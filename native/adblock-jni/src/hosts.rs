//! Rules that block a whole hostname (`||host^`, alone or with one option of [TABLES]), kept as one
//! number each instead of a rule of the engine.
//!
//! They are more than half of the default network rules. In the engine each one is a record with its pattern
//! that is compared with the URL; here a request looks up its hostname and parent domains in a
//! sorted table. A match is reported to the engine as an already matched rule, so exceptions,
//! `$important` and redirects are decided by the engine as before.

use adblock::request::{Request, RequestType};
use std::collections::HashSet;

/// Spellings of the only option of each table. An option is a table of its own because `$badfilter`
/// disables the rule written with that same option and no other.
const TABLES: [&[&str]; 5] = [&[""], &["third-party", "3p"], &["popup"], &["all"], &["document", "doc"]];
const ANY: usize = 0;
const THIRD_PARTY: usize = 1;
const POPUP: usize = 2;
const ALL: usize = 3;
const DOCUMENT: usize = 4;

/// One table per entry of [TABLES].
#[derive(Default, PartialEq, Debug)]
pub struct Hosts {
    tables: [Vec<u64>; TABLES.len()],
}

#[derive(Default)]
pub struct HostsBuilder {
    hosts: Hosts,
    disabled: [HashSet<u64>; TABLES.len()],
}

/// Hostname, table and whether the line is a `$badfilter` that disables that same rule.
fn parse(line: &str) -> Option<(&str, usize, bool)> {
    let (host, options) = line.strip_prefix("||")?.split_once('^')?;
    if host.is_empty() || host.starts_with('.') || host.ends_with('.') ||
        !host.bytes().all(|b| b.is_ascii_lowercase() || b.is_ascii_digit() || matches!(b, b'.' | b'-' | b'_'))
    {
        return None;
    }
    let (option, disabled) = match options {
        "" => ("", false),
        _ => match options.strip_prefix('$')? {
            "" => return None,
            "badfilter" => ("", true),
            other => match other.strip_suffix(",badfilter").or_else(|| other.strip_prefix("badfilter,")) {
                Some("") => return None,
                Some(option) => (option, true),
                None => (other, false),
            },
        },
    };
    let table = TABLES.iter().position(|names| names.contains(&option))?;
    Some((host, table, disabled))
}

/// FNV-1a: stored in the compiled cache, so it must not change between builds.
fn hash(host: &str) -> u64 {
    host.bytes().fold(0xcbf2_9ce4_8422_2325, |hash, byte| (hash ^ u64::from(byte)).wrapping_mul(0x100_0000_01b3))
}

impl HostsBuilder {
    /// Takes the line when it is one of these rules.
    pub fn take(&mut self, line: &str) -> bool {
        let Some((host, table, disabled)) = parse(line) else { return false };
        if disabled {
            self.disabled[table].insert(hash(host));
        } else {
            self.hosts.tables[table].push(hash(host));
        }
        true
    }

    pub fn finish(mut self) -> Hosts {
        for (table, disabled) in self.hosts.tables.iter_mut().zip(&self.disabled) {
            table.retain(|host| !disabled.contains(host));
            table.sort_unstable();
            table.dedup();
            table.shrink_to_fit();
        }
        self.hosts
    }
}

impl Hosts {
    /// Without a type, a rule for a whole hostname covers the page itself and everything it loads,
    /// but not popups, which need `$popup` or `$all`.
    pub fn matches(&self, request: &Request) -> bool {
        let tables: &[usize] = match (&request.request_type, request.is_third_party) {
            (RequestType::Csp, _) => return false,
            (RequestType::Popup, _) => &[POPUP, ALL],
            (RequestType::Document, true) => &[ANY, THIRD_PARTY, ALL, DOCUMENT],
            (RequestType::Document, false) => &[ANY, ALL, DOCUMENT],
            (_, true) => &[ANY, THIRD_PARTY, ALL],
            (_, false) => &[ANY, ALL],
        };
        let host = request.hostname.as_str();
        std::iter::once(0).chain(host.match_indices('.').map(|(dot, _)| dot + 1)).any(|start| {
            let key = hash(&host[start..]);
            tables.iter().any(|&table| self.tables[table].binary_search(&key).is_ok())
        })
    }

    /// Table length and values, little endian, for each table.
    pub fn to_bytes(&self) -> Vec<u8> {
        let mut out = Vec::with_capacity(self.tables.iter().map(|table| 8 + table.len() * 8).sum());
        for table in &self.tables {
            out.extend_from_slice(&(table.len() as u64).to_le_bytes());
            out.extend(table.iter().flat_map(|host| host.to_le_bytes()));
        }
        out
    }

    /// None unless the bytes are exactly the sorted tables.
    pub fn from_bytes(mut bytes: &[u8]) -> Option<Self> {
        let mut hosts = Hosts::default();
        for table in &mut hosts.tables {
            let (length, rest) = bytes.split_first_chunk::<8>()?;
            let size = usize::try_from(u64::from_le_bytes(*length)).ok()?.checked_mul(8)?;
            let values = rest.get(..size)?;
            bytes = &rest[size..];
            *table = values.chunks_exact(8).map(|value| u64::from_le_bytes(value.try_into().unwrap())).collect();
            if !table.is_sorted() {
                return None;
            }
        }
        bytes.is_empty().then_some(hosts)
    }
}
