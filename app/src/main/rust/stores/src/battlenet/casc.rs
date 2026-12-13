// SPDX-License-Identifier: GPL-3.0-or-later
//! Local CASC storage (`<game>/<data dir>/data`), written the way the Battle.net Agent writes it.
//!
//!   data.###         archives of [30-byte header][BLTE blob as the CDN serves it], at most 1 GiB
//!                    each, starting with 16 segment headers
//!   XXYYYYYYYY.idx   16 index files (bucket XX, version YYYYYYYY): 9-byte key → archive, offset,
//!                    size, sorted, lookup3-checked, with room for the game's update section
//!
//! The layouts and checksums follow Waypoint's description of Agent-written storage (0BSD,
//! https://github.com/wowlocal/waypoint-launcher). `shmem` is left for the game to rebuild.

use std::collections::HashSet;
use std::fs::{self, File, OpenOptions};
use std::io::{Read, Seek, SeekFrom, Write};
use std::path::{Path, PathBuf};

use super::tact::Key;

const OFFSET_BITS: u32 = 30;
pub const ARCHIVE_SIZE: u64 = 1 << 30;
const MAX_ARCHIVES: u64 = 0x3FF;
pub const HEADER: usize = 30;
const SEGMENT_HEADERS: u64 = 16 * 30;
const UPDATE_ALIGN: usize = 0x1000;
const UPDATE_RESERVE: usize = 0x7800;
const FILE_ALIGN: usize = 0x10000;
const SEED_A: u32 = 0x3D6B_E971;
const TABLE: [u32; 16] = [
    0x049396B8, 0x72A82A9B, 0xEE626CCA, 0x9917754F, 0x15DE40B1, 0xF5A8A9B6, 0x421EAC7E, 0xA9D55C9A, 0x317FD40C, 0x04FAF80D,
    0x3D6BE971, 0x52933CFD, 0x27F64B7D, 0xC6F5C11B, 0xD5757E3A, 0x6C388745,
];
pub const JOURNAL: &str = ".droiddeck-journal";
const RECORD: usize = 16 + 2 + 8 + 4 + 1;
const MARKER: Key = [0xFF; 16];

pub fn hashlittle2(bytes: &[u8], pc: u32, pb: u32) -> (u32, u32) {
    fn rot(x: u32, k: u32) -> u32 {
        x.rotate_left(k)
    }
    let mut a = 0xdead_beefu32.wrapping_add(bytes.len() as u32).wrapping_add(pc);
    let mut b = a;
    let mut c = a.wrapping_add(pb);
    let word = |s: &[u8]| u32::from_le_bytes([s[0], s[1], s[2], s[3]]);
    let mut rest = bytes;
    while rest.len() > 12 {
        a = a.wrapping_add(word(&rest[0..4]));
        b = b.wrapping_add(word(&rest[4..8]));
        c = c.wrapping_add(word(&rest[8..12]));
        a = a.wrapping_sub(c); a ^= rot(c, 4); c = c.wrapping_add(b);
        b = b.wrapping_sub(a); b ^= rot(a, 6); a = a.wrapping_add(c);
        c = c.wrapping_sub(b); c ^= rot(b, 8); b = b.wrapping_add(a);
        a = a.wrapping_sub(c); a ^= rot(c, 16); c = c.wrapping_add(b);
        b = b.wrapping_sub(a); b ^= rot(a, 19); a = a.wrapping_add(c);
        c = c.wrapping_sub(b); c ^= rot(b, 4); b = b.wrapping_add(a);
        rest = &rest[12..];
    }
    if rest.is_empty() {
        return (c, b);
    }
    let mut tail = [0u8; 12];
    tail[..rest.len()].copy_from_slice(rest);
    a = a.wrapping_add(word(&tail[0..4]));
    b = b.wrapping_add(word(&tail[4..8]));
    c = c.wrapping_add(word(&tail[8..12]));
    c ^= b; c = c.wrapping_sub(rot(b, 14));
    a ^= c; a = a.wrapping_sub(rot(c, 11));
    b ^= a; b = b.wrapping_sub(rot(a, 25));
    c ^= b; c = c.wrapping_sub(rot(b, 16));
    a ^= c; a = a.wrapping_sub(rot(c, 4));
    b ^= a; b = b.wrapping_sub(rot(a, 14));
    c ^= b; c = c.wrapping_sub(rot(b, 24));
    (c, b)
}

pub fn hashlittle(bytes: &[u8], seed: u32) -> u32 {
    hashlittle2(bytes, seed, 0).0
}

pub type Key9 = [u8; 9];

pub fn key9(key: &Key) -> Key9 {
    let mut out = [0u8; 9];
    out.copy_from_slice(&key[..9]);
    out
}

/// Which of the 16 index files a key goes in.
pub fn bucket(key: &[u8], seed: u8) -> usize {
    let x = key.iter().take(9).fold(0u8, |x, b| x ^ b);
    (((x >> 4) ^ x).wrapping_add(seed) & 0x0F) as usize
}

#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub struct Entry {
    pub key: Key9,
    pub archive: u16,
    pub offset: u32,
    pub size: u32,
}

impl Entry {
    fn storage_offset(&self) -> u64 {
        (self.archive as u64) << OFFSET_BITS | self.offset as u64
    }
}

