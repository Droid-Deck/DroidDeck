//! What one download may ask of each content host. A host that answers HTTP 403 gets an access token
//! (`ContentServerDirectory.GetCDNAuthToken`, one per app, depot and host) and is asked again; a host
//! that still refuses, or that Steam gives no token for, is left out for the rest of the download,
//! unless a depot it did not refuse has no other host left.
//! Tokens stay in memory and never reach a log line or an error.

use crate::fetch_core::{HostAccess, HostState};
use crate::steam::pb::ccontentserverdirectory::CContentServerDirectoryServerInfo;
use std::collections::HashMap;
use std::sync::Mutex;
use std::time::{Duration, Instant};

const TOKEN_ATTEMPTS: u32 = 2;
/// A token is replaced this long before it expires, or in the last quarter of a shorter life.
const RENEW_MARGIN: Duration = Duration::from_secs(60);
/// A token refused sooner than this after it was issued did not run out: the host does not want it.
const MIN_TOKEN_AGE: Duration = if cfg!(test) {
    Duration::from_millis(300)
} else {
    Duration::from_secs(60)
};

/// A token with less than this left is used until it is refused: renewing it first would never end.
const MIN_TOKEN_LIFE: Duration = if cfg!(test) {
    Duration::from_millis(100)
} else {
    Duration::from_secs(5)
};

pub enum TokenAnswer {
    Granted {
        token: String,
        /// None when the expiry is missing or already past by this device's clock.
        valid_for: Option<Duration>,
    },
    Refused(String),
    NoAnswer,
}

pub trait TokenSource: Sync {
    /// Asks Steam for a token. Returns early once `stop` says so.
    fn cdn_token(&self, app_id: u32, depot_id: u32, host: &str, stop: &dyn Fn() -> bool) -> TokenAnswer;
}

#[derive(Clone, Debug, Eq, Hash, PartialEq)]
struct Key {
    app_id: u32,
    depot_id: u32,
    host: String,
}

impl Key {
    fn new(app_id: u32, depot_id: u32, server: &CContentServerDirectoryServerInfo) -> Self {
        Self {
            app_id,
            depot_id,
            host: crate::steam::cdn::host_key(server),
        }
    }
}

struct Token {
    grant: u64,
    query: String,
    issued: Instant,
    renew_at: Option<Instant>,
    accepted: bool,
}

enum Slot {
    Wanted,
    Held(Token),
}

#[derive(Clone, Copy, PartialEq, Eq)]
enum Why {
    RefusedToken,
    NoAccess,
    NoAnswer,
}

struct Dropped {
    key: Key,
    why: Why,
}

#[derive(Default)]
struct State {
    slots: HashMap<Key, Slot>,
    dropped: Vec<Dropped>,
    grants: u64,
}

pub struct CdnAccess<'a> {
    tokens: &'a dyn TokenSource,
    log: &'a (dyn Fn(&str) + Sync),
    state: Mutex<State>,
}

fn describe(server: &CContentServerDirectoryServerInfo) -> String {
    let kind = if server.server_type.is_empty() { "unknown" } else { &server.server_type };
    format!("host={} type={kind}", crate::steam::cdn::host_key(server))
}

/// The token as a URL query: Steam sends it with or without the leading `?`.
fn as_query(token: &str) -> Option<String> {
    let token = token.trim().trim_start_matches('?');
    (!token.is_empty()).then(|| format!("?{token}"))
}

impl<'a> CdnAccess<'a> {
    pub fn new(tokens: &'a dyn TokenSource, log: &'a (dyn Fn(&str) + Sync)) -> Self {
        Self {
            tokens,
            log,
            state: Mutex::new(State::default()),
        }
    }

    /// The indexes of the servers to use for a depot, in their given order: those no depot of this download
    /// left out, or, when there are none, those this depot did not.
    pub fn open(&self, app_id: u32, depot_id: u32, servers: &[CContentServerDirectoryServerInfo]) -> Vec<usize> {
        let state = self.state.lock().expect("cdn access poisoned");
        let keys: Vec<Key> = servers.iter().map(|s| Key::new(app_id, depot_id, s)).collect();
        let pick = |out: &dyn Fn(&Key) -> bool| (0..keys.len()).filter(|&i| !out(&keys[i])).collect::<Vec<_>>();
        let unused = pick(&|key| state.dropped.iter().any(|d| d.key.host == key.host));
        if unused.is_empty() {
            pick(&|key| state.is_dropped(key))
        } else {
            unused
        }
    }

