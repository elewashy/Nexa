//! Cosmetic, procedural, style, and scriptlet filter parser (exact parity with `CosmeticFilterParser.kt`).

use crate::domain_constraint::DomainConstraint;
use crate::types::scriptlet_catalog;
use regex::RegexBuilder;

pub const ALL_SCRIPTLETS_KEY: &str = "+js()";

#[repr(u8)]
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum CosmeticKind {
    Hide = 0,
    Style = 1,
    Procedural = 2,
    Scriptlet = 3,
}

#[derive(Clone, Debug)]
pub struct ScriptletCall {
    pub name: String,
    pub args: Vec<String>,
    pub key: String,
}

impl ScriptletCall {
    pub fn new(name: String, args: Vec<String>) -> Self {
        let mut key = String::with_capacity(name.len() + args.iter().map(|a| a.len() + 1).sum::<usize>());
        key.push_str(&name);
        for a in &args {
            key.push('\0');
            key.push_str(a);
        }
        Self { name, args, key }
    }
}

#[derive(Clone, Debug)]
pub struct ParsedCosmeticFilter {
    pub kind: CosmeticKind,
    pub exception: bool,
    pub domains: Option<DomainConstraint>,
    pub ancestors: Option<DomainConstraint>,
    pub host_regexes: Vec<String>,
    pub key: String,
    pub selector: String,
    pub style_css: Option<String>,
    pub scriptlet: Option<ScriptletCall>,
}

impl ParsedCosmeticFilter {
    pub fn is_generic(&self) -> bool {
        self.domains.is_none() && self.ancestors.is_none() && self.host_regexes.is_empty()
    }

    pub fn is_negated_generic(&self) -> bool {
        self.ancestors.is_none()
            && self.host_regexes.is_empty()
            && self.domains.as_ref().is_some_and(|d| !d.has_includes())
    }
}

#[allow(clippy::large_enum_variant)]
pub enum CosmeticParseResult {
    Filter(ParsedCosmeticFilter),
    Unsupported,
    NotCosmetic,
}

const SEPARATORS: &[&str] = &[
    "#@$?#", "#$?#", "#@$#", "#@%#", "#@?#", "#@#", "#$#", "#%#", "#?#", "##",
];

const PROCEDURAL_OPERATORS: &[&str] = &[
    ":has-text(",
    ":-abp-contains(",
    ":contains(",
    ":upward(",
    ":nth-ancestor(",
    ":xpath(",
    ":matches-css(",
    ":matches-css-before(",
    ":matches-css-after(",
    ":min-text-length(",
    ":matches-attr(",
    ":matches-path(",
    ":matches-media(",
    ":remove()",
    ":remove-attr(",
    ":remove-class(",
    ":style(",
    ":if(",
    ":if-not(",
    ":watch-attr(",
    ":others()",
    ":shadow(",
    ":matches-prop(",
];

const UNSUPPORTED_OPERATORS: &[&str] = &[":spath(", ":-abp-properties("];

pub fn hide_rule(selector: &str) -> String {
    let mut out = String::with_capacity(selector.len() + 24);
    out.push_str(selector);
    out.push_str("{display:none!important}");
    out
}

pub fn parse_cosmetic(line: &str, trusted: bool) -> CosmeticParseResult {
    let Some((sep_idx, sep)) = find_separator(line) else {
        return CosmeticParseResult::NotCosmetic;
    };
    let domain_part = &line[..sep_idx];
    let Some(domain_entries) = split_domain_list(domain_part) else {
        return CosmeticParseResult::NotCosmetic;
    };
    let body = line[sep_idx + sep.len()..].trim();
    if body.is_empty() {
        return CosmeticParseResult::Unsupported;
    }

    let exception = sep.starts_with("#@");
    let Some(domains) = parse_domains(&domain_entries) else {
        return CosmeticParseResult::Unsupported;
    };

    let result = match sep {
        "#%#" | "#@%#" => parse_adguard_scriptlet(body, exception, domains, trusted),
        "#$#" | "#@$#" => parse_css_injection(body, exception, domains, false),
        "#$?#" | "#@$?#" => parse_css_injection(body, exception, domains, true),
        "#?#" | "#@?#" => parse_selector(body, exception, domains),
        _ => {
            if body.starts_with("+js(") {
                parse_ubo_scriptlet(body, exception, domains, trusted)
            } else if body.starts_with('^') {
                CosmeticParseResult::Unsupported
            } else {
                parse_selector(body, exception, domains)
            }
        }
    };

    if let CosmeticParseResult::Filter(ref f) = result {
        let has_positive = f.domains.as_ref().is_some_and(|d| d.has_includes())
            || f.ancestors.is_some()
            || !f.host_regexes.is_empty();
        if !f.exception
            && !has_positive
            && f.kind != CosmeticKind::Hide
            && f.kind != CosmeticKind::Scriptlet
        {
            return CosmeticParseResult::Unsupported;
        }
    }
    result
}

