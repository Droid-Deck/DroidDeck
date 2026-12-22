// SPDX-License-Identifier: GPL-3.0-or-later
//! Blizzard's content delivery formats (TACT): the version tables, build and CDN configs, BLTE, the
//! encoding table, the install and download manifests and the CDN archive indexes.

use std::collections::HashMap;
use std::io::{Read, Write};

use flate2::{Decompress, FlushDecompress, Status};

use crate::md5_small::{md5, Md5};

pub type Key = [u8; 16];

pub fn hex(bytes: &[u8]) -> String {
    const HEX: &[u8; 16] = b"0123456789abcdef";
    let mut out = String::with_capacity(bytes.len() * 2);
    for b in bytes {
        out.push(HEX[(b >> 4) as usize] as char);
        out.push(HEX[(b & 0x0f) as usize] as char);
    }
    out
}

pub fn key_from_hex(text: &str) -> Option<Key> {
    let text = text.trim();
    if text.len() != 32 {
        return None;
    }
    let mut out = [0u8; 16];
    for (i, slot) in out.iter_mut().enumerate() {
        *slot = u8::from_str_radix(text.get(i * 2..i * 2 + 2)?, 16).ok()?;
    }
    Some(out)
}

pub fn is_key_hex(text: &str) -> bool {
    text.len() == 32 && text.bytes().all(|b| b.is_ascii_hexdigit())
}

fn be(bytes: &[u8]) -> u64 {
    bytes.iter().fold(0u64, |v, b| v << 8 | *b as u64)
}

struct Reader<'a> {
    data: &'a [u8],
    at: usize,
}

impl<'a> Reader<'a> {
    fn new(data: &'a [u8]) -> Self {
        Reader { data, at: 0 }
    }

    fn take(&mut self, n: usize) -> Result<&'a [u8], String> {
        let end = self.at.checked_add(n).filter(|e| *e <= self.data.len()).ok_or("unexpected end of data")?;
        let out = &self.data[self.at..end];
        self.at = end;
        Ok(out)
    }

    fn u8(&mut self) -> Result<u8, String> {
        Ok(self.take(1)?[0])
    }

    fn be(&mut self, n: usize) -> Result<u64, String> {
        Ok(be(self.take(n)?))
    }

    fn cstring(&mut self) -> Result<String, String> {
        let rest = &self.data[self.at..];
        let end = rest.iter().position(|b| *b == 0).ok_or("unterminated string")?;
        let text = String::from_utf8_lossy(&rest[..end]).into_owned();
        self.at += end + 1;
        Ok(text)
    }
}

/// A `Name!TYPE:size|…` table as the version service serves it.
pub fn bpsv(text: &str) -> Vec<HashMap<String, String>> {
    let mut columns: Vec<String> = Vec::new();
    let mut rows = Vec::new();
    for line in text.lines() {
        if line.is_empty() || line.starts_with('#') {
            continue;
        }
        let cells: Vec<&str> = line.split('|').collect();
        if columns.is_empty() {
            columns = cells.iter().map(|c| c.split('!').next().unwrap_or("").to_string()).collect();
            continue;
        }
        rows.push(columns.iter().cloned().zip(cells.iter().map(|c| c.to_string())).collect());
    }
    rows
}

/// A `key = value value …` build or CDN config.
#[derive(Default, Clone)]
pub struct Config {
    pub values: Vec<(String, Vec<String>)>,
}

impl Config {
    pub fn parse(text: &str) -> Config {
        let mut values = Vec::new();
        for line in text.lines() {
            if line.starts_with('#') {
                continue;
            }
            let Some((key, value)) = line.split_once('=') else { continue };
            values.push((key.trim().to_string(), value.split_whitespace().map(str::to_string).collect()));
        }
        Config { values }
    }

    pub fn get(&self, key: &str) -> &[String] {
        self.values.iter().find(|(k, _)| k == key).map(|(_, v)| v.as_slice()).unwrap_or(&[])
    }

    pub fn first(&self, key: &str) -> Option<&str> {
        self.get(key).first().map(String::as_str)
    }

    /// The encoded key of an `install = <content key> <encoded key>` entry.
    pub fn encoded(&self, key: &str) -> Option<Key> {
        self.get(key).get(1).and_then(|k| key_from_hex(k))
    }
}

