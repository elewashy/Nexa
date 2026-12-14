//! Zero-copy `rkyv` archived AdBlock engine representation, streaming compiler, and `NXRS` snapshot codec.

use crate::cosmetic_parser::{
    hide_rule, leading_low_generic_token, parse_cosmetic, CosmeticKind, CosmeticParseResult,
    ParsedCosmeticFilter,
};
use crate::domain_constraint::DomainConstraint;
use crate::hash::{fnv_hash_str, is_valid_hostname};
use crate::list_parser::{
    hosts_file_hosts, is_cosmetic_start, is_plain_hostname, Preprocessor,
};
use crate::network_parser::{
    candidate_tokens, parse_network, NetworkParseResult, ParsedNetworkFilter,
};
use crate::types::filter_flags;
use rkyv::{Archive, Deserialize, Serialize};
use std::collections::{HashMap, HashSet};
use std::io::{self, BufRead, Read, Write};
use std::sync::atomic::{AtomicBool, Ordering};

pub const SNAPSHOT_MAGIC: &[u8; 4] = b"NXRS";
pub const SNAPSHOT_VERSION: u32 = 1;
const SNAPSHOT_ALIGN: usize = 16;

/// Byte range `(offset, len)` into `CompiledEngineData::arena`.
#[derive(Archive, Serialize, Deserialize, Clone, Copy, Debug, Default, PartialEq, Eq)]
pub struct Span {
    pub offset: u32,
    pub len: u32,
}

impl Span {
    pub const EMPTY: Span = Span { offset: 0, len: 0 };

    #[inline]
    pub fn is_empty(&self) -> bool {
        self.len == 0
    }
}

/// Compressed Sparse Row (CSR) hash index: sorted `keys`, parallel `offsets` (len = keys + 1), flat `values`.
#[derive(Archive, Serialize, Deserialize, Clone, Debug, Default)]
pub struct CsrIndex {
    pub keys: Vec<u64>,
    pub offsets: Vec<u32>,
    pub values: Vec<u32>,
}

/// Interned `DomainConstraint` referencing slices inside `CompiledEngineData::constraint_hashes`.
#[derive(Archive, Serialize, Deserialize, Clone, Copy, Debug)]
pub struct ConstraintRec {
    pub inc_offset: u32,
    pub inc_len: u32,
    pub exc_offset: u32,
    pub exc_len: u32,
    pub has_entities: bool,
}

pub const NO_CONSTRAINT: u32 = u32::MAX;

/// Compact compiled network filter record (~56 bytes flat, zero heap pointers).
#[derive(Archive, Serialize, Deserialize, Clone, Copy, Debug)]
pub struct NetworkFilterRec {
    pub flags: u32,
    pub type_mask: u32,
    pub page_options: u32,
    pub method_mask: u32,
    pub pattern: Span,
    pub hostname_length: i32,
    pub domains_idx: u32,
    pub to_domains_idx: u32,
    pub deny_allow_idx: u32,
    pub redirect_id: u16,
    pub redirect_priority: i32,
    pub modifier: Span,
    pub has_modifier: bool,
    pub text: Span,
}

#[derive(Archive, Serialize, Deserialize, Clone, Debug, Default)]
pub struct CsrNetworkIndex {
    pub by_host: CsrIndex,
    pub by_token: CsrIndex,
    pub by_page: CsrIndex,
    pub unindexed: Vec<u32>,
    pub size: u32,
}

#[derive(Archive, Serialize, Deserialize, Clone, Copy, Debug)]
pub struct CosmeticFilterRec {
    pub kind: u8,
    pub exception: bool,
    pub domains_idx: u32,
    pub ancestors_idx: u32,
    pub host_regex_offset: u32,
    pub host_regex_len: u32,
    pub key: Span,
    pub selector: Span,
    pub style_css: Span,
    pub has_style_css: bool,
    pub scriptlet_name: Span,
    pub scriptlet_args_offset: u32,
    pub scriptlet_args_len: u32,
    pub has_scriptlet: bool,
}

#[derive(Archive, Serialize, Deserialize, Clone, Copy, Debug)]
pub struct LowGenericEntry {
    pub token: Span,
    pub selector: Span,
}

#[derive(Archive, Serialize, Deserialize, Clone, Copy, Debug)]
pub struct SourceCountEntry {
    pub source: Span,
    pub count: u32,
}

