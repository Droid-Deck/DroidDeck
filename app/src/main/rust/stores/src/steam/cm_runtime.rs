use crate::steam::cm_client::{decode_multi_records, CMClientCore, ClientState, InboundAction};
use crate::steam::cmsg_protobuf_header::{CMsgProtoBufHeader, INVALID_JOB_ID};
use crate::steam::emsg::{has_proto_flag, strip_proto_flag, EMsg};
use crate::steam::encrypted_channel::{ChannelDisconnectReason, ChannelState, EncryptedChannel};
use crate::steam::heartbeat::Heartbeat;
use crate::steam::job_manager::{JobManager, JobResult};
use crate::steam::pb::cmsg_client_pics::CMsgClientPICSProductInfoResponse;
use crate::steam::pb::cmsg_clientserver_login::CMsgClientLogonResponse;
use crate::steam::proto_envelope::decode_proto_envelope;
use crate::steam::transport::Transport;
use crate::steam::wire_format::read_u32_le;
use std::collections::HashMap;
use std::panic::{self, AssertUnwindSafe};
use std::sync::{Arc, Mutex};
use std::time::Duration;
use zeroize::Zeroize;

type StateCallback = Box<dyn Fn(ClientState) + Send + Sync + 'static>;
type ClientMessageCallback = Box<dyn Fn(EMsg, &CMsgProtoBufHeader, &[u8]) + Send + Sync + 'static>;

/// MULTI batches nest at most this deep (Steam sends one level).
const MAX_MULTI_DEPTH: u32 = 2;

pub struct CMClientRuntime {
    flush: Mutex<()>,
    core: Arc<CMClientCore>,
    channel: EncryptedChannel,
    jobs: JobManager,
    heartbeat: Mutex<Heartbeat>,
    pics_product_info: Mutex<HashMap<u64, CMsgClientPICSProductInfoResponse>>,
    on_state: Mutex<Option<StateCallback>>,
    on_client_message: Mutex<Option<ClientMessageCallback>>,
}

impl CMClientRuntime {
    pub fn new(core: Arc<CMClientCore>, transport: Box<dyn Transport>) -> Arc<Self> {
        let runtime = Arc::new(Self {
            flush: Mutex::new(()),
            core,
            channel: EncryptedChannel::new(transport),
            jobs: JobManager::default(),
            heartbeat: Mutex::new(Heartbeat::default()),
            pics_product_info: Mutex::new(HashMap::new()),
            on_state: Mutex::new(None),
            on_client_message: Mutex::new(None),
        });

        let weak = Arc::downgrade(&runtime);
        runtime.channel.set_on_connected(move || {
            if let Some(runtime) = weak.upgrade() {
                runtime.on_channel_connected();
            }
        });

        let weak = Arc::downgrade(&runtime);
        runtime.channel.set_on_disconnected(move |reason, detail| {
            if let Some(runtime) = weak.upgrade() {
                runtime.on_channel_disconnected(reason, detail);
            }
        });

        let weak = Arc::downgrade(&runtime);
        runtime.channel.set_on_message(move |bytes| {
            if let Some(runtime) = weak.upgrade() {
                runtime.handle_channel_message(bytes);
            }
        });

        runtime
    }

    pub fn core(&self) -> &Arc<CMClientCore> {
        &self.core
    }

    pub fn connect(&self, url: &str) -> bool {
        self.core.set_state(ClientState::Connecting);
        self.notify_state(ClientState::Connecting);
        if self.channel.connect(url) {
            true
        } else {
            self.core.set_state(ClientState::Disconnected);
            self.notify_state(ClientState::Disconnected);
            false
        }
    }

    pub fn disconnect(&self) {
        self.heartbeat.lock().expect("heartbeat poisoned").stop();
        self.channel.disconnect();
        self.jobs.fail_all("CMClient disconnected");
        self.core.reset_session_identity();
        self.core.set_state(ClientState::Disconnected);
        self.notify_state(ClientState::Disconnected);
    }

    pub fn set_ca_bundle_path(&self, path: &str) {
        self.channel.set_ca_bundle_path(path);
    }

    pub fn set_on_state<F>(&self, callback: F)
    where
        F: Fn(ClientState) + Send + Sync + 'static,
    {
        *self.on_state.lock().expect("runtime callback poisoned") = Some(Box::new(callback));
    }

