//! 64-bit FNV-1a hashing, hostname normalization (IDNA), and static PSL resolution.

use psl::Psl;
use smallvec::SmallVec;

pub const FNV_OFFSET: u64 = 0xcbf29ce484222325;
const FNV_PRIME: u64 = 0x100000001b3;

#[inline]
pub fn fnv_hash_bytes(bytes: &[u8]) -> u64 {
    fnv_append_bytes(FNV_OFFSET, bytes)
}

#[inline]
pub fn fnv_append_bytes(mut h: u64, bytes: &[u8]) -> u64 {
    for &b in bytes {
        h = (h ^ b as u64).wrapping_mul(FNV_PRIME);
    }
    h
}

#[inline]
pub fn fnv_hash_str(s: &str) -> u64 {
    fnv_hash_bytes(s.as_bytes())
}

#[inline]
pub fn fnv_hash_ascii_lower(bytes: &[u8]) -> u64 {
    let mut h = FNV_OFFSET;
    for &b in bytes {
        h = (h ^ b.to_ascii_lowercase() as u64).wrapping_mul(FNV_PRIME);
    }
    h
}

/// Hash of `prefix + ".*"` — the uBO entity form (`example.*`).
#[inline]
pub fn fnv_entity(prefix: &[u8]) -> u64 {
    fnv_append_bytes(fnv_hash_bytes(prefix), b".*")
}

/// Normalizes a hostname: trims whitespace & trailing dots, converts IDN to ASCII punycode, lowercases.
pub fn normalize_host(raw: &str) -> Option<String> {
    let trimmed = raw.trim().trim_end_matches('.');
    if trimmed.is_empty() {
        return None;
    }
    if trimmed.is_ascii() {
        return Some(trimmed.to_ascii_lowercase());
    }
    idna::domain_to_ascii_cow(trimmed.as_bytes(), idna::AsciiDenyList::EMPTY)
        .ok()
        .map(|s| s.to_ascii_lowercase())
}

pub fn is_ip_address(host: &str) -> bool {
    let bytes = host.as_bytes();
    if bytes.is_empty() {
        return false;
    }
    if bytes[0] == b'[' {
        return true;
    }
    if !bytes[bytes.len() - 1].is_ascii_digit() {
        return false;
    }
    let mut dots = 0u32;
    for &b in bytes {
        if b == b'.' {
            dots += 1;
        } else if !b.is_ascii_digit() {
            return false;
        }
    }
    dots == 3
}

pub fn is_valid_hostname(host: &str) -> bool {
    let bytes = host.as_bytes();
    if bytes.is_empty()
        || bytes.len() > 253
        || bytes[0] == b'.'
        || bytes[0] == b'-'
        || bytes[bytes.len() - 1] == b'.'
    {
        return false;
    }
    let mut prev = b'.';
    for &b in bytes {
        let ok = b.is_ascii_lowercase()
            || b.is_ascii_digit()
            || b == b'-'
            || b == b'.'
            || b == b'_';
        if !ok || (b == b'.' && prev == b'.') {
            return false;
        }
        prev = b;
    }
    true
}

/// Extracts the host byte range `(start, end)` from an http(s)/ws(s) URL without allocating.
pub fn host_range_of(url: &str) -> Option<(usize, usize)> {
    let bytes = url.as_bytes();
    let scheme_end = find_scheme_sep(bytes)?;
    let mut start = scheme_end + 3;
    let mut end = bytes.len();
    for (i, &b) in bytes.iter().enumerate().skip(start) {
        if b == b'/' || b == b'?' || b == b'#' {
            end = i;
            break;
        }
    }
    // Strip userinfo (`user@host`).
    if let Some(at) = bytes[start..end].iter().rposition(|&b| b == b'@') {
        start += at + 1;
    }
    if start >= end {
        return None;
    }
    let mut host_end = end;
    if bytes[start] == b'[' {
        let close = bytes[start..end].iter().position(|&b| b == b']')?;
        host_end = start + close + 1;
    } else if let Some(colon) = bytes[start..end].iter().position(|&b| b == b':') {
        host_end = start + colon;
    }
    while host_end > start && bytes[host_end - 1] == b'.' {
        host_end -= 1;
    }
    if host_end <= start {
        return None;
    }
    Some((start, host_end))
}