/// Complete compiled AdBlock engine stored in a single `rkyv` zero-copy buffer.
#[derive(Archive, Serialize, Deserialize, Clone, Debug, Default)]
pub struct CompiledEngineData {
    /// Single contiguous UTF-8 string arena for all patterns, selectors, CSS, and args.
    pub arena: Vec<u8>,
    /// Flat array of all sorted FNV-1a hashes used by interned `DomainConstraint`s.
    pub constraint_hashes: Vec<u64>,
    pub constraints: Vec<ConstraintRec>,

    pub network_filters_count: u32,
    pub cosmetic_filters_count: u32,
    pub scriptlet_filters_count: u32,

    /// Sorted FNV-1a hashes of pure `||host^` filters.
    pub pure_hostnames: Vec<u64>,

    pub network_table: Vec<NetworkFilterRec>,
    pub important_blocks: CsrNetworkIndex,
    pub blocks: CsrNetworkIndex,
    pub exceptions: CsrNetworkIndex,
    pub redirects: CsrNetworkIndex,
    pub redirect_exceptions: CsrNetworkIndex,
    pub page_exceptions: CsrNetworkIndex,
    pub remove_param_filters: CsrNetworkIndex,
    pub remove_param_exceptions: CsrNetworkIndex,
    pub csp_filters: CsrNetworkIndex,
    pub csp_exceptions: CsrNetworkIndex,

    pub cosmetic_table: Vec<CosmeticFilterRec>,
    pub cosmetic_host_regexes: Vec<Span>,
    pub cosmetic_scriptlet_args: Vec<Span>,
    pub cosmetic_specific: CsrIndex,
    pub cosmetic_ancestor_specific: CsrIndex,
    pub cosmetic_regex_specific: Vec<u32>,
    pub cosmetic_negated_generic: Vec<u32>,
    pub cosmetic_generic_scriptlets: Vec<u32>,
    /// Generic cosmetic exception keys indexed by FNV hash -> span index in `generic_exception_keys`.
    pub generic_exception_keys: Vec<Span>,
    pub generic_exceptions_index: CsrIndex,
    /// Low-generic `.class`/`#id` filters indexed by FNV hash -> index in `low_generic_entries`.
    pub low_generic_entries: Vec<LowGenericEntry>,
    pub low_generic_index: CsrIndex,
    pub high_generic_selectors: Vec<Span>,
    pub high_generic_css_escaped: Span,

    pub source_counts: Vec<SourceCountEntry>,
}

/// Statistics returned from adding one filter list.
#[derive(Clone, Copy, Debug, Default, PartialEq, Eq)]
pub struct FilterListStats {
    pub network_filters: u32,
    pub cosmetic_filters: u32,
    pub scriptlet_filters: u32,
    pub unsupported: u32,
}

impl FilterListStats {
    pub fn total(&self) -> u32 {
        self.network_filters + self.cosmetic_filters + self.scriptlet_filters
    }
}

#[derive(Debug)]
pub enum CompileError {
    Cancelled,
    Io(io::Error),
    Serialize(String),
}

impl From<io::Error> for CompileError {
    fn from(e: io::Error) -> Self {
        Self::Io(e)
    }
}

/// Streaming compiler producing a compact `CompiledEngineData` with cooperative cancellation.
pub struct EngineBuilder {
    seen: HashSet<String>,
    bad_filters: HashSet<String>,
    pure_hostnames: Vec<(String, u64)>,
    network_filters: Vec<ParsedNetworkFilter>,
    cosmetic_filters: Vec<ParsedCosmeticFilter>,
    source_order: Vec<String>,
    source_counts: HashMap<String, u32>,
}

impl Default for EngineBuilder {
    fn default() -> Self {
        Self::new()
    }
}

impl EngineBuilder {
    pub fn new() -> Self {
        Self {
            seen: HashSet::new(),
            bad_filters: HashSet::new(),
            pure_hostnames: Vec::new(),
            network_filters: Vec::new(),
            cosmetic_filters: Vec::new(),
            source_order: Vec::new(),
            source_counts: HashMap::new(),
        }
    }