    /// Why no server is left for a depot, for the player.
    pub fn refusal(&self, app_id: u32, depot_id: u32) -> String {
        let state = self.state.lock().expect("cdn access poisoned");
        let dropped: Vec<Why> = state
            .dropped
            .iter()
            .filter(|d| (d.key.app_id, d.key.depot_id) == (app_id, depot_id))
            .map(|d| d.why)
            .collect();
        let why: Vec<String> = [
            (Why::RefusedToken, "refused even with access from Steam"),
            (Why::NoAccess, "Steam gave no access"),
            (Why::NoAnswer, "Steam did not answer"),
        ]
        .into_iter()
        .map(|(why, text)| (dropped.iter().filter(|d| **d == why).count(), text))
        .filter(|(count, _)| *count > 0)
        .map(|(count, text)| format!("{text}: {count}"))
        .collect();
        format!(
            "Steam's download servers refused these files (HTTP 403). Servers tried: {} ({})",
            dropped.len(),
            why.join(", ")
        )
    }

    /// Access to `servers` for one depot, as the fetch core asks for it.
    pub fn for_depot<'b>(
        &'b self,
        app_id: u32,
        depot_id: u32,
        servers: &'b [CContentServerDirectoryServerInfo],
    ) -> DepotAccess<'b> {
        DepotAccess {
            access: self,
            app_id,
            depot_id,
            servers,
        }
    }

    fn say(&self, line: String) {
        (self.log)(&line);
    }
}

impl State {
    fn is_dropped(&self, key: &Key) -> bool {
        self.dropped.iter().any(|d| d.key == *key)
    }

    /// False when the host was already left out.
    fn drop_host(&mut self, key: &Key, why: Why) -> bool {
        if self.is_dropped(key) {
            return false;
        }
        self.dropped.push(Dropped { key: key.clone(), why });
        true
    }
}

pub struct DepotAccess<'a> {
    access: &'a CdnAccess<'a>,
    app_id: u32,
    depot_id: u32,
    servers: &'a [CContentServerDirectoryServerInfo],
}

impl DepotAccess<'_> {
    fn key(&self, host: usize) -> Key {
        Key::new(self.app_id, self.depot_id, &self.servers[host])
    }
}

