//! Zero-copy runtime matcher & cosmetic payload evaluator operating directly on `&ArchivedCompiledEngineData`.

use crate::cosmetic_parser::{compile_host_regex, hide_rule, ALL_SCRIPTLETS_KEY, CosmeticKind};
use crate::domain_constraint::{is_excluded_slices, matches_slices};
use crate::glob;
use crate::hash::{
    fnv_hash_bytes, fnv_hash_str, host_range_of, suffix_hashes, tokenize_url, HostContext,
};
use crate::remove_params;
use crate::snapshot::{
    append_json_escaped_inner, ArchivedCompiledEngineData, ArchivedCosmeticFilterRec,
    ArchivedCsrIndex, ArchivedCsrNetworkIndex, ArchivedNetworkFilterRec, ArchivedSpan,
    NO_CONSTRAINT,
};
use crate::types::{filter_flags, method, page_option, redirect_resources, request_type};
use regex::{Regex, RegexBuilder};
use smallvec::SmallVec;
use std::collections::{HashMap, HashSet};
use std::sync::RwLock;

pub const MAX_URL_LENGTH: usize = 4096;
pub const EMPTY_COSMETIC_PAYLOAD: &str =
    "{\"css\":\"\",\"procedural\":[],\"generic\":false,\"scriptlets\":[]}";

#[repr(u8)]
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum Decision {
    NoMatch = 0,
    Allow = 1,
    Block = 2,
    Redirect = 3,
}

#[derive(Clone, Debug, PartialEq, Eq)]
pub struct MatchOutcome {
    pub decision: Decision,
    /// Index into `network_table`, or `u32::MAX` for pure hostname / synthetic `$document` allowlist.
    pub filter_index: u32,
    /// Canonical redirect resource ID (`redirect_resources::NO_REDIRECT_ID` when none).
    pub redirect_id: u16,
    /// Pure hostname matched suffix (e.g. `ads.example.com`) when `filter_index == u32::MAX` and `decision == Block/Redirect`.
    pub pure_host: Option<String>,
    /// True for synthetic `$document` page allowlisting.
    pub page_allowlisted: bool,
}

impl MatchOutcome {
    pub const NO_MATCH: MatchOutcome = MatchOutcome {
        decision: Decision::NoMatch,
        filter_index: u32::MAX,
        redirect_id: redirect_resources::NO_REDIRECT_ID,
        pure_host: None,
        page_allowlisted: false,
    };

    pub const PAGE_ALLOWLISTED: MatchOutcome = MatchOutcome {
        decision: Decision::Allow,
        filter_index: u32::MAX,
        redirect_id: redirect_resources::NO_REDIRECT_ID,
        pure_host: None,
        page_allowlisted: true,
    };

    pub fn should_block(&self) -> bool {
        matches!(self.decision, Decision::Block | Decision::Redirect)
    }

    pub fn redirect_name(&self) -> Option<&'static str> {
        if self.decision == Decision::Redirect {
            redirect_resources::by_id(self.redirect_id)
        } else {
            None
        }
    }

    /// Packs hot-path decision into a single `i64` for zero-allocation JNI return:
    /// - bits 0..2: decision (`0..3`)
    /// - bit 2: `page_allowlisted`
    /// - bits 3..19: `redirect_id` (`u16`)
    /// - bits 19..51: `filter_index` (`u32`, `u32::MAX` if pure-hostname/synthetic)
    #[inline]
    pub fn pack_jni(&self) -> i64 {
        let mut bits = (self.decision as u64) & 0x3;
        if self.page_allowlisted {
            bits |= 1 << 2;
        }
        bits |= (self.redirect_id as u64) << 3;
        bits |= (self.filter_index as u64) << 19;
        bits as i64
    }
}

/// Lazily compiled regex cache attached to a loaded archived engine.
#[derive(Default)]
pub struct RegexCache {
    network: RwLock<HashMap<u32, Option<Regex>>>,
    cosmetic_host: RwLock<HashMap<u32, Option<Regex>>>,
}

impl RegexCache {
    pub fn new() -> Self {
        Self::default()
    }

    fn matches_network(&self, filter_id: u32, pattern: &str, match_case: bool, raw_url: &str) -> bool {
        if let Ok(guard) = self.network.read() {
            if let Some(entry) = guard.get(&filter_id) {
                return entry.as_ref().is_some_and(|re| re.is_match(raw_url));
            }
        }
        let compiled = RegexBuilder::new(pattern)
            .case_insensitive(!match_case)
            .build()
            .ok();
        let hit = compiled.as_ref().is_some_and(|re| re.is_match(raw_url));
        if let Ok(mut guard) = self.network.write() {
            guard.insert(filter_id, compiled);
        }
        hit
    }

    fn matches_cosmetic_host(&self, regex_idx: u32, pattern: &str, host: &str) -> bool {
        if let Ok(guard) = self.cosmetic_host.read() {
            if let Some(entry) = guard.get(&regex_idx) {
                return entry.as_ref().is_some_and(|re| re.is_match(host));
            }
        }
        let compiled = compile_host_regex(pattern);
        let hit = compiled.as_ref().is_some_and(|re| re.is_match(host));
        if let Ok(mut guard) = self.cosmetic_host.write() {
            guard.insert(regex_idx, compiled);
        }
        hit
    }
}

/// Borrowed view over an archived engine + its regex cache (works on `Mmap` or `AlignedVec`).
pub struct EngineView<'a> {
    pub data: &'a ArchivedCompiledEngineData,
    pub regexes: &'a RegexCache,
}

struct EvalRequest<'a> {
    raw_url: &'a str,
    url: &'a str,
    host: &'a str,
    host_start: usize,
    host_end: usize,
    rtype: u32,
    exception_types: u32,
    method: u32,
    host_ctx: HostContext<'a>,
    page_ctx: HostContext<'a>,
    is_third_party: bool,
}

struct EvalKeys {
    host_suffixes: SmallVec<[u64; 16]>,
    page_suffixes: SmallVec<[u64; 16]>,
    tokens: SmallVec<[u64; 64]>,
}

impl<'a> EngineView<'a> {
    #[inline]
    pub fn new(data: &'a ArchivedCompiledEngineData, regexes: &'a RegexCache) -> Self {
        Self { data, regexes }
    }