    pub fn add_reader<R: BufRead>(
        &mut self,
        mut reader: R,
        trusted: bool,
        source_key: Option<&str>,
        cancel: Option<&AtomicBool>,
    ) -> Result<FilterListStats, CompileError> {
        let mut stats = FilterListStats::default();
        let mut pre = Preprocessor::new();
        let mut line = String::new();
        let mut line_no = 0u32;

        loop {
            if line_no & 0x3ff == 0 {
                if let Some(flag) = cancel {
                    if flag.load(Ordering::Relaxed) {
                        return Err(CompileError::Cancelled);
                    }
                }
            }
            line.clear();
            let n = reader.read_line(&mut line)?;
            if n == 0 {
                break;
            }
            line_no = line_no.wrapping_add(1);
            self.parse_line(&line, trusted, &mut pre, &mut stats);
        }

        if let Some(key) = source_key {
            self.record_source_count(key, stats.total());
        }
        Ok(stats)
    }

    pub fn add_rules<'a, I: IntoIterator<Item = &'a str>>(
        &mut self,
        rules: I,
        trusted: bool,
        source_key: Option<&str>,
        cancel: Option<&AtomicBool>,
    ) -> Result<FilterListStats, CompileError> {
        let mut stats = FilterListStats::default();
        let mut pre = Preprocessor::new();
        for (idx, line) in rules.into_iter().enumerate() {
            if idx & 0x3ff == 0 {
                if let Some(flag) = cancel {
                    if flag.load(Ordering::Relaxed) {
                        return Err(CompileError::Cancelled);
                    }
                }
            }
            self.parse_line(line, trusted, &mut pre, &mut stats);
        }
        if let Some(key) = source_key {
            self.record_source_count(key, stats.total());
        }
        Ok(stats)
    }

    fn record_source_count(&mut self, key: &str, added: u32) {
        if let Some(existing) = self.source_counts.get_mut(key) {
            *existing += added;
        } else {
            self.source_order.push(key.to_owned());
            self.source_counts.insert(key.to_owned(), added);
        }
    }

    fn parse_line(
        &mut self,
        raw_line: &str,
        trusted: bool,
        pre: &mut Preprocessor,
        stats: &mut FilterListStats,
    ) {
        let line = raw_line.trim();
        if line.is_empty() {
            return;
        }
        let first = line.as_bytes()[0];
        if first == b'!' {
            if line.starts_with("!#") {
                pre.handle_directive(line);
            }
            return;
        }
        if !pre.active {
            return;
        }
        if first == b'[' && line.ends_with(']') {
            return;
        }
        if first == b'#' && !is_cosmetic_start(line) {
            return;
        }

        if line.contains('#') {
            match parse_cosmetic(line, trusted) {
                CosmeticParseResult::Filter(f) => {
                    if self.seen.insert(line.to_owned()) {
                        if f.kind == CosmeticKind::Scriptlet {
                            stats.scriptlet_filters += 1;
                        } else {
                            stats.cosmetic_filters += 1;
                        }
                        self.cosmetic_filters.push(f);
                    }
                    return;
                }
                CosmeticParseResult::Unsupported => {
                    stats.unsupported += 1;
                    return;
                }
                CosmeticParseResult::NotCosmetic => {}
            }
        }

        if let Some(hosts) = hosts_file_hosts(line) {
            for host in hosts {
                if self.add_hostname(&host) {
                    stats.network_filters += 1;
                }
            }
            return;
        }
        if is_plain_hostname(line) {
            let lower = line.to_ascii_lowercase();
            if self.add_hostname(&lower) {
                stats.network_filters += 1;
            }
            return;
        }

        match parse_network(line) {
            NetworkParseResult::Filter(f) => {
                if self.add_network(f) {
                    stats.network_filters += 1;
                }
            }
            NetworkParseResult::BadFilter(target) => {
                self.bad_filters.insert(target);
            }
            NetworkParseResult::Unsupported => {
                stats.unsupported += 1;
            }
        }
    }

    fn add_hostname(&mut self, host: &str) -> bool {
        let text = format!("||{host}^");
        if !self.seen.insert(text.clone()) {
            return false;
        }
        self.pure_hostnames.push((text, fnv_hash_str(host)));
        true
    }

    fn add_network(&mut self, filter: ParsedNetworkFilter) -> bool {
        if !self.seen.insert(filter.text.clone()) {
            return false;
        }
        if (filter.flags & filter_flags::PURE_HOSTNAME != 0) && !filter.is_exception() {
            let host_slice = &filter.pattern[..filter.hostname_length as usize];
            let hash = fnv_hash_str(host_slice);
            self.pure_hostnames.push((filter.text, hash));
            return true;
        }
        self.network_filters.push(filter);
        true
    }