impl HostAccess for DepotAccess<'_> {
    fn state(&self, host: usize) -> HostState {
        let key = self.key(host);
        let state = self.access.state.lock().expect("cdn access poisoned");
        if state.is_dropped(&key) {
            return HostState::Dropped;
        }
        match state.slots.get(&key) {
            Some(Slot::Wanted) => HostState::Renew,
            Some(Slot::Held(t)) if t.renew_at.is_some_and(|at| at <= Instant::now()) => HostState::Renew,
            _ => HostState::Ready,
        }
    }

    fn grant(&self, host: usize) -> (u64, String) {
        let state = self.access.state.lock().expect("cdn access poisoned");
        match state.slots.get(&self.key(host)) {
            Some(Slot::Held(t)) => (t.grant, t.query.clone()),
            _ => (0, String::new()),
        }
    }

    fn accepted(&self, host: usize, grant: u64) {
        if grant == 0 {
            return;
        }
        let mut state = self.access.state.lock().expect("cdn access poisoned");
        if let Some(Slot::Held(t)) = state.slots.get_mut(&self.key(host)) {
            if t.grant == grant {
                t.accepted = true;
            }
        }
    }

    fn refused(&self, host: usize, grant: u64) {
        let key = self.key(host);
        let server = describe(&self.servers[host]);
        let depot = self.depot_id;
        let line = {
            let mut state = self.access.state.lock().expect("cdn access poisoned");
            if state.is_dropped(&key) {
                return;
            }
            let ran_out = match state.slots.get(&key) {
                None => None,
                Some(Slot::Wanted) => return,
                // Sent before the token in use was issued.
                Some(Slot::Held(t)) if t.grant != grant => return,
                Some(Slot::Held(t)) => {
                    let due = t.renew_at.is_some_and(|at| at <= Instant::now());
                    Some(t.accepted && (due || t.issued.elapsed() >= MIN_TOKEN_AGE))
                }
            };
            match ran_out {
                None => {
                    state.slots.insert(key, Slot::Wanted);
                    format!("cdn-refused {server} depot={depot} status=403 signed=no next=ask-steam")
                }
                Some(true) => {
                    state.slots.insert(key, Slot::Wanted);
                    format!("cdn-refused {server} depot={depot} status=403 signed=yes next=renew")
                }
                Some(false) => {
                    state.drop_host(&key, Why::RefusedToken);
                    format!("cdn-dropped {server} depot={depot} reason=refused-while-signed status=403")
                }
            }
        };
        self.access.say(line);
    }

    fn renew(&self, host: usize, stop: &dyn Fn() -> bool) {
        let key = self.key(host);
        let server = describe(&self.servers[host]);
        let depot = self.depot_id;
        // Steam issues the token for the directory's `host`; requests go to `vhost` when there is one.
        let asked_host = &self.servers[host].host;
        let (mut why, mut reason) = (Why::NoAnswer, "steam-did-not-answer".to_string());
        for _ in 0..TOKEN_ATTEMPTS {
            if stop() {
                return;
            }
            match self.access.tokens.cdn_token(self.app_id, depot, asked_host, stop) {
                TokenAnswer::Granted { token, valid_for } => {
                    let Some(query) = as_query(&token) else {
                        (why, reason) = (Why::NoAccess, "steam-has-no-access-for-it".to_string());
                        break;
                    };
                    let now = Instant::now();
                    let valid_for = valid_for.filter(|life| *life >= MIN_TOKEN_LIFE);
                    let renew_at = valid_for.and_then(|life| now.checked_add(life - RENEW_MARGIN.min(life / 4)));
                    {
                        let mut state = self.access.state.lock().expect("cdn access poisoned");
                        state.grants += 1;
                        let grant = state.grants;
                        state.slots.insert(
                            key,
                            Slot::Held(Token {
                                grant,
                                query,
                                issued: now,
                                renew_at,
                                accepted: false,
                            }),
                        );
                    }
                    let valid = valid_for.map_or("unknown".to_string(), |life| format!("{}s", life.as_secs()));
                    self.access.say(format!("cdn-signed {server} depot={depot} valid_for={valid}"));
                    return;
                }
                TokenAnswer::Refused(answer) => {
                    (why, reason) = (Why::NoAccess, format!("steam-refused-access {answer}"));
                    break;
                }
                TokenAnswer::NoAnswer => {}
            }
        }
        if stop() {
            return;
        }
        let dropped = self
            .access
            .state
            .lock()
            .expect("cdn access poisoned")
            .drop_host(&key, why);
        if dropped {
            self.access.say(format!("cdn-dropped {server} depot={depot} reason={reason}"));
        }
    }
}

#[cfg(test)]
pub mod testing {
    use super::*;
    use std::io::{BufRead, BufReader, Write};
    use std::net::TcpListener;
    use std::sync::atomic::{AtomicUsize, Ordering};
    use std::sync::Arc;

    type Answer = dyn Fn(&str, &str) -> (u16, Vec<u8>) + Send + Sync;

    /// A content host on this machine; `answer` gets the path and the query of each request.
    pub struct ContentHost {
        pub host: String,
        hits: Arc<AtomicUsize>,
    }

    impl ContentHost {
        pub fn hits(&self) -> usize {
            self.hits.load(Ordering::SeqCst)
        }

        pub fn server(&self) -> CContentServerDirectoryServerInfo {
            CContentServerDirectoryServerInfo {
                server_type: "CDN".into(),
                host: self.host.clone(),
                ..Default::default()
            }
        }
    }

