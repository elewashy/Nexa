//! ABP / uBlock Origin / AdGuard network filter parser & token extractor.

use crate::domain_constraint::DomainConstraint;
use crate::hash::{fnv_hash_str, is_token_byte, is_valid_hostname, normalize_host};
use crate::remove_params;
use crate::types::{filter_flags, method, page_option, redirect_resources, request_type};

#[derive(Clone, Debug)]
pub struct ParsedNetworkFilter {
    pub flags: u32,
    pub type_mask: u32,
    pub page_options: u32,
    pub method_mask: u32,
    pub pattern: String,
    pub hostname_length: i32,
    pub domains: Option<DomainConstraint>,
    pub to_domains: Option<DomainConstraint>,
    pub deny_allow: Option<DomainConstraint>,
    pub redirect_id: u16,
    pub redirect_priority: i32,
    pub modifier: Option<String>,
    pub text: String,
}

impl ParsedNetworkFilter {
    pub fn is_exception(&self) -> bool {
        self.flags & filter_flags::EXCEPTION != 0
    }
    pub fn is_important(&self) -> bool {
        self.flags & filter_flags::IMPORTANT != 0
    }
}

#[allow(clippy::large_enum_variant)]
pub enum NetworkParseResult {
    Filter(ParsedNetworkFilter),
    BadFilter(String),
    Unsupported,
}

const UNSUPPORTED_OPTIONS: &[&str] = &[
    "replace",
    "header",
    "permissions",
    "urlskip",
    "urltransform",
    "uritransform",
    "cookie",
    "stealth",
    "cname",
    "ipaddress",
    "sitekey",
    "webrtc",
    "app",
    "network",
    "hls",
    "jsonprune",
    "xmlprune",
    "referrerpolicy",
    "inline-script",
    "inline-font",
    "responseheader",
    "addheader",
    "removeheader",
    "top",
    "genericblock-legacy",
];

const IGNORED_OPTIONS: &[&str] = &["_", "reason", "content", "extension"];
const META_IGNORED_DIRECTIVES: &[&str] = &["sandbox", "frame-ancestors", "report-uri", "report-to"];

pub fn parse_network(line: &str) -> NetworkParseResult {
    let (exception, text) = match line.strip_prefix("@@") {
        Some(rest) => (true, rest),
        None => (false, line),
    };

    let options_start = find_options_start(text);
    let (pattern_part, options_part) = match options_start {
        Some(idx) => (&text[..idx], &text[idx + 1..]),
        None => (text, ""),
    };

    let mut options = OptionState::new(exception);
    if !options_part.is_empty() {
        for raw in split_options(options_part) {
            if !options.apply(raw.trim()) {
                return NetworkParseResult::Unsupported;
            }
        }
    }
    if options.badfilter {
        return NetworkParseResult::BadFilter(canonical_without_badfilter(line));
    }
    let Some(pattern) = parse_pattern(pattern_part, options.match_case()) else {
        return NetworkParseResult::Unsupported;
    };
    build_filter(line, exception, pattern, options)
}

fn build_filter(
    line: &str,
    exception: bool,
    pattern: ParsedPattern,
    options: OptionState,
) -> NetworkParseResult {
    let mut flags = pattern.flags | options.flags;
    if exception {
        flags |= filter_flags::EXCEPTION;
    }

    if options.modifier_flag != 0 {
        return build_modifier(line, exception, pattern, options, flags);
    }
    if options.page_options != 0 && !exception {
        return NetworkParseResult::Unsupported;
    }
    if options.ignored_page_only
        && options.page_options == 0
        && exception
        && options.positive_types == 0
    {
        return NetworkParseResult::Unsupported;
    }

    let mut type_mask = if options.positive_types != 0 {
        options.positive_types & !options.negative_types
    } else if options.negative_types != 0 {
        request_type::DEFAULT_TYPES & !options.negative_types
    } else {
        request_type::DEFAULT_TYPES
    };
    if !exception && (type_mask & request_type::DOCUMENT != 0) {
        type_mask |= request_type::SUBDOCUMENT;
    }
    if options.page_options != 0 {
        type_mask = request_type::DOCUMENT | request_type::SUBDOCUMENT;
    }
    if type_mask == 0 {
        return NetworkParseResult::Unsupported;
    }

    if pattern.is_pure_hostname && options.is_empty() {
        flags |= filter_flags::PURE_HOSTNAME;
    }

    NetworkParseResult::Filter(ParsedNetworkFilter {
        flags,
        type_mask,
        page_options: options.page_options,
        method_mask: options.method_mask,
        pattern: pattern.body,
        hostname_length: pattern.hostname_length,
        domains: options.domains,
        to_domains: options.to_domains,
        deny_allow: options.deny_allow,
        redirect_id: options.redirect_id,
        redirect_priority: options.redirect_priority,
        modifier: None,
        text: line.to_owned(),
    })
}