/// The 30-byte header in front of each blob: the reversed key (all 16 bytes for build-config files,
/// else 9 and zeros), the size with the header, flags and two checksums tied to the position.
pub fn entry_header(key: &Key, blob: usize, archive: u16, offset: u32, flags: u16, full: bool) -> [u8; HEADER] {
    let mut k = *key;
    if !full {
        for b in &mut k[9..] {
            *b = 0;
        }
    }
    let mut h = [0u8; HEADER];
    for i in 0..16 {
        h[i] = k[15 - i];
    }
    h[0x10..0x14].copy_from_slice(&((blob + HEADER) as u32).to_le_bytes());
    h[0x14..0x16].copy_from_slice(&flags.to_le_bytes());
    let a = hashlittle(&h[..0x16], SEED_A);
    h[0x16..0x1A].copy_from_slice(&a.to_le_bytes());
    let p = ((archive as u64) << OFFSET_BITS | offset as u64) as u32;
    let x = p.wrapping_add(0x1E);
    let encoded = (TABLE[(x & 0xF) as usize] ^ x).to_le_bytes();
    let mut folded = [0u8; 4];
    for (i, b) in h[..0x1A].iter().enumerate() {
        folded[i & 3] ^= b;
    }
    for j in 0..4 {
        let i = 0x1A + j;
        h[i] = folded[i & 3] ^ encoded[(p.wrapping_add(i as u32) & 3) as usize];
    }
    h
}

/// The 16 headers every archive starts with, and their index entries (header i is in bucket i).
fn segment_headers(base: &Key, archive: u16) -> (Vec<u8>, Vec<(usize, Entry)>) {
    let mut out = Vec::with_capacity(SEGMENT_HEADERS as usize);
    let mut entries = Vec::with_capacity(16);
    for b in 0..16 {
        let mut key = *base;
        key[1] = archive as u8;
        key[2] = (archive >> 8) as u8;
        key[0] = (0..=255u8)
            .find(|probe| {
                let mut k = key;
                k[0] = *probe;
                bucket(&k, 1) == b
            })
            .unwrap_or(0);
        let offset = (b * HEADER) as u32;
        out.extend_from_slice(&entry_header(&key, 0, archive, offset, 1, true));
        entries.push((b, Entry { key: key9(&key), archive, offset, size: HEADER as u32 }));
    }
    (out, entries)
}

pub fn index_name(bucket: usize, version: u32) -> String {
    format!("{bucket:02x}{version:08x}.idx")
}

fn index_size(sorted_end: usize) -> usize {
    let update = (sorted_end + UPDATE_ALIGN - 1) & !(UPDATE_ALIGN - 1);
    (update + UPDATE_RESERVE + FILE_ALIGN - 1) & !(FILE_ALIGN - 1)
}

/// One `.idx` file (version 7).
pub fn index_file(bucket: usize, entries: &mut [Entry]) -> Vec<u8> {
    let mut header = Vec::with_capacity(16);
    header.extend_from_slice(&7u16.to_le_bytes());
    header.extend_from_slice(&[bucket as u8, 0, 4, 5, 9, OFFSET_BITS as u8]);
    header.extend_from_slice(&(MAX_ARCHIVES << OFFSET_BITS).to_le_bytes());
    let mut out = Vec::with_capacity(entries.len() * 18 + 0x10000);
    out.extend_from_slice(&(header.len() as u32).to_le_bytes());
    out.extend_from_slice(&hashlittle(&header, 0).to_le_bytes());
    out.extend_from_slice(&header);
    while out.len() % 16 != 0 {
        out.push(0);
    }
    entries.sort_by(|a, b| a.key.cmp(&b.key).then(a.storage_offset().cmp(&b.storage_offset())));
    let mut body = Vec::with_capacity(entries.len() * 18);
    let (mut pc, mut pb) = (0u32, 0u32);
    for e in entries.iter() {
        let mut record = [0u8; 18];
        record[..9].copy_from_slice(&e.key);
        let so = e.storage_offset();
        for i in 0..5 {
            record[9 + i] = (so >> (8 * (4 - i))) as u8;
        }
        record[14..18].copy_from_slice(&e.size.to_le_bytes());
        (pc, pb) = hashlittle2(&record, pc, pb);
        body.extend_from_slice(&record);
    }
    out.extend_from_slice(&(body.len() as u32).to_le_bytes());
    out.extend_from_slice(&pc.to_le_bytes());
    out.extend_from_slice(&body);
    let total = index_size(out.len());
    out.resize(total, 0);
    out
}

fn u32le(b: &[u8], at: usize) -> u32 {
    u32::from_le_bytes([b[at], b[at + 1], b[at + 2], b[at + 3]])
}

fn read_entry(b: &[u8], at: usize, bits: u32) -> Entry {
    let so = b[at + 9..at + 14].iter().fold(0u64, |v, x| v << 8 | *x as u64);
    let mut key = [0u8; 9];
    key.copy_from_slice(&b[at..at + 9]);
    Entry { key, archive: (so >> bits) as u16, offset: (so & ((1u64 << bits) - 1)) as u32, size: u32le(b, at + 14) }
}