    pub fn set_on_client_message<F>(&self, callback: F)
    where
        F: Fn(EMsg, &CMsgProtoBufHeader, &[u8]) + Send + Sync + 'static,
    {
        *self
            .on_client_message
            .lock()
            .expect("runtime callback poisoned") = Some(Box::new(callback));
    }

    pub fn next_job_id(&self) -> u64 {
        self.jobs.next_job_id()
    }

    pub fn track_job<F>(&self, job_id: u64, callback: F, timeout: Option<Duration>)
    where
        F: FnOnce(JobResult) + Send + 'static,
    {
        self.jobs.track(job_id, callback, timeout);
    }

    pub fn flush_outbound(&self) -> usize {
        if self.channel.state() != ChannelState::Encrypted {
            return 0;
        }
        // One flush at a time, so two flushers cannot send queued wires out of order.
        let _flushing = self.flush.lock().expect("flush poisoned");
        let mut wires = self.core.take_outbound_wires();
        let mut sent = 0usize;
        for idx in 0..wires.len() {
            if self.channel.send(&wires[idx]) {
                // Outbound wires can hold the logon token; clear each one once it is sent.
                wires[idx].zeroize();
                sent += 1;
                continue;
            }
            self.core.restore_outbound_wires_front(wires.split_off(idx));
            break;
        }
        sent
    }

    pub fn handle_channel_message(self: &Arc<Self>, bytes: &[u8]) -> InboundAction {
        self.handle_message_at(bytes, 0)
    }

    fn handle_message_at(self: &Arc<Self>, bytes: &[u8], depth: u32) -> InboundAction {
        let Some(envelope) = decode_proto_envelope(bytes) else {
            return self.handle_non_proto_message(bytes);
        };
        self.process_envelope(envelope.emsg, &envelope.header, &envelope.body, depth)
    }

    fn process_envelope(
        self: &Arc<Self>,
        emsg: EMsg,
        header: &CMsgProtoBufHeader,
        body: &[u8],
        depth: u32,
    ) -> InboundAction {
        let action = self.core.route_inbound(emsg, header, body);
        match &action {
            InboundAction::Multi => {
                if depth >= MAX_MULTI_DEPTH {
                    return InboundAction::ParseFailed("MULTI nested too deep");
                }
                if let Some(records) = decode_multi_records(body) {
                    for record in records {
                        self.handle_message_at(&record, depth + 1);
                    }
                }
            }
            InboundAction::DeliverJob(result) => {
                self.jobs.deliver(
                    header.jobid_target,
                    result.eresult,
                    result.error_message.clone(),
                    &result.body,
                );
            }
            InboundAction::LogonOk => {
                // No persona or friends traffic: this session exists only to download.
                self.start_heartbeat_from_logon(body);
                self.notify_state(ClientState::LoggedOn);
                self.notify_client_message(emsg, header, body);
            }
            InboundAction::LoggedOff => {
                self.heartbeat.lock().expect("heartbeat poisoned").stop();
                self.notify_state(self.core.state());
                self.notify_client_message(emsg, header, body);
            }
            InboundAction::Ignored | InboundAction::ParseFailed(_) => {}
            InboundAction::PicsProductInfo => self.handle_pics_product_info(header, body),
            InboundAction::LicenseList(_) | InboundAction::ClientMessage => {
                self.notify_client_message(emsg, header, body);
            }
        }
        action
    }

    fn on_channel_connected(self: &Arc<Self>) {
        // Always send ClientHello first; pre-existing queued wires (e.g. a
        // logon enqueued before the channel finished negotiating) must come
        // after the Hello or Steam rejects the conversation as malformed.
        // If a Hello was already prequeued, do not duplicate it.
        let queued = self.core.take_outbound_wires();
        let head_is_hello = queued
            .first()
            .and_then(|wire| decode_proto_envelope(wire))
            .is_some_and(|env| env.emsg == EMsg::CLIENT_HELLO);
        let combined = if head_is_hello {
            queued
        } else {
            let hello = self.core.build_client_hello().wire;
            let mut combined = Vec::with_capacity(queued.len() + 1);
            combined.push(hello);
            combined.extend(queued);
            combined
        };
        self.core.restore_outbound_wires_front(combined);
        // Connected is published only once Hello heads the queue, so a logon queued by a waiter
        // that wakes on it cannot get ahead of the Hello.
        self.core.set_state(ClientState::Connected);
        self.notify_state(ClientState::Connected);
        self.flush_outbound();
    }