/// Checks a blob exactly as the CDN serves it: the encoded key is the MD5 of the BLTE header (of the
/// whole blob when it has no chunk table), and every chunk carries its own MD5.
pub fn blte_verify(blob: &[u8], key: &Key) -> Result<(), String> {
    if blob.len() < 8 || &blob[..4] != b"BLTE" {
        return Err(format!("{} is not BLTE", hex(key)));
    }
    let header = be(&blob[4..8]) as usize;
    if header == 0 {
        return if md5(blob) == *key { Ok(()) } else { Err(format!("checksum of {}", hex(key))) };
    }
    if header > blob.len() || header < 12 || md5(&blob[..header]) != *key {
        return Err(format!("checksum of {}", hex(key)));
    }
    let mut r = Reader::new(&blob[8..header]);
    r.u8()?;
    let count = r.be(3)? as usize;
    let mut at = header;
    for index in 0..count {
        let compressed = r.be(4)? as usize;
        r.be(4)?;
        let sum = r.take(16)?;
        let end = at.checked_add(compressed).filter(|e| *e <= blob.len()).ok_or_else(|| format!("chunk {index} of {}", hex(key)))?;
        if md5(&blob[at..end]) != sum {
            return Err(format!("checksum of {} chunk {index}", hex(key)));
        }
        at = end;
    }
    if at != blob.len() {
        return Err(format!("length of {}", hex(key)));
    }
    Ok(())
}

/// Decodes a BLTE stream into `out`, chunk by chunk. Returns the MD5 of the decoded bytes (the
/// content key) and their length.
pub fn blte_decode<R: Read, W: Write>(input: &mut R, out: &mut W) -> Result<(Key, u64), String> {
    let mut sum = Md5::new();
    let mut written = 0u64;
    {
        let mut emit = |piece: &[u8]| -> Result<(), String> {
            sum.update(piece);
            written += piece.len() as u64;
            out.write_all(piece).map_err(|e| format!("write: {e}"))
        };
        decode_into(input, &mut emit)?;
    }
    Ok((sum.finalize(), written))
}

pub fn blte_decode_bytes(blob: &[u8]) -> Result<Vec<u8>, String> {
    let mut out = Vec::with_capacity(blob.len() * 2);
    blte_decode(&mut &blob[..], &mut out)?;
    Ok(out)
}

/// The largest header table or chunk read into memory: far above what a real manifest or file chunk
/// holds, far below what a hostile length could ask for.
const MAX_BLOCK: usize = 256 << 20;

/// Reads exactly `n` bytes, growing the buffer as they arrive: a length a truncated or hostile
/// stream declares is never reserved up front, and one past [`MAX_BLOCK`] is refused.
fn read_exact<R: Read>(input: &mut R, n: usize) -> Result<Vec<u8>, String> {
    if n > MAX_BLOCK {
        return Err("BLTE block is larger than any Blizzard serves".into());
    }
    let mut buf = Vec::with_capacity(n.min(1 << 20));
    input.take(n as u64).read_to_end(&mut buf).map_err(|e| format!("BLTE read: {e}"))?;
    if buf.len() != n {
        return Err("BLTE read: unexpected end of data".into());
    }
    Ok(buf)
}

fn decode_into<R: Read>(input: &mut R, emit: &mut dyn FnMut(&[u8]) -> Result<(), String>) -> Result<(), String> {
    let head = read_exact(input, 8)?;
    if &head[..4] != b"BLTE" {
        return Err("not BLTE".into());
    }
    let header = be(&head[4..8]) as usize;
    if header == 0 {
        let mut rest = Vec::new();
        input.read_to_end(&mut rest).map_err(|e| format!("BLTE read: {e}"))?;
        return decode_chunk(&rest, None, emit).map(|_| ());
    }
    if header < 12 {
        return Err("BLTE header".into());
    }
    let table = read_exact(input, header - 8)?;
    let mut r = Reader::new(&table);
    let flags = r.u8()?;
    if flags != 0x0F {
        return Err(format!("BLTE table flags {flags}"));
    }
    let count = r.be(3)? as usize;
    if count.checked_mul(24).map_or(true, |n| n > table.len()) {
        return Err("BLTE chunk table".into());
    }
    let mut chunks = Vec::with_capacity(count);
    for _ in 0..count {
        let compressed = r.be(4)? as usize;
        let decoded = r.be(4)? as usize;
        let mut sum = [0u8; 16];
        sum.copy_from_slice(r.take(16)?);
        chunks.push((compressed, decoded, sum));
    }
    for (index, (compressed, decoded, sum)) in chunks.into_iter().enumerate() {
        let chunk = read_exact(input, compressed)?;
        if md5(&chunk) != sum {
            return Err(format!("BLTE chunk {index} checksum"));
        }
        let produced = decode_chunk(&chunk, Some(decoded), emit)?;
        if produced != decoded as u64 {
            return Err(format!("BLTE chunk {index} size"));
        }
    }
    Ok(())
}

