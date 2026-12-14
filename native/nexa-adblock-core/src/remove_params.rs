//! `$removeparam` query-parameter stripping (uBO semantics).

use regex::{Regex, RegexBuilder};

pub fn compile_regex(spec: &str) -> Option<Regex> {
    if !spec.starts_with('/') {
        return None;
    }
    let close = spec.rfind('/')?;
    if close == 0 {
        return None;
    }
    let flags = &spec[close + 1..];
    if flags.bytes().any(|b| b != b'i') {
        return None;
    }
    let pattern = &spec[1..close];
    RegexBuilder::new(pattern)
        .case_insensitive(!flags.is_empty())
        .build()
        .ok()
}

pub fn is_valid_spec(value: &str) -> bool {
    let spec = value.strip_prefix('~').unwrap_or(value);
    if !spec.starts_with('/') {
        return value != "~";
    }
    compile_regex(spec).is_some()
}

enum ParamMatcher<'a> {
    All,
    Exact { name: &'a str, negated: bool },
    Pattern { regex: Regex, negated: bool },
}

impl<'a> ParamMatcher<'a> {
    fn from_spec(spec: &'a str) -> Option<Self> {
        if spec.is_empty() {
            return Some(Self::All);
        }
        let (negated, body) = match spec.strip_prefix('~') {
            Some(rest) => (true, rest),
            None => (false, spec),
        };
        if body.starts_with('/') {
            let regex = compile_regex(body)?;
            Some(Self::Pattern { regex, negated })
        } else {
            Some(Self::Exact {
                name: body,
                negated,
            })
        }
    }

    fn matches(&self, raw_pair: &str) -> bool {
        match self {
            Self::All => true,
            Self::Exact { name, negated } => {
                let raw_name = raw_pair.split_once('=').map(|(k, _)| k).unwrap_or(raw_pair);
                let decoded = decode_form_component(raw_name);
                let hit = decoded == *name;
                if *negated {
                    !hit
                } else {
                    hit
                }
            }
            Self::Pattern { regex, negated } => {
                let decoded = decode_form_component(raw_pair);
                let hit = regex.is_match(&decoded);
                if *negated {
                    !hit
                } else {
                    hit
                }
            }
        }
    }
}

/// Strips parameters selected by `specs`, returning `None` when nothing changed.
pub fn strip(url: &str, specs: &[&str]) -> Option<String> {
    let query_start = url.find('?')?;
    if specs.is_empty() {
        return None;
    }
    let query_end = url[query_start..]
        .find('#')
        .map(|rel| query_start + rel)
        .unwrap_or(url.len());
    if query_end == query_start + 1 {
        return None;
    }
    let matchers: Vec<ParamMatcher<'_>> = specs
        .iter()
        .filter_map(|s| ParamMatcher::from_spec(s))
        .collect();
    if matchers.is_empty() {
        return None;
    }

    let query_slice = &url[query_start + 1..query_end];
    let mut parts_count = 0usize;
    let mut kept = Vec::new();
    for part in query_slice.split('&') {
        parts_count += 1;
        if part.is_empty() || !matchers.iter().any(|m| m.matches(part)) {
            kept.push(part);
        }
    }
    if kept.len() == parts_count {
        return None;
    }
    let mut out = String::with_capacity(url.len());
    out.push_str(&url[..query_start]);
    let mut first = true;
    for part in kept {
        if part.is_empty() {
            continue;
        }
        out.push(if first { '?' } else { '&' });
        first = false;
        out.push_str(part);
    }
    out.push_str(&url[query_end..]);
    Some(out)
}

fn decode_form_component(s: &str) -> String {
    if !s.contains('%') && !s.contains('+') {
        return s.to_owned();
    }
    let bytes = s.as_bytes();
    let mut out = Vec::with_capacity(bytes.len());
    let mut i = 0;
    while i < bytes.len() {
        match bytes[i] {
            b'+' => {
                out.push(b' ');
                i += 1;
            }
            b'%' if i + 2 < bytes.len() => {
                if let (Some(hi), Some(lo)) = (hex_val(bytes[i + 1]), hex_val(bytes[i + 2])) {
                    out.push((hi << 4) | lo);
                    i += 3;
                } else {
                    return s.to_owned();
                }
            }
            b'%' => return s.to_owned(),
            b => {
                out.push(b);
                i += 1;
            }
        }
    }
    String::from_utf8(out).unwrap_or_else(|_| s.to_owned())
}

#[inline]
fn hex_val(b: u8) -> Option<u8> {
    match b {
        b'0'..=b'9' => Some(b - b'0'),
        b'a'..=b'f' => Some(b - b'a' + 10),
        b'A'..=b'F' => Some(b - b'A' + 10),
        _ => None,
    }
}