/// A v7 index file's bucket and entries, with the update section the game or the Agent appended
/// applied (a later record of a key replaces the earlier one; a non-zero status removes it).
pub fn parse_index(b: &[u8]) -> Result<(usize, Vec<Entry>), String> {
    if b.len() < 0x28 {
        return Err("index file too short".into());
    }
    let header = u32le(b, 0) as usize;
    if header < 16 || 8 + header > b.len() || hashlittle(&b[8..8 + header], 0) != u32le(b, 4) {
        return Err("index header".into());
    }
    if u16::from_le_bytes([b[8], b[9]]) != 7 || b[0x0C] != 4 || b[0x0D] != 5 || b[0x0E] != 9 {
        return Err("index format".into());
    }
    let bits = b[0x0F] as u32;
    let block = (8 + header + 15) & !15;
    if block + 8 > b.len() {
        return Err("index file".into());
    }
    let size = u32le(b, block) as usize;
    let start = block + 8;
    if size % 18 != 0 || start + size > b.len() {
        return Err("index entries".into());
    }
    let mut entries = Vec::with_capacity(size / 18);
    let (mut pc, mut pb) = (0u32, 0u32);
    let mut at = start;
    while at < start + size {
        (pc, pb) = hashlittle2(&b[at..at + 18], pc, pb);
        entries.push(read_entry(b, at, bits));
        at += 18;
    }
    if pc != u32le(b, block + 4) {
        return Err(format!("index checksum of bucket {}", b[0x0A]));
    }
    let mut updates: Vec<(Entry, u8)> = Vec::new();
    let mut page = (start + size + 0x1FF) & !0x1FF;
    while page + 0x200 <= b.len() {
        for slot in 0..(0x200 / 24) {
            let at = page + slot * 24;
            let guard = u32le(b, at);
            if guard == 0 {
                break;
            }
            if guard & 0x8000_0000 == 0 || hashlittle(&b[at + 4..at + 23], 0) | 0x8000_0000 != guard {
                continue;
            }
            updates.push((read_entry(b, at + 4, bits), b[at + 22]));
        }
        page += 0x200;
    }
    if !updates.is_empty() {
        for (entry, status) in updates {
            entries.retain(|e| e.key != entry.key);
            if status == 0 {
                entries.push(entry);
            }
        }
    }
    Ok((b[0x0A] as usize, entries))
}

pub struct State {
    pub versions: [u32; 16],
    pub archive_sizes: Vec<u64>,
    pub base: Option<Key>,
}

fn archive_path(dir: &Path, archive: u16) -> PathBuf {
    dir.join(format!("data.{archive:03}"))
}

/// The storage's index versions and archives, or None when the folder holds no finished storage.
pub fn scan(dir: &Path) -> Result<Option<State>, String> {
    let Ok(read) = fs::read_dir(dir) else { return Ok(None) };
    let mut latest: [Option<u32>; 16] = [None; 16];
    let mut highest: Option<u16> = None;
    for entry in read.flatten() {
        let name = entry.file_name().to_string_lossy().into_owned();
        if name.len() == 14 && name.is_ascii() && name.ends_with(".idx") {
            if let (Ok(b), Ok(v)) = (usize::from_str_radix(&name[..2], 16), u32::from_str_radix(&name[2..10], 16)) {
                if b < 16 {
                    latest[b] = Some(latest[b].map_or(v, |o| o.max(v)));
                }
            }
        } else if let Some(n) = name.strip_prefix("data.").and_then(|n| n.parse::<u16>().ok()) {
            highest = Some(highest.map_or(n, |h| h.max(n)));
        }
    }
    let found = latest.iter().filter(|v| v.is_some()).count();
    if found == 0 {
        return Ok(None);
    }
    if found < 16 {
        return Err(format!("the game data has {found} of 16 index files"));
    }
    let mut versions = [0u32; 16];
    for (i, v) in latest.iter().enumerate() {
        versions[i] = v.unwrap_or(0);
    }
    let archive_sizes = match highest {
        Some(h) => (0..=h).map(|a| fs::metadata(archive_path(dir, a)).map(|m| m.len()).unwrap_or(0)).collect(),
        None => Vec::new(),
    };
    let mut base = None;
    if let Ok(mut f) = File::open(archive_path(dir, 0)) {
        let mut head = [0u8; 16];
        if f.read_exact(&mut head).is_ok() {
            head.reverse();
            base = Some(head);
        }
    }
    Ok(Some(State { versions, archive_sizes, base }))
}

pub fn load_bucket(dir: &Path, bucket: usize, version: u32) -> Result<Vec<Entry>, String> {
    let name = index_name(bucket, version);
    let data = fs::read(dir.join(&name)).map_err(|e| format!("{name}: {e}"))?;
    let (found, entries) = parse_index(&data).map_err(|e| format!("{name}: {e}"))?;
    if found != bucket {
        return Err(format!("{name} is for bucket {found}"));
    }
    Ok(entries)
}

/// Writes blobs into a storage: a new one, or appended to one that exists (an update), whoever
/// wrote it. Every write is journaled, so an interrupted run picks up where it stopped. Existing
/// data is never moved or rewritten; `finish` writes every index file as its next version and only
/// then removes the old ones.
pub struct Writer {
    dir: PathBuf,
    base: Key,
    versions: [u32; 16],
    update: bool,
    first_new: i32,
    archive: i32,
    end: u64,
    file: Option<File>,
    journal: File,
    journal_len: u64,
    /// Set when a failed journal write could not be undone: the next open repairs it.
    broken: bool,
    stored: Vec<Key9>,
    added: HashSet<Key9>,
    unsynced: u64,
    /// Per archive, the end of the data the installed index may still point at.
    limits: Vec<u64>,
}

fn entry_within(limits: &[u64], e: &Entry) -> bool {
    limits.get(e.archive as usize).is_some_and(|len| e.offset as u64 + e.size as u64 <= *len)
}

/// The journal's bytes; a journal that is not there is an install that has not started.
fn read_journal(path: &Path) -> Result<Vec<u8>, String> {
    match fs::read(path) {
        Ok(data) => Ok(data),
        Err(e) if e.kind() == std::io::ErrorKind::NotFound => Ok(Vec::new()),
        Err(e) => Err(format!("Could not read the game data journal: {e}")),
    }
}