fn decode_chunk(chunk: &[u8], size_hint: Option<usize>, emit: &mut dyn FnMut(&[u8]) -> Result<(), String>) -> Result<u64, String> {
    let Some((&mode, body)) = chunk.split_first() else { return Ok(0) };
    match mode {
        b'N' => {
            emit(body)?;
            Ok(body.len() as u64)
        }
        b'Z' => {
            let mut z = Decompress::new(true);
            let mut buf = vec![0u8; size_hint.unwrap_or(256 << 10).clamp(4096, 1 << 20)];
            let mut produced = 0u64;
            loop {
                let before_in = z.total_in();
                let before_out = z.total_out();
                let status = z
                    .decompress(&body[before_in as usize..], &mut buf, FlushDecompress::None)
                    .map_err(|e| format!("zlib: {e}"))?;
                let n = (z.total_out() - before_out) as usize;
                if n > 0 {
                    emit(&buf[..n])?;
                    produced += n as u64;
                }
                match status {
                    Status::StreamEnd => return Ok(produced),
                    _ if n == 0 && z.total_in() == before_in => return Err("zlib stream is cut short".into()),
                    _ => {}
                }
            }
        }
        b'F' => {
            let mut produced = 0u64;
            let mut inner = |piece: &[u8]| -> Result<(), String> {
                produced += piece.len() as u64;
                emit(piece)
            };
            decode_into(&mut &body[..], &mut inner)?;
            Ok(produced)
        }
        b'E' => Err("encrypted content".into()),
        other => Err(format!("BLTE chunk mode {other}")),
    }
}

/// Encoded keys and sizes for the content keys asked for.
pub fn encoding_lookup(data: &[u8], wanted: &[Key]) -> Result<HashMap<Key, (Key, u64)>, String> {
    let mut r = Reader::new(data);
    if r.take(2)? != b"EN" {
        return Err("encoding table header".into());
    }
    r.u8()?;
    let ckey = r.u8()? as usize;
    let ekey = r.u8()? as usize;
    let page = r.be(2)? as usize * 1024;
    r.be(2)?;
    let pages = r.be(4)? as usize;
    r.be(4)?;
    r.u8()?;
    let espec = r.be(4)? as usize;
    if ckey != 16 || ekey < 16 || page == 0 {
        return Err(format!("encoding key sizes {ckey}/{ekey}"));
    }
    let start = r.at + espec + pages * (ckey + 16);
    let mut remaining: std::collections::HashSet<Key> = wanted.iter().copied().collect();
    let mut found = HashMap::new();
    for p in 0..pages {
        if remaining.is_empty() {
            break;
        }
        let mut at = start + p * page;
        let end = (at + page).min(data.len());
        while at + 6 + ckey + ekey <= end {
            let count = data[at] as usize;
            if count == 0 {
                break;
            }
            let mut content = [0u8; 16];
            content.copy_from_slice(&data[at + 6..at + 22]);
            if remaining.remove(&content) {
                let mut encoded = [0u8; 16];
                encoded.copy_from_slice(&data[at + 22..at + 38]);
                found.insert(content, (encoded, be(&data[at + 1..at + 6])));
            }
            at += 6 + ckey + count * ekey;
        }
    }
    Ok(found)
}

#[derive(Clone)]
pub struct Tag {
    pub name: String,
    pub kind: u16,
    pub mask: Vec<u8>,
}

fn read_tags(r: &mut Reader, count: usize, entries: usize) -> Result<Vec<Tag>, String> {
    let size = entries.div_ceil(8);
    let mut tags = Vec::with_capacity(count);
    for _ in 0..count {
        let name = r.cstring()?;
        let kind = r.be(2)? as u16;
        tags.push(Tag { name, kind, mask: r.take(size)?.to_vec() });
    }
    Ok(tags)
}

