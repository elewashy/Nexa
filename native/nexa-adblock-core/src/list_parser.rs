//! Line-by-line filter list parser, `!#if` preprocessor, and custom rule syntax helpers.

use crate::cosmetic_parser::{parse_cosmetic, CosmeticKind, CosmeticParseResult};
use crate::hash::{is_valid_hostname, normalize_host};
use crate::network_parser::{parse_network, NetworkParseResult};
use crate::types::filter_flags;

const LOCAL_HOSTS: &[&str] = &[
    "localhost",
    "localhost.localdomain",
    "local",
    "broadcasthost",
    "ip6-localhost",
];

const TRUE_ENV_TOKENS: &[&str] = &[
    "ext_ublock",
    "env_chromium",
    "env_mobile",
    "cap_user_stylesheet",
];

pub const MAX_RULE_LENGTH: usize = 4096;

#[inline]
pub fn is_cosmetic_start(line: &str) -> bool {
    line.starts_with("##")
        || line.starts_with("#@#")
        || line.starts_with("#?#")
        || line.starts_with("#@?#")
        || line.starts_with("#$#")
        || line.starts_with("#@$#")
        || line.starts_with("#%#")
        || line.starts_with("#@%#")
}

pub fn hosts_file_hosts(line: &str) -> Option<Vec<String>> {
    let space = line.find([' ', '\t'])?;
    if space == 0 {
        return None;
    }
    let ip = &line[..space];
    if !matches!(ip, "0.0.0.0" | "127.0.0.1" | "::" | "::1" | "::0") {
        return None;
    }
    let rest = line[space + 1..]
        .split_once('#')
        .map(|(l, _)| l)
        .unwrap_or(&line[space + 1..])
        .trim();
    if rest.is_empty() {
        return Some(Vec::new());
    }
    let hosts = rest
        .split([' ', '\t'])
        .filter_map(|token| {
            let host = normalize_host(token)?;
            if !LOCAL_HOSTS.contains(&host.as_str())
                && is_valid_hostname(&host)
                && host.contains('.')
            {
                Some(host)
            } else {
                None
            }
        })
        .collect();
    Some(hosts)
}

pub fn is_plain_hostname(line: &str) -> bool {
    if !line.contains('.') || line.len() > 253 || line.ends_with('.') {
        return false;
    }
    if !line.bytes().all(|b| {
        b.is_ascii_lowercase()
            || b.is_ascii_uppercase()
            || b.is_ascii_digit()
            || matches!(b, b'-' | b'.' | b'_')
    }) {
        return false;
    }
    is_valid_hostname(&line.to_ascii_lowercase())
}

/// `!#if` / `!#else` / `!#endif` preprocessor state.
#[derive(Default)]
pub struct Preprocessor {
    conditions: Vec<bool>,
    pub active: bool,
}

impl Preprocessor {
    pub fn new() -> Self {
        Self {
            conditions: Vec::new(),
            active: true,
        }
    }

    pub fn handle_directive(&mut self, line: &str) {
        if line.starts_with("!#if ") || line == "!#if" {
            self.conditions.push(self.active);
            self.active = self.active && eval_expr(line[4..].trim());
        } else if line.starts_with("!#else") {
            if let Some(&parent) = self.conditions.last() {
                self.active = parent && !self.active;
            }
        } else if line.starts_with("!#endif") {
            if let Some(prev) = self.conditions.pop() {
                self.active = prev;
            }
        }
    }
}

fn eval_expr(expr: &str) -> bool {
    let mut eval = ExprEval {
        bytes: expr.as_bytes(),
        i: 0,
    };
    eval.parse_or()
}

struct ExprEval<'a> {
    bytes: &'a [u8],
    i: usize,
}

impl<'a> ExprEval<'a> {
    fn parse_or(&mut self) -> bool {
        let mut val = self.parse_and();
        while self.consume(b"||") {
            val = self.parse_and() || val;
        }
        val
    }

    fn parse_and(&mut self) -> bool {
        let mut val = self.parse_unary();
        while self.consume(b"&&") {
            val = self.parse_unary() && val;
        }
        val
    }

    fn parse_unary(&mut self) -> bool {
        self.skip_spaces();
        if self.consume(b"!") {
            return !self.parse_unary();
        }
        if self.consume(b"(") {
            let val = self.parse_or();
            self.consume(b")");
            return val;
        }
        let start = self.i;
        while self.i < self.bytes.len()
            && (self.bytes[self.i].is_ascii_alphanumeric() || self.bytes[self.i] == b'_')
        {
            self.i += 1;
        }
        let tok = std::str::from_utf8(&self.bytes[start..self.i]).unwrap_or("");
        TRUE_ENV_TOKENS.contains(&tok)
    }

    fn consume(&mut self, token: &[u8]) -> bool {
        self.skip_spaces();
        if self.bytes[self.i..].starts_with(token) {
            self.i += token.len();
            true
        } else {
            false
        }
    }

    fn skip_spaces(&mut self) {
        while self.i < self.bytes.len() && self.bytes[self.i] == b' ' {
            self.i += 1;
        }
    }
}