/// Publishes a whole journal at once: a reader finds the old one or the new one, never a start of it.
fn publish_journal(path: &Path, bytes: &[u8]) -> Result<(), String> {
    let tmp = path.with_extension("tmp");
    let write = || -> std::io::Result<()> {
        let mut f = File::create(&tmp)?;
        f.write_all(bytes)?;
        f.sync_all()?;
        fs::rename(&tmp, path)
    };
    write().map_err(|e| {
        let _ = fs::remove_file(&tmp);
        format!("Could not start the game data journal: {e}")
    })
}

fn random_key() -> Key {
    let mut key = [0u8; 16];
    rand::Rng::fill(&mut rand::thread_rng(), &mut key[..]);
    key
}

fn record(key: &Key, archive: u16, offset: u64, size: u32, flag: u8) -> [u8; RECORD] {
    let mut r = [0u8; RECORD];
    r[..16].copy_from_slice(key);
    r[16..18].copy_from_slice(&archive.to_le_bytes());
    r[18..26].copy_from_slice(&offset.to_le_bytes());
    r[26..30].copy_from_slice(&size.to_le_bytes());
    r[30] = flag;
    r
}

struct Record {
    key: Key,
    archive: u16,
    offset: u64,
    size: u32,
}

fn records(data: &[u8]) -> Vec<Record> {
    data.chunks_exact(RECORD)
        .map(|r| {
            let mut key = [0u8; 16];
            key.copy_from_slice(&r[..16]);
            Record {
                key,
                archive: u16::from_le_bytes([r[16], r[17]]),
                offset: u64::from_le_bytes(r[18..26].try_into().unwrap()),
                size: u32::from_le_bytes(r[26..30].try_into().unwrap()),
            }
        })
        .collect()
}