/// The entries a Battle.net tag string selects, as a bitmap (MSB first).
///
/// The string holds `:`-separated sets (a speech set and a text set). Within a set the manifest's
/// tags named in it are grouped by type; an entry is selected when, for every such type, it carries
/// one of the named tags. Option tags (type bit 0x4000) opt extra files in: files marked with an
/// option the set does not name are left out. Unknown words, and a trailing `?`, change nothing.
pub fn select(tag_string: &str, tags: &[Tag], entries: usize) -> Vec<u8> {
    let size = entries.div_ceil(8);
    let mut sets: Vec<&str> = tag_string.split(':').collect();
    if sets.is_empty() {
        sets.push("");
    }
    let mut result = vec![0u8; size];
    for set in sets {
        let names: std::collections::HashSet<&str> = set.split_whitespace().map(|w| w.trim_end_matches('?')).collect();
        let mut selected = vec![0xFFu8; size];
        let mut groups: Vec<(u16, Vec<u8>)> = Vec::new();
        for tag in tags.iter().filter(|t| names.contains(t.name.as_str()) && t.kind & 0x4000 == 0) {
            let group = match groups.iter_mut().find(|(k, _)| *k == tag.kind) {
                Some(g) => g,
                None => {
                    groups.push((tag.kind, vec![0u8; size]));
                    groups.last_mut().unwrap()
                }
            };
            for (i, b) in tag.mask.iter().take(size).enumerate() {
                group.1[i] |= b;
            }
        }
        for (_, any) in &groups {
            for i in 0..size {
                selected[i] &= any[i];
            }
        }
        for tag in tags.iter().filter(|t| t.kind & 0x4000 != 0 && !names.contains(t.name.as_str())) {
            for (i, b) in tag.mask.iter().take(size).enumerate() {
                selected[i] &= !b;
            }
        }
        for i in 0..size {
            result[i] |= selected[i];
        }
    }
    if entries % 8 != 0 && size > 0 {
        result[size - 1] &= (0xFF00u16 >> (entries % 8)) as u8;
    }
    result
}

pub fn selected(mask: &[u8], i: usize) -> bool {
    mask.get(i / 8).is_some_and(|b| b & (0x80 >> (i % 8)) != 0)
}

pub struct InstallEntry {
    pub path: String,
    pub content: Key,
    pub size: u64,
}

pub struct InstallManifest {
    pub tags: Vec<Tag>,
    pub entries: Vec<InstallEntry>,
}

impl InstallManifest {
    pub fn parse(data: &[u8]) -> Result<InstallManifest, String> {
        let mut r = Reader::new(data);
        if r.take(2)? != b"IN" {
            return Err("install manifest header".into());
        }
        r.u8()?;
        let hash = r.u8()? as usize;
        let tag_count = r.be(2)? as usize;
        let count = r.be(4)? as usize;
        if hash != 16 {
            return Err(format!("install manifest key size {hash}"));
        }
        let tags = read_tags(&mut r, tag_count, count)?;
        let mut entries = Vec::with_capacity(count.min(data.len() / 21));
        for _ in 0..count {
            let path = r.cstring()?.replace('\\', "/");
            let mut content = [0u8; 16];
            content.copy_from_slice(r.take(16)?);
            entries.push(InstallEntry { path, content, size: r.be(4)? });
        }
        Ok(InstallManifest { tags, entries })
    }

    pub fn select(&self, tag_string: &str) -> Vec<&InstallEntry> {
        let mask = select(tag_string, &self.tags, self.entries.len());
        self.entries.iter().enumerate().filter(|(i, _)| selected(&mask, *i)).map(|(_, e)| e).collect()
    }
}

/// The download manifest, read in place: WoW's lists about three million files.
pub struct DownloadManifest<'a> {
    data: &'a [u8],
    key_size: usize,
    entry_size: usize,
    start: usize,
    pub count: usize,
    pub tags: Vec<Tag>,
}

