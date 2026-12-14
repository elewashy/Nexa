//! Compact, zero-allocation Public Suffix List (eTLD+1) resolver backed by the
//! sorted Mozilla Public Suffix List binary table (`public_suffix_database.bin`, ~130 KB `.rodata`).
//!
//! Replaces the ~1.1 MB generated-code `psl` crate with an ~130 KB data table and
//! O(log N) binary search, matching OkHttp's `PublicSuffixDatabase` behavior exactly.

use smallvec::SmallVec;
use std::cell::RefCell;
use std::cmp::Ordering;

static PSL_BLOB: &[u8] = include_bytes!("../data/public_suffix_database.bin");
const _: () = assert!(PSL_BLOB.len() >= 8);

#[inline]
fn slices() -> (&'static [u8], &'static [u8]) {
    let rules_len = u32::from_be_bytes([PSL_BLOB[0], PSL_BLOB[1], PSL_BLOB[2], PSL_BLOB[3]]) as usize;
    let rules_start = 4;
    let rules_end = rules_start + rules_len;
    let exc_len = u32::from_be_bytes([
        PSL_BLOB[rules_end],
        PSL_BLOB[rules_end + 1],
        PSL_BLOB[rules_end + 2],
        PSL_BLOB[rules_end + 3],
    ]) as usize;
    let exc_start = rules_end + 4;
    let exc_end = exc_start + exc_len;
    (&PSL_BLOB[rules_start..rules_end], &PSL_BLOB[exc_start..exc_end])
}

/// Compares a newline-delimited PSL rule line against `labels[start..]` (optionally prefixed with `*.`).
#[inline]
fn cmp_rule_vs_labels(rule: &[u8], wildcard: bool, labels: &[&[u8]]) -> Ordering {
    let mut r_idx = 0usize;
    let r_len = rule.len();
    let total_parts = labels.len() + usize::from(wildcard);
    for part_i in 0..total_parts {
        if part_i > 0 {
            if r_idx >= r_len {
                return Ordering::Less;
            }
            match rule[r_idx].cmp(&b'.') {
                Ordering::Equal => r_idx += 1,
                ord => return ord,
            }
        }
        let part: &[u8] = if wildcard && part_i == 0 {
            b"*"
        } else {
            labels[part_i - usize::from(wildcard)]
        };
        for &b in part {
            if r_idx >= r_len {
                return Ordering::Less;
            }
            match rule[r_idx].cmp(&b) {
                Ordering::Equal => r_idx += 1,
                ord => return ord,
            }
        }
    }
    if r_idx < r_len {
        Ordering::Greater
    } else {
        Ordering::Equal
    }
}

/// Binary searches a sorted newline-delimited byte slice for `labels` (optionally prefixed with `*.`).
fn contains_rule(blob: &[u8], wildcard: bool, labels: &[&[u8]]) -> bool {
    if blob.is_empty() {
        return false;
    }
    let mut low = 0usize;
    let mut high = blob.len();
    while low < high {
        let mut mid = low + (high - low) / 2;
        // Find start of the line containing `mid`.
        while mid > 0 && blob[mid - 1] != b'\n' {
            mid -= 1;
        }
        // Find end of this line.
        let mut end = mid;
        while end < blob.len() && blob[end] != b'\n' {
            end += 1;
        }
        if mid == end {
            // Trailing newline at end of blob.
            high = mid;
            continue;
        }
        match cmp_rule_vs_labels(&blob[mid..end], wildcard, labels) {
            Ordering::Equal => return true,
            Ordering::Less => {
                low = (end + 1).min(high);
            }
            Ordering::Greater => {
                high = mid;
            }
        }
    }
    false
}

/// Tiny zero-lock per-thread 2-entry cache for recent `registrable_domain` lookups
/// (eliminates redundant PSL binary searches for repeated `page_host` across 100+ requests/page).
struct CacheSlot {
    host: [u8; 128],
    host_len: u8,
    /// `u8::MAX` means `None`; otherwise byte offset inside `host` where registrable domain starts.
    reg_offset: u8,
}

impl CacheSlot {
    const EMPTY: Self = Self {
        host: [0; 128],
        host_len: 0,
        reg_offset: u8::MAX,
    };
}

thread_local! {
    static PSL_CACHE: RefCell<([CacheSlot; 2], usize)> =
        const { RefCell::new(([CacheSlot::EMPTY, CacheSlot::EMPTY], 0)) };
}