    pub fn build(mut self, cancel: Option<&AtomicBool>) -> Result<CompiledEngineData, CompileError> {
        if let Some(flag) = cancel {
            if flag.load(Ordering::Relaxed) {
                return Err(CompileError::Cancelled);
            }
        }
        // Release dedup set before index assembly to lower peak RSS.
        self.seen.clear();
        self.seen.shrink_to_fit();

        let mut arena = ArenaBuilder::new();
        let mut constraints = ConstraintPoolBuilder::new();

        // Filter out badfilters and partition into the 10 network indexes.
        let mut active_filters: Vec<ParsedNetworkFilter> = Vec::with_capacity(self.network_filters.len());
        let mut index_lists: [Vec<u32>; 10] = Default::default();
        let mut network_count = 0u32;

        for f in self.network_filters {
            if self.bad_filters.contains(&f.text) {
                continue;
            }
            network_count += 1;
            let id = active_filters.len() as u32;
            let flags = f.flags;
            let is_exc = f.is_exception();
            let is_imp = f.is_important();
            let page_opts = f.page_options;

            if flags & filter_flags::REMOVEPARAM != 0 {
                index_lists[if is_exc { 7 } else { 6 }].push(id);
            } else if flags & filter_flags::CSP != 0 {
                index_lists[if is_exc { 9 } else { 8 }].push(id);
            } else if is_exc && page_opts != 0 {
                index_lists[5].push(id);
            } else if is_exc && (flags & filter_flags::REDIRECT_RULE != 0) {
                index_lists[4].push(id);
            } else if is_exc {
                index_lists[2].push(id);
            } else if flags & filter_flags::REDIRECT_RULE != 0 {
                index_lists[3].push(id);
            } else {
                index_lists[if is_imp { 0 } else { 1 }].push(id);
                if flags & filter_flags::REDIRECT_BLOCKING != 0 {
                    index_lists[3].push(id);
                }
            }
            active_filters.push(f);
        }

        let mut pure_hostnames = Vec::with_capacity(self.pure_hostnames.len());
        for (text, hash) in self.pure_hostnames {
            if !self.bad_filters.contains(&text) {
                pure_hostnames.push(hash);
            }
        }
        network_count += pure_hostnames.len() as u32;
        pure_hostnames.sort_unstable();
        pure_hostnames.dedup();

        // Compute candidate tokens and global token frequencies across all indexed filters.
        let mut frequency: HashMap<u64, u32> = HashMap::new();
        let mut filter_tokens: Vec<Vec<u64>> = Vec::with_capacity(active_filters.len());
        for f in &active_filters {
            let toks = if f.hostname_length > 0 {
                Vec::new()
            } else {
                candidate_tokens(f)
            };
            for &t in &toks {
                *frequency.entry(t).or_insert(0) += 1;
            }
            filter_tokens.push(toks);
        }

        let bad_tokens = bad_token_hashes();
        let build_net_index = |ids: &[u32]| -> CsrNetworkIndex {
            let mut by_host = CsrBuilder::new();
            let mut by_token = CsrBuilder::new();
            let mut by_page = CsrBuilder::new();
            let mut unindexed = Vec::new();
            for &id in ids {
                let f = &active_filters[id as usize];
                if f.hostname_length > 0 {
                    let host = f.pattern[..f.hostname_length as usize].to_ascii_lowercase();
                    by_host.add(fnv_hash_str(&host), id);
                    continue;
                }
                let candidates = &filter_tokens[id as usize];
                if !candidates.is_empty() {
                    let mut best = candidates[0];
                    let mut best_score = u32::MAX;
                    for &t in candidates {
                        let base = frequency.get(&t).copied().unwrap_or(0);
                        let score = base.saturating_add(if bad_tokens.contains(&t) {
                            1_000_000
                        } else {
                            0
                        });
                        if score < best_score {
                            best_score = score;
                            best = t;
                        }
                    }
                    by_token.add(best, id);
                    continue;
                }
                if let Some(ref d) = f.domains {
                    if d.has_includes() {
                        for &h in &d.includes {
                            by_page.add(h, id);
                        }
                        continue;
                    }
                }
                unindexed.push(id);
            }
            CsrNetworkIndex {
                by_host: by_host.build(),
                by_token: by_token.build(),
                by_page: by_page.build(),
                unindexed,
                size: ids.len() as u32,
            }
        };

        let important_blocks = build_net_index(&index_lists[0]);
        let blocks = build_net_index(&index_lists[1]);
        let exceptions = build_net_index(&index_lists[2]);
        let redirects = build_net_index(&index_lists[3]);
        let redirect_exceptions = build_net_index(&index_lists[4]);
        let page_exceptions = build_net_index(&index_lists[5]);
        let remove_param_filters = build_net_index(&index_lists[6]);
        let remove_param_exceptions = build_net_index(&index_lists[7]);
        let csp_filters = build_net_index(&index_lists[8]);
        let csp_exceptions = build_net_index(&index_lists[9]);

        let mut network_table = Vec::with_capacity(active_filters.len());
        for f in active_filters {
            let pattern = arena.intern(&f.pattern);
            let (modifier, has_modifier) = match f.modifier {
                Some(ref m) => (arena.intern(m), true),
                None => (Span::EMPTY, false),
            };
            let text = arena.intern(&f.text);
            let domains_idx = constraints.intern_opt(f.domains);
            let to_domains_idx = constraints.intern_opt(f.to_domains);
            let deny_allow_idx = constraints.intern_opt(f.deny_allow);
            network_table.push(NetworkFilterRec {
                flags: f.flags,
                type_mask: f.type_mask,
                page_options: f.page_options,
                method_mask: f.method_mask,
                pattern,
                hostname_length: f.hostname_length,
                domains_idx,
                to_domains_idx,
                deny_allow_idx,
                redirect_id: f.redirect_id,
                redirect_priority: f.redirect_priority,
                modifier,
                has_modifier,
                text,
            });
        }

        // Build cosmetic index.
        let mut cosmetic_count = 0u32;
        let mut scriptlet_count = 0u32;
        let mut generic_hide = Vec::new();
        let mut generic_exceptions_set: HashSet<String> = HashSet::new();
        let mut specific_filters: Vec<ParsedCosmeticFilter> = Vec::new();
        let mut negated_generic_raw: Vec<ParsedCosmeticFilter> = Vec::new();
        let mut generic_scriptlets_raw: Vec<ParsedCosmeticFilter> = Vec::new();

        for f in self.cosmetic_filters {
            let is_scriptlet = f.kind == CosmeticKind::Scriptlet;
            if is_scriptlet {
                scriptlet_count += 1;
            } else {
                cosmetic_count += 1;
            }
            if f.is_generic() && f.exception {
                generic_exceptions_set.insert(f.key);
            } else if f.is_generic() {
                if is_scriptlet {
                    generic_scriptlets_raw.push(f);
                } else {
                    generic_hide.push(f);
                }
            } else if f.is_negated_generic() {
                if !f.exception {
                    if is_scriptlet {
                        generic_scriptlets_raw.push(f);
                    } else {
                        negated_generic_raw.push(f);
                    }
                }
            } else {
                specific_filters.push(f);
            }
        }

        let mut cosmetic_table = Vec::new();
        let mut cosmetic_host_regexes = Vec::new();
        let mut cosmetic_scriptlet_args = Vec::new();
        let mut cosmetic_specific = CsrBuilder::new();
        let mut cosmetic_ancestor_specific = CsrBuilder::new();
        let mut cosmetic_regex_specific = Vec::new();
        let mut cosmetic_negated_generic = Vec::new();
        let mut cosmetic_generic_scriptlets = Vec::new();

        let mut push_cosmetic = |f: ParsedCosmeticFilter| -> u32 {
            let id = cosmetic_table.len() as u32;
            let host_regex_offset = cosmetic_host_regexes.len() as u32;
            let host_regex_len = f.host_regexes.len() as u32;
            for r in &f.host_regexes {
                cosmetic_host_regexes.push(arena.intern(r));
            }
            let (scriptlet_name, scriptlet_args_offset, scriptlet_args_len, has_scriptlet) =
                match f.scriptlet {
                    Some(ref call) => {
                        let off = cosmetic_scriptlet_args.len() as u32;
                        let len = call.args.len() as u32;
                        for a in &call.args {
                            cosmetic_scriptlet_args.push(arena.intern(a));
                        }
                        (arena.intern(&call.name), off, len, true)
                    }
                    None => (Span::EMPTY, 0, 0, false),
                };
            let key = arena.intern(&f.key);
            let selector = arena.intern(&f.selector);
            let (style_css, has_style_css) = match f.style_css {
                Some(ref s) => (arena.intern(s), true),
                None => (Span::EMPTY, false),
            };
            let domains_idx = constraints.intern_opt(f.domains);
            let ancestors_idx = constraints.intern_opt(f.ancestors);
            cosmetic_table.push(CosmeticFilterRec {
                kind: f.kind as u8,
                exception: f.exception,
                domains_idx,
                ancestors_idx,
                host_regex_offset,
                host_regex_len,
                key,
                selector,
                style_css,
                has_style_css,
                scriptlet_name,
                scriptlet_args_offset,
                scriptlet_args_len,
                has_scriptlet,
            });
            id
        };

        for f in specific_filters {
            let domain_hashes: Vec<u64> = f
                .domains
                .as_ref()
                .filter(|d| d.has_includes())
                .map(|d| d.includes.clone())
                .unwrap_or_default();
            let ancestor_hashes: Vec<u64> = f
                .ancestors
                .as_ref()
                .map(|a| a.includes.clone())
                .unwrap_or_default();
            let has_regex = !f.host_regexes.is_empty();
            let id = push_cosmetic(f);
            for h in domain_hashes {
                cosmetic_specific.add(h, id);
            }
            for h in ancestor_hashes {
                cosmetic_specific.add(h, id);
                cosmetic_ancestor_specific.add(h, id);
            }
            if has_regex {
                cosmetic_regex_specific.push(id);
            }
        }

        for f in negated_generic_raw {
            if generic_exceptions_set.contains(&f.key) {
                continue;
            }
            if f.kind != CosmeticKind::Hide && f.style_css.is_none() {
                continue;
            }
            let id = push_cosmetic(f);
            cosmetic_negated_generic.push(id);
        }

        for f in generic_scriptlets_raw {
            if generic_exceptions_set.contains(&f.key) {
                continue;
            }
            let id = push_cosmetic(f);
            cosmetic_generic_scriptlets.push(id);
        }

        let mut generic_exception_keys = Vec::with_capacity(generic_exceptions_set.len());
        let mut generic_exc_csr = CsrBuilder::new();
        for key in &generic_exceptions_set {
            let idx = generic_exception_keys.len() as u32;
            let span = arena.intern(key);
            generic_exception_keys.push(span);
            generic_exc_csr.add(fnv_hash_str(key), idx);
        }

        let mut low_generic_entries = Vec::new();
        let mut low_generic_csr = CsrBuilder::new();
        let mut high_generic_selectors = Vec::new();
        let mut high_generic_css_raw = String::new();

        for f in generic_hide {
            if generic_exceptions_set.contains(&f.key) {
                continue;
            }
            if let Some(tok) = leading_low_generic_token(&f.selector) {
                let entry_idx = low_generic_entries.len() as u32;
                let token_span = arena.intern(tok);
                let sel_span = arena.intern(&f.selector);
                low_generic_entries.push(LowGenericEntry {
                    token: token_span,
                    selector: sel_span,
                });
                low_generic_csr.add(fnv_hash_str(tok), entry_idx);
            } else {
                high_generic_selectors.push(arena.intern(&f.selector));
                high_generic_css_raw.push_str(&hide_rule(&f.selector));
                high_generic_css_raw.push('\n');
            }
        }

        // Pre-escape high-generic CSS once at compile time so payload() does a single memcpy!
        let mut high_generic_escaped = String::with_capacity(high_generic_css_raw.len() + 64);
        append_json_escaped_inner(&high_generic_css_raw, &mut high_generic_escaped);
        let high_generic_css_escaped = arena.intern(&high_generic_escaped);

        let source_counts: Vec<SourceCountEntry> = self
            .source_order
            .into_iter()
            .map(|src| {
                let count = self.source_counts.get(&src).copied().unwrap_or(0);
                SourceCountEntry {
                    source: arena.intern(&src),
                    count,
                }
            })
            .collect();

        Ok(CompiledEngineData {
            arena: arena.into_bytes(),
            constraint_hashes: constraints.hashes,
            constraints: constraints.recs,
            network_filters_count: network_count,
            cosmetic_filters_count: cosmetic_count,
            scriptlet_filters_count: scriptlet_count,
            pure_hostnames,
            network_table,
            important_blocks,
            blocks,
            exceptions,
            redirects,
            redirect_exceptions,
            page_exceptions,
            remove_param_filters,
            remove_param_exceptions,
            csp_filters,
            csp_exceptions,
            cosmetic_table,
            cosmetic_host_regexes,
            cosmetic_scriptlet_args,
            cosmetic_specific: cosmetic_specific.build(),
            cosmetic_ancestor_specific: cosmetic_ancestor_specific.build(),
            cosmetic_regex_specific,
            cosmetic_negated_generic,
            cosmetic_generic_scriptlets,
            generic_exception_keys,
            generic_exceptions_index: generic_exc_csr.build(),
            low_generic_entries,
            low_generic_index: low_generic_csr.build(),
            high_generic_selectors,
            high_generic_css_escaped,
            source_counts,
        })
    }
}