fn build_modifier(
    line: &str,
    exception: bool,
    pattern: ParsedPattern,
    options: OptionState,
    pattern_flags: u32,
) -> NetworkParseResult {
    let modifier_flag = options.modifier_flag;
    if options.redirect_id != redirect_resources::NO_REDIRECT_ID
        || (options.page_options & !page_option::DOCUMENT != 0)
    {
        return NetworkParseResult::Unsupported;
    }
    let documents = request_type::DOCUMENT | request_type::SUBDOCUMENT;
    let explicit = if options.positive_types != 0 {
        options.positive_types & !options.negative_types
    } else if options.negative_types != 0 {
        (request_type::ALL & !request_type::POPUP) & !options.negative_types
    } else {
        0
    };
    let type_mask = if modifier_flag == filter_flags::CSP {
        if explicit == 0 {
            documents
        } else {
            explicit & documents
        }
    } else if explicit == 0 {
        request_type::DOCUMENT
    } else {
        explicit & request_type::DOCUMENT
    };
    if type_mask == 0 {
        return NetworkParseResult::Unsupported;
    }
    if !exception && modifier_flag == filter_flags::CSP && options.modifier_value.is_empty() {
        return NetworkParseResult::Unsupported;
    }
    NetworkParseResult::Filter(ParsedNetworkFilter {
        flags: pattern_flags
            | modifier_flag
            | if exception {
                filter_flags::EXCEPTION
            } else {
                0
            },
        type_mask,
        page_options: 0,
        method_mask: options.method_mask,
        pattern: pattern.body,
        hostname_length: pattern.hostname_length,
        domains: options.domains,
        to_domains: options.to_domains,
        deny_allow: options.deny_allow,
        redirect_id: redirect_resources::NO_REDIRECT_ID,
        redirect_priority: 0,
        modifier: Some(options.modifier_value),
        text: line.to_owned(),
    })
}

pub fn meta_csp_policy(raw: &str) -> Option<String> {
    let kept: Vec<&str> = raw
        .split(';')
        .map(str::trim)
        .filter(|directive| {
            if directive.is_empty() {
                return false;
            }
            let name = directive
                .split_once(' ')
                .map(|(n, _)| n)
                .unwrap_or(directive)
                .to_ascii_lowercase();
            !META_IGNORED_DIRECTIVES.contains(&name.as_str())
        })
        .collect();
    if kept.is_empty() {
        None
    } else {
        Some(kept.join("; "))
    }
}

struct ParsedPattern {
    body: String,
    flags: u32,
    hostname_length: i32,
    is_pure_hostname: bool,
}