impl Writer {
    pub fn open(dir: &Path) -> Result<Writer, String> {
        fs::create_dir_all(dir).map_err(|e| format!("Could not create the game data folder: {e}"))?;
        let journal_path = dir.join(JOURNAL);
        let saved = read_journal(&journal_path)?;
        // A journal with no whole record, beside index files that do not scan, says nothing about
        // which of them are ours: nothing is removed.
        let fresh_journal = saved.len() >= 16 && records(&saved[16..]).first().is_some_and(|r| r.key != MARKER);
        let state = match scan(dir) {
            // A fresh install interrupted while it published its index files holds only some of the
            // 16: they are ours, and the journal has every blob they list.
            Err(_) if fresh_journal => {
                for entry in fs::read_dir(dir).map_err(|e| e.to_string())?.flatten() {
                    let name = entry.file_name().to_string_lossy().into_owned();
                    if name.ends_with(".idx") || name.ends_with(".idx.tmp") {
                        fs::remove_file(entry.path()).map_err(|e| format!("Could not clear a partial index file: {e}"))?;
                    }
                }
                None
            }
            other => other?,
        };
        let mut versions = [0u32; 16];
        let mut stored: Vec<Key9> = Vec::new();
        let (base, start) = if saved.len() >= 16 {
            let mut base = [0u8; 16];
            base.copy_from_slice(&saved[..16]);
            let recs = records(&saved[16..]);
            let start = recs.first().filter(|r| r.key == MARKER).map(|r| (r.archive, r.offset));
            if start.is_some() && state.is_none() {
                return Err("The game data an update was adding to is gone".into());
            }
            // Published game data beside a journal that says nothing about it: which archives are
            // ours cannot be told, so none is removed.
            if start.is_none() && state.is_some() && recs.is_empty() {
                return Err("The game data journal does not say which archives belong to this install".into());
            }
            (base, start)
        } else if let Some(state) = &state {
            let last = state.archive_sizes.len().checked_sub(1).ok_or("The game data has no archives")? as u16;
            let base = state.base.unwrap_or_else(random_key);
            let mut head = base.to_vec();
            head.extend_from_slice(&record(&MARKER, last, state.archive_sizes[last as usize], 0, 2));
            publish_journal(&journal_path, &head)?;
            (base, Some((last, state.archive_sizes[last as usize])))
        } else {
            // Archives with neither an index nor a journal beside them were not made by this install
            // (its journal is published before its first archive): they are someone's game data, so
            // none is removed and the install stops.
            let foreign = fs::read_dir(dir).map_err(|e| e.to_string())?.flatten().any(|entry| entry.file_name().to_string_lossy().starts_with("data."));
            if foreign {
                return Err("The game data folder holds archives that have no index and no journal: they are left as they are".into());
            }
            let _ = fs::remove_file(dir.join("shmem"));
            let base = random_key();
            publish_journal(&journal_path, &base)?;
            (base, None)
        };
        let saved = read_journal(&journal_path)?;
        let skip = if start.is_some() { 1 } else { 0 };
        let recs = records(saved.get(16..).unwrap_or(&[]));
        let (mut archive, mut end) = match start {
            Some((a, o)) => (a as i32, o),
            None => (-1, 0),
        };
        let mut kept = skip;
        let mut added = HashSet::new();
        for r in recs.iter().skip(skip) {
            let len = fs::metadata(archive_path(dir, r.archive)).map(|m| m.len()).unwrap_or(0);
            let next = r.archive as i32 == archive && r.offset == end || r.archive as i32 == archive + 1 && r.offset == SEGMENT_HEADERS;
            if !next || r.offset + r.size as u64 > len {
                break;
            }
            archive = r.archive as i32;
            end = r.offset + r.size as u64;
            added.insert(key9(&r.key));
            kept += 1;
        }
        let mut journal_len = (16 + kept * RECORD) as u64;
        let mut saved = saved;
        let mut marker_end = start.map(|s| s.1);
        if archive >= 0 {
            // An archive that shrank below where the update began has lost data: the update resumes
            // from what is really there, and the file is never extended back to a stale offset.
            let len = fs::metadata(archive_path(dir, archive as u16)).map(|m| m.len()).map_err(|e| format!("Could not open the game data: {e}"))?;
            if len < end {
                if kept != skip || start.is_none() || len < SEGMENT_HEADERS {
                    return Err("The game data is shorter than its journal says".into());
                }
                end = len;
                marker_end = Some(len);
                let mut head = base.to_vec();
                head.extend_from_slice(&record(&MARKER, archive as u16, end, 0, 2));
                publish_journal(&journal_path, &head)?;
                journal_len = head.len() as u64;
                saved = head;
            }
        }
        if saved.len() as u64 != journal_len {
            // Records past the last one that holds, and a record a failed write left half written.
            let f = OpenOptions::new().write(true).open(&journal_path).map_err(|e| e.to_string())?;
            f.set_len(journal_len).map_err(|e| e.to_string())?;
        }
        // How far into each archive the installed index may point. Whatever lies past the end of the
        // archive the update began in, or past where it now stops, is gone for good: later appends
        // reuse that space, so an old entry there would name another blob's bytes.
        let mut limits: Vec<u64> = Vec::new();
        if let Some(state) = &state {
            versions = state.versions;
            limits = state.archive_sizes.clone();
            if let (Some((a, _)), Some(m)) = (start, marker_end) {
                if let Some(l) = limits.get_mut(a as usize) {
                    *l = (*l).min(m);
                }
            }
            // What recovery leaves of each archive: the one it resumes in is cut back to where it
            // resumes, and the ones after it are removed below. A blob there is not stored.
            let first_removed = archive.max(start.map_or(0, |(a, _)| a as i32 + 1) - 1) + 1;
            for (i, l) in limits.iter_mut().enumerate() {
                if i as i32 >= first_removed {
                    *l = 0;
                } else if i as i32 == archive {
                    *l = (*l).min(end);
                }
            }
            for (b, v) in state.versions.iter().enumerate() {
                stored.extend(load_bucket(dir, b, *v)?.into_iter().filter(|e| entry_within(&limits, e)).map(|e| e.key));
            }
            stored.sort_unstable();
            stored.dedup();
        }
        let first_new = start.map_or(0, |(a, _)| a as i32 + 1);
        let mut next_archive = archive.max(first_new - 1) + 1;
        loop {
            let extra = archive_path(dir, next_archive as u16);
            if !extra.exists() {
                break;
            }
            fs::remove_file(extra).map_err(|e| e.to_string())?;
            next_archive += 1;
        }
        let mut file = None;
        if archive >= 0 {
            let f = OpenOptions::new().write(true).open(archive_path(dir, archive as u16)).map_err(|e| format!("Could not open the game data: {e}"))?;
            f.set_len(end).map_err(|e| format!("Could not trim the game data: {e}"))?;
            file = Some(f);
        }
        let journal = OpenOptions::new().append(true).open(&journal_path).map_err(|e| e.to_string())?;
        Ok(Writer {
            dir: dir.to_path_buf(),
            base,
            versions,
            update: start.is_some(),
            first_new,
            archive,
            end,
            file,
            journal,
            journal_len,
            broken: false,
            stored,
            added,
            unsynced: 0,
            limits,
        })
    }

    pub fn is_update(&self) -> bool {
        self.update
    }

    pub fn contains(&self, key: &Key) -> bool {
        let k = key9(key);
        self.stored.binary_search(&k).is_ok() || self.added.contains(&k)
    }

    fn start_archive(&mut self) -> Result<(), String> {
        self.sync()?;
        let next = self.archive + 1;
        if next as u64 >= MAX_ARCHIVES {
            return Err("The game data is larger than a storage can hold".into());
        }
        let archive = next as u16;
        let mut f = OpenOptions::new()
            .create(true)
            .truncate(true)
            .write(true)
            .open(archive_path(&self.dir, archive))
            .map_err(|e| format!("Could not create a game data archive: {e}"))?;
        let (head, _) = segment_headers(&self.base, archive);
        f.write_all(&head).map_err(|e| format!("Could not write the game data: {e}"))?;
        self.archive = next;
        self.end = SEGMENT_HEADERS;
        self.file = Some(f);
        Ok(())
    }

    /// Appends one BLTE blob as the CDN served it. Keys already stored are skipped. A failed write
    /// leaves nothing behind.
    pub fn append(&mut self, key: &Key, blob: &[u8], full: bool) -> Result<bool, String> {
        if self.broken {
            return Err("The game data journal needs repair: start the install again".into());
        }
        if self.contains(key) {
            return Ok(false);
        }
        let size = (HEADER + blob.len()) as u64;
        if size > ARCHIVE_SIZE - SEGMENT_HEADERS {
            return Err(format!("a {}-byte file is larger than a storage archive", blob.len()));
        }
        if self.archive < 0 || self.end + size > ARCHIVE_SIZE {
            self.start_archive()?;
        }
        let archive = self.archive as u16;
        let offset = self.end;
        let header = entry_header(key, blob.len(), archive, offset as u32, 0, full);
        let rec = record(key, archive, offset, size as u32, full as u8);
        let file = self.file.as_mut().ok_or("no open archive")?;
        let written = file
            .seek(SeekFrom::Start(offset))
            .and_then(|_| file.write_all(&header))
            .and_then(|_| file.write_all(blob))
            .and_then(|_| self.journal.write_all(&rec));
        if let Err(e) = written {
            let _ = file.set_len(offset);
            if self.journal.set_len(self.journal_len).is_err() {
                self.broken = true;
            }
            return Err(format!("Could not write the game data: {e}"));
        }
        self.journal_len += RECORD as u64;
        self.end += size;
        self.added.insert(key9(key));
        self.unsynced += size;
        if self.unsynced > 64 << 20 {
            self.sync()?;
        }
        Ok(true)
    }

