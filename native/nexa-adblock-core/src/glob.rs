//! Iterative two-pointer ABP wildcard matching (`*` and `^`).

#[inline]
pub fn is_separator(b: u8) -> bool {
    !(b.is_ascii_lowercase()
        || b.is_ascii_uppercase()
        || b.is_ascii_digit()
        || b == b'_'
        || b == b'-'
        || b == b'.'
        || b == b'%')
}

/// Matches `pattern` against `s` starting at byte offset `start`.
pub fn match_at(s: &[u8], start: usize, pattern: &[u8], anchored_end: bool) -> bool {
    let s_len = s.len();
    let p_len = pattern.len();
    let mut si = start;
    let mut pi = 0usize;
    let mut star_p: Option<usize> = None;
    let mut star_s = 0usize;

    loop {
        if pi < p_len && pattern[pi] == b'*' {
            star_p = Some(pi);
            pi += 1;
            star_s = si;
            continue;
        }
        if pi == p_len {
            if !anchored_end || si == s_len {
                return true;
            }
        } else if si < s_len {
            let pc = pattern[pi];
            let matched = if pc == b'^' {
                is_separator(s[si])
            } else {
                pc == s[si]
            };
            if matched {
                pi += 1;
                si += 1;
                continue;
            }
        } else if pattern[pi] == b'^' {
            // `^` also matches the end of the URL.
            pi += 1;
            continue;
        }

        if let Some(sp) = star_p {
            if star_s < s_len {
                pi = sp + 1;
                star_s += 1;
                si = star_s;
                continue;
            }
        }
        return false;
    }
}

/// Unanchored search across `s`.
pub fn find(s: &[u8], pattern: &[u8], anchored_end: bool) -> bool {
    if pattern.is_empty() {
        return true;
    }
    let first = pattern[0];
    if first == b'*' {
        return match_at(s, 0, pattern, anchored_end);
    }
    if first == b'^' {
        for i in 0..=s.len() {
            if match_at(s, i, pattern, anchored_end) {
                return true;
            }
        }
        return false;
    }
    let mut offset = 0usize;
    while offset < s.len() {
        match s[offset..].iter().position(|&b| b == first) {
            Some(rel) => {
                let pos = offset + rel;
                if match_at(s, pos, pattern, anchored_end) {
                    return true;
                }
                offset = pos + 1;
            }
            None => return false,
        }
    }
    false
}