fn parse_pattern(raw: &str, match_case: bool) -> Option<ParsedPattern> {
    if raw.len() > 2 && raw.starts_with('/') && raw.ends_with('/') && looks_like_regex(raw) {
        let source = &raw[1..raw.len() - 1];
        return Some(ParsedPattern {
            body: source.to_owned(),
            flags: filter_flags::REGEX,
            hostname_length: -1,
            is_pure_hostname: false,
        });
    }

    let mut flags = 0u32;
    let mut slice = raw;
    if let Some(rest) = slice.strip_prefix("||") {
        flags |= filter_flags::HOST_ANCHOR;
        slice = rest;
    } else if let Some(rest) = slice.strip_prefix('|') {
        flags |= filter_flags::LEFT_ANCHOR;
        slice = rest;
    }
    if slice.ends_with('|') && !slice.ends_with("\\|") {
        flags |= filter_flags::RIGHT_ANCHOR;
        slice = &slice[..slice.len() - 1];
    }

    let mut body = collapse_stars(slice);
    if flags & filter_flags::HOST_ANCHOR == 0 {
        if body.starts_with('*') {
            body.remove(0);
            flags &= !filter_flags::LEFT_ANCHOR;
        }
    } else if body.starts_with('*') {
        body.remove(0);
        flags &= !filter_flags::HOST_ANCHOR;
    }
    if body.ends_with('*') && (flags & filter_flags::RIGHT_ANCHOR == 0) {
        let trimmed_len = body.trim_end_matches('*').len();
        body.truncate(trimmed_len);
    }
    if body.is_empty() {
        flags &= !(filter_flags::HOST_ANCHOR | filter_flags::LEFT_ANCHOR | filter_flags::RIGHT_ANCHOR);
    }

    if !body.is_ascii() {
        body = punycode_host_part(&body, flags)?;
    }
    if !match_case {
        body = body.to_lowercase();
    }
    if body.contains(' ') {
        return None;
    }

    let mut hostname_length = -1i32;
    let mut pure = false;
    if flags & filter_flags::HOST_ANCHOR != 0 {
        let bytes = body.as_bytes();
        let mut i = 0usize;
        while i < bytes.len() && is_host_byte(bytes[i]) {
            i += 1;
        }
        let terminator = bytes.get(i).copied();
        let complete = i > 0
            && (terminator == Some(b'^')
                || terminator == Some(b'/')
                || terminator == Some(b':')
                || (terminator.is_none() && (flags & filter_flags::RIGHT_ANCHOR != 0)));
        if complete && bytes[0] != b'.' && bytes[i - 1] != b'.' {
            hostname_length = i as i32;
        }
        pure = complete
            && terminator == Some(b'^')
            && i == bytes.len() - 1
            && (flags & filter_flags::RIGHT_ANCHOR == 0)
            && is_valid_hostname(&body[..i]);
    }

    Some(ParsedPattern {
        body,
        flags,
        hostname_length,
        is_pure_hostname: pure,
    })
}

#[inline]
fn is_host_byte(b: u8) -> bool {
    b.is_ascii_lowercase()
        || b.is_ascii_uppercase()
        || b.is_ascii_digit()
        || b == b'-'
        || b == b'.'
        || b == b'_'
}

fn collapse_stars(body: &str) -> String {
    if !body.contains("**") {
        return body.to_owned();
    }
    let mut out = String::with_capacity(body.len());
    let mut prev_star = false;
    for ch in body.chars() {
        if ch == '*' && prev_star {
            continue;
        }
        prev_star = ch == '*';
        out.push(ch);
    }
    out
}

fn punycode_host_part(body: &str, flags: u32) -> Option<String> {
    if flags & filter_flags::HOST_ANCHOR == 0 {
        return Some(body.to_owned());
    }
    let end = body
        .find(['^', '/', '*', ':'])
        .unwrap_or(body.len());
    let host = normalize_host(&body[..end])?;
    let mut out = String::with_capacity(host.len() + body.len() - end);
    out.push_str(&host);
    out.push_str(&body[end..]);
    Some(out)
}

fn looks_like_regex(raw: &str) -> bool {
    let inner = &raw[1..raw.len() - 1];
    if inner.is_empty() {
        return false;
    }
    inner.bytes().any(|b| {
        matches!(
            b,
            b'\\' | b'[' | b'(' | b'|' | b'?' | b'+' | b'{' | b'^' | b'$' | b'.'
        )
    })
}

pub fn find_options_start(text: &str) -> Option<usize> {
    if text.starts_with('/') {
        if text.len() > 1 && text.ends_with('/') {
            return None;
        }
        if let Some(regex_end) = text.rfind("/$") {
            if regex_end > 0 {
                return Some(regex_end + 1);
            }
        }
    }
    let idx = text.rfind('$')?;
    let tail = &text[idx + 1..];
    if tail.is_empty() || (tail.contains('/') && !tail.contains('=')) {
        return None;
    }
    Some(idx)
}