impl<'a> DownloadManifest<'a> {
    pub fn parse(data: &'a [u8]) -> Result<DownloadManifest<'a>, String> {
        let mut r = Reader::new(data);
        if r.take(2)? != b"DL" {
            return Err("download manifest header".into());
        }
        let version = r.u8()?;
        if !(1..=3).contains(&version) {
            return Err(format!("download manifest v{version}"));
        }
        let key_size = r.u8()? as usize;
        let checksum = r.u8()? != 0;
        let count = r.be(4)? as usize;
        let tag_count = r.be(2)? as usize;
        let mut flags = 0;
        if version >= 2 {
            flags = r.u8()? as usize;
        }
        if version >= 3 {
            r.take(4)?;
        }
        if key_size < 16 {
            return Err(format!("download manifest key size {key_size}"));
        }
        let entry_size = key_size + 5 + 1 + if checksum { 4 } else { 0 } + flags;
        let start = r.at;
        r.take(count.checked_mul(entry_size).ok_or("download manifest size")?)?;
        let tags = read_tags(&mut r, tag_count, count)?;
        Ok(DownloadManifest { data, key_size, entry_size, start, count, tags })
    }

    pub fn key(&self, i: usize) -> Key {
        let at = self.start + i * self.entry_size;
        let mut key = [0u8; 16];
        key.copy_from_slice(&self.data[at..at + 16]);
        key
    }

    pub fn size(&self, i: usize) -> u64 {
        let at = self.start + i * self.entry_size + self.key_size;
        be(&self.data[at..at + 5])
    }
}

/// Every entry of a CDN `.index` file: `(encoded key, size, offset)`. `visit` returns false to stop.
pub fn archive_index(data: &[u8], mut visit: impl FnMut(&Key, u64, u64) -> bool) -> Result<(), String> {
    const FOOTER: usize = 28;
    if data.len() < FOOTER {
        return Err("archive index too short".into());
    }
    let f = &data[data.len() - FOOTER + 8..];
    let block = f[3] as usize * 1024;
    let offset_bytes = f[4] as usize;
    let size_bytes = f[5] as usize;
    let key_size = f[6] as usize;
    let checksum = f[7] as usize;
    let entry = key_size + size_bytes + offset_bytes;
    if block == 0 || key_size < 16 || entry == 0 {
        return Err("archive index footer".into());
    }
    let per_block_bytes = block + key_size + checksum;
    let body = data.len() - FOOTER;
    let blocks = body / per_block_bytes;
    if blocks == 0 {
        return Err("archive index has no blocks".into());
    }
    // Every block carries its last key and checksum in the table behind them: bytes lost anywhere
    // before the footer leave a length that is not a whole number of them.
    if body % per_block_bytes != 0 {
        return Err("archive index is cut short".into());
    }
    // The footer counts the entries: the blocks must hold exactly that many before any is trusted,
    // so an entry erased in place (the length unchanged) is found here, not by a failed download later.
    let listed = u32::from_le_bytes([f[8], f[9], f[10], f[11]]) as usize;
    let mut held = 0usize;
    for b in 0..blocks {
        let mut at = b * block;
        let end = at + block;
        while at + entry <= end && !data[at..at + key_size].iter().all(|x| *x == 0) {
            held += 1;
            at += entry;
        }
    }
    if held != listed {
        return Err(format!("archive index lists {listed} entries but holds {held}"));
    }
    // Each block's checksum is the start of its MD5, kept behind the last keys: an offset or size
    // damaged in place, with the count and length unchanged, is found here and not by every retry.
    if checksum == 0 || checksum > 16 {
        return Err("archive index footer".into());
    }
    let sums = blocks * block + blocks * key_size;
    for b in 0..blocks {
        let want = &data[sums + b * checksum..sums + (b + 1) * checksum];
        if md5(&data[b * block..(b + 1) * block])[..checksum] != *want {
            return Err(format!("archive index block {b} does not match its checksum"));
        }
    }
    for b in 0..blocks {
        let mut at = b * block;
        let end = at + block;
        while at + entry <= end {
            let k = &data[at..at + key_size];
            if k.iter().all(|x| *x == 0) {
                break;
            }
            let mut key = [0u8; 16];
            key.copy_from_slice(&k[..16]);
            let size = be(&data[at + key_size..at + key_size + size_bytes]);
            let offset = be(&data[at + key_size + size_bytes..at + entry]);
            if !visit(&key, size, offset) {
                return Ok(());
            }
            at += entry;
        }
    }
    Ok(())
}

#[cfg(test)]
mod tests {
    use super::*;