/// Serializes `data` into the `NXRS` 16-byte-aligned snapshot format with CRC32 integrity check.
pub fn write_snapshot<W: Write>(
    data: &CompiledEngineData,
    key: &str,
    mut writer: W,
) -> Result<(), CompileError> {
    let payload = rkyv::to_bytes::<rkyv::rancor::Error>(data)
        .map_err(|e| CompileError::Serialize(e.to_string()))?;
    let crc = crc32fast::hash(&payload);
    let key_bytes = key.as_bytes();
    let header_unpadded = 4 + 4 + 4 + key_bytes.len() + 4 + 4;
    let pad_len = (SNAPSHOT_ALIGN - (header_unpadded % SNAPSHOT_ALIGN)) % SNAPSHOT_ALIGN;

    writer.write_all(SNAPSHOT_MAGIC)?;
    writer.write_all(&SNAPSHOT_VERSION.to_le_bytes())?;
    writer.write_all(&(key_bytes.len() as u32).to_le_bytes())?;
    writer.write_all(key_bytes)?;
    writer.write_all(&crc.to_le_bytes())?;
    writer.write_all(&(payload.len() as u32).to_le_bytes())?;
    if pad_len > 0 {
        let zeros = [0u8; SNAPSHOT_ALIGN];
        writer.write_all(&zeros[..pad_len])?;
    }
    writer.write_all(&payload)?;
    writer.flush()?;
    Ok(())
}