fn split_options(options: &str) -> Vec<String> {
    if !options.contains('\\') {
        return options.split(',').map(str::to_owned).collect();
    }
    let mut out = Vec::new();
    let mut cur = String::new();
    let mut chars = options.chars().peekable();
    while let Some(c) = chars.next() {
        if c == '\\' && chars.peek() == Some(&',') {
            chars.next();
            cur.push(',');
            continue;
        }
        if c == ',' {
            out.push(std::mem::take(&mut cur));
        } else {
            cur.push(c);
        }
    }
    out.push(cur);
    out
}

fn canonical_without_badfilter(line: &str) -> String {
    let (prefix_len, body) = match line.strip_prefix("@@") {
        Some(rest) => (2, rest),
        None => (0, line),
    };
    let Some(rel) = find_options_start(body) else {
        return line.to_owned();
    };
    let options_start = prefix_len + rel;
    let kept: Vec<String> = split_options(&line[options_start + 1..])
        .into_iter()
        .map(|s| s.trim().to_owned())
        .filter(|s| s != "badfilter")
        .collect();
    if kept.is_empty() {
        line[..options_start].to_owned()
    } else {
        format!("{}{}", &line[..options_start + 1], kept.join(","))
    }
}

struct OptionState {
    exception: bool,
    flags: u32,
    positive_types: u32,
    negative_types: u32,
    page_options: u32,
    method_mask: u32,
    domains: Option<DomainConstraint>,
    to_domains: Option<DomainConstraint>,
    deny_allow: Option<DomainConstraint>,
    redirect_id: u16,
    redirect_priority: i32,
    badfilter: bool,
    ignored_page_only: bool,
    count: u32,
    modifier_flag: u32,
    modifier_value: String,
}

impl OptionState {
    fn new(exception: bool) -> Self {
        Self {
            exception,
            flags: 0,
            positive_types: 0,
            negative_types: 0,
            page_options: 0,
            method_mask: 0,
            domains: None,
            to_domains: None,
            deny_allow: None,
            redirect_id: redirect_resources::NO_REDIRECT_ID,
            redirect_priority: 0,
            badfilter: false,
            ignored_page_only: false,
            count: 0,
            modifier_flag: 0,
            modifier_value: String::new(),
        }
    }

    fn match_case(&self) -> bool {
        self.flags & filter_flags::MATCH_CASE != 0
    }

    fn is_empty(&self) -> bool {
        self.count == 0
    }