    fn blte_n(payload: &[u8]) -> Vec<u8> {
        let mut chunk = vec![b'N'];
        chunk.extend_from_slice(payload);
        let mut header = b"BLTE".to_vec();
        header.extend_from_slice(&36u32.to_be_bytes());
        header.push(0x0F);
        header.extend_from_slice(&[0, 0, 1]);
        header.extend_from_slice(&(chunk.len() as u32).to_be_bytes());
        header.extend_from_slice(&(payload.len() as u32).to_be_bytes());
        header.extend_from_slice(&md5(&chunk));
        header.extend_from_slice(&chunk);
        header
    }

    #[test]
    fn blte_round_trip_and_verify() {
        let blob = blte_n(b"hello world");
        let key = md5(&blob[..36]);
        blte_verify(&blob, &key).unwrap();
        assert_eq!(blte_decode_bytes(&blob).unwrap(), b"hello world");
        let mut bad = blob.clone();
        *bad.last_mut().unwrap() ^= 1;
        assert!(blte_verify(&bad, &key).is_err());
    }

    #[test]
    fn blte_zlib_chunk() {
        use flate2::{write::ZlibEncoder, Compression};
        let mut e = ZlibEncoder::new(Vec::new(), Compression::default());
        e.write_all(&[7u8; 5000]).unwrap();
        let mut chunk = vec![b'Z'];
        chunk.extend(e.finish().unwrap());
        let mut blob = b"BLTE".to_vec();
        blob.extend_from_slice(&0u32.to_be_bytes());
        blob.extend_from_slice(&chunk);
        assert_eq!(blte_decode_bytes(&blob).unwrap(), vec![7u8; 5000]);
    }

    #[test]
    fn tag_selection_groups_types_and_options() {
        let tags = vec![
            Tag { name: "Windows".into(), kind: 1, mask: vec![0b1110_0000] },
            Tag { name: "OSX".into(), kind: 1, mask: vec![0b0001_0000] },
            Tag { name: "enUS".into(), kind: 3, mask: vec![0b1101_0000] },
            Tag { name: "HighRes".into(), kind: 0x4000, mask: vec![0b0100_0000] },
        ];
        let mask = select("Windows enUS speech?:Windows enUS text?", &tags, 4);
        assert_eq!(mask, vec![0b1000_0000]);
        let mask = select("Windows enUS HighRes", &tags, 4);
        assert_eq!(mask, vec![0b1100_0000]);
        let only_unknown = select("unknown?", &tags, 4);
        assert_eq!(only_unknown, select("", &tags, 4));
        assert_eq!(only_unknown, vec![0b1011_0000]);
    }

    #[test]
    fn a_declared_length_the_input_does_not_hold_is_an_error() {
        let mut blob = b"BLTE".to_vec();
        blob.extend_from_slice(&(0x7FFF_FFF0u32).to_be_bytes());
        assert!(blte_decode_bytes(&blob).is_err());
        let mut chunks = b"BLTE".to_vec();
        chunks.extend_from_slice(&36u32.to_be_bytes());
        chunks.extend_from_slice(&[0x0F, 0xFF, 0xFF, 0xFF]);
        chunks.extend_from_slice(&[0u8; 24]);
        assert!(blte_decode_bytes(&chunks).is_err());
        assert!(read_exact(&mut &b"abc"[..], 1 << 40).is_err());
        let mut manifest = b"IN\x01\x10\x00\x00\xFF\xFF\xFF\xFF".to_vec();
        manifest.push(0);
        assert!(InstallManifest::parse(&manifest).is_err());
    }

    #[test]
    fn a_stream_that_supplies_more_than_the_block_limit_is_refused() {
        let mut endless = std::io::repeat(7u8);
        assert!(read_exact(&mut endless, MAX_BLOCK + 1).is_err());
        assert_eq!(read_exact(&mut endless, 1000).unwrap().len(), 1000);
    }

    #[test]
    fn a_tag_whose_mask_is_cut_short_is_an_error() {
        // Nine entries need two mask bytes per tag; the last tag has one.
        let mut data = Vec::new();
        data.extend_from_slice(b"a\0\0\x01\xFF\xFF");
        data.extend_from_slice(b"b\0\0\x01\xFF");
        let mut r = Reader::new(&data);
        assert!(read_tags(&mut r, 2, 9).is_err());
        let mut whole = data.clone();
        whole.push(0xFF);
        let mut r = Reader::new(&whole);
        assert_eq!(read_tags(&mut r, 2, 9).unwrap().len(), 2);
    }