/// Validates a snapshot buffer's header, key, CRC32, and `rkyv` bytecheck, returning the aligned payload slice.
pub fn validate_snapshot<'a>(
    bytes: &'a [u8],
    expected_key: &str,
) -> Result<Option<&'a ArchivedCompiledEngineData>, io::Error> {
    if bytes.len() < 20 {
        return Ok(None);
    }
    if &bytes[0..4] != SNAPSHOT_MAGIC {
        return Ok(None);
    }
    let version = u32::from_le_bytes([bytes[4], bytes[5], bytes[6], bytes[7]]);
    if version != SNAPSHOT_VERSION {
        return Ok(None);
    }
    let key_len = u32::from_le_bytes([bytes[8], bytes[9], bytes[10], bytes[11]]) as usize;
    let key_end = 12usize
        .checked_add(key_len)
        .ok_or_else(|| io::Error::new(io::ErrorKind::InvalidData, "overflow key len"))?;
    let meta_end = key_end
        .checked_add(8)
        .ok_or_else(|| io::Error::new(io::ErrorKind::InvalidData, "overflow header"))?;
    if bytes.len() < meta_end {
        return Err(io::Error::new(
            io::ErrorKind::UnexpectedEof,
            "truncated snapshot header",
        ));
    }
    if &bytes[12..key_end] != expected_key.as_bytes() {
        return Ok(None);
    }
    let expected_crc = u32::from_le_bytes([
        bytes[key_end],
        bytes[key_end + 1],
        bytes[key_end + 2],
        bytes[key_end + 3],
    ]);
    let payload_len = u32::from_le_bytes([
        bytes[key_end + 4],
        bytes[key_end + 5],
        bytes[key_end + 6],
        bytes[key_end + 7],
    ]) as usize;
    let pad_len = (SNAPSHOT_ALIGN - (meta_end % SNAPSHOT_ALIGN)) % SNAPSHOT_ALIGN;
    let payload_start = meta_end + pad_len;
    let payload_end = payload_start
        .checked_add(payload_len)
        .ok_or_else(|| io::Error::new(io::ErrorKind::InvalidData, "overflow payload"))?;
    if bytes.len() != payload_end {
        return Err(io::Error::new(
            io::ErrorKind::InvalidData,
            "snapshot payload length mismatch",
        ));
    }
    let payload = &bytes[payload_start..payload_end];
    if crc32fast::hash(payload) != expected_crc {
        return Err(io::Error::new(
            io::ErrorKind::InvalidData,
            "snapshot CRC32 mismatch",
        ));
    }
    let archived = rkyv::access::<ArchivedCompiledEngineData, rkyv::rancor::Error>(payload)
        .map_err(|e| io::Error::new(io::ErrorKind::InvalidData, e.to_string()))?;
    Ok(Some(archived))
}