/// Ordinal-matched with Kotlin's `RuleKind` enum!
#[repr(i32)]
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum RuleKindCode {
    Block = 0,
    ImportantBlock = 1,
    Allow = 2,
    ElementHiding = 3,
    ElementHidingException = 4,
    Scriptlet = 5,
    Modifier = 6,
    BadFilter = 7,
    Comment = 8,
    RequiresTrust = 9,
    Unsupported = 10,
}

/// Exact port of `FilterRuleSyntax.classify`.
pub fn classify_rule(rule: &str, trusted: bool) -> RuleKindCode {
    let line = rule.trim();
    if line.is_empty() || line.chars().count() > MAX_RULE_LENGTH {
        return RuleKindCode::Unsupported;
    }
    let first = line.as_bytes()[0];
    if first == b'!' {
        return RuleKindCode::Comment;
    }
    if first == b'[' && line.ends_with(']') {
        return RuleKindCode::Comment;
    }
    if first == b'#' && !is_cosmetic_start(line) {
        return RuleKindCode::Comment;
    }

    if line.contains('#') {
        match parse_cosmetic(line, trusted) {
            CosmeticParseResult::Filter(f) => {
                return if f.kind == CosmeticKind::Scriptlet {
                    RuleKindCode::Scriptlet
                } else if f.exception {
                    RuleKindCode::ElementHidingException
                } else {
                    RuleKindCode::ElementHiding
                };
            }
            CosmeticParseResult::Unsupported => {
                if !trusted && matches!(parse_cosmetic(line, true), CosmeticParseResult::Filter(_)) {
                    return RuleKindCode::RequiresTrust;
                }
                return RuleKindCode::Unsupported;
            }
            CosmeticParseResult::NotCosmetic => {}
        }
    }

    if let Some(hosts) = hosts_file_hosts(line) {
        return if hosts.is_empty() {
            RuleKindCode::Unsupported
        } else {
            RuleKindCode::Block
        };
    }
    if is_plain_hostname(line) {
        return RuleKindCode::Block;
    }

    match parse_network(line) {
        NetworkParseResult::BadFilter(_) => RuleKindCode::BadFilter,
        NetworkParseResult::Unsupported => RuleKindCode::Unsupported,
        NetworkParseResult::Filter(f) => {
            let modifier_only = (f.flags & filter_flags::MODIFIER_MASK != 0)
                || (f.flags & filter_flags::REDIRECT_RULE != 0);
            if modifier_only {
                RuleKindCode::Modifier
            } else if f.is_exception() {
                RuleKindCode::Allow
            } else if f.is_important() {
                RuleKindCode::ImportantBlock
            } else {
                RuleKindCode::Block
            }
        }
    }
}

/// Exact port of `FilterRuleSyntax.normalize`. `allow = false` => Block, `allow = true` => Allow.
pub fn normalize_rule(input: &str, allow: bool) -> Option<String> {
    let mut rule = input.trim().to_owned();
    if rule.is_empty() {
        return None;
    }
    if rule.starts_with('!') {
        return Some(rule);
    }
    if let Some(p) = url_to_pattern(&rule) {
        rule = p;
    }
    if is_plain_hostname(&rule) {
        rule = format!("||{}^", rule.to_ascii_lowercase());
    }
    if !allow {
        return Some(rule);
    }

    const COSMETIC_SEPS: &[(&str, &str)] = &[
        ("#?#", "#@?#"),
        ("#$#", "#@$#"),
        ("#%#", "#@%#"),
        ("##", "#@#"),
    ];
    const COSMETIC_EXCEPTIONS: &[&str] = &["#@#", "#@?#", "#@$#", "#@%#"];

    if rule.starts_with("@@") || COSMETIC_EXCEPTIONS.iter().any(|ex| rule.contains(ex)) {
        return Some(rule);
    }
    for &(sep, exc) in COSMETIC_SEPS {
        if let Some(pos) = rule.find(sep) {
            let mut out = String::with_capacity(rule.len() + 1);
            out.push_str(&rule[..pos]);
            out.push_str(exc);
            out.push_str(&rule[pos + sep.len()..]);
            return Some(out);
        }
    }
    Some(format!("@@{rule}"))
}

fn url_to_pattern(input: &str) -> Option<String> {
    let lower = input.to_ascii_lowercase();
    let scheme_end = if lower.starts_with("https://") {
        8
    } else if lower.starts_with("http://") {
        7
    } else {
        return None;
    };
    if input.chars().any(char::is_whitespace) {
        return None;
    }
    let rest = &input[scheme_end..];
    let rest = rest.split_once('#').map(|(r, _)| r).unwrap_or(rest);
    let host_end = rest
        .find(['/', '?', ':'])
        .unwrap_or(rest.len());
    let host = normalize_host(&rest[..host_end])?;
    if !is_valid_hostname(&host) {
        return None;
    }
    let tail = &rest[host_end..];
    let tail = if tail.starts_with(':') {
        let idx = tail.find(['/', '?']).unwrap_or(tail.len());
        &tail[idx..]
    } else {
        tail
    };
    if tail.is_empty() || tail == "/" {
        Some(format!("||{host}^"))
    } else {
        Some(format!("||{host}{tail}"))
    }
}