    fn on_channel_disconnected(self: &Arc<Self>, _reason: ChannelDisconnectReason, detail: &str) {
        self.heartbeat.lock().expect("heartbeat poisoned").stop();
        self.jobs
            .fail_all(&format!("channel disconnected: {detail}"));
        self.pics_product_info
            .lock()
            .expect("pics product info poisoned")
            .clear();
        self.core.reset_session_identity();
        self.core.set_state(ClientState::Disconnected);
        self.notify_state(ClientState::Disconnected);
    }

    fn handle_pics_product_info(&self, header: &CMsgProtoBufHeader, body: &[u8]) {
        if header.jobid_target == INVALID_JOB_ID {
            return;
        }
        let mut pending = self
            .pics_product_info
            .lock()
            .expect("pics product info poisoned");
        // Fragments of jobs that timed out or failed are dropped, and a late one starts nothing.
        pending.retain(|job, _| self.jobs.is_tracked(*job));
        let Some(response) = CMsgClientPICSProductInfoResponse::deserialize(body) else {
            pending.remove(&header.jobid_target);
            drop(pending);
            // 0 (Invalid) is a failure to every caller; -1 would be delivered as success.
            self.jobs.deliver(
                header.jobid_target,
                0,
                "PICS product-info parse failed".to_string(),
                &[],
            );
            return;
        };
        if !self.jobs.is_tracked(header.jobid_target) {
            return;
        }
        if response.response_pending {
            let acc = pending.entry(header.jobid_target).or_default();
            merge_pics_product_info(acc, response);
            return;
        }
        let mut merged = pending.remove(&header.jobid_target).unwrap_or_default();
        merge_pics_product_info(&mut merged, response);
        let body = merged.serialize();
        self.jobs
            .deliver(header.jobid_target, 1, String::new(), &body);
    }

    fn start_heartbeat_from_logon(self: &Arc<Self>, body: &[u8]) {
        let Some(resp) = CMsgClientLogonResponse::deserialize(body) else {
            return;
        };
        if resp.heartbeat_seconds <= 0 {
            return;
        }
        let weak = Arc::downgrade(self);
        let interval = Duration::from_secs(resp.heartbeat_seconds as u64);
        self.heartbeat
            .lock()
            .expect("heartbeat poisoned")
            .start(interval, move || {
                if let Some(runtime) = weak.upgrade() {
                    runtime
                        .core
                        .enqueue_wire(runtime.core.build_heartbeat().wire);
                    runtime.flush_outbound();
                }
            });
    }

    fn handle_non_proto_message(&self, bytes: &[u8]) -> InboundAction {
        if bytes.len() >= 4 {
            let raw = read_u32_le(bytes);
            if !has_proto_flag(raw) {
                let legacy = strip_proto_flag(raw);
                if legacy == EMsg::CHANNEL_ENCRYPT_REQUEST
                    || legacy == EMsg::CHANNEL_ENCRYPT_RESPONSE
                    || legacy == EMsg::CHANNEL_ENCRYPT_RESULT
                {
                    return InboundAction::Ignored;
                }
            }
        }
        InboundAction::ParseFailed("ProtoEnvelope")
    }

    fn notify_state(&self, state: ClientState) {
        if let Some(callback) = self
            .on_state
            .lock()
            .expect("runtime callback poisoned")
            .as_ref()
        {
            let _ = panic::catch_unwind(AssertUnwindSafe(|| callback(state)));
        }
    }

    fn notify_client_message(&self, emsg: EMsg, header: &CMsgProtoBufHeader, body: &[u8]) {
        if let Some(callback) = self
            .on_client_message
            .lock()
            .expect("runtime callback poisoned")
            .as_ref()
        {
            let _ = panic::catch_unwind(AssertUnwindSafe(|| callback(emsg, header, body)));
        }
    }
}