    #[inline]
    pub fn span_str(&self, span: &ArchivedSpan) -> &'a str {
        let off = span.offset.to_native() as usize;
        let len = span.len.to_native() as usize;
        let slice = &self.data.arena[off..off + len];
        std::str::from_utf8(slice).unwrap_or("")
    }

    pub fn filter_text(&self, filter_idx: u32) -> Option<&'a str> {
        self.data
            .network_table
            .get(filter_idx as usize)
            .map(|f| self.span_str(&f.text))
    }

    pub fn outcome_filter_text(&self, outcome: &MatchOutcome) -> Option<String> {
        if outcome.page_allowlisted {
            return Some("$document".to_owned());
        }
        if outcome.filter_index != u32::MAX {
            return self.filter_text(outcome.filter_index).map(str::to_owned);
        }
        outcome.pure_host.as_ref().map(|h| format!("||{h}^"))
    }

    pub fn stats(&self) -> (u32, u32, u32) {
        (
            self.data.network_filters_count.to_native(),
            self.data.cosmetic_filters_count.to_native(),
            self.data.scriptlet_filters_count.to_native(),
        )
    }

    pub fn source_rule_counts(&self) -> Vec<(&'a str, u32)> {
        self.data
            .source_counts
            .iter()
            .map(|e| (self.span_str(&e.source), e.count.to_native()))
            .collect()
    }

    /// Computes page-level exception option bits (`$document`, `$elemhide`, `$generichide`, ...).
    pub fn page_options(&self, page_url: &str) -> u32 {
        if self.data.page_exceptions.size.to_native() == 0 {
            return 0;
        }
        let mut lower_buf = String::new();
        let Some((req, keys)) = self.build_request(
            page_url,
            request_type::DOCUMENT,
            0,
            None,
            "GET",
            &mut lower_buf,
        ) else {
            return 0;
        };
        let mut options = 0u32;
        self.for_each_match(&self.data.page_exceptions, &req, &keys, |_, f| {
            options |= f.page_options.to_native();
        });
        options
    }

    pub fn is_same_site(&self, url_a: &str, url_b: &str) -> bool {
        let Some((sa, ea)) = host_range_of(url_a) else {
            return false;
        };
        let Some((sb, eb)) = host_range_of(url_b) else {
            return false;
        };
        let ha = url_a[sa..ea].to_ascii_lowercase();
        let hb = url_b[sb..eb].to_ascii_lowercase();
        if ha == hb {
            return true;
        }
        let ctx_a = HostContext::of(&ha);
        let ctx_b = HostContext::of(&hb);
        match (ctx_a.registrable, ctx_b.registrable) {
            (Some(ra), Some(rb)) => ra == rb,
            _ => false,
        }
    }

    /// Evaluates a subresource request (the Chromium `shouldInterceptRequest` hot path).
    pub fn match_request(
        &self,
        url: &str,
        rtype: u32,
        alt_types: u32,
        page_host: Option<&str>,
        page_options: u32,
        http_method: &str,
    ) -> MatchOutcome {
        let m = match method::from_name(http_method) {
            0 => method::GET,
            v => v,
        };
        self.match_request_with_method(url, rtype, alt_types, page_host, page_options, m)
    }

    /// Evaluates a subresource request using a pre-resolved `types::method` bitmask.
    pub fn match_request_with_method(
        &self,
        url: &str,
        rtype: u32,
        alt_types: u32,
        page_host: Option<&str>,
        page_options: u32,
        method_bit: u32,
    ) -> MatchOutcome {
        if page_options & page_option::DISABLE_NETWORK != 0 {
            return MatchOutcome::PAGE_ALLOWLISTED;
        }
        let mut lower_buf = String::new();
        let Some((req, keys)) = self.build_request_with_method(
            url,
            rtype,
            alt_types,
            page_host.filter(|h| !h.is_empty()),
            if method_bit == 0 { method::GET } else { method_bit },
            &mut lower_buf,
        ) else {
            return MatchOutcome::NO_MATCH;
        };
        let generic_block_disabled = page_options & page_option::GENERICBLOCK != 0;
        self.evaluate(&req, &keys, generic_block_disabled, false)
    }

    /// Evaluates a top-level document navigation.
    pub fn match_document(&self, url: &str, http_method: &str) -> MatchOutcome {
        let m = match method::from_name(http_method) {
            0 => method::GET,
            v => v,
        };
        self.match_document_with_method(url, m)
    }

    /// Evaluates a top-level document navigation using a pre-resolved `types::method` bitmask.
    pub fn match_document_with_method(&self, url: &str, method_bit: u32) -> MatchOutcome {
        let opts = self.page_options(url);
        if opts & page_option::DISABLE_NETWORK != 0 {
            return MatchOutcome::PAGE_ALLOWLISTED;
        }
        let mut lower_buf = String::new();
        let Some((req, keys)) = self.build_request_with_method(
            url,
            request_type::DOCUMENT,
            0,
            None,
            if method_bit == 0 { method::GET } else { method_bit },
            &mut lower_buf,
        ) else {
            return MatchOutcome::NO_MATCH;
        };
        self.evaluate(&req, &keys, opts & page_option::GENERICBLOCK != 0, true)
    }

    pub fn is_popup_allowlisted(&self, url: &str, opener_host: &str, opener_options: u32) -> bool {
        if opener_options & page_option::DISABLE_NETWORK != 0 {
            return true;
        }
        let mut lower_buf = String::new();
        let Some((req, keys)) = self.build_request(
            url,
            request_type::POPUP,
            0,
            Some(opener_host).filter(|h| !h.is_empty()),
            "GET",
            &mut lower_buf,
        ) else {
            return false;
        };
        self.find_first(&self.data.exceptions, &req, &keys, |_| true)
            .is_some()
    }

    pub fn match_popup(
        &self,
        url: &str,
        opener_host: &str,
        opener_options: u32,
        user_gesture: bool,
    ) -> MatchOutcome {
        if opener_options & page_option::DISABLE_NETWORK != 0 {
            return MatchOutcome::PAGE_ALLOWLISTED;
        }
        let mut lower_buf = String::new();
        let Some((req, keys)) = self.build_request(
            url,
            request_type::POPUP,
            0,
            Some(opener_host).filter(|h| !h.is_empty()),
            "GET",
            &mut lower_buf,
        ) else {
            return MatchOutcome::NO_MATCH;
        };
        if !req.is_third_party {
            return MatchOutcome::NO_MATCH;
        }
        let targeted = |f: &ArchivedNetworkFilterRec| -> bool {
            if user_gesture {
                (f.flags.to_native() & filter_flags::HOST_ANCHOR != 0)
                    || f.to_domains_idx.to_native() != NO_CONSTRAINT
            } else {
                true
            }
        };
        if let Some((idx, _)) = self.find_first(&self.data.important_blocks, &req, &keys, targeted)
        {
            if let Some((exc_idx, _)) = self.find_first(&self.data.exceptions, &req, &keys, |f| {
                f.flags.to_native() & filter_flags::IMPORTANT != 0
            }) {
                return MatchOutcome {
                    decision: Decision::Allow,
                    filter_index: exc_idx,
                    redirect_id: redirect_resources::NO_REDIRECT_ID,
                    pure_host: None,
                    page_allowlisted: false,
                };
            }
            return MatchOutcome {
                decision: Decision::Block,
                filter_index: idx,
                redirect_id: redirect_resources::NO_REDIRECT_ID,
                pure_host: None,
                page_allowlisted: false,
            };
        }
        let Some((block_idx, _)) = self.find_first(&self.data.blocks, &req, &keys, targeted) else {
            return MatchOutcome::NO_MATCH;
        };
        if let Some((exc_idx, _)) = self.find_first(&self.data.exceptions, &req, &keys, |_| true) {
            return MatchOutcome {
                decision: Decision::Allow,
                filter_index: exc_idx,
                redirect_id: redirect_resources::NO_REDIRECT_ID,
                pure_host: None,
                page_allowlisted: false,
            };
        }
        MatchOutcome {
            decision: Decision::Block,
            filter_index: block_idx,
            redirect_id: redirect_resources::NO_REDIRECT_ID,
            pure_host: None,
            page_allowlisted: false,
        }
    }

    pub fn remove_params(&self, url: &str) -> Option<String> {
        if self.data.remove_param_filters.size.to_native() == 0 || !url.contains('?') {
            return None;
        }
        if self.page_options(url) & page_option::DISABLE_NETWORK != 0 {
            return None;
        }
        let mut lower_buf = String::new();
        let (req, keys) =
            self.build_request(url, request_type::DOCUMENT, 0, None, "GET", &mut lower_buf)?;
        let mut specs: Vec<&str> = Vec::new();
        self.for_each_match(&self.data.remove_param_filters, &req, &keys, |_, f| {
            let s = if f.has_modifier {
                self.span_str(&f.modifier)
            } else {
                ""
            };
            if !specs.contains(&s) {
                specs.push(s);
            }
        });
        if specs.is_empty()
            || !self.cancel_modifiers(&self.data.remove_param_exceptions, &req, &keys, &mut specs)
        {
            return None;
        }
        remove_params::strip(url, &specs)
    }

    pub fn csp_policies(&self, frame_url: &str, top_url: Option<&str>) -> Vec<&'a str> {
        if self.data.csp_filters.size.to_native() == 0 {
            return Vec::new();
        }
        let page_url = top_url.filter(|&t| !t.is_empty() && t != frame_url);
        let is_frame = page_url.is_some();
        let page_host_owned = page_url
            .or(Some(frame_url))
            .and_then(|u| host_range_of(u).map(|(s, e)| u[s..e].to_ascii_lowercase()))
            .unwrap_or_default();
        let mut lower_buf = String::new();
        let Some((req, keys)) = self.build_request(
            frame_url,
            if is_frame {
                request_type::SUBDOCUMENT
            } else {
                request_type::DOCUMENT
            },
            0,
            Some(page_host_owned.as_str()).filter(|h| !h.is_empty()),
            "GET",
            &mut lower_buf,
        ) else {
            return Vec::new();
        };
        let mut policies: Vec<&str> = Vec::new();
        self.for_each_match(&self.data.csp_filters, &req, &keys, |_, f| {
            if f.has_modifier {
                let s = self.span_str(&f.modifier);
                if !s.is_empty() && !policies.contains(&s) {
                    policies.push(s);
                }
            }
        });
        if policies.is_empty()
            || !self.cancel_modifiers(&self.data.csp_exceptions, &req, &keys, &mut policies)
        {
            return Vec::new();
        }
        policies
    }

    fn cancel_modifiers(
        &self,
        index: &ArchivedCsrNetworkIndex,
        req: &EvalRequest<'_>,
        keys: &EvalKeys,
        values: &mut Vec<&str>,
    ) -> bool {
        let mut cancel_all = false;
        self.for_each_match(index, req, keys, |_, exc| {
            let v = if exc.has_modifier {
                self.span_str(&exc.modifier)
            } else {
                ""
            };
            if v.is_empty() {
                cancel_all = true;
            } else {
                values.retain(|&x| x != v);
            }
        });
        !cancel_all && !values.is_empty()
    }

    // ── Cosmetic & scriptlets ───────────────────────────────────────────

    fn effective_options(&self, frame_url: &str, top_url: Option<&str>) -> u32 {
        let mut opts = self.page_options(frame_url);
        if let Some(top) = top_url.filter(|&t| !t.is_empty() && t != frame_url) {
            opts |= self.page_options(top) & page_option::DOCUMENT;
        }
        opts
    }

    /// Builds the JSON payload for `content.js` in a single output buffer.
    pub fn cosmetic_payload(
        &self,
        frame_url: &str,
        top_url: Option<&str>,
        cosmetic_filtering: bool,
    ) -> String {
        let options = self.effective_options(frame_url, top_url);
        let Some((hs, he)) = host_range_of(frame_url) else {
            return EMPTY_COSMETIC_PAYLOAD.to_owned();
        };
        let host = frame_url[hs..he].to_ascii_lowercase();
        if host.is_empty() {
            return EMPTY_COSMETIC_PAYLOAD.to_owned();
        }

        let policies = if options & page_option::DISABLE_NETWORK != 0 {
            Vec::new()
        } else {
            self.csp_policies(frame_url, top_url)
        };

        let disable_cosmetics = !cosmetic_filtering
            || (options & (page_option::DOCUMENT | page_option::ELEMHIDE) != 0);
        if disable_cosmetics {
            if policies.is_empty() {
                return EMPTY_COSMETIC_PAYLOAD.to_owned();
            }
            let mut out = String::with_capacity(EMPTY_COSMETIC_PAYLOAD.len() + 64);
            out.push_str(&EMPTY_COSMETIC_PAYLOAD[..EMPTY_COSMETIC_PAYLOAD.len() - 1]);
            append_csp_field(&policies, &mut out);
            out.push('}');
            return out;
        }

        let top_host = top_url
            .filter(|t| !t.is_empty())
            .and_then(|u| host_range_of(u).map(|(s, e)| u[s..e].to_ascii_lowercase()))
            .filter(|th| !th.is_empty() && th != &host);
        let frame_ctx = HostContext::of(&host);
        let top_ctx = top_host.as_deref().map(HostContext::of);

        let resolved = self.resolve_cosmetics(frame_ctx, top_ctx);
        let specific_disabled = options & page_option::SPECIFICHIDE != 0;
        let generic_disabled = options & page_option::GENERICHIDE != 0;
        let include_scriptlets = self.data.scriptlet_filters_count.to_native() > 0
            && (options & page_option::SCRIPTLET_DISABLING == 0);

        let high_escaped = self.span_str(&self.data.high_generic_css_escaped);
        let est_cap = 128 + if !generic_disabled { high_escaped.len() } else { 0 };
        let mut out = String::with_capacity(est_cap);

        out.push_str("{\"css\":\"");
        if !specific_disabled {
            for css in &resolved.specific_css {
                append_json_escaped_inner(css, &mut out);
                out.push_str("\\n");
            }
        }
        if !generic_disabled {
            if resolved.exception_keys.is_empty() {
                out.push_str(high_escaped);
            } else {
                for sel_span in self.data.high_generic_selectors.iter() {
                    let sel = self.span_str(sel_span);
                    if !resolved.exception_keys.contains(sel) {
                        append_json_escaped_inner(sel, &mut out);
                        out.push_str("{display:none!important}\\n");
                    }
                }
            }
            for css in &resolved.negated_generic_css {
                append_json_escaped_inner(css, &mut out);
                out.push_str("\\n");
            }
        }
        out.push_str("\",\"procedural\":[");
        if !specific_disabled {
            for (i, p) in resolved.procedural.iter().enumerate() {
                if i > 0 {
                    out.push(',');
                }
                out.push('"');
                append_json_escaped_inner(p, &mut out);
                out.push('"');
            }
        }
        out.push_str("],\"generic\":");
        let has_generic = !generic_disabled && !self.data.low_generic_entries.is_empty();
        out.push_str(if has_generic { "true" } else { "false" });
        out.push_str(",\"scriptlets\":[");
        if include_scriptlets {
            for (i, (name, args)) in resolved.scriptlets.iter().enumerate() {
                if i > 0 {
                    out.push(',');
                }
                out.push_str("[\"");
                append_json_escaped_inner(name, &mut out);
                out.push_str("\",[");
                for (j, arg) in args.iter().enumerate() {
                    if j > 0 {
                        out.push(',');
                    }
                    out.push('"');
                    append_json_escaped_inner(arg, &mut out);
                    out.push('"');
                }
                out.push_str("]]");
            }
        }
        out.push(']');
        if !policies.is_empty() {
            append_csp_field(&policies, &mut out);
        }
        out.push('}');
        out
    }

    pub fn generic_css(&self, frame_url: &str, top_url: Option<&str>, tokens_str: &str) -> String {
        if tokens_str.is_empty() || self.data.low_generic_entries.is_empty() {
            return String::new();
        }
        let options = self.effective_options(frame_url, top_url);
        if options & (page_option::DOCUMENT | page_option::ELEMHIDE | page_option::GENERICHIDE) != 0
        {
            return String::new();
        }
        let Some((hs, he)) = host_range_of(frame_url) else {
            return String::new();
        };
        let host = frame_url[hs..he].to_ascii_lowercase();
        let top_host = top_url
            .filter(|t| !t.is_empty())
            .and_then(|u| host_range_of(u).map(|(s, e)| u[s..e].to_ascii_lowercase()))
            .filter(|th| !th.is_empty() && th != &host);
        let exceptions = self
            .resolve_cosmetics(HostContext::of(&host), top_host.as_deref().map(HostContext::of))
            .exception_keys;

        let mut out = String::new();
        let mut count = 0usize;
        for token in tokens_str.split(' ') {
            if token.len() <= 1 {
                continue;
            }
            count += 1;
            if count > 2048 {
                break;
            }
            let h = fnv_hash_str(token);
            if let Some(indices) = csr_get(&self.data.low_generic_index, h) {
                for entry_idx in indices {
                    let entry = &self.data.low_generic_entries[entry_idx.to_native() as usize];
                    if self.span_str(&entry.token) != token {
                        continue;
                    }
                    let sel = self.span_str(&entry.selector);
                    if !exceptions.contains(sel) {
                        out.push_str(sel);
                        out.push_str("{display:none!important}\n");
                    }
                }
            }
        }
        out
    }

    pub fn scriptlets_for_host(&self, host: &str) -> Vec<(String, Vec<String>)> {
        if host.is_empty() || self.data.scriptlet_filters_count.to_native() == 0 {
            return Vec::new();
        }
        let url = format!("https://{host}/");
        if self.page_options(&url) & page_option::SCRIPTLET_DISABLING != 0 {
            return Vec::new();
        }
        let lower = host.to_ascii_lowercase();
        self.resolve_cosmetics(HostContext::of(&lower), None).scriptlets
    }

    // ── Internals ───────────────────────────────────────────────────────

    fn evaluate(
        &self,
        req: &EvalRequest<'_>,
        keys: &EvalKeys,
        generic_block_disabled: bool,
        strict_document: bool,
    ) -> MatchOutcome {
        let accept = |f: &ArchivedNetworkFilterRec| -> bool {
            if generic_block_disabled {
                !self.is_generic_network(f)
            } else {
                true
            }
        };

        if let Some((imp_idx, imp_filter)) =
            self.find_first(&self.data.important_blocks, req, keys, accept)
        {
            if let Some((exc_idx, _)) = self.find_first(&self.data.exceptions, req, keys, |f| {
                f.flags.to_native() & filter_flags::IMPORTANT != 0
            }) {
                return MatchOutcome {
                    decision: Decision::Allow,
                    filter_index: exc_idx,
                    redirect_id: redirect_resources::NO_REDIRECT_ID,
                    pure_host: None,
                    page_allowlisted: false,
                };
            }
            return self.blocked_outcome(req, keys, imp_idx, Some(imp_filter), None);
        }

        let pure_match = if !generic_block_disabled
            && ((req.rtype & request_type::DEFAULT_TYPES != 0) || strict_document)
        {
            self.pure_hostname_match(req.host)
        } else {
            None
        };
        let strict_hostname_block = strict_document && pure_match.is_some();

        let (block_idx, block_filter, pure_host) = if let Some(suffix) = pure_match {
            (u32::MAX, None, Some(suffix.to_owned()))
        } else {
            let Some((idx, f)) = self.find_first(&self.data.blocks, req, keys, accept) else {
                return MatchOutcome::NO_MATCH;
            };
            (idx, Some(f), None)
        };

        if let Some((exc_idx, _)) = self.find_first(&self.data.exceptions, req, keys, |_| true) {
            return MatchOutcome {
                decision: Decision::Allow,
                filter_index: exc_idx,
                redirect_id: redirect_resources::NO_REDIRECT_ID,
                pure_host: None,
                page_allowlisted: false,
            };
        }

        if strict_hostname_block {
            let as_sub = EvalRequest {
                raw_url: req.raw_url,
                url: req.url,
                host: req.host,
                host_start: req.host_start,
                host_end: req.host_end,
                rtype: request_type::OTHER,
                exception_types: request_type::OTHER,
                method: method::GET,
                host_ctx: req.host_ctx,
                page_ctx: req.page_ctx,
                is_third_party: req.is_third_party,
            };
            if let Some((exc_idx, _)) =
                self.find_first(&self.data.exceptions, &as_sub, keys, |f| {
                    f.flags.to_native() & filter_flags::PURE_HOSTNAME != 0
                })
            {
                return MatchOutcome {
                    decision: Decision::Allow,
                    filter_index: exc_idx,
                    redirect_id: redirect_resources::NO_REDIRECT_ID,
                    pure_host: None,
                    page_allowlisted: false,
                };
            }
        }

        self.blocked_outcome(req, keys, block_idx, block_filter, pure_host)
    }

    fn blocked_outcome(
        &self,
        req: &EvalRequest<'_>,
        keys: &EvalKeys,
        block_idx: u32,
        block_filter: Option<&'a ArchivedNetworkFilterRec>,
        pure_host: Option<String>,
    ) -> MatchOutcome {
        if req.rtype & (request_type::DOCUMENT | request_type::POPUP) != 0 {
            return MatchOutcome {
                decision: Decision::Block,
                filter_index: block_idx,
                redirect_id: redirect_resources::NO_REDIRECT_ID,
                pure_host,
                page_allowlisted: false,
            };
        }
        let mut best: Option<(u32, &'a ArchivedNetworkFilterRec)> = block_filter
            .filter(|f| f.flags.to_native() & filter_flags::REDIRECT_BLOCKING != 0)
            .map(|f| (block_idx, f));
        self.for_each_match(&self.data.redirects, req, keys, |idx, cand| {
            let take = match best {
                None => true,
                Some((_, cur)) => {
                    cand.redirect_priority.to_native() > cur.redirect_priority.to_native()
                }
            };
            if take {
                best = Some((idx, cand));
            }
        });
        let Some((chosen_idx, chosen)) = best else {
            return MatchOutcome {
                decision: Decision::Block,
                filter_index: block_idx,
                redirect_id: redirect_resources::NO_REDIRECT_ID,
                pure_host,
                page_allowlisted: false,
            };
        };
        let rid = chosen.redirect_id.to_native();
        if rid == redirect_resources::NO_REDIRECT_ID || rid == redirect_resources::NONE_REDIRECT_ID {
            return MatchOutcome {
                decision: Decision::Block,
                filter_index: block_idx,
                redirect_id: redirect_resources::NO_REDIRECT_ID,
                pure_host,
                page_allowlisted: false,
            };
        }
        let cancelled = self
            .find_first(&self.data.redirect_exceptions, req, keys, |f| {
                let r = f.redirect_id.to_native();
                r == redirect_resources::ANY_REDIRECT_ID || r == rid
            })
            .is_some();
        if cancelled {
            MatchOutcome {
                decision: Decision::Block,
                filter_index: block_idx,
                redirect_id: redirect_resources::NO_REDIRECT_ID,
                pure_host,
                page_allowlisted: false,
            }
        } else {
            MatchOutcome {
                decision: Decision::Redirect,
                filter_index: chosen_idx,
                redirect_id: rid,
                pure_host: None,
                page_allowlisted: false,
            }
        }
    }

    fn pure_hostname_match<'b>(&self, host: &'b str) -> Option<&'b str> {
        if self.data.pure_hostnames.is_empty() || host.is_empty() {
            return None;
        }
        let bytes = host.as_bytes();
        let mut start = 0usize;
        loop {
            let h = fnv_hash_bytes(&bytes[start..]);
            if self
                .data
                .pure_hostnames
                .binary_search_by_key(&h, |v| v.to_native())
                .is_ok()
            {
                return Some(&host[start..]);
            }
            let rel = bytes[start..].iter().position(|&b| b == b'.')?;
            start += rel + 1;
        }
    }

    fn build_request<'b>(
        &self,
        url: &'b str,
        rtype: u32,
        alt_types: u32,
        page_host: Option<&'b str>,
        http_method: &str,
        lower_buf: &'b mut String,
    ) -> Option<(EvalRequest<'b>, EvalKeys)> {
        let m = match method::from_name(http_method) {
            0 => method::GET,
            v => v,
        };
        self.build_request_with_method(url, rtype, alt_types, page_host, m, lower_buf)
    }

    fn build_request_with_method<'b>(
        &self,
        url: &'b str,
        rtype: u32,
        alt_types: u32,
        page_host: Option<&'b str>,
        m: u32,
        lower_buf: &'b mut String,
    ) -> Option<(EvalRequest<'b>, EvalKeys)> {
        let bounded = if url.len() > MAX_URL_LENGTH {
            // Cut safely on a UTF-8 char boundary.
            let mut end = MAX_URL_LENGTH;
            while end > 0 && !url.is_char_boundary(end) {
                end -= 1;
            }
            &url[..end]
        } else {
            url
        };
        let lower: &'b str = if bounded
            .bytes()
            .all(|b| b.is_ascii() && !b.is_ascii_uppercase())
        {
            bounded
        } else {
            lower_buf.clear();
            if bounded.is_ascii() {
                lower_buf.reserve(bounded.len());
                for b in bounded.bytes() {
                    lower_buf.push(b.to_ascii_lowercase() as char);
                }
            } else {
                lower_buf.push_str(&bounded.to_lowercase());
            }
            lower_buf.as_str()
        };
        let raw_url = if lower.len() == bounded.len() {
            bounded
        } else {
            lower
        };

        let scheme_end = lower.find("://")?;
        if !matches!(
            &lower[..scheme_end],
            "http" | "https" | "ws" | "wss"
        ) {
            return None;
        }
        let (host_start, host_end) = host_range_of(lower)?;
        let host = &lower[host_start..host_end];
        let host_ctx = HostContext::of(host);
        let page_ctx = match page_host {
            Some(ph) if !ph.is_empty() => HostContext::of(ph),
            _ => host_ctx,
        };
        let is_third_party = if page_ctx.host.is_empty() || host_ctx.host == page_ctx.host {
            false
        } else {
            host_ctx.registrable.unwrap_or(host_ctx.host)
                != page_ctx.registrable.unwrap_or(page_ctx.host)
        };

        let req = EvalRequest {
            raw_url,
            url: lower,
            host,
            host_start,
            host_end,
            rtype,
            exception_types: rtype | alt_types,
            method: m,
            host_ctx,
            page_ctx,
            is_third_party,
        };
        let keys = EvalKeys {
            host_suffixes: suffix_hashes(host, None),
            page_suffixes: suffix_hashes(page_ctx.host, Some(page_ctx)),
            tokens: tokenize_url(lower),
        };
        Some((req, keys))
    }

    fn find_first<P>(
        &self,
        index: &'a ArchivedCsrNetworkIndex,
        req: &EvalRequest<'_>,
        keys: &EvalKeys,
        mut predicate: P,
    ) -> Option<(u32, &'a ArchivedNetworkFilterRec)>
    where
        P: FnMut(&'a ArchivedNetworkFilterRec) -> bool,
    {
        if index.size.to_native() == 0 {
            return None;
        }
        for &h in &keys.host_suffixes {
            if let Some(bucket) = csr_get(&index.by_host, h) {
                for id in bucket {
                    let idx = id.to_native();
                    let f = &self.data.network_table[idx as usize];
                    if predicate(f) && self.matches_network_filter(idx, f, req) {
                        return Some((idx, f));
                    }
                }
            }
        }
        for &t in &keys.tokens {
            if let Some(bucket) = csr_get(&index.by_token, t) {
                for id in bucket {
                    let idx = id.to_native();
                    let f = &self.data.network_table[idx as usize];
                    if predicate(f) && self.matches_network_filter(idx, f, req) {
                        return Some((idx, f));
                    }
                }
            }
        }
        for &h in &keys.page_suffixes {
            if let Some(bucket) = csr_get(&index.by_page, h) {
                for id in bucket {
                    let idx = id.to_native();
                    let f = &self.data.network_table[idx as usize];
                    if predicate(f) && self.matches_network_filter(idx, f, req) {
                        return Some((idx, f));
                    }
                }
            }
        }
        for id in index.unindexed.iter() {
            let idx = id.to_native();
            let f = &self.data.network_table[idx as usize];
            if predicate(f) && self.matches_network_filter(idx, f, req) {
                return Some((idx, f));
            }
        }
        None
    }

    fn for_each_match<F>(
        &self,
        index: &'a ArchivedCsrNetworkIndex,
        req: &EvalRequest<'_>,
        keys: &EvalKeys,
        mut action: F,
    ) where
        F: FnMut(u32, &'a ArchivedNetworkFilterRec),
    {
        if index.size.to_native() == 0 {
            return;
        }
        let mut first: Option<u32> = None;
        let mut seen: Option<HashSet<u32>> = None;
        let mut visit = |idx: u32| {
            let f = &self.data.network_table[idx as usize];
            if !self.matches_network_filter(idx, f, req) {
                return;
            }
            match first {
                None => {
                    first = Some(idx);
                    action(idx, f);
                }
                Some(f0) if f0 == idx => {}
                Some(f0) => {
                    let set = seen.get_or_insert_with(|| {
                        let mut s = HashSet::with_capacity(4);
                        s.insert(f0);
                        s
                    });
                    if set.insert(idx) {
                        action(idx, f);
                    }
                }
            }
        };
        for &h in &keys.host_suffixes {
            if let Some(bucket) = csr_get(&index.by_host, h) {
                for id in bucket {
                    visit(id.to_native());
                }
            }
        }
        for &t in &keys.tokens {
            if let Some(bucket) = csr_get(&index.by_token, t) {
                for id in bucket {
                    visit(id.to_native());
                }
            }
        }
        for &h in &keys.page_suffixes {
            if let Some(bucket) = csr_get(&index.by_page, h) {
                for id in bucket {
                    visit(id.to_native());
                }
            }
        }
        for id in index.unindexed.iter() {
            visit(id.to_native());
        }
    }

    fn is_generic_network(&self, f: &ArchivedNetworkFilterRec) -> bool {
        let idx = f.domains_idx.to_native();
        if idx == NO_CONSTRAINT {
            return true;
        }
        self.data.constraints[idx as usize].inc_len.to_native() == 0
    }

    fn matches_constraint(&self, idx: u32, ctx: HostContext<'_>) -> bool {
        if idx == NO_CONSTRAINT {
            return true;
        }
        let c = &self.data.constraints[idx as usize];
        let inc = self.constraint_slice(c.inc_offset.to_native(), c.inc_len.to_native());
        let exc = self.constraint_slice(c.exc_offset.to_native(), c.exc_len.to_native());
        matches_slices(&inc, &exc, c.has_entities, ctx)
    }

    fn is_constraint_excluded(&self, idx: u32, ctx: HostContext<'_>) -> bool {
        if idx == NO_CONSTRAINT {
            return false;
        }
        let c = &self.data.constraints[idx as usize];
        let inc = self.constraint_slice(c.inc_offset.to_native(), c.inc_len.to_native());
        let exc = self.constraint_slice(c.exc_offset.to_native(), c.exc_len.to_native());
        is_excluded_slices(&inc, &exc, c.has_entities, ctx)
    }

    #[inline]
    fn constraint_slice(&self, offset: u32, len: u32) -> SmallVec<[u64; 8]> {
        let off = offset as usize;
        let end = off + len as usize;
        self.data.constraint_hashes[off..end]
            .iter()
            .map(|v| v.to_native())
            .collect()
    }

    fn matches_network_filter(
        &self,
        filter_id: u32,
        f: &ArchivedNetworkFilterRec,
        req: &EvalRequest<'_>,
    ) -> bool {
        let flags = f.flags.to_native();
        let types = if flags & filter_flags::EXCEPTION != 0 {
            req.exception_types
        } else {
            req.rtype
        };
        if f.type_mask.to_native() & types == 0 {
            return false;
        }
        let mm = f.method_mask.to_native();
        if mm != 0 && (mm & req.method == 0) {
            return false;
        }
        if flags & filter_flags::PARTY_MASK != 0 {
            if (flags & filter_flags::THIRD_PARTY != 0) && !req.is_third_party {
                return false;
            }
            if (flags & filter_flags::FIRST_PARTY != 0) && req.is_third_party {
                return false;
            }
            if (flags & filter_flags::STRICT_THIRD_PARTY != 0) && req.host == req.page_ctx.host {
                return false;
            }
            if (flags & filter_flags::STRICT_FIRST_PARTY != 0) && req.host != req.page_ctx.host {
                return false;
            }
        }
        let dom = f.domains_idx.to_native();
        if dom != NO_CONSTRAINT && !self.matches_constraint(dom, req.page_ctx) {
            return false;
        }
        let to_dom = f.to_domains_idx.to_native();
        if to_dom != NO_CONSTRAINT && !self.matches_constraint(to_dom, req.host_ctx) {
            return false;
        }
        let deny = f.deny_allow_idx.to_native();
        if deny != NO_CONSTRAINT && self.matches_constraint(deny, req.host_ctx) {
            return false;
        }

        // Pattern matching.
        let pat = self.span_str(&f.pattern);
        if flags & filter_flags::REGEX != 0 {
            return self.regexes.matches_network(
                filter_id,
                pat,
                flags & filter_flags::MATCH_CASE != 0,
                req.raw_url,
            );
        }
        if pat.is_empty() {
            return true;
        }
        let url_bytes = if flags & filter_flags::MATCH_CASE != 0 {
            req.raw_url.as_bytes()
        } else {
            req.url.as_bytes()
        };
        let pat_bytes = pat.as_bytes();
        let anchored_end = flags & filter_flags::RIGHT_ANCHOR != 0;

        if flags & filter_flags::HOST_ANCHOR != 0 {
            let mut start = req.host_start;
            let end = req.host_end;
            while start < end {
                if glob::match_at(url_bytes, start, pat_bytes, anchored_end) {
                    return true;
                }
                match url_bytes[start..end].iter().position(|&b| b == b'.') {
                    Some(rel) => start += rel + 1,
                    None => break,
                }
            }
            false
        } else if flags & filter_flags::LEFT_ANCHOR != 0 {
            glob::match_at(url_bytes, 0, pat_bytes, anchored_end)
        } else {
            glob::find(url_bytes, pat_bytes, anchored_end)
        }
    }

    fn has_generic_exception(&self, key: &str) -> bool {
        if self.data.generic_exception_keys.is_empty() {
            return false;
        }
        let h = fnv_hash_str(key);
        if let Some(bucket) = csr_get(&self.data.generic_exceptions_index, h) {
            for idx in bucket {
                if self.span_str(&self.data.generic_exception_keys[idx.to_native() as usize]) == key
                {
                    return true;
                }
            }
        }
        false
    }

    fn cosmetic_applies_to(
        &self,
        f: &ArchivedCosmeticFilterRec,
        frame: HostContext<'_>,
        top: Option<HostContext<'_>>,
    ) -> bool {
        let dom = f.domains_idx.to_native();
        if dom != NO_CONSTRAINT && self.is_constraint_excluded(dom, frame) {
            return false;
        }
        let anc = f.ancestors_idx.to_native();
        let rx_len = f.host_regex_len.to_native();
        let positive = anc != NO_CONSTRAINT || rx_len > 0;
        if dom != NO_CONSTRAINT {
            let has_inc = self.data.constraints[dom as usize].inc_len.to_native() > 0;
            if (has_inc || !positive) && self.matches_constraint(dom, frame) {
                return true;
            }
        }
        if rx_len > 0 {
            let rx_off = f.host_regex_offset.to_native();
            for i in 0..rx_len {
                let rx_idx = rx_off + i;
                let pat = self.span_str(&self.data.cosmetic_host_regexes[rx_idx as usize]);
                if self.regexes.matches_cosmetic_host(rx_idx, pat, frame.host) {
                    return true;
                }
            }
        }
        if anc == NO_CONSTRAINT {
            return false;
        }
        self.matches_constraint(anc, frame)
            || top.is_some_and(|t| self.matches_constraint(anc, t))
    }

    fn resolve_cosmetics(
        &self,
        frame: HostContext<'_>,
        top: Option<HostContext<'_>>,
    ) -> ResolvedHostCosmetics<'a> {
        let frame_top = top.filter(|t| t.host != frame.host);
        let mut candidate_ids: Vec<u32> = Vec::new();
        let mut seen_cand: HashSet<u32> = HashSet::new();

        for h in suffix_hashes(frame.host, Some(frame)) {
            if let Some(bucket) = csr_get(&self.data.cosmetic_specific, h) {
                for id in bucket {
                    let v = id.to_native();
                    if seen_cand.insert(v) {
                        candidate_ids.push(v);
                    }
                }
            }
        }
        if let Some(ft) = frame_top {
            if !self.data.cosmetic_ancestor_specific.keys.is_empty() {
                for h in suffix_hashes(ft.host, Some(ft)) {
                    if let Some(bucket) = csr_get(&self.data.cosmetic_ancestor_specific, h) {
                        for id in bucket {
                            let v = id.to_native();
                            if seen_cand.insert(v) {
                                candidate_ids.push(v);
                            }
                        }
                    }
                }
            }
        }
        for id in self.data.cosmetic_regex_specific.iter() {
            let v = id.to_native();
            if seen_cand.insert(v) {
                candidate_ids.push(v);
            }
        }

        let mut exception_keys: HashSet<&'a str> = HashSet::new();
        let mut all_scriptlets_disabled = self.has_generic_exception(ALL_SCRIPTLETS_KEY);
        let mut applicable: Vec<u32> = Vec::with_capacity(candidate_ids.len());

        for id in candidate_ids {
            let f = &self.data.cosmetic_table[id as usize];
            if !self.cosmetic_applies_to(f, frame, frame_top) {
                continue;
            }
            if f.exception {
                let k = self.span_str(&f.key);
                if f.kind == CosmeticKind::Scriptlet as u8 && k == ALL_SCRIPTLETS_KEY {
                    all_scriptlets_disabled = true;
                }
                exception_keys.insert(k);
            } else {
                applicable.push(id);
            }
        }

        let mut specific_css: Vec<String> = Vec::new();
        let mut seen_css: HashSet<u64> = HashSet::new();
        let mut procedural: Vec<String> = Vec::new();
        let mut seen_proc: HashSet<&'a str> = HashSet::new();
        let mut scriptlets: Vec<(String, Vec<String>)> = Vec::new();
        let mut seen_scriptlets: HashSet<&'a str> = HashSet::new();

        for id in applicable {
            let f = &self.data.cosmetic_table[id as usize];
            let key = self.span_str(&f.key);
            if exception_keys.contains(key) || self.has_generic_exception(key) {
                continue;
            }
            match f.kind {
                k if k == CosmeticKind::Hide as u8 => {
                    let css = hide_rule(self.span_str(&f.selector));
                    if seen_css.insert(fnv_hash_str(&css)) {
                        specific_css.push(css);
                    }
                }
                k if k == CosmeticKind::Style as u8 => {
                    if f.has_style_css {
                        let css_str = self.span_str(&f.style_css);
                        if seen_css.insert(fnv_hash_str(css_str)) {
                            specific_css.push(css_str.to_owned());
                        }
                    }
                }
                k if k == CosmeticKind::Procedural as u8 => {
                    let sel = self.span_str(&f.selector);
                    if seen_proc.insert(sel) {
                        procedural.push(sel.to_owned());
                    }
                }
                k if k == CosmeticKind::Scriptlet as u8
                    && !all_scriptlets_disabled
                    && f.has_scriptlet
                    && seen_scriptlets.insert(key) =>
                {
                    scriptlets.push(self.extract_scriptlet(f));
                }
                _ => {}
            }
        }

        if !all_scriptlets_disabled {
            for id in self.data.cosmetic_generic_scriptlets.iter() {
                let f = &self.data.cosmetic_table[id.to_native() as usize];
                let key = self.span_str(&f.key);
                let dom = f.domains_idx.to_native();
                if exception_keys.contains(key)
                    || (dom != NO_CONSTRAINT && !self.matches_constraint(dom, frame))
                    || !seen_scriptlets.insert(key)
                {
                    continue;
                }
                if f.has_scriptlet {
                    scriptlets.push(self.extract_scriptlet(f));
                }
            }
        }

        let mut negated_generic_css = Vec::new();
        for id in self.data.cosmetic_negated_generic.iter() {
            let f = &self.data.cosmetic_table[id.to_native() as usize];
            let key = self.span_str(&f.key);
            let dom = f.domains_idx.to_native();
            if exception_keys.contains(key)
                || (dom != NO_CONSTRAINT && !self.matches_constraint(dom, frame))
            {
                continue;
            }
            if f.kind == CosmeticKind::Hide as u8 {
                negated_generic_css.push(hide_rule(self.span_str(&f.selector)));
            } else if f.kind == CosmeticKind::Style as u8 && f.has_style_css {
                negated_generic_css.push(self.span_str(&f.style_css).to_owned());
            }
        }

        ResolvedHostCosmetics {
            specific_css,
            procedural,
            negated_generic_css,
            exception_keys,
            scriptlets,
        }
    }

    fn extract_scriptlet(&self, f: &ArchivedCosmeticFilterRec) -> (String, Vec<String>) {
        let name = self.span_str(&f.scriptlet_name).to_owned();
        let off = f.scriptlet_args_offset.to_native() as usize;
        let len = f.scriptlet_args_len.to_native() as usize;
        let args = self.data.cosmetic_scriptlet_args[off..off + len]
            .iter()
            .map(|sp| self.span_str(sp).to_owned())
            .collect();
        (name, args)
    }
}

struct ResolvedHostCosmetics<'a> {
    specific_css: Vec<String>,
    procedural: Vec<String>,
    negated_generic_css: Vec<String>,
    exception_keys: HashSet<&'a str>,
    scriptlets: Vec<(String, Vec<String>)>,
}

fn append_csp_field(policies: &[&str], out: &mut String) {
    out.push_str(",\"csp\":[");
    for (i, p) in policies.iter().enumerate() {
        if i > 0 {
            out.push(',');
        }
        out.push('"');
        append_json_escaped_inner(p, out);
        out.push('"');
    }
    out.push(']');
}

#[inline]
fn csr_get(csr: &ArchivedCsrIndex, key: u64) -> Option<&[rkyv::rend::u32_le]> {
    let idx = csr
        .keys
        .binary_search_by_key(&key, |k| k.to_native())
        .ok()?;
    let start = csr.offsets[idx].to_native() as usize;
    let end = csr.offsets[idx + 1].to_native() as usize;
    Some(&csr.values[start..end])
}