    fn apply(&mut self, raw_option: &str) -> bool {
        if raw_option.is_empty() {
            return true;
        }
        self.count += 1;
        let (raw_name, value) = match raw_option.split_once('=') {
            Some((k, v)) => (k, v),
            None => (raw_option, ""),
        };
        let (negated, name_slice) = match raw_name.strip_prefix('~') {
            Some(rest) => (true, rest),
            None => (false, raw_name),
        };
        let name = name_slice.to_ascii_lowercase();

        if name.is_empty() || name.bytes().all(|b| b == b'_') {
            return true;
        }
        if IGNORED_OPTIONS.contains(&name.as_str()) {
            if name == "content" || name == "extension" {
                self.ignored_page_only = true;
            }
            return true;
        }
        if UNSUPPORTED_OPTIONS.contains(&name.as_str()) || name.starts_with("strict-") {
            return false;
        }

        let rtype = request_type::from_option(&name);
        if rtype != 0 {
            if negated {
                self.negative_types |= rtype;
            } else {
                self.positive_types |= rtype;
            }
            if self.exception && !negated && rtype == request_type::DOCUMENT {
                self.page_options |= page_option::DOCUMENT;
            }
            return true;
        }

        match name.as_str() {
            "all" => self.positive_types |= request_type::ALL,
            "third-party" | "3p" => {
                self.flags |= if negated {
                    filter_flags::FIRST_PARTY
                } else {
                    filter_flags::THIRD_PARTY
                };
            }
            "first-party" | "1p" => {
                self.flags |= if negated {
                    filter_flags::THIRD_PARTY
                } else {
                    filter_flags::FIRST_PARTY
                };
            }
            "strict3p" => self.flags |= filter_flags::STRICT_THIRD_PARTY,
            "strict1p" => self.flags |= filter_flags::STRICT_FIRST_PARTY,
            "important" => self.flags |= filter_flags::IMPORTANT,
            "match-case" => self.flags |= filter_flags::MATCH_CASE,
            "badfilter" => self.badfilter = true,
            "domain" | "from" => {
                let Some(d) = DomainConstraint::parse(value, '|') else {
                    return false;
                };
                self.domains = Some(d);
            }
            "to" => {
                let Some(d) = DomainConstraint::parse(value, '|') else {
                    return false;
                };
                self.to_domains = Some(d);
            }
            "denyallow" => {
                let Some(d) = DomainConstraint::parse(value, '|') else {
                    return false;
                };
                self.deny_allow = Some(d);
            }
            "method" => {
                let mut include = 0u32;
                let mut exclude = 0u32;
                for m in value.split('|') {
                    let (neg, m_name) = match m.strip_prefix('~') {
                        Some(rest) => (true, rest),
                        None => (false, m),
                    };
                    let bit = method::from_name(m_name);
                    if bit == 0 {
                        return false;
                    }
                    if neg {
                        exclude |= bit;
                    } else {
                        include |= bit;
                    }
                }
                self.method_mask = (if include != 0 { include } else { method::ALL }) & !exclude;
            }
            "redirect" | "redirect-rule" | "rewrite" | "empty" | "mp4" => {
                return self.apply_redirect(&name, value);
            }
            "removeparam" | "queryprune" => {
                if negated || self.modifier_flag != 0 || !remove_params::is_valid_spec(value) {
                    return false;
                }
                self.modifier_flag = filter_flags::REMOVEPARAM;
                self.modifier_value = value.to_owned();
            }
            "csp" => {
                if negated || self.modifier_flag != 0 {
                    return false;
                }
                self.modifier_flag = filter_flags::CSP;
                if !value.is_empty() {
                    let Some(policy) = meta_csp_policy(value) else {
                        return false;
                    };
                    self.modifier_value = policy;
                }
            }
            "elemhide" | "ehide" => self.page_options |= page_option::ELEMHIDE,
            "generichide" | "ghide" => self.page_options |= page_option::GENERICHIDE,
            "specifichide" | "shide" => self.page_options |= page_option::SPECIFICHIDE,
            "genericblock" => self.page_options |= page_option::GENERICBLOCK,
            "jsinject" => self.page_options |= page_option::JSINJECT,
            "urlblock" => self.page_options |= page_option::URLBLOCK,
            _ => return false,
        }
        true
    }

    fn apply_redirect(&mut self, name: &str, value: &str) -> bool {
        let (resource, is_rule) = match name {
            "empty" => ("empty", false),
            "mp4" => ("noopmp4-1s", false),
            "rewrite" => match value.strip_prefix("abp-resource:") {
                Some(rest) => (rest, false),
                None => return false,
            },
            _ => (value, name == "redirect-rule"),
        };
        let (resource_name, priority) = match resource.rfind(':') {
            Some(colon) if colon > 0 => {
                let Ok(p) = resource[colon + 1..].parse::<i32>() else {
                    return false;
                };
                (&resource[..colon], p)
            }
            _ => (resource, 0),
        };
        self.redirect_priority = priority;
        if self.exception {
            self.redirect_id = if resource_name.is_empty() {
                redirect_resources::ANY_REDIRECT_ID
            } else {
                redirect_resources::canonical_name(resource_name)
                    .map(redirect_resources::id_of)
                    .unwrap_or(redirect_resources::NO_REDIRECT_ID)
            };
            self.flags |= filter_flags::REDIRECT_RULE;
            return true;
        }
        if resource_name == redirect_resources::NONE && !is_rule {
            return false;
        }
        let Some(canonical) = redirect_resources::canonical_name(resource_name) else {
            return false;
        };
        self.redirect_id = redirect_resources::id_of(canonical);
        if !is_rule {
            self.flags |= filter_flags::REDIRECT_BLOCKING;
        } else {
            self.flags |= filter_flags::REDIRECT_RULE;
        }
        true
    }
}