/// Computes the byte offset inside `host` where the registrable domain (eTLD+1) starts, or `None`.
fn compute_registrable_offset(host: &str) -> Option<usize> {
    let bytes = host.as_bytes();
    if bytes.is_empty() {
        return None;
    }
    // Collect label slices and their starting byte offsets on the stack.
    let mut labels: SmallVec<[&[u8]; 16]> = SmallVec::new();
    let mut offsets: SmallVec<[usize; 16]> = SmallVec::new();
    let mut start = 0usize;
    for (i, &b) in bytes.iter().enumerate() {
        if b == b'.' {
            if i == start {
                return None; // Empty label (`..` or leading `.`)
            }
            labels.push(&bytes[start..i]);
            offsets.push(start);
            start = i + 1;
        }
    }
    if start < bytes.len() {
        labels.push(&bytes[start..]);
        offsets.push(start);
    }
    let n = labels.len();
    if n < 2 {
        return None;
    }

    let (rules, exceptions) = slices();

    // 1. Exact rule match (longest matching suffix wins: smallest `i`).
    let mut exact_labels = 0usize;
    for i in 0..n {
        if contains_rule(rules, false, &labels[i..]) {
            exact_labels = n - i;
            break;
        }
    }

    // 2. Wildcard rule match (`*.rest`).
    let mut wildcard_labels = 0usize;
    if n > 1 {
        for i in 1..n {
            if contains_rule(rules, true, &labels[i..]) {
                wildcard_labels = 1 + (n - i);
                break;
            }
        }
    }

    // 3. Exception rule (`!rule` cancels wildcard; exception itself is the registrable domain).
    if wildcard_labels > 0 {
        for i in 0..(n - 1) {
            if contains_rule(exceptions, false, &labels[i..]) {
                return Some(offsets[i]);
            }
        }
    }

    // Mozilla PSL prevailing rule: longest match, defaulting to implicit `*` (1 suffix label).
    let suffix_labels = exact_labels.max(wildcard_labels).max(1);
    if n <= suffix_labels {
        // `host` itself is a public suffix (e.g. `co.uk`, `com`, `github.io`).
        return None;
    }
    let reg_label_idx = n - suffix_labels - 1;
    Some(offsets[reg_label_idx])
}

/// Zero-allocation registrable domain (eTLD+1) lookup matching OkHttp's `PublicSuffixDatabase`.
#[inline]
pub fn registrable_domain(host: &str) -> Option<&str> {
    let bytes = host.as_bytes();
    if bytes.is_empty() {
        return None;
    }
    if bytes.len() <= 128 {
        let cached = PSL_CACHE.with(|cell| {
            let state = cell.borrow();
            for slot in &state.0 {
                if slot.host_len as usize == bytes.len() && &slot.host[..bytes.len()] == bytes {
                    return Some(if slot.reg_offset == u8::MAX {
                        None
                    } else {
                        Some(slot.reg_offset as usize)
                    });
                }
            }
            None
        });
        if let Some(opt_off) = cached {
            return opt_off.map(|off| &host[off..]);
        }
    }

    let result = compute_registrable_offset(host);

    if bytes.len() <= 128 {
        PSL_CACHE.with(|cell| {
            let mut state = cell.borrow_mut();
            let idx = state.1 & 1;
            state.1 = state.1.wrapping_add(1);
            let slot = &mut state.0[idx];
            slot.host[..bytes.len()].copy_from_slice(bytes);
            slot.host_len = bytes.len() as u8;
            slot.reg_offset = result.map_or(u8::MAX, |off| {
                debug_assert!(off < 128);
                off as u8
            });
        });
    }

    result.map(|off| &host[off..])
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn public_suffix_standard_wildcard_exception_and_private_rules() {
        assert_eq!(registrable_domain("www.example.com"), Some("example.com"));
        assert_eq!(registrable_domain("example.com"), Some("example.com"));
        assert_eq!(registrable_domain("com"), None);
        assert_eq!(registrable_domain("a.b.example.co.uk"), Some("example.co.uk"));
        assert_eq!(registrable_domain("co.uk"), None);
        assert_eq!(registrable_domain("user.github.io"), Some("user.github.io"));
        assert_eq!(registrable_domain("github.io"), None);
        // Wildcard `*.ck` + exception `!www.ck`, and `*.kobe.jp` + `!city.kobe.jp`
        assert_eq!(registrable_domain("a.b.ck"), Some("a.b.ck"));
        assert_eq!(registrable_domain("b.ck"), None);
        assert_eq!(registrable_domain("www.ck"), Some("www.ck"));
        assert_eq!(registrable_domain("sub.www.ck"), Some("www.ck"));
        assert_eq!(registrable_domain("city.kobe.jp"), Some("city.kobe.jp"));
        assert_eq!(registrable_domain("a.city.kobe.jp"), Some("city.kobe.jp"));
        assert_eq!(registrable_domain("b.kobe.jp"), None);
        assert_eq!(registrable_domain("a.b.kobe.jp"), Some("a.b.kobe.jp"));
        // IDN punycode public suffixes (`andøy.no` -> `xn--andy-ira.no`, `.рф` -> `xn--p1ai`)
        assert_eq!(registrable_domain("xn--andy-ira.no"), None);
        assert_eq!(registrable_domain("foo.xn--andy-ira.no"), Some("foo.xn--andy-ira.no"));
        assert_eq!(registrable_domain("sub.foo.xn--andy-ira.no"), Some("foo.xn--andy-ira.no"));
        assert_eq!(registrable_domain("xn--p1ai"), None);
        assert_eq!(registrable_domain("sub.site.xn--p1ai"), Some("site.xn--p1ai"));
        // Unlisted private/test TLDs via implicit `*`
        assert_eq!(registrable_domain("sub.ads.example"), Some("ads.example"));
        assert_eq!(registrable_domain("localhost"), None);
    }
}