/// Reads an owned snapshot into an aligned buffer (useful for non-mmap tests).
pub fn read_snapshot_aligned<R: Read>(mut reader: R) -> io::Result<rkyv::util::AlignedVec<16>> {
    let mut raw = Vec::new();
    reader.read_to_end(&mut raw)?;
    let mut aligned = rkyv::util::AlignedVec::<16>::with_capacity(raw.len());
    aligned.extend_from_slice(&raw);
    Ok(aligned)
}

/// Appends JSON-escaped contents (without enclosing quotes), matching `CosmeticIndex.kt`'s `Json.quote`.
pub fn append_json_escaped_inner(s: &str, out: &mut String) {
    for ch in s.chars() {
        match ch {
            '"' => out.push_str("\\\""),
            '\\' => out.push_str("\\\\"),
            '\n' => out.push_str("\\n"),
            '\r' => out.push_str("\\r"),
            '\t' => out.push_str("\\t"),
            '\u{2028}' => out.push_str("\\u2028"),
            '\u{2029}' => out.push_str("\\u2029"),
            c if (c as u32) < 0x20 => {
                use std::fmt::Write as _;
                let _ = write!(out, "\\u{:04x}", c as u32);
            }
            c => out.push(c),
        }
    }
}

struct ArenaBuilder {
    bytes: Vec<u8>,
}