    #[test]
    fn an_archive_index_with_only_a_footer_is_rejected() {
        let mut footer = vec![0u8; 8];
        footer.extend_from_slice(&[1, 0, 0, 4, 4, 4, 16, 8, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0]);
        assert!(archive_index(&footer, |_, _, _| true).is_err());
    }

    fn index_of(counts: &[usize], listed: u32) -> Vec<u8> {
        // 4 KiB blocks of 16+4+4-byte entries, an 8-byte checksum per block; counts[b] entries in block b.
        let blocks = counts.len();
        let mut data = Vec::new();
        for (b, n) in counts.iter().enumerate() {
            let mut block = vec![0u8; 4096];
            for i in 0..*n {
                block[i * 24..i * 24 + 16].copy_from_slice(&[(b * 170 + i) as u8 | 1; 16]);
            }
            data.extend_from_slice(&block);
        }
        data.extend(vec![1u8; blocks * 16]);
        for block in data[..blocks * 4096].to_vec().chunks(4096) {
            data.extend_from_slice(&md5(block)[..8]);
        }
        data.extend_from_slice(&[0u8; 8]);
        let mut footer = vec![1, 0, 0, 4, 4, 4, 16, 8];
        footer.extend_from_slice(&listed.to_le_bytes());
        footer.extend_from_slice(&[0u8; 8]);
        data.extend_from_slice(&footer);
        data
    }

    #[test]
    fn a_whole_multi_block_index_is_read_and_a_cut_one_is_refused() {
        let whole = index_of(&[170, 3], 173);
        let mut seen = 0;
        archive_index(&whole, |_, _, _| { seen += 1; true }).unwrap();
        assert_eq!(seen, 173);
        let mut early = 0;
        archive_index(&whole, |_, _, _| { early += 1; false }).unwrap();
        assert_eq!(early, 1);
        let mut cut = whole.clone();
        cut.drain(100..120);
        assert!(archive_index(&cut, |_, _, _| true).is_err());
        assert!(archive_index(&index_of(&[170, 3], 3), |_, _, _| true).is_err());
    }

    #[test]
    fn an_entry_erased_in_place_is_found_by_the_footer_count() {
        // Same length, same footer: one entry zeroed at the end of the last block.
        let erased = index_of(&[170, 2], 173);
        assert!(archive_index(&erased, |_, _, _| true).is_err());
    }

    #[test]
    fn an_offset_damaged_in_place_is_found_by_the_block_checksum() {
        let mut data = index_of(&[170, 3], 173);
        assert!(archive_index(&data, |_, _, _| true).is_ok());
        data[20] ^= 0x55;
        assert!(archive_index(&data, |_, _, _| true).is_err());
    }

    #[test]
    fn a_selection_that_names_no_manifest_tag_still_leaves_out_option_files() {
        let tags = vec![
            Tag { name: "HighRes".into(), kind: 0x4001, mask: vec![0b0100_0000] },
            Tag { name: "Windows".into(), kind: 1, mask: vec![0b1111_1111] },
        ];
        // Entry 1 is HighRes: left out of a selection that does not name it, kept in one that does.
        assert_eq!(select("enUS", &tags, 2)[0] & 0b1100_0000, 0b1000_0000);
        assert_eq!(select("HighRes", &tags, 2)[0] & 0b0100_0000, 0b0100_0000);
    }

    #[test]
    fn bpsv_reads_rows() {
        let rows = bpsv("Region!STRING:0|BuildConfig!HEX:16\n## seqn = 1\nus|abc\neu|def\n");
        assert_eq!(rows.len(), 2);
        assert_eq!(rows[1]["BuildConfig"], "def");
    }

    #[test]
    fn config_reads_pairs() {
        let c = Config::parse("# Build Configuration\n\nroot = 00112233445566778899aabbccddeeff\ninstall = 00112233445566778899aabbccddeeff ffeeddccbbaa99887766554433221100\n");
        assert_eq!(c.encoded("install").unwrap()[0], 0xff);
        assert!(c.encoded("root").is_none());
    }
}