    fn sync(&mut self) -> Result<(), String> {
        if let Some(f) = &self.file {
            f.sync_data().map_err(|e| format!("Could not save the game data: {e}"))?;
        }
        self.journal.sync_data().map_err(|e| format!("Could not save the game data journal: {e}"))?;
        self.unsynced = 0;
        Ok(())
    }

    /// Writes the next version of every index file; the storage is usable afterwards.
    pub fn finish(mut self) -> Result<usize, String> {
        self.sync()?;
        self.file = None;
        let journal = fs::read(self.dir.join(JOURNAL)).map_err(|e| e.to_string())?;
        let recs = records(&journal[16..]);
        let skip = if self.update { 1 } else { 0 };
        let mut segments: Vec<Vec<Entry>> = vec![Vec::new(); 16];
        if self.archive >= self.first_new {
            for a in self.first_new..=self.archive {
                for (b, e) in segment_headers(&self.base, a as u16).1 {
                    segments[b].push(e);
                }
            }
        }
        let mut written = Vec::new();
        let mut count = 0;
        for b in 0..16 {
            let mut entries = if self.update {
                let mut old = load_bucket(&self.dir, b, self.versions[b])?;
                old.retain(|e| entry_within(&self.limits, e));
                old
            } else {
                Vec::new()
            };
            entries.append(&mut segments[b]);
            let additions: Vec<Entry> = recs
                .iter()
                .skip(skip)
                .filter(|r| bucket(&r.key, 0) == b)
                .map(|r| Entry { key: key9(&r.key), archive: r.archive, offset: r.offset as u32, size: r.size })
                .collect();
            if !additions.is_empty() {
                let replaced: std::collections::HashSet<Key9> = additions.iter().map(|e| e.key).collect();
                entries.retain(|e| !replaced.contains(&e.key));
                entries.extend(additions);
            }
            entries.sort_by(|x, y| x.key.cmp(&y.key).then(x.storage_offset().cmp(&y.storage_offset())));
            entries.dedup_by(|x, y| x.key == y.key && x.storage_offset() == y.storage_offset());
            count += entries.len();
            let name = index_name(b, self.versions[b] + 1);
            let data = index_file(b, &mut entries);
            let tmp = self.dir.join(format!("{name}.tmp"));
            let mut f = File::create(&tmp).map_err(|e| format!("Could not write {name}: {e}"))?;
            f.write_all(&data).and_then(|_| f.sync_all()).map_err(|e| format!("Could not write {name}: {e}"))?;
            fs::rename(&tmp, self.dir.join(&name)).map_err(|e| format!("Could not write {name}: {e}"))?;
            written.push(name);
        }
        let _ = fs::remove_file(self.dir.join("shmem"));
        for entry in fs::read_dir(&self.dir).map_err(|e| e.to_string())?.flatten() {
            let name = entry.file_name().to_string_lossy().into_owned();
            if name.ends_with(".idx") && !written.contains(&name) {
                let _ = fs::remove_file(entry.path());
            }
        }
        let lock = self.dir.join("index.lock.0");
        if !lock.exists() {
            let _ = File::create(lock);
        }
        drop(self.journal);
        fs::remove_file(self.dir.join(JOURNAL)).map_err(|e| e.to_string())?;
        Ok(count)
    }
}