#[inline]
fn find_scheme_sep(bytes: &[u8]) -> Option<usize> {
    bytes.windows(3).position(|w| w == b"://")
}

/// Extracts lowercase hostname of a URL (trimming trailing dots).
pub fn host_of(url: &str) -> Option<String> {
    let (s, e) = host_range_of(url)?;
    Some(url[s..e].to_ascii_lowercase())
}

/// Zero-allocation registrable domain (eTLD+1) using compile-time static Public Suffix List.
#[inline]
pub fn registrable_domain(host: &str) -> Option<&str> {
    if host.is_empty() || is_ip_address(host) {
        return None;
    }
    if let Some(domain) = psl::List.domain(host.as_bytes()) {
        let d = std::str::from_utf8(domain.as_bytes()).ok()?;
        // Reject bare public suffixes where domain == suffix.
        if d.contains('.') {
            return Some(d);
        }
    }
    // Fallback for private/unlisted TLDs (e.g. `.example`, `.test`, `.local` used in tests)
    // matching HeuristicRegistrableDomainResolver.
    let last_dot = host.rfind('.')?;
    if last_dot == 0 {
        return None;
    }
    let second_dot = host[..last_dot].rfind('.');
    Some(match second_dot {
        Some(idx) => &host[idx + 1..],
        None => host,
    })
}

/// Lightweight borrowed host context (zero allocations!).
#[derive(Clone, Copy, Debug)]
pub struct HostContext<'a> {
    pub host: &'a str,
    pub registrable: Option<&'a str>,
    /// Length of the public suffix including its leading dot (`.com` = 4, `.co.uk` = 6), or 0.
    pub public_suffix_len: usize,
}

impl<'a> HostContext<'a> {
    pub const EMPTY: HostContext<'static> = HostContext {
        host: "",
        registrable: None,
        public_suffix_len: 0,
    };

    #[inline]
    pub fn of(host: &'a str) -> Self {
        if host.is_empty() {
            return Self::EMPTY;
        }
        let registrable = registrable_domain(host);
        let public_suffix_len = registrable
            .and_then(|r| r.find('.').filter(|&i| i > 0).map(|i| r.len() - i))
            .unwrap_or(0);
        Self {
            host,
            registrable,
            public_suffix_len,
        }
    }
}

/// Computes suffix (and optionally entity) FNV-1a hashes into a stack `SmallVec`.
pub fn suffix_hashes(host: &str, ctx: Option<HostContext<'_>>) -> SmallVec<[u64; 16]> {
    let mut out = SmallVec::new();
    let bytes = host.as_bytes();
    if bytes.is_empty() {
        return out;
    }
    let entity_end = ctx
        .filter(|c| c.public_suffix_len > 0)
        .map(|c| bytes.len().saturating_sub(c.public_suffix_len));
    let mut start = 0usize;
    while out.len() < 31 {
        out.push(fnv_hash_bytes(&bytes[start..]));
        if let Some(ee) = entity_end {
            if start < ee {
                out.push(fnv_entity(&bytes[start..ee]));
            }
        }
        match bytes[start..].iter().position(|&b| b == b'.') {
            Some(rel) => start += rel + 1,
            None => break,
        }
    }
    out
}

#[inline]
pub fn is_token_byte(b: u8) -> bool {
    b.is_ascii_lowercase() || b.is_ascii_digit() || b == b'%' || b.is_ascii_uppercase()
}

/// Tokenizes a URL into up to 64 FNV-1a token hashes on the stack.
pub fn tokenize_url(url: &str) -> SmallVec<[u64; 64]> {
    let mut out = SmallVec::new();
    let bytes = url.as_bytes();
    let len = bytes.len();
    let mut i = 0;
    while i < len && out.len() < 64 {
        while i < len && !is_token_byte(bytes[i]) {
            i += 1;
        }
        let start = i;
        while i < len && is_token_byte(bytes[i]) {
            i += 1;
        }
        if i > start {
            out.push(fnv_hash_bytes(&bytes[start..i]));
        }
    }
    out
}