impl ArenaBuilder {
    fn new() -> Self {
        Self {
            bytes: Vec::with_capacity(64 * 1024),
        }
    }

    fn intern(&mut self, s: &str) -> Span {
        if s.is_empty() {
            return Span::EMPTY;
        }
        let offset = self.bytes.len() as u32;
        self.bytes.extend_from_slice(s.as_bytes());
        Span {
            offset,
            len: s.len() as u32,
        }
    }

    fn into_bytes(self) -> Vec<u8> {
        self.bytes
    }
}

struct ConstraintPoolBuilder {
    hashes: Vec<u64>,
    recs: Vec<ConstraintRec>,
    dedup: HashMap<DomainConstraint, u32>,
}

impl ConstraintPoolBuilder {
    fn new() -> Self {
        Self {
            hashes: Vec::new(),
            recs: Vec::new(),
            dedup: HashMap::new(),
        }
    }

    fn intern_opt(&mut self, c: Option<DomainConstraint>) -> u32 {
        let Some(c) = c else {
            return NO_CONSTRAINT;
        };
        if let Some(&id) = self.dedup.get(&c) {
            return id;
        }
        let id = self.recs.len() as u32;
        let inc_offset = self.hashes.len() as u32;
        let inc_len = c.includes.len() as u32;
        self.hashes.extend_from_slice(&c.includes);
        let exc_offset = self.hashes.len() as u32;
        let exc_len = c.excludes.len() as u32;
        self.hashes.extend_from_slice(&c.excludes);
        self.recs.push(ConstraintRec {
            inc_offset,
            inc_len,
            exc_offset,
            exc_len,
            has_entities: c.has_entities,
        });
        self.dedup.insert(c, id);
        id
    }
}

struct CsrBuilder {
    pending: HashMap<u64, Vec<u32>>,
}

impl CsrBuilder {
    fn new() -> Self {
        Self {
            pending: HashMap::new(),
        }
    }

    fn add(&mut self, key: u64, value: u32) {
        self.pending.entry(key).or_default().push(value);
    }

    fn build(self) -> CsrIndex {
        let mut keys: Vec<u64> = self.pending.keys().copied().collect();
        keys.sort_unstable();
        let mut offsets = Vec::with_capacity(keys.len() + 1);
        let mut values = Vec::new();
        offsets.push(0);
        for &k in &keys {
            if let Some(bucket) = self.pending.get(&k) {
                values.extend_from_slice(bucket);
            }
            offsets.push(values.len() as u32);
        }
        CsrIndex {
            keys,
            offsets,
            values,
        }
    }
}

fn bad_token_hashes() -> HashSet<u64> {
    const BAD: &[&str] = &[
        "http", "https", "www", "com", "net", "org", "js", "html", "php", "css", "png", "jpg",
        "gif", "cdn", "static", "assets", "min", "v1", "id", "ref", "utm", "source", "x", "s",
        "a", "p",
    ];
    BAD.iter().map(|s| fnv_hash_str(s)).collect()
}

pub fn is_valid_pure_host(host: &str) -> bool {
    is_valid_hostname(host)
}