pub fn has_journal(dir: &Path) -> bool {
    dir.join(JOURNAL).is_file()
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn lookup3_matches_reference() {
        // The values lookup3.c's own driver prints.
        let text = b"Four score and seven years ago";
        assert_eq!(hashlittle(text, 0), 0x17770551);
        assert_eq!(hashlittle(text, 1), 0xcd628161);
        assert_eq!(hashlittle2(b"", 0, 0), (0xdeadbeef, 0xdeadbeef));
        assert_eq!(hashlittle2(b"", 0, 0xdeadbeef), (0xbd5b7dde, 0xdeadbeef));
        assert_eq!(hashlittle2(b"", 0xdeadbeef, 0xdeadbeef), (0x9c093ccd, 0xbd5b7dde));
    }

    #[test]
    fn segment_headers_cover_every_bucket() {
        let (head, entries) = segment_headers(&[7u8; 16], 3);
        assert_eq!(head.len(), SEGMENT_HEADERS as usize);
        for (b, e) in &entries {
            assert_eq!(bucket(&e.key, 1), *b);
            assert_eq!(e.archive, 3);
        }
    }

    #[test]
    fn index_file_round_trips() {
        let mut entries = vec![
            Entry { key: [9; 9], archive: 1, offset: 480, size: 100 },
            Entry { key: [1; 9], archive: 0, offset: 510, size: 40 },
        ];
        let data = index_file(4, &mut entries);
        assert_eq!(data.len() % 0x10000, 0);
        let (b, read) = parse_index(&data).unwrap();
        assert_eq!(b, 4);
        assert_eq!(read, entries);
    }

    #[test]
    fn writer_creates_resumes_and_updates() {
        let dir = std::env::temp_dir().join(format!("dd-casc-{}", std::process::id()));
        let _ = fs::remove_dir_all(&dir);
        let k1 = [1u8; 16];
        let k2 = [2u8; 16];
        let k3 = [3u8; 16];
        {
            let mut w = Writer::open(&dir).unwrap();
            assert!(w.append(&k1, b"BLTE-one", false).unwrap());
        }
        let mut w = Writer::open(&dir).unwrap();
        assert!(w.contains(&k1));
        assert!(w.append(&k2, b"BLTE-two", true).unwrap());
        assert!(!w.is_update());
        w.finish().unwrap();
        let state = scan(&dir).unwrap().unwrap();
        assert_eq!(state.versions, [1; 16]);
        let mut w = Writer::open(&dir).unwrap();
        assert!(w.is_update());
        assert!(w.contains(&k2));
        assert!(w.append(&k3, b"BLTE-three", false).unwrap());
        w.finish().unwrap();
        let state = scan(&dir).unwrap().unwrap();
        assert_eq!(state.versions, [2; 16]);
        let all: Vec<Entry> = (0..16).flat_map(|b| load_bucket(&dir, b, 2).unwrap()).collect();
        for k in [k1, k2, k3] {
            let e = all.iter().find(|e| e.key == key9(&k)).unwrap();
            let data = fs::read(archive_path(&dir, e.archive)).unwrap();
            let at = e.offset as usize;
            let mut back = [0u8; 16];
            for i in 0..16 {
                back[i] = data[at + 15 - i];
            }
            assert_eq!(&back[..9], &k[..9]);
        }
        let _ = fs::remove_dir_all(&dir);
    }

    fn scratch(name: &str) -> PathBuf {
        let dir = std::env::temp_dir().join(format!("dd-casc-{name}-{}", std::process::id()));
        let _ = fs::remove_dir_all(&dir);
        dir
    }

    #[test]
    fn a_fresh_install_interrupted_while_publishing_its_indexes_resumes() {
        let dir = scratch("publish");
        let (k1, k2) = ([1u8; 16], [2u8; 16]);
        {
            let mut w = Writer::open(&dir).unwrap();
            w.append(&k1, b"BLTE-one", false).unwrap();
            w.append(&k2, b"BLTE-two", false).unwrap();
        }
        let first = index_name(0, 1);
        fs::write(dir.join(&first), b"left by an interrupted publish").unwrap();
        assert!(scan(&dir).is_err());
        let w = Writer::open(&dir).unwrap();
        assert!(w.contains(&k1) && w.contains(&k2));
        assert!(!dir.join(&first).exists());
        w.finish().unwrap();
        assert_eq!(scan(&dir).unwrap().unwrap().versions, [1; 16]);
        let _ = fs::remove_dir_all(&dir);
    }

    #[test]
    fn incomplete_indexes_without_a_journal_are_still_refused() {
        let dir = scratch("nojournal");
        fs::create_dir_all(&dir).unwrap();
        fs::write(dir.join(index_name(0, 1)), b"x").unwrap();
        assert!(Writer::open(&dir).is_err());
        let _ = fs::remove_dir_all(&dir);
    }

    #[test]
    fn a_half_written_journal_record_is_cut_off_on_reopen() {
        let dir = scratch("torn");
        let (k1, k2) = ([1u8; 16], [2u8; 16]);
        {
            let mut w = Writer::open(&dir).unwrap();
            w.append(&k1, b"BLTE-one", false).unwrap();
        }
        let journal = dir.join(JOURNAL);
        let mut f = OpenOptions::new().append(true).open(&journal).unwrap();
        f.write_all(&[7u8; 11]).unwrap();
        drop(f);
        let mut w = Writer::open(&dir).unwrap();
        assert_eq!(fs::metadata(&journal).unwrap().len(), (16 + RECORD) as u64);
        w.append(&k2, b"BLTE-two", false).unwrap();
        w.finish().unwrap();
        let all: Vec<Entry> = (0..16).flat_map(|b| load_bucket(&dir, b, 1).unwrap()).collect();
        for k in [k1, k2] {
            assert_eq!(all.iter().filter(|e| e.key == key9(&k)).count(), 1);
        }
        let _ = fs::remove_dir_all(&dir);
    }

    #[test]
    fn an_entry_past_the_end_of_its_archive_is_downloaded_again() {
        let dir = scratch("short");
        let (k1, k2) = ([1u8; 16], [2u8; 16]);
        let mut w = Writer::open(&dir).unwrap();
        w.append(&k1, b"BLTE-one", false).unwrap();
        w.append(&k2, b"BLTE-two", false).unwrap();
        w.finish().unwrap();
        let archive = archive_path(&dir, 0);
        let len = fs::metadata(&archive).unwrap().len();
        OpenOptions::new().write(true).open(&archive).unwrap().set_len(len - 4).unwrap();
        let mut w = Writer::open(&dir).unwrap();
        assert!(w.contains(&k1));
        assert!(!w.contains(&k2));
        assert!(w.append(&k2, b"BLTE-two", false).unwrap());
        w.finish().unwrap();
        let all: Vec<Entry> = (0..16).flat_map(|b| load_bucket(&dir, b, 2).unwrap()).collect();
        assert_eq!(all.iter().filter(|e| e.key == key9(&k2)).count(), 1);
        let _ = fs::remove_dir_all(&dir);
    }

    #[test]
    fn an_archive_that_shrank_below_the_update_marker_is_not_extended_again() {
        let dir = scratch("shrunk");
        let k1 = [1u8; 16];
        let mut w = Writer::open(&dir).unwrap();
        w.append(&k1, b"BLTE-one", false).unwrap();
        w.finish().unwrap();
        let archive = archive_path(&dir, 0);
        let len = fs::metadata(&archive).unwrap().len();
        drop(Writer::open(&dir).unwrap());
        OpenOptions::new().write(true).open(&archive).unwrap().set_len(len - 4).unwrap();
        let w = Writer::open(&dir).unwrap();
        assert!(!w.contains(&k1));
        drop(w);
        assert_eq!(fs::metadata(&archive).unwrap().len(), len - 4);
        drop(Writer::open(&dir).unwrap());
        assert_eq!(fs::metadata(&archive).unwrap().len(), len - 4);
        let _ = fs::remove_dir_all(&dir);
    }

    #[test]
    fn an_archive_cut_into_its_segment_headers_is_not_resumed() {
        let dir = scratch("headers-cut");
        let mut w = Writer::open(&dir).unwrap();
        w.append(&[1u8; 16], b"BLTE-one", false).unwrap();
        w.finish().unwrap();
        let archive = archive_path(&dir, 0);
        drop(Writer::open(&dir).unwrap());
        OpenOptions::new().write(true).open(&archive).unwrap().set_len(100).unwrap();
        assert!(Writer::open(&dir).is_err());
        assert_eq!(fs::metadata(&archive).unwrap().len(), 100);
        let _ = fs::remove_dir_all(&dir);
    }

    #[test]
    fn an_index_name_with_a_multibyte_character_is_ignored() {
        let dir = scratch("odd-names");
        fs::create_dir_all(&dir).unwrap();
        fs::write(dir.join("a\u{e9}bcdefgh.idx"), b"").unwrap();
        assert_eq!(scan(&dir).unwrap().is_none(), true);
        let _ = fs::remove_dir_all(&dir);
    }

    #[test]
    fn a_cut_entry_is_not_revived_by_a_later_blob_that_fills_its_space() {
        let dir = scratch("revive");
        let (k1, k2, k3) = ([1u8; 16], [2u8; 16], [3u8; 16]);
        let mut w = Writer::open(&dir).unwrap();
        w.append(&k1, b"BLTE-one", false).unwrap();
        w.append(&k2, b"BLTE-two", false).unwrap();
        w.finish().unwrap();
        let archive = archive_path(&dir, 0);
        let len = fs::metadata(&archive).unwrap().len();
        OpenOptions::new().write(true).open(&archive).unwrap().set_len(len - 4).unwrap();
        let mut w = Writer::open(&dir).unwrap();
        assert!(!w.contains(&k2));
        assert!(w.append(&k3, &[9u8; 64], false).unwrap());
        drop(w);
        let w = Writer::open(&dir).unwrap();
        assert!(w.contains(&k1) && w.contains(&k3));
        assert!(!w.contains(&k2));
        w.finish().unwrap();
        let all: Vec<Entry> = (0..16).flat_map(|b| load_bucket(&dir, b, 2).unwrap()).collect();
        assert_eq!(all.iter().filter(|e| e.key == key9(&k2)).count(), 0);
        assert_eq!(all.iter().filter(|e| e.key == key9(&k3)).count(), 1);
        let _ = fs::remove_dir_all(&dir);
    }

    #[test]
    fn archives_with_no_index_and_no_journal_are_left_alone() {
        let dir = scratch("foreign");
        fs::create_dir_all(&dir).unwrap();
        fs::write(archive_path(&dir, 0), b"somebody else's game data").unwrap();
        assert!(Writer::open(&dir).is_err());
        assert_eq!(fs::read(archive_path(&dir, 0)).unwrap(), b"somebody else's game data");
        let _ = fs::remove_dir_all(&dir);
    }

    #[test]
    fn a_short_journal_beside_some_index_files_removes_nothing() {
        let dir = scratch("partial");
        let mut w = Writer::open(&dir).unwrap();
        w.append(&[1u8; 16], b"BLTE-one", false).unwrap();
        w.finish().unwrap();
        let idx: Vec<_> = fs::read_dir(&dir).unwrap().flatten().filter(|e| e.file_name().to_string_lossy().ends_with(".idx")).collect();
        fs::remove_file(idx[0].path()).unwrap();
        fs::write(dir.join(JOURNAL), [7u8; 20]).unwrap();
        assert!(Writer::open(&dir).is_err());
        assert!(archive_path(&dir, 0).exists());
        assert_eq!(fs::read_dir(&dir).unwrap().flatten().filter(|e| e.file_name().to_string_lossy().ends_with(".idx")).count(), idx.len() - 1);
        let _ = fs::remove_dir_all(&dir);
    }

    #[test]
    fn a_journal_with_no_records_beside_published_data_is_not_trusted_to_delete_archives() {
        let dir = scratch("ambiguous");
        let mut w = Writer::open(&dir).unwrap();
        w.append(&[1u8; 16], b"BLTE-one", false).unwrap();
        w.finish().unwrap();
        let archive = archive_path(&dir, 0);
        fs::write(dir.join(JOURNAL), [7u8; 16]).unwrap();
        assert!(Writer::open(&dir).is_err());
        assert!(archive.exists());
        let _ = fs::remove_dir_all(&dir);
    }
}