    pub fn content_host(answer: impl Fn(&str, &str) -> (u16, Vec<u8>) + Send + Sync + 'static) -> ContentHost {
        let listener = TcpListener::bind("127.0.0.1:0").unwrap();
        let host = listener.local_addr().unwrap().to_string();
        let hits = Arc::new(AtomicUsize::new(0));
        let counter = Arc::clone(&hits);
        let answer: Arc<Answer> = Arc::new(answer);
        std::thread::spawn(move || {
            for stream in listener.incoming().flatten() {
                let (answer, counter) = (Arc::clone(&answer), Arc::clone(&counter));
                std::thread::spawn(move || {
                    let mut reader = BufReader::new(stream);
                    let mut request = String::new();
                    let _ = reader.read_line(&mut request);
                    let mut line = String::new();
                    while reader.read_line(&mut line).is_ok_and(|n| n > 0) && !line.trim().is_empty() {
                        line.clear();
                    }
                    counter.fetch_add(1, Ordering::SeqCst);
                    let target = request.split(' ').nth(1).unwrap_or("/");
                    let (path, query) = target.split_once('?').unwrap_or((target, ""));
                    let (status, body) = answer(path, query);
                    let head = format!(
                        "HTTP/1.1 {status} X\r\nContent-Length: {}\r\nConnection: close\r\n\r\n",
                        body.len()
                    );
                    let mut stream = reader.into_inner();
                    let _ = stream.write_all(head.as_bytes());
                    let _ = stream.write_all(&body);
                });
            }
        });
        ContentHost { host, hits }
    }

    /// Hands out `t=<n>` tokens for hosts `grants` accepts, each valid for `life`.
    pub struct FakeSteam {
        pub life: Option<Duration>,
        pub grants: fn(&str) -> bool,
        pub hangs: bool,
        pub asked: Mutex<Vec<(u32, u32, String)>>,
        pub issued: AtomicUsize,
    }

    impl FakeSteam {
        pub fn new(grants: fn(&str) -> bool) -> Self {
            Self {
                life: Some(Duration::from_secs(3600)),
                grants,
                hangs: false,
                asked: Mutex::new(Vec::new()),
                issued: AtomicUsize::new(0),
            }
        }
    }

    impl TokenSource for FakeSteam {
        fn cdn_token(&self, app_id: u32, depot_id: u32, host: &str, stop: &dyn Fn() -> bool) -> TokenAnswer {
            self.asked.lock().unwrap().push((app_id, depot_id, host.to_string()));
            if self.hangs {
                while !stop() {
                    std::thread::sleep(Duration::from_millis(10));
                }
                return TokenAnswer::NoAnswer;
            }
            if !(self.grants)(host) {
                return TokenAnswer::Refused("eresult=15 AccessDenied".into());
            }
            let n = self.issued.fetch_add(1, Ordering::SeqCst) + 1;
            TokenAnswer::Granted {
                token: format!("?t=secret{n}"),
                valid_for: self.life,
            }
        }
    }
}

#[cfg(test)]
mod tests {
    use super::testing::FakeSteam;
    use super::*;

    fn server(host: &str) -> CContentServerDirectoryServerInfo {
        CContentServerDirectoryServerInfo {
            server_type: "CDN".into(),
            host: host.into(),
            ..Default::default()
        }
    }

    const GO: &dyn Fn() -> bool = &|| false;

    #[test]
    fn a_refused_host_gets_a_token_for_its_app_and_depot() {
        let steam = FakeSteam::new(|_| true);
        let lines = Mutex::new(Vec::new());
        let log = |l: &str| lines.lock().unwrap().push(l.to_string());
        let access = CdnAccess::new(&steam, &log);
        let servers = [server("a"), server("b")];
        let depot = access.for_depot(10, 11, &servers);
        assert_eq!(depot.grant(0), (0, String::new()));
        depot.refused(0, 0);
        assert_eq!(depot.state(0), HostState::Renew);
        assert_eq!(depot.state(1), HostState::Ready);
        depot.renew(0, GO);
        assert_eq!(depot.state(0), HostState::Ready);
        assert_eq!(depot.grant(0), (1, "?t=secret1".to_string()));
        assert_eq!(*steam.asked.lock().unwrap(), [(10, 11, "a".to_string())]);
        // A request sent before the token was there says nothing about the token.
        depot.refused(0, 0);
        assert_eq!(depot.state(0), HostState::Ready);
        // Another depot of the same download has a token of its own.
        assert_eq!(access.for_depot(10, 12, &servers).grant(0).0, 0);
        assert!(lines.lock().unwrap().iter().all(|l| !l.contains("secret")));
    }