fn find_separator(line: &str) -> Option<(usize, &'static str)> {
    let mut from = 0usize;
    while let Some(rel) = line[from..].find('#') {
        let idx = from + rel;
        if idx + 1 >= line.len() {
            return None;
        }
        let tail = &line[idx..];
        for &sep in SEPARATORS {
            if tail.starts_with(sep) {
                return Some((idx, sep));
            }
        }
        from = idx + 1;
    }
    None
}

fn split_domain_list(part: &str) -> Option<Vec<&str>> {
    let mut entries = Vec::new();
    let bytes = part.as_bytes();
    let mut i = 0usize;
    while i <= bytes.len() {
        let negated = i < bytes.len() && bytes[i] == b'~';
        let start = if negated { i + 1 } else { i };
        if start < bytes.len() && bytes[start] == b'/' {
            let mut end = None;
            let mut j = start + 1;
            while j < bytes.len() {
                if bytes[j] == b'\\' {
                    j += 2;
                    continue;
                }
                if bytes[j] == b'/' && (j + 1 == bytes.len() || bytes[j + 1] == b',') {
                    end = Some(j);
                    break;
                }
                j += 1;
            }
            let end = end?;
            if end == start + 1 {
                return None;
            }
            entries.push(&part[i..=end]);
            i = end + 2;
            continue;
        }
        let comma = part[i..]
            .find(',')
            .map(|r| i + r)
            .unwrap_or(part.len());
        let entry = &part[i..comma];
        for ch in entry.chars() {
            let ok = ch.is_ascii_alphanumeric()
                || matches!(ch, '.' | '-' | '_' | '~' | '*' | '>')
                || (ch as u32) > 0x7f;
            if !ok {
                return None;
            }
        }
        entries.push(entry);
        i = comma + 1;
    }
    Some(entries)
}

struct ParsedDomains {
    direct: Option<DomainConstraint>,
    ancestors: Option<DomainConstraint>,
    regexes: Vec<String>,
}

fn parse_domains(entries: &[&str]) -> Option<ParsedDomains> {
    let mut direct = Vec::new();
    let mut ancestors = Vec::new();
    let mut regexes = Vec::new();

    for raw in entries {
        let entry = raw.trim();
        if entry.is_empty() || entry == "*" {
            continue;
        }
        if entry.starts_with('/') {
            let src = &entry[1..entry.len() - 1];
            // Validate regex syntax eagerly; reject unsupported regexes.
            compile_host_regex(src)?;
            regexes.push(src.to_owned());
        } else if entry.starts_with("~/") {
            return None;
        } else if let Some(host) = entry.strip_suffix(">>") {
            if host.is_empty() || host.starts_with('~') || host.contains('>') {
                return None;
            }
            ancestors.push(host);
        } else if entry.contains('>') {
            return None;
        } else {
            direct.push(entry);
        }
    }

    if direct.is_empty() && ancestors.is_empty() && regexes.is_empty() {
        return Some(ParsedDomains {
            direct: None,
            ancestors: None,
            regexes: Vec::new(),
        });
    }
    let direct_constraint = if direct.is_empty() {
        None
    } else {
        Some(DomainConstraint::parse(&direct.join(","), ',')?)
    };
    let ancestor_constraint = if ancestors.is_empty() {
        None
    } else {
        Some(DomainConstraint::parse(&ancestors.join(","), ',')?)
    };
    Some(ParsedDomains {
        direct: direct_constraint,
        ancestors: ancestor_constraint,
        regexes,
    })
}

pub fn compile_host_regex(source: &str) -> Option<regex::Regex> {
    RegexBuilder::new(source).case_insensitive(true).build().ok()
}

fn parse_selector(body: &str, exception: bool, domains: ParsedDomains) -> CosmeticParseResult {
    if body.is_empty() || UNSUPPORTED_OPERATORS.iter().any(|op| body.contains(op)) {
        return CosmeticParseResult::Unsupported;
    }
    let has_procedural = PROCEDURAL_OPERATORS.iter().any(|op| body.contains(op));
    let selector = if !has_procedural && body.contains(":-abp-has(") {
        body.replace(":-abp-has(", ":has(")
    } else {
        body.to_owned()
    };

    if !has_procedural {
        if !is_safe_css(&selector) {
            return CosmeticParseResult::Unsupported;
        }
        return make_filter(
            CosmeticKind::Hide,
            exception,
            domains,
            selector.clone(),
            selector,
            None,
        );
    }

    if let Some((base, declarations)) = style_suffix(&selector) {
        if !PROCEDURAL_OPERATORS.iter().any(|op| base.contains(op))
            && is_safe_css(base)
            && is_safe_declarations(declarations)
        {
            let css = format!("{base}{{{declarations}}}");
            let key = format!("{base}:style({declarations})");
            return make_filter(
                CosmeticKind::Style,
                exception,
                domains,
                key,
                base.to_owned(),
                Some(css),
            );
        }
    }

    make_filter(
        CosmeticKind::Procedural,
        exception,
        domains,
        selector.clone(),
        selector,
        None,
    )
}

