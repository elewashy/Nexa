//! Domain constraints (`domain=`, `to=`, `denyallow=`, cosmetic host lists).

use crate::hash::{
    fnv_entity, fnv_hash_bytes, fnv_hash_str, is_ip_address, is_valid_hostname, normalize_host,
    HostContext,
};

#[derive(Clone, Debug, PartialEq, Eq, Hash)]
pub struct DomainConstraint {
    pub includes: Vec<u64>,
    pub excludes: Vec<u64>,
    pub has_entities: bool,
}

impl DomainConstraint {
    pub fn has_includes(&self) -> bool {
        !self.includes.is_empty()
    }

    pub fn parse(list: &str, separator: char) -> Option<Self> {
        let mut includes = Vec::new();
        let mut excludes = Vec::new();
        let mut has_entities = false;

        for raw in list.split(separator) {
            let mut token = raw.trim();
            if token.is_empty() {
                continue;
            }
            let negated = token.starts_with('~');
            if negated {
                token = &token[1..];
            }
            if token.starts_with('/') {
                return None;
            }
            let is_entity = token.ends_with(".*");
            let host_part = if is_entity {
                &token[..token.len() - 2]
            } else {
                token
            };
            let Some(host) = normalize_host(host_part) else {
                continue;
            };
            if !is_valid_hostname(&host) && !is_ip_address(&host) {
                continue;
            }
            let hash = if is_entity {
                has_entities = true;
                fnv_entity(host.as_bytes())
            } else {
                fnv_hash_str(&host)
            };
            if negated {
                excludes.push(hash);
            } else {
                includes.push(hash);
            }
        }
        if includes.is_empty() && excludes.is_empty() {
            return None;
        }
        includes.sort_unstable();
        includes.dedup();
        excludes.sort_unstable();
        excludes.dedup();
        Some(Self {
            includes,
            excludes,
            has_entities,
        })
    }
}

/// Evaluates a domain constraint directly on sorted `&[u64]` slices (zero-copy friendly).
pub fn matches_slices(
    includes: &[u64],
    excludes: &[u64],
    has_entities: bool,
    ctx: HostContext<'_>,
) -> bool {
    let bytes = ctx.host.as_bytes();
    if bytes.is_empty() {
        return includes.is_empty();
    }
    let entity_end = bytes.len().saturating_sub(ctx.public_suffix_len);
    let mut start = 0usize;
    loop {
        let host_hash = fnv_hash_bytes(&bytes[start..]);
        let entity_hash = if has_entities && ctx.public_suffix_len > 0 && start < entity_end {
            Some(fnv_entity(&bytes[start..entity_end]))
        } else {
            None
        };
        if !excludes.is_empty()
            && (excludes.binary_search(&host_hash).is_ok()
                || entity_hash.is_some_and(|eh| excludes.binary_search(&eh).is_ok()))
        {
            return false;
        }
        if !includes.is_empty()
            && (includes.binary_search(&host_hash).is_ok()
                || entity_hash.is_some_and(|eh| includes.binary_search(&eh).is_ok()))
        {
            return true;
        }
        match bytes[start..].iter().position(|&b| b == b'.') {
            Some(rel) => start += rel + 1,
            None => break,
        }
    }
    includes.is_empty()
}

/// True when `ctx` is explicitly excluded before any more-specific inclusion.
pub fn is_excluded_slices(
    includes: &[u64],
    excludes: &[u64],
    has_entities: bool,
    ctx: HostContext<'_>,
) -> bool {
    let bytes = ctx.host.as_bytes();
    if excludes.is_empty() || bytes.is_empty() {
        return false;
    }
    let entity_end = bytes.len().saturating_sub(ctx.public_suffix_len);
    let mut start = 0usize;
    loop {
        let host_hash = fnv_hash_bytes(&bytes[start..]);
        let entity_hash = if has_entities && ctx.public_suffix_len > 0 && start < entity_end {
            Some(fnv_entity(&bytes[start..entity_end]))
        } else {
            None
        };
        if excludes.binary_search(&host_hash).is_ok()
            || entity_hash.is_some_and(|eh| excludes.binary_search(&eh).is_ok())
        {
            return true;
        }
        if !includes.is_empty()
            && (includes.binary_search(&host_hash).is_ok()
                || entity_hash.is_some_and(|eh| includes.binary_search(&eh).is_ok()))
        {
            return false;
        }
        match bytes[start..].iter().position(|&b| b == b'.') {
            Some(rel) => start += rel + 1,
            None => break,
        }
    }
    false
}