/// Extracts candidate indexing tokens from a compiled network filter (matching `NetworkFilterIndex.kt`).
pub fn candidate_tokens(filter: &ParsedNetworkFilter) -> Vec<u64> {
    if filter.flags & filter_flags::REGEX != 0 {
        return regex_tokens(&filter.pattern);
    }
    let p = filter.pattern.to_ascii_lowercase();
    let bytes = p.as_bytes();
    let left_anchored =
        filter.flags & (filter_flags::HOST_ANCHOR | filter_flags::LEFT_ANCHOR) != 0;
    let right_anchored = filter.flags & filter_flags::RIGHT_ANCHOR != 0;
    let mut out = Vec::with_capacity(4);
    let mut i = 0usize;
    while i < bytes.len() {
        if !is_token_byte(bytes[i]) {
            i += 1;
            continue;
        }
        let start = i;
        while i < bytes.len() && is_token_byte(bytes[i]) {
            i += 1;
        }
        let left_ok = if start == 0 {
            left_anchored
        } else {
            bytes[start - 1] != b'*'
        };
        let right_ok = if i == bytes.len() {
            right_anchored
        } else {
            bytes[i] != b'*'
        };
        if left_ok && right_ok {
            out.push(fnv_hash_str(&p[start..i]));
        }
    }
    out
}

fn regex_tokens(source: &str) -> Vec<u64> {
    let s = source.to_ascii_lowercase();
    let bytes = s.as_bytes();
    let mut depth = 0i32;
    let mut in_class = false;
    let mut k = 0usize;
    while k < bytes.len() {
        let c = bytes[k];
        if c == b'\\' {
            k += 2;
            continue;
        }
        if in_class {
            if c == b']' {
                in_class = false;
            }
        } else {
            match c {
                b'[' => in_class = true,
                b'(' => depth += 1,
                b')' => depth -= 1,
                b'|' if depth == 0 => return Vec::new(),
                _ => {}
            }
        }
        k += 1;
    }

    let mut out = Vec::with_capacity(2);
    let mut i = 0usize;
    depth = 0;
    in_class = false;
    let mut prev_lit_sep = false;
    while i < bytes.len() {
        let c = bytes[i];
        if in_class {
            if c == b'\\' {
                i += 2;
            } else {
                if c == b']' {
                    in_class = false;
                }
                i += 1;
            }
            prev_lit_sep = false;
            continue;
        }
        match c {
            b'\\' if i + 1 < bytes.len() => {
                let next = bytes[i + 1];
                prev_lit_sep = depth == 0
                    && !next.is_ascii_alphanumeric()
                    && !is_quantifier(bytes, i + 2);
                i += 2;
            }
            b'[' => {
                in_class = true;
                i += 1;
                prev_lit_sep = false;
            }
            b'(' => {
                depth += 1;
                i += 1;
                prev_lit_sep = false;
            }
            b')' => {
                depth -= 1;
                i += 1;
                prev_lit_sep = false;
            }
            b'a'..=b'z' | b'0'..=b'9' => {
                let start = i;
                while i < bytes.len() && (bytes[i].is_ascii_lowercase() || bytes[i].is_ascii_digit())
                {
                    i += 1;
                }
                let end = i;
                let left_ok = prev_lit_sep;
                let next = bytes.get(end).copied();
                let next_is_quant = matches!(next, Some(b'?' | b'*' | b'+' | b'{'));
                let right_ok = match next {
                    None => false,
                    Some(b'\\') => {
                        end + 1 < bytes.len()
                            && !bytes[end + 1].is_ascii_alphanumeric()
                            && !is_quantifier(bytes, end + 2)
                    }
                    Some(b'/' | b'-' | b'=' | b'&' | b'_' | b':') => {
                        !is_quantifier(bytes, end + 1)
                    }
                    Some(b'$') => end == bytes.len() - 1,
                    _ => false,
                };
                if depth == 0 && left_ok && right_ok && !next_is_quant && end - start >= 2 {
                    out.push(fnv_hash_str(&s[start..end]));
                }
                prev_lit_sep = false;
            }
            b'/' | b'-' | b'=' | b'&' | b'_' | b':' => {
                prev_lit_sep = depth == 0 && !is_quantifier(bytes, i + 1);
                i += 1;
            }
            _ => {
                prev_lit_sep = false;
                i += 1;
            }
        }
    }
    out
}

#[inline]
fn is_quantifier(bytes: &[u8], idx: usize) -> bool {
    matches!(bytes.get(idx), Some(b'?' | b'*' | b'+' | b'{'))
}