fn parse_css_injection(
    body: &str,
    exception: bool,
    domains: ParsedDomains,
    procedural: bool,
) -> CosmeticParseResult {
    let Some(open) = body.rfind('{') else {
        return CosmeticParseResult::Unsupported;
    };
    if open == 0 || !body.ends_with('}') {
        return CosmeticParseResult::Unsupported;
    }
    let selector = body[..open].trim();
    let declarations = body[open + 1..body.len() - 1].trim();
    if declarations.is_empty() || !is_safe_declarations(declarations) {
        return CosmeticParseResult::Unsupported;
    }
    let compact: String = declarations.chars().filter(|&c| c != ' ').collect();
    if compact == "remove:true;" || compact == "remove:true" {
        return parse_selector(&format!("{selector}:remove()"), exception, domains);
    }
    if procedural || PROCEDURAL_OPERATORS.iter().any(|op| selector.contains(op)) {
        return parse_selector(
            &format!("{selector}:style({declarations})"),
            exception,
            domains,
        );
    }
    if !is_safe_css(selector) {
        return CosmeticParseResult::Unsupported;
    }
    make_filter(
        CosmeticKind::Style,
        exception,
        domains,
        format!("{selector}:style({declarations})"),
        selector.to_owned(),
        Some(format!("{selector}{{{declarations}}}")),
    )
}

fn parse_ubo_scriptlet(
    body: &str,
    exception: bool,
    domains: ParsedDomains,
    trusted: bool,
) -> CosmeticParseResult {
    if !body.ends_with(')') {
        return CosmeticParseResult::Unsupported;
    }
    let inner = body[4..body.len() - 1].trim();
    if inner.is_empty() {
        if !exception {
            return CosmeticParseResult::Unsupported;
        }
        return make_filter(
            CosmeticKind::Scriptlet,
            true,
            domains,
            ALL_SCRIPTLETS_KEY.to_owned(),
            String::new(),
            None,
        );
    }
    let mut parts = split_ubo_args(inner);
    if parts.is_empty() {
        return CosmeticParseResult::Unsupported;
    }
    let raw_name = parts.remove(0);
    let Some(name) = resolve_scriptlet_name(&raw_name, exception, trusted) else {
        return CosmeticParseResult::Unsupported;
    };
    make_scriptlet(ScriptletCall::new(name, parts), exception, domains)
}

fn parse_adguard_scriptlet(
    body: &str,
    exception: bool,
    domains: ParsedDomains,
    trusted: bool,
) -> CosmeticParseResult {
    let Some(rest) = body.strip_prefix("//scriptlet(") else {
        return CosmeticParseResult::Unsupported;
    };
    let Some(inner) = rest.strip_suffix(')') else {
        return CosmeticParseResult::Unsupported;
    };
    let Some(mut args) = parse_quoted_args(inner) else {
        return CosmeticParseResult::Unsupported;
    };
    if args.is_empty() {
        return CosmeticParseResult::Unsupported;
    }
    let raw_name = args.remove(0);
    let Some(name) = resolve_scriptlet_name(&raw_name, exception, trusted) else {
        return CosmeticParseResult::Unsupported;
    };
    make_scriptlet(ScriptletCall::new(name, args), exception, domains)
}

fn resolve_scriptlet_name(raw: &str, exception: bool, trusted: bool) -> Option<String> {
    let trimmed = raw.trim();
    let name = trimmed.strip_suffix(".js").unwrap_or(trimmed);
    if name.is_empty() {
        return None;
    }
    if let Some(canonical) = scriptlet_catalog::resolve(name, trusted) {
        return Some(canonical.to_owned());
    }
    if exception {
        Some(scriptlet_catalog::canonical_name(name).to_owned())
    } else {
        None
    }
}

fn make_scriptlet(
    call: ScriptletCall,
    exception: bool,
    domains: ParsedDomains,
) -> CosmeticParseResult {
    CosmeticParseResult::Filter(ParsedCosmeticFilter {
        kind: CosmeticKind::Scriptlet,
        exception,
        domains: domains.direct,
        ancestors: domains.ancestors,
        host_regexes: domains.regexes,
        key: call.key.clone(),
        selector: call.name.clone(),
        style_css: None,
        scriptlet: Some(call),
    })
}