fn merge_pics_product_info(
    acc: &mut CMsgClientPICSProductInfoResponse,
    mut next: CMsgClientPICSProductInfoResponse,
) {
    acc.apps.append(&mut next.apps);
    acc.packages.append(&mut next.packages);
    acc.unknown_appids.append(&mut next.unknown_appids);
    acc.unknown_packageids.append(&mut next.unknown_packageids);
    if next.http_min_size > 0 {
        acc.http_min_size = next.http_min_size;
    }
    if !next.http_host.is_empty() {
        acc.http_host = next.http_host;
    }
    acc.meta_data_only = next.meta_data_only;
    acc.response_pending = false;
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::steam::proto_envelope::encode_proto_envelope;
    use crate::steam::proto_wire::Writer as ProtoWriter;
    use crate::steam::transport::{ConnectedCallback, DisconnectedCallback, MessageCallback};
    use crate::steam::transport::{TransportDisconnectReason, TransportState};
    use crate::steam::wire_format::Writer as WireWriter;
    use std::sync::mpsc;

    #[test]
    fn connected_channel_sends_client_hello_and_reports_state() {
        let shared = Arc::new(MockTransportState::default());
        let runtime = runtime_with_shared_transport(Arc::clone(&shared));
        let states = Arc::new(Mutex::new(Vec::new()));
        let states_cb = Arc::clone(&states);
        runtime.set_on_state(move |state| states_cb.lock().unwrap().push(state));

        assert!(runtime.connect("wss://cm.example.com:443/cmsocket/"));
        shared.fire_connected();

        assert_eq!(
            states.lock().unwrap().as_slice(),
            &[ClientState::Connecting, ClientState::Connected]
        );
        let sent = shared.take_sent();
        assert_eq!(
            decode_proto_envelope(&sent[0]).unwrap().emsg,
            EMsg::CLIENT_HELLO
        );
    }

    #[test]
    fn connected_channel_flushes_prequeued_hello_without_duplicate() {
        let shared = Arc::new(MockTransportState::default());
        let runtime = runtime_with_shared_transport(Arc::clone(&shared));
        runtime
            .core
            .enqueue_wire(runtime.core.build_client_hello().wire);

        assert!(runtime.connect("wss://cm.example.com:443/cmsocket/"));
        shared.fire_connected();

        let sent = shared.take_sent();
        assert_eq!(sent.len(), 1);
        assert_eq!(
            decode_proto_envelope(&sent[0]).unwrap().emsg,
            EMsg::CLIENT_HELLO
        );
    }

    #[test]
    fn flush_outbound_preserves_core_queue_order() {
        let shared = Arc::new(MockTransportState::default());
        let runtime = runtime_with_shared_transport(Arc::clone(&shared));
        assert!(runtime.connect("wss://cm.example.com:443/cmsocket/"));
        shared.fire_connected();
        shared.take_sent();

        runtime.core.enqueue_wire(vec![1, 2, 3]);
        runtime.core.enqueue_wire(vec![4, 5, 6]);
        assert_eq!(runtime.flush_outbound(), 2);
        assert_eq!(shared.take_sent(), vec![vec![1, 2, 3], vec![4, 5, 6]]);
    }

    #[test]
    fn inbound_job_response_is_delivered() {
        let shared = Arc::new(MockTransportState::default());
        let runtime = runtime_with_shared_transport(shared);
        let job_id = runtime.next_job_id();
        let (tx, rx) = mpsc::channel();
        runtime.track_job(job_id, move |result| tx.send(result).unwrap(), None);

        let header = CMsgProtoBufHeader {
            jobid_target: job_id,
            eresult: 1,
            ..Default::default()
        };
        let wire = encode_proto_envelope(EMsg::SERVICE_METHOD_RESPONSE, &header, b"reply");
        assert_eq!(
            runtime.handle_channel_message(&wire),
            InboundAction::DeliverJob(JobResult {
                eresult: 1,
                error_message: String::new(),
                body: b"reply".to_vec(),
                synthetic_failure: false,
            })
        );
        assert_eq!(rx.recv().unwrap().body, b"reply");
    }

    #[test]
    fn multi_records_are_redispatched() {
        let shared = Arc::new(MockTransportState::default());
        let runtime = runtime_with_shared_transport(shared);
        let (tx, rx) = mpsc::channel();
        runtime.set_on_client_message(move |emsg, _, body| {
            tx.send((emsg, body.to_vec())).unwrap();
        });

        let inner = encode_proto_envelope(
            EMsg::CLIENT_SESSION_TOKEN,
            &CMsgProtoBufHeader::default(),
            &account_info_body("Ada"),
        );
        let mut records = Vec::new();
        WireWriter::new(&mut records).u32(inner.len() as u32);
        records.extend_from_slice(&inner);
        let mut multi_body = Vec::new();
        ProtoWriter::new(&mut multi_body).bytes_field(2, &records);
        let multi = encode_proto_envelope(EMsg::MULTI, &CMsgProtoBufHeader::default(), &multi_body);

        assert_eq!(runtime.handle_channel_message(&multi), InboundAction::Multi);
        assert_eq!(
            rx.recv().unwrap(),
            (EMsg::CLIENT_SESSION_TOKEN, account_info_body("Ada"))
        );
    }

    #[test]
    fn legacy_channel_encrypt_frames_are_ignored() {
        let shared = Arc::new(MockTransportState::default());
        let runtime = runtime_with_shared_transport(shared);
        let mut legacy = Vec::new();
        WireWriter::new(&mut legacy).u32(EMsg::CHANNEL_ENCRYPT_REQUEST.0);
        assert_eq!(
            runtime.handle_channel_message(&legacy),
            InboundAction::Ignored
        );
    }

    fn runtime_with_shared_transport(shared: Arc<MockTransportState>) -> Arc<CMClientRuntime> {
        CMClientRuntime::new(
            Arc::new(CMClientCore::default()),
            Box::new(MockTransport { shared }),
        )
    }

    fn account_info_body(name: &str) -> Vec<u8> {
        let mut body = Vec::new();
        ProtoWriter::new(&mut body).string_field(1, name);
        body
    }

    struct MockTransportState {
        state: Mutex<TransportState>,
        connected: Mutex<Option<ConnectedCallback>>,
        disconnected: Mutex<Option<DisconnectedCallback>>,
        message: Mutex<Option<MessageCallback>>,
        sent: Mutex<Vec<Vec<u8>>>,
    }

    impl Default for MockTransportState {
        fn default() -> Self {
            Self {
                state: Mutex::new(TransportState::Disconnected),
                connected: Mutex::new(None),
                disconnected: Mutex::new(None),
                message: Mutex::new(None),
                sent: Mutex::new(Vec::new()),
            }
        }
    }

    impl MockTransportState {
        fn fire_connected(&self) {
            *self.state.lock().unwrap() = TransportState::Connected;
            if let Some(callback) = self.connected.lock().unwrap().as_ref() {
                callback();
            }
        }

        #[allow(dead_code)]
        fn fire_disconnected(&self, reason: TransportDisconnectReason, detail: &str) {
            *self.state.lock().unwrap() = TransportState::Disconnected;
            if let Some(callback) = self.disconnected.lock().unwrap().as_ref() {
                callback(reason, detail);
            }
        }

        #[allow(dead_code)]
        fn fire_message(&self, bytes: &[u8]) {
            if let Some(callback) = self.message.lock().unwrap().as_ref() {
                callback(bytes);
            }
        }

        fn take_sent(&self) -> Vec<Vec<u8>> {
            std::mem::take(&mut *self.sent.lock().unwrap())
        }
    }

    /// Answers each PICS request on the mock transport; the first `empty` product info answers
    /// leave out the appinfo.
    fn app_info_after(empty: u32) -> (bool, u32) {
        let (found, asked, _) = app_info_stopped(empty, u32::MAX, None);
        (found, asked)
    }

    /// [`app_info_after`], leaving product info asks past `answered` unanswered and asking the
    /// lookup to stop `stop_after` the first ask that reached `answered`; also gives how long the
    /// lookup took to return once stopped.
    fn app_info_stopped(
        empty: u32,
        answered: u32,
        stop_after: Option<Duration>,
    ) -> (bool, u32, Duration) {
        use crate::steam::pb::cmsg_client_pics::PicsAppInfoResp;
        use std::sync::atomic::{AtomicBool, AtomicU32, Ordering::SeqCst};
        let shared = Arc::new(MockTransportState::default());
        let runtime = runtime_with_shared_transport(Arc::clone(&shared));
        assert!(runtime.connect("wss://cm.example.com:443/cmsocket/"));
        shared.fire_connected();
        runtime.core.set_state(ClientState::LoggedOn);
        let session = crate::steam::session::Session::for_test(Arc::clone(&runtime));
        let done = AtomicBool::new(false);
        let asked = AtomicU32::new(0);
        let stop_at = std::sync::OnceLock::<std::time::Instant>::new();
        let stopped = || stop_at.get().is_some_and(|at| std::time::Instant::now() >= *at);
        let (found, late) = std::thread::scope(|scope| {
            scope.spawn(|| {
                while !done.load(SeqCst) {
                    for wire in shared.take_sent() {
                        let Some(sent) = decode_proto_envelope(&wire) else {
                            continue;
                        };
                        let header = CMsgProtoBufHeader {
                            jobid_target: sent.header.jobid_source,
                            eresult: 1,
                            ..Default::default()
                        };
                        let (emsg, body) = if sent.emsg == EMsg::CLIENT_PICS_ACCESS_TOKEN_REQUEST {
                            (EMsg::CLIENT_PICS_ACCESS_TOKEN_RESPONSE, Vec::new())
                        } else if sent.emsg == EMsg::CLIENT_PICS_PRODUCT_INFO_REQUEST {
                            let ask = asked.fetch_add(1, SeqCst);
                            if let Some(after) = stop_after {
                                if ask + 1 >= answered.min(empty) {
                                    stop_at.get_or_init(|| std::time::Instant::now() + after);
                                }
                            }
                            if ask >= answered {
                                continue;
                            }
                            let buffer = if ask < empty {
                                Vec::new()
                            } else {
                                b"\"appinfo\" { \"common\" { \"name\" \"Game\" } }".to_vec()
                            };
                            let response = CMsgClientPICSProductInfoResponse {
                                apps: vec![PicsAppInfoResp {
                                    appid: 7,
                                    buffer,
                                    ..Default::default()
                                }],
                                ..Default::default()
                            };
                            (EMsg::CLIENT_PICS_PRODUCT_INFO_RESPONSE, response.serialize())
                        } else {
                            continue;
                        };
                        runtime.handle_channel_message(&encode_proto_envelope(emsg, &header, &body));
                    }
                    std::thread::sleep(Duration::from_millis(2));
                }
            });
            let found = session.app_info(7, &stopped).is_some();
            let late = stop_at.get().map_or(Duration::ZERO, |at| at.elapsed());
            done.store(true, SeqCst);
            (found, late)
        });
        (found, asked.load(SeqCst), late)
    }

    #[test]
    fn an_answer_without_the_appinfo_is_asked_again() {
        assert_eq!(app_info_after(1), (true, 2));
    }

    #[test]
    fn an_appinfo_that_never_arrives_is_given_up_after_three_asks() {
        assert_eq!(app_info_after(10), (false, 3));
    }

    #[test]
    fn a_cancel_during_the_retry_pause_ends_the_lookup() {
        let (found, asked, late) = app_info_stopped(1, u32::MAX, Some(Duration::from_millis(200)));
        assert_eq!((found, asked), (false, 1));
        assert!(late < Duration::from_millis(500), "{late:?}");
    }

    #[test]
    fn a_cancel_during_a_slow_second_ask_ends_the_lookup() {
        let (found, asked, late) = app_info_stopped(u32::MAX, 1, Some(Duration::from_millis(1500)));
        assert_eq!((found, asked), (false, 2));
        assert!(late < Duration::from_millis(500), "{late:?}");
    }

    /// A logged-on session on the mock transport whose license list holds package 5; `answer` replies to what
    /// `act` sends.
    fn with_licensed_session<T>(
        answer: impl Fn(EMsg) -> Option<(EMsg, Vec<u8>)> + Sync,
        act: impl FnOnce(&crate::steam::session::Session) -> T,
    ) -> T {
        use std::sync::atomic::{AtomicBool, Ordering::SeqCst};
        let shared = Arc::new(MockTransportState::default());
        let runtime = runtime_with_shared_transport(Arc::clone(&shared));
        assert!(runtime.connect("wss://cm.example.com:443/cmsocket/"));
        shared.fire_connected();
        runtime.core.set_state(ClientState::LoggedOn);
        let mut license = Vec::new();
        ProtoWriter::new(&mut license).uint32_field(1, 5);
        let mut list = Vec::new();
        {
            let mut writer = ProtoWriter::new(&mut list);
            writer.int32_field(1, 1);
            writer.submessage_field(2, &license);
        }
        runtime.handle_channel_message(&encode_proto_envelope(
            EMsg::CLIENT_LICENSE_LIST,
            &CMsgProtoBufHeader::default(),
            &list,
        ));
        let session = crate::steam::session::Session::for_test(Arc::clone(&runtime));
        let done = AtomicBool::new(false);
        std::thread::scope(|scope| {
            scope.spawn(|| {
                while !done.load(SeqCst) {
                    for wire in shared.take_sent() {
                        let Some(sent) = decode_proto_envelope(&wire) else {
                            continue;
                        };
                        let header = CMsgProtoBufHeader {
                            jobid_target: sent.header.jobid_source,
                            eresult: 1,
                            ..Default::default()
                        };
                        if let Some((emsg, body)) = answer(sent.emsg) {
                            runtime.handle_channel_message(&encode_proto_envelope(emsg, &header, &body));
                        }
                    }
                    std::thread::sleep(Duration::from_millis(2));
                }
            });
            let out = act(&session);
            done.store(true, SeqCst);
            out
        })
    }

    #[test]
    fn a_cancel_ends_a_library_load_that_is_waiting() {
        use std::sync::atomic::{AtomicBool, AtomicU32, Ordering::SeqCst};
        let asked = AtomicU32::new(0);
        let cancelled = AtomicBool::new(false);
        let started = std::time::Instant::now();
        let err = with_licensed_session(
            |emsg| {
                if emsg == EMsg::CLIENT_PICS_PRODUCT_INFO_REQUEST {
                    asked.fetch_add(1, SeqCst);
                    cancelled.store(true, SeqCst);
                }
                None
            },
            |session| session.library_until(&|| cancelled.load(SeqCst)).err(),
        );
        assert!(err.is_some());
        assert_eq!(asked.load(SeqCst), 1);
        assert!(started.elapsed() < Duration::from_secs(2), "{:?}", started.elapsed());
    }

    #[test]
    fn a_cancel_during_the_license_request_asks_nothing_more() {
        use crate::steam::pb::cmsg_client_pics::PicsAppInfoResp;
        use std::sync::atomic::{AtomicBool, AtomicU32, Ordering::SeqCst};
        let product_asks = AtomicU32::new(0);
        let cancelled = AtomicBool::new(false);
        let result = with_licensed_session(
            |emsg| {
                if emsg == EMsg::CLIENT_PICS_ACCESS_TOKEN_REQUEST {
                    Some((EMsg::CLIENT_PICS_ACCESS_TOKEN_RESPONSE, Vec::new()))
                } else if emsg == EMsg::CLIENT_PICS_PRODUCT_INFO_REQUEST {
                    // The app's appinfo first, then the package of the license list.
                    let apps = if product_asks.fetch_add(1, SeqCst) == 0 {
                        vec![PicsAppInfoResp {
                            appid: 7,
                            buffer: b"\"appinfo\" { \"common\" { \"freetogame\" \"1\" } }".to_vec(),
                            ..Default::default()
                        }]
                    } else {
                        Vec::new()
                    };
                    let response = CMsgClientPICSProductInfoResponse {
                        apps,
                        unknown_packageids: vec![5],
                        ..Default::default()
                    };
                    Some((EMsg::CLIENT_PICS_PRODUCT_INFO_RESPONSE, response.serialize()))
                } else if emsg == EMsg::CLIENT_REQUEST_FREE_LICENSE {
                    cancelled.store(true, SeqCst);
                    let mut body = Vec::new();
                    {
                        let mut writer = ProtoWriter::new(&mut body);
                        writer.int32_field(1, 1);
                        writer.uint32_field(3, 7);
                    }
                    Some((EMsg::CLIENT_REQUEST_FREE_LICENSE_RESPONSE, body))
                } else {
                    None
                }
            },
            |session| {
                crate::steam::install::build_plan(session, 7, "english", true, &|| cancelled.load(SeqCst))
                    .err()
            },
        );
        assert_eq!(result.as_deref(), Some("cancelled"));
        assert_eq!(product_asks.load(SeqCst), 2);
    }

    #[test]
    fn a_cancel_ends_a_sign_in_that_is_waiting_for_the_server() {
        let started = std::time::Instant::now();
        let connects = std::sync::atomic::AtomicU32::new(0);
        let login = crate::steam::signin::SavedLogin {
            account: "a".to_string(),
            token: "t".to_string().into(),
            steam_id: 1,
            steam_root: Default::default(),
        };
        let urls: Vec<String> = (0..4).map(|n| format!("wss://cm{n}.example.com/")).collect();
        let result = crate::steam::session::connect_and_logon(
            &urls,
            &login,
            "",
            &|| started.elapsed() > Duration::from_millis(200),
            &|| {
                connects.fetch_add(1, std::sync::atomic::Ordering::SeqCst);
                Box::new(MockTransport {
                    shared: Arc::new(MockTransportState::default()),
                })
            },
        );
        assert_eq!(result.err().as_deref(), Some("cancelled"));
        assert_eq!(connects.load(std::sync::atomic::Ordering::SeqCst), 1);
        assert!(started.elapsed() < Duration::from_secs(1));
    }

    #[test]
    fn a_cancel_during_the_license_list_wait_leaves_no_logged_on_session() {
        use crate::steam::proto_envelope::decode_proto_envelope;
        use std::sync::atomic::{AtomicBool, Ordering::SeqCst};
        let shared = Arc::new(MockTransportState::default());
        let login = crate::steam::signin::SavedLogin {
            account: "a".to_string(),
            token: "t".to_string().into(),
            steam_id: 1,
            steam_root: Default::default(),
        };
        let done = AtomicBool::new(false);
        let started = std::time::Instant::now();
        let result = std::thread::scope(|scope| {
            scope.spawn(|| {
                let mut connected = false;
                while !done.load(SeqCst) {
                    if !connected && shared.message.lock().unwrap().is_some() {
                        std::thread::sleep(Duration::from_millis(20));
                        shared.fire_connected();
                        connected = true;
                    }
                    for wire in shared.take_sent() {
                        if decode_proto_envelope(&wire).is_some_and(|sent| sent.emsg == EMsg::CLIENT_LOGON) {
                            let mut body = Vec::new();
                            ProtoWriter::new(&mut body).int32_field(1, 1);
                            let header = CMsgProtoBufHeader {
                                steamid: 1,
                                client_sessionid: 1,
                                ..Default::default()
                            };
                            shared.fire_message(&encode_proto_envelope(EMsg::CLIENT_LOGON_RESPONSE, &header, &body));
                        }
                    }
                    std::thread::sleep(Duration::from_millis(2));
                }
            });
            let result = crate::steam::session::connect_and_logon(
                &["wss://cm.example.com/".to_string()],
                &login,
                "",
                &|| started.elapsed() > Duration::from_millis(500),
                &|| Box::new(MockTransport { shared: Arc::clone(&shared) }),
            );
            done.store(true, SeqCst);
            result.map(|_| ())
        });
        assert_eq!(result.err().as_deref(), Some("cancelled"));
        assert!(started.elapsed() < Duration::from_secs(2), "{:?}", started.elapsed());
    }

    struct MockTransport {
        shared: Arc<MockTransportState>,
    }

    impl Transport for MockTransport {
        fn connect(&mut self, _url: &str) -> bool {
            *self.shared.state.lock().unwrap() = TransportState::Connecting;
            true
        }

        fn send(&mut self, data: &[u8]) -> bool {
            if self.state() != TransportState::Connected {
                return false;
            }
            self.shared.sent.lock().unwrap().push(data.to_vec());
            true
        }

        fn disconnect(&mut self) {
            *self.shared.state.lock().unwrap() = TransportState::Disconnected;
        }

        fn state(&self) -> TransportState {
            *self.shared.state.lock().unwrap()
        }

        fn set_on_message(&mut self, cb: MessageCallback) {
            *self.shared.message.lock().unwrap() = Some(cb);
        }

        fn set_on_connected(&mut self, cb: ConnectedCallback) {
            *self.shared.connected.lock().unwrap() = Some(cb);
        }

        fn set_on_disconnected(&mut self, cb: DisconnectedCallback) {
            *self.shared.disconnected.lock().unwrap() = Some(cb);
        }
    }
}