    #[test]
    fn a_host_that_refuses_its_token_is_left_out_while_another_is_there() {
        let steam = FakeSteam::new(|_| true);
        let access = CdnAccess::new(&steam, &|_| {});
        let servers = [server("a"), server("b")];
        let depot = access.for_depot(10, 11, &servers);
        depot.refused(0, 0);
        depot.renew(0, GO);
        depot.accepted(0, 1);
        depot.refused(0, 1);
        assert_eq!(depot.state(0), HostState::Dropped);
        assert_eq!(access.open(10, 11, &servers), [1]);
        assert_eq!(access.open(10, 12, &servers), [1]);
        // Its token was for depot 11 only, so another depot may still ask when nothing else is left.
        assert_eq!(access.for_depot(10, 12, &servers).state(0), HostState::Ready);
        assert_eq!(access.open(10, 12, &servers[..1]), [0]);
        assert!(access.open(10, 11, &servers[..1]).is_empty());
    }

    #[test]
    fn a_token_is_renewed_before_it_expires_or_when_a_used_one_runs_out() {
        let mut steam = FakeSteam::new(|_| true);
        steam.life = Some(Duration::from_millis(400));
        let access = CdnAccess::new(&steam, &|_| {});
        let servers = [server("a")];
        let depot = access.for_depot(10, 11, &servers);
        depot.refused(0, 0);
        depot.renew(0, GO);
        assert_eq!(depot.state(0), HostState::Ready);
        std::thread::sleep(Duration::from_millis(320));
        assert_eq!(depot.state(0), HostState::Renew);

        let mut steam = FakeSteam::new(|_| true);
        steam.life = None;
        let access = CdnAccess::new(&steam, &|_| {});
        let depot = access.for_depot(10, 11, &servers);
        depot.refused(0, 0);
        depot.renew(0, GO);
        depot.accepted(0, 1);
        std::thread::sleep(MIN_TOKEN_AGE);
        assert_eq!(depot.state(0), HostState::Ready);
        depot.refused(0, 1);
        assert_eq!(depot.state(0), HostState::Renew);
        depot.renew(0, GO);
        assert_eq!(depot.grant(0).0, 2);
    }

    #[test]
    fn a_short_lived_token_is_renewed_when_it_ran_out_and_used_when_it_is_nearly_over() {
        let mut steam = FakeSteam::new(|_| true);
        steam.life = Some(Duration::from_millis(120));
        let access = CdnAccess::new(&steam, &|_| {});
        let servers = [server("a")];
        let depot = access.for_depot(10, 11, &servers);
        depot.refused(0, 0);
        depot.renew(0, GO);
        depot.accepted(0, 1);
        std::thread::sleep(Duration::from_millis(100));
        // Sent while the token was good, answered after it ran out.
        depot.refused(0, 1);
        assert_eq!(depot.state(0), HostState::Renew);

        let mut steam = FakeSteam::new(|_| true);
        steam.life = Some(Duration::from_millis(1));
        let access = CdnAccess::new(&steam, &|_| {});
        let depot = access.for_depot(10, 11, &servers);
        depot.refused(0, 0);
        depot.renew(0, GO);
        std::thread::sleep(Duration::from_millis(5));
        assert_eq!(depot.state(0), HostState::Ready);
    }

    #[test]
    fn the_refusal_says_how_many_servers_had_access() {
        let steam = FakeSteam::new(|host| host != "b");
        let access = CdnAccess::new(&steam, &|_| {});
        let servers = [server("a"), server("b")];
        let depot = access.for_depot(10, 11, &servers);
        for host in 0..2 {
            depot.refused(host, 0);
            depot.renew(host, GO);
        }
        depot.refused(0, 1);
        assert!(access.open(10, 11, &servers).is_empty());
        assert_eq!(
            access.refusal(10, 11),
            "Steam's download servers refused these files (HTTP 403). Servers tried: 2 \
             (refused even with access from Steam: 1, Steam gave no access: 1)"
        );
    }

    #[test]
    fn a_stopped_renewal_leaves_the_host_as_it_was() {
        let steam = FakeSteam::new(|_| true);
        let access = CdnAccess::new(&steam, &|_| {});
        let servers = [server("a")];
        let depot = access.for_depot(10, 11, &servers);
        depot.refused(0, 0);
        depot.renew(0, &|| true);
        assert_eq!(depot.state(0), HostState::Renew);
        assert!(steam.asked.lock().unwrap().is_empty());
    }

    #[test]
    fn a_token_without_its_question_mark_still_makes_a_query() {
        assert_eq!(as_query("?a=b"), Some("?a=b".into()));
        assert_eq!(as_query("a=b"), Some("?a=b".into()));
        assert_eq!(as_query(" ? "), None);
    }
}