fn make_filter(
    kind: CosmeticKind,
    exception: bool,
    domains: ParsedDomains,
    key: String,
    selector: String,
    style_css: Option<String>,
) -> CosmeticParseResult {
    CosmeticParseResult::Filter(ParsedCosmeticFilter {
        kind,
        exception,
        domains: domains.direct,
        ancestors: domains.ancestors,
        host_regexes: domains.regexes,
        key,
        selector,
        style_css,
        scriptlet: None,
    })
}

fn style_suffix(selector: &str) -> Option<(&str, &str)> {
    if !selector.ends_with(')') {
        return None;
    }
    let idx = selector.rfind(":style(")?;
    if idx == 0 {
        return None;
    }
    let declarations = selector[idx + 7..selector.len() - 1].trim();
    if declarations.is_empty() {
        return None;
    }
    Some((selector[..idx].trim(), declarations))
}

fn is_safe_css(selector: &str) -> bool {
    !selector.is_empty()
        && !selector.contains('{')
        && !selector.contains('}')
        && !selector.contains("/*")
        && !selector.starts_with('@')
}

fn is_safe_declarations(declarations: &str) -> bool {
    if declarations.contains('{') || declarations.contains('}') || declarations.contains("/*") {
        return false;
    }
    let lower = declarations.to_ascii_lowercase();
    !lower.contains("url(") && !lower.contains("expression(") && !lower.contains("@import")
}

/// Splits uBO `+js(...)` arguments: commas separate, `\,` escapes, quotes group.
fn split_ubo_args(inner: &str) -> Vec<String> {
    let mut out = Vec::new();
    let chars: Vec<char> = inner.chars().collect();
    let len = chars.len();
    let mut i = 0usize;

    while i <= len {
        while i < len && chars[i] == ' ' {
            i += 1;
        }
        if i < len && matches!(chars[i], '\'' | '"' | '`') {
            let quote = chars[i];
            let mut buf = String::new();
            let mut j = i + 1;
            let mut closed = false;
            while j < len {
                let c = chars[j];
                if c == '\\' && j + 1 < len && chars[j + 1] == quote {
                    buf.push(quote);
                    j += 2;
                    continue;
                }
                if c == quote {
                    closed = true;
                    break;
                }
                buf.push(c);
                j += 1;
            }
            if closed {
                let mut k = j + 1;
                while k < len && chars[k] == ' ' {
                    k += 1;
                }
                if k >= len || chars[k] == ',' {
                    out.push(buf);
                    i = k + 1;
                    if k >= len {
                        break;
                    }
                    continue;
                }
            }
        }
        let mut buf = String::new();
        let mut j = i;
        while j < len {
            let c = chars[j];
            if c == '\\' && j + 1 < len && chars[j + 1] == ',' {
                buf.push(',');
                j += 2;
                continue;
            }
            if c == ',' {
                break;
            }
            buf.push(c);
            j += 1;
        }
        out.push(buf.trim().to_owned());
        if j >= len {
            break;
        }
        i = j + 1;
    }
    out
}

fn parse_quoted_args(inner: &str) -> Option<Vec<String>> {
    let mut out = Vec::new();
    let chars: Vec<char> = inner.chars().collect();
    let len = chars.len();
    let mut i = 0usize;
    while i < len {
        let c = chars[i];
        if c == ' ' || c == ',' {
            i += 1;
            continue;
        }
        if c != '\'' && c != '"' {
            return None;
        }
        let mut buf = String::new();
        let mut j = i + 1;
        let mut closed = false;
        while j < len {
            let ch = chars[j];
            if ch == '\\' && j + 1 < len {
                buf.push(chars[j + 1]);
                j += 2;
                continue;
            }
            if ch == c {
                closed = true;
                break;
            }
            buf.push(ch);
            j += 1;
        }
        if !closed {
            return None;
        }
        out.push(buf);
        i = j + 1;
    }
    Some(out)
}

/// `.ad-banner > img` -> Some(".ad-banner"); `#sponsor` -> Some("#sponsor"); otherwise None.
pub fn leading_low_generic_token(selector: &str) -> Option<&str> {
    let bytes = selector.as_bytes();
    if bytes.len() < 2 || (bytes[0] != b'.' && bytes[0] != b'#') {
        return None;
    }
    let mut end = 1usize;
    for (rel, ch) in selector[1..].char_indices() {
        if ch.is_alphanumeric() || ch == '-' || ch == '_' {
            end = 1 + rel + ch.len_utf8();
            continue;
        }
        if ch == '\\' {
            return None;
        }
        break;
    }
    if end == 1 {
        return None;
    }
    if end < selector.len() && selector[end..].contains(',') {
        return None;
    }
    Some(&selector[..end])
}
