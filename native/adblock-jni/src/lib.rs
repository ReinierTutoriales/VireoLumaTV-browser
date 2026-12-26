//! JNI bridge between VireoBrowserTV and Brave's adblock-rust engine.
//!
//! The engine is created once per filter-list generation and shared by every WebView thread:
//! with the "single-thread" feature disabled `adblock::Engine` is `Sync`, so callers need no lock
//! of their own. adblock-rust still serializes each network check on its internal regex-manager
//! mutex (adblock-rust `Blocker::borrow_regex_manager`): checks are thread-safe, not parallel.
//! Handles are raw pointers to boxed [Blocker]s owned by `com.reiniertutoriales.vireobrowsertv.adblock.RustAdblock`.

mod hosts;
mod scoped;

use adblock::blocker::BlockerResult;
use adblock::cosmetic_filter_cache::UrlSpecificResources;
use adblock::lists::{FilterSet, ParseOptions};
use adblock::request::Request;
use adblock::resources::{InMemoryResourceStorage, PermissionMask, Resource, ResourceImpl, ResourceStorageBackend};
use adblock::Engine;
use hosts::{Hosts, HostsBuilder};
use scoped::Scoped;
use jni::errors::ThrowRuntimeExAndDefault;
use jni::objects::{JBooleanArray, JClass, JObjectArray, JString};
use std::borrow::Cow;
use std::collections::{HashMap, HashSet, VecDeque};
use std::fs::File;
use std::io::{self, BufWriter, Read, Write};
use std::sync::{Arc, Mutex};
use jni::sys::{jboolean, jint, jlong};
use jni::{Env, EnvUnowned};

/// No match.
const ALLOW: jint = 0;
/// Blocked; the caller answers with an empty error response.
const BLOCK: jint = 1;
/// Blocked and a `$redirect` resource is available (see `nativeVerdict`).
const BLOCK_REDIRECT: jint = 2;
/// `nativeVerdict` answer for a request blocked without a `$redirect` resource.
const VERDICT_BLOCK: &str = "!";
/// Permission of `trusted-*` scriptlet resources (see AdblockResources) and of the lists that
/// may use them. Other lists, including a custom subscription, cannot inject those scriptlets.
const TRUSTED: PermissionMask = PermissionMask::from_bits(1);

fn text(env: &Env, value: &JString) -> jni::errors::Result<String> {
    value.try_to_string(env)
}

/// One resource table per generation, shared with the rule engine built from it.
#[derive(Clone)]
struct SharedResources(Arc<InMemoryResourceStorage>);

impl SharedResources {
    fn new(resources: Vec<Resource>) -> Self {
        Self(Arc::new(InMemoryResourceStorage::from_resources(resources)))
    }
}

impl ResourceStorageBackend for SharedResources {
    fn get_resource(&self, resource_ident: &str) -> Option<ResourceImpl> {
        self.0.get_resource(resource_ident)
    }
}

/// The list engine and the rules it cannot apply itself (see [scoped]).
struct Blocker {
    engine: Engine,
    hosts: Hosts,
    scoped: Option<Scoped>,
    main_priorities: MainPriorities,
    /// Selectors of generic `#@#selector` exceptions, which adblock-rust rejects: never hidden anywhere.
    unhide: HashSet<String>,
    /// Recent documents' generic-hiding inputs, newest first (see [Blocker::page]).
    pages: Mutex<VecDeque<(String, Arc<PageHiding>)>>,
}

/// Redirect rules in the main engine with `$important` or explicit `:priority` (plus `(false, 0)` if any `< 0`).
struct MainPriorities {
    levels: Vec<(bool, i32, Engine)>,
    source: String,
}

impl MainPriorities {
    fn build(source: String, resources: &SharedResources) -> Self {
        let mut has_ranked = false;
        let mut has_negative = false;
        let mut rules = Vec::new();
        for line in source.lines() {
            let Some(rest) = line.get(1..) else { continue };
            let trusted = line.starts_with('T');
            let imp = scoped::redirect_important(rest);
            let prio = scoped::redirect_priority(rest);
            if imp || prio != 0 {
                has_ranked = true;
                if !imp && prio < 0 {
                    has_negative = true;
                }
            }
            rules.push((imp, prio, trusted, rest));
        }
        if !has_ranked {
            return MainPriorities { levels: Vec::new(), source: String::new() };
        }
        let mut by_level: HashMap<(bool, i32), [String; 2]> = HashMap::new();
        let mut kept_source = String::new();
        let mut exceptions = [String::new(), String::new()];
        for (imp, prio, trusted, rest) in rules {
            let is_exception = rest.starts_with("@@");
            if is_exception || imp || prio != 0 || has_negative {
                let pair = if is_exception { &mut exceptions } else { by_level.entry((imp, prio)).or_default() };
                pair[usize::from(trusted)].push_str(rest);
                pair[usize::from(trusted)].push('\n');
                kept_source.push(if trusted { 'T' } else { 'U' });
                kept_source.push_str(rest);
                kept_source.push('\n');
            }
        }
        let mut levels = Vec::with_capacity(by_level.len());
        for ((imp, prio), [plain, trusted]) in by_level {
            let mut set = FilterSet::new(false);
            set.add_filter_list(trusted, options(true));
            set.add_filter_list(plain, options(false));
            // Each level must see the same redirect exceptions as the full engine.
            set.add_filter_list(exceptions[1].clone(), options(true));
            set.add_filter_list(exceptions[0].clone(), options(false));
            let mut eng = Engine::new_with_filter_set(set);
            eng.use_resource_storage(resources.clone());
            levels.push((imp, prio, eng));
        }
        levels.sort_by_key(|a| std::cmp::Reverse((a.0, a.1)));
        MainPriorities { levels, source: kept_source }
    }

    fn best_redirect(&self, request: &Request) -> Option<(bool, i32, String)> {
        for (imp, prio, eng) in &self.levels {
            if let Some(body) = eng.check_network_request(request).redirect {
                return Some((*imp, *prio, body));
            }
        }
        None
    }
}

/// What generic hiding needs from a document's cosmetic resources: `$generichide` and the
/// `#@#.class` / `#@###id` exceptions. A page sends its classes in many batches; without this
/// each batch recomputed every cosmetic resource of the URL (about 13 times the selector lookup).
struct PageHiding {
    generichide: bool,
    exceptions: HashSet<String>,
}

/// Documents remembered per rule generation: the frames of a page and a few recent pages.
const PAGES: usize = 16;

/// Serialized [Blocker]: magic, then main engine, main priority source and generic exceptions
/// and hostname tables (each as length + bytes), then the scoped source.
const MAGIC: &[u8; 5] = b"VIRO4";

impl Blocker {
    fn new(engine: Engine, hosts: Hosts, scoped: Option<Scoped>, main_priorities: MainPriorities, unhide: HashSet<String>) -> Self {
        Blocker { engine, hosts, scoped, main_priorities, unhide, pages: Mutex::new(VecDeque::with_capacity(PAGES)) }
    }

    /// Keeps the generic-hiding inputs of `resources`, computed for `url` (without `#fragment`).
    fn remember(&self, url: &str, resources: &UrlSpecificResources) -> Arc<PageHiding> {
        let key = page_key(url);
        let page = Arc::new(PageHiding { generichide: resources.generichide, exceptions: resources.exceptions.clone() });
        let mut pages = self.pages.lock().unwrap_or_else(|e| e.into_inner());
        pages.retain(|(known, _)| known != key);
        pages.truncate(PAGES - 1);
        pages.push_front((key.to_owned(), Arc::clone(&page)));
        page
    }

    /// Generic-hiding inputs for `url`, from [remember] or computed once, promoted as LRU.
    fn page(&self, url: &str) -> Arc<PageHiding> {
        let key = page_key(url);
        {
            let mut pages = self.pages.lock().unwrap_or_else(|e| e.into_inner());
            if let Some(index) = pages.iter().position(|(known, _)| known == key) {
                let entry = pages.remove(index).unwrap();
                let page = Arc::clone(&entry.1);
                pages.push_front(entry);
                return page;
            }
        }
        self.remember(key, &self.cosmetics(key))
    }

    /// Cosmetic resources for `url` with the generic exceptions applied, as uBlock Origin does.
    fn cosmetics(&self, url: &str) -> UrlSpecificResources {
        let mut resources = self.engine.url_cosmetic_resources(url);
        if !self.unhide.is_empty() {
            resources.hide_selectors.retain(|selector| !self.unhide.contains(selector));
        }
        resources
    }

    /// Writes the container part by part: the engine's bytes are not copied into a second buffer.
    fn write(&self, out: &mut impl Write) -> io::Result<()> {
        let main = self.engine.serialize();
        let prio = self.main_priorities.source.as_bytes();
        out.write_all(MAGIC)?;
        out.write_all(&(main.len() as u64).to_le_bytes())?;
        out.write_all(&main)?;
        out.write_all(&(prio.len() as u64).to_le_bytes())?;
        out.write_all(prio)?;
        let unhide = self.unhide.iter().map(String::as_str).collect::<Vec<_>>().join("\n");
        out.write_all(&(unhide.len() as u64).to_le_bytes())?;
        out.write_all(unhide.as_bytes())?;
        let hosts = self.hosts.to_bytes();
        out.write_all(&(hosts.len() as u64).to_le_bytes())?;
        out.write_all(&hosts)?;
        out.write_all(self.scoped.as_ref().map(Scoped::source).unwrap_or("").as_bytes())?;
        out.flush()
    }

    #[cfg(test)]
    fn serialize(&self) -> Vec<u8> {
        let mut out = Vec::new();
        self.write(&mut out).unwrap();
        out
    }

    #[cfg(test)]
    fn deserialize(bytes: &[u8], resources: &str) -> Option<Self> {
        Self::restore(bytes, bytes.len() as u64, resources)
    }

    fn restore(mut input: impl Read, size: u64, resources: &str) -> Option<Self> {
        let mut header = [0; MAGIC.len() + 8];
        input.read_exact(&mut header).ok()?;
        let length = u64::from_le_bytes(header.strip_prefix(MAGIC.as_slice())?.try_into().ok()?);
        let tail = size.checked_sub(header.len() as u64 + 8)?.checked_sub(length)?;
        // Keep the DAT separate from the unaligned VIRO2 header and auxiliary sources.
        fn section(input: &mut impl Read, length: u64) -> Option<Vec<u8>> {
            let len = usize::try_from(length).ok()?;
            let mut bytes = Vec::new();
            bytes.try_reserve_exact(len).ok()?;
            input.take(length).read_to_end(&mut bytes).ok()?;
            (bytes.len() == len).then_some(bytes)
        }
        let main = section(&mut input, length)?;
        let mut field = [0; 8];
        input.read_exact(&mut field).ok()?;
        let priority = u64::from_le_bytes(field);
        let tail = tail.checked_sub(priority)?.checked_sub(field.len() as u64)?;
        let prio_source = String::from_utf8(section(&mut input, priority)?).ok()?;
        input.read_exact(&mut field).ok()?;
        let unhidden = u64::from_le_bytes(field);
        let tail = tail.checked_sub(unhidden)?.checked_sub(field.len() as u64)?;
        let unhide = String::from_utf8(section(&mut input, unhidden)?).ok()?.lines().map(str::to_owned).collect();
        input.read_exact(&mut field).ok()?;
        let length = u64::from_le_bytes(field);
        let scoped = tail.checked_sub(length)?;
        let hosts = Hosts::from_bytes(&section(&mut input, length)?)?;
        let source = String::from_utf8(section(&mut input, scoped)?).ok()?;
        let mut engine = Engine::default();
        // SAFETY: ownership of the private Vec moves into Engine. Its slice is stable
        // and no writer or file mapping can modify those bytes after the transfer.
        unsafe { engine.deserialize_from_owner(main) }.ok()?;
        let storage = SharedResources::new(parse_resources(resources));
        let main_priorities = MainPriorities::build(prio_source, &storage);
        engine.use_resource_storage(storage.clone());
        Some(Blocker::new(engine, hosts, Scoped::build(source, options, storage), main_priorities, unhide))
    }

    /// Main blocks win; exceptions lift scoped rules unless a matching rule is important.
    /// A `$redirect-rule=` in either engine supplies a replacement when the other blocks,
    /// and competing redirects are resolved by `$important` first and numeric `:priority` second.
    fn check(&self, request: &Request, source: &str) -> BlockerResult {
        let mut result = self.engine.check_network_request_subset(request, self.hosts.matches(request), false);
        let Some((scoped, scoped_imp, scoped_prio)) = self.scoped.as_ref().and_then(|s| s.check(request, hostname(source))) else {
            return result;
        };
        let ranked_main = |body| {
            self.main_priorities.best_redirect(request).unwrap_or((false, 0, body))
        };
        if result.should_block() {
            if let Some(scoped_redirect) = scoped.redirect {
                result.redirect = Some(match result.redirect.take().map(ranked_main) {
                    None => scoped_redirect,
                    Some((main_imp, main_prio, main_body)) => {
                        if (scoped_imp, scoped_prio) > (main_imp, main_prio) { scoped_redirect } else { main_body }
                    }
                });
            }
            return result;
        }
        if !scoped.should_block() {
            return result;
        }
        if !scoped.important
            && (result.exception.is_some()
                || self.engine.check_network_request_subset(request, true, false).exception.is_some())
        {
            return result;
        }
        let mut out = scoped;
        if let Some((main_imp, main_prio, main_body)) = result.redirect.map(ranked_main) {
            out.redirect = Some(match out.redirect {
                None => main_body,
                Some(scoped_body) => {
                    if (main_imp, main_prio) > (scoped_imp, scoped_prio) { main_body } else { scoped_body }
                }
            });
        }
        out
    }
}

/// Document URL without `#fragment`, since cosmetic rules only depend on scheme, host, path and query.
fn page_key(url: &str) -> &str {
    url.split('#').next().unwrap_or(url)
}

/// Compiles lists one at a time into a [Blocker].
struct Builder {
    set: FilterSet,
    hosts: HostsBuilder,
    scoped: String,
    main_redirects: String,
    unhide: HashSet<String>,
    resources: Vec<Resource>,
    /// Names and aliases of the shipped resources, for [has_shipped_redirect].
    known: HashSet<String>,
}

impl Builder {
    fn new(resources: Vec<Resource>) -> Self {
        let known = resources
            .iter()
            .filter(|r| r.kind.supports_redirect())
            .flat_map(|r| std::iter::once(&r.name).chain(&r.aliases))
            .cloned()
            .collect();
        Builder { set: FilterSet::new(false), hosts: HostsBuilder::default(), scoped: String::new(), main_redirects: String::new(), unhide: HashSet::new(), resources, known }
    }

    fn add(&mut self, list: String, trusted: bool) {
        // Filter and route each line once. Reuse the JNI string if nothing is moved or dropped.
        let mut main = None;
        let flag = if trusted { 'T' } else { 'U' };
        let mut offset = 0;
        for original in list.split_inclusive('\n') {
            let line = normalize(original.trim());
            if let Some(selector) = generic_exception(&line) {
                self.unhide.insert(selector.to_owned());
            }
            let drop = !has_shipped_redirect(&line, &self.known) ||
                self.hosts.take(&line) ||
                scoped::take_rule(&line, flag, &mut self.scoped);
            if drop {
                main.get_or_insert_with(|| list[..offset].to_owned());
            } else {
                if matches!(&line, Cow::Owned(_)) {
                    let keep = main.get_or_insert_with(|| list[..offset].to_owned());
                    keep.push_str(&line);
                    keep.push('\n');
                } else if let Some(ref mut keep) = main {
                    keep.push_str(original);
                }
                if line.contains("redirect") && !line.starts_with('!') && !line.starts_with('[') {
                    self.main_redirects.push(flag);
                    self.main_redirects.push_str(&line);
                    self.main_redirects.push('\n');
                }
            }
            offset += original.len();
        }
        self.set.add_filter_list(main.unwrap_or(list), options(trusted));
    }

    fn finish(self) -> Blocker {
        let storage = SharedResources::new(self.resources);
        let scoped = Scoped::build(self.scoped, options, storage.clone());
        let main_priorities = MainPriorities::build(self.main_redirects, &storage);
        let mut engine = Engine::new_with_filter_set(self.set);
        engine.use_resource_storage(storage);
        Blocker::new(engine, self.hosts.finish(), scoped, main_priorities, self.unhide)
    }
}

/// Host of an http(s) URL without user info or port ("" when there is none).
fn hostname(url: &str) -> &str {
    let rest = url.split_once("://").map_or("", |(_, rest)| rest);
    let authority = rest.split(['/', '?', '#']).next().unwrap_or("");
    let host = authority.rsplit_once('@').map_or(authority, |(_, host)| host);
    if host.starts_with('[') { host } else { host.split(':').next().unwrap_or("") }
}

fn engine<'a>(handle: jlong) -> Option<&'a Blocker> {
    if handle == 0 {
        None
    } else {
        // SAFETY: handles are only produced by `into_handle` and destroyed once by `nativeDestroy`.
        Some(unsafe { &*(handle as *const Blocker) })
    }
}

fn into_handle(blocker: Blocker) -> jlong {
    Box::into_raw(Box::new(blocker)) as jlong
}

fn parse_resources(resources_json: &str) -> Vec<Resource> {
    serde_json::from_str::<Vec<Resource>>(resources_json).unwrap_or_default()
}

#[cfg(test)]
fn load_resources(engine: &mut Engine, resources_json: &str) {
    engine.use_resources(parse_resources(resources_json));
}

/// Rewrites valid uBlock Origin syntax that adblock-rust would reject with the whole rule.
fn normalize(line: &str) -> Cow<'_, str> {
    if line.starts_with('!') || line.starts_with('[') {
        Cow::Borrowed(line)
    } else if scoped::is_cosmetic(line) {
        quote_scriptlet_arguments(line).map_or(Cow::Borrowed(line), Cow::Owned)
    } else {
        known_options(line).map_or(Cow::Borrowed(line), Cow::Owned)
    }
}

/// `$popunder` screens new windows as `$popup` does; `reason=` (text for uBO's warning page) and
/// `_` (a separator) do not affect matching. None when the line has none of them.
fn known_options(line: &str) -> Option<String> {
    let (pattern, options) = line.rsplit_once('$')?;
    let ignored = |option: &str| option.starts_with("reason=") || (!option.is_empty() && option.bytes().all(|b| b == b'_'));
    if !options.split(',').any(|option| option == "popunder" || ignored(option)) {
        return None;
    }
    let options: Vec<_> = options.split(',').filter(|option| !ignored(option))
        .map(|option| if option == "popunder" { "popup" } else { option }).collect();
    Some(if options.is_empty() { pattern.to_owned() } else { format!("{pattern}${}", options.join(",")) })
}

/// Selector of a generic `#@#selector` exception.
fn generic_exception(line: &str) -> Option<&str> {
    line.strip_prefix("#@#").filter(|selector| !selector.is_empty() && !selector.starts_with("+js(") && !selector.starts_with('^'))
}

/// uBlock Origin reads an argument whose opening quote has no matching end (`'0x`, `"key":1`) as
/// plain text; adblock-rust rejects the rule. Such arguments are wrapped in a quote they do not use.
/// None when nothing has to change or an argument cannot be wrapped.
fn quote_scriptlet_arguments(line: &str) -> Option<String> {
    let start = line.find("+js(")? + 4;
    let body = line[start..].strip_suffix(')')?;
    if !body.contains(['"', '\'', '`']) {
        return None;
    }
    let mut out = line[..start].to_owned();
    let mut rest = body;
    let mut changed = false;
    loop {
        let trimmed = rest.trim_start();
        out.push_str(&rest[..rest.len() - trimmed.len()]);
        let quote = trimmed.chars().next().filter(|c| matches!(c, '"' | '\'' | '`'));
        let closed = quote.and_then(|quote| {
            let end = unescaped(&trimmed[1..], quote)? + 2;
            let after = trimmed[end..].trim_start();
            (after.is_empty() || after.starts_with(',')).then_some(trimmed.len() - after.len())
        });
        let end = closed.unwrap_or_else(|| unescaped(trimmed, ',').unwrap_or(trimmed.len()));
        let argument = &trimmed[..end];
        if quote.is_some() && closed.is_none() {
            let text = argument.trim_end().replace("\\,", ",");
            let wrap = ['"', '\'', '`'].into_iter().find(|c| !text.contains(*c)).filter(|_| !text.ends_with('\\'))?;
            out.push(wrap);
            out.push_str(&text);
            out.push(wrap);
            changed = true;
        } else {
            out.push_str(argument);
        }
        if end == trimmed.len() {
            break;
        }
        out.push(',');
        rest = &trimmed[end + 1..];
    }
    out.push(')');
    changed.then_some(out)
}

/// Index of the first `wanted` character that no backslash escapes.
fn unescaped(text: &str, wanted: char) -> Option<usize> {
    let mut escaped = false;
    text.char_indices().find(|&(_, c)| {
        let found = c == wanted && !escaped;
        escaped = c == '\\' && !escaped;
        found
    }).map(|(index, _)| index)
}

/// Name of a `redirect=`/`redirect-rule=` option without its `:priority` suffix.
fn redirect_target(option: &str) -> Option<&str> {
    let value = option.strip_prefix("redirect=").or_else(|| option.strip_prefix("redirect-rule="))?;
    Some(value.split(':').next().unwrap_or(value))
}

/// Drops network rules whose `$redirect` resource is not shipped. adblock-rust would still block the
/// request with no replacement (a hard error for players expecting e.g. the IMA SDK); uBlock Origin
/// discards such filters instead, so the request goes through.
fn has_shipped_redirect(line: &str, known: &HashSet<String>) -> bool {
    if !line.contains("redirect") || line.contains("##") || line.contains("#@#") {
        return true;
    }
    let Some((_, modifiers)) = line.rsplit_once('$') else { return true };
    modifiers.split(',').filter_map(redirect_target)
        .all(|name| name == "none" || known.contains(name))
}

fn options(trusted: bool) -> ParseOptions {
    ParseOptions { permissions: if trusted { TRUSTED } else { PermissionMask::default() }, ..ParseOptions::default() }
}

/// [method] is the HTTP method ("GET", "POST", "HEAD"...): rules with `$method=` match on it.
fn request(url: &str, source: &str, kind: &str, method: &str) -> Option<Request> {
    Request::new(url, source, kind, method).ok()
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_com_reiniertutoriales_vireobrowsertv_adblock_RustAdblock_nativeCompile<'caller>(
    mut unowned: EnvUnowned<'caller>,
    _class: JClass<'caller>,
    lists: JObjectArray<'caller, JString<'caller>>,
    trusted: JBooleanArray<'caller>,
    resources: JString<'caller>,
) -> jlong {
    unowned
        .with_env(|env| -> jni::errors::Result<jlong> {
            let mut builder = Builder::new(parse_resources(&text(env, &resources)?));
            let count = lists.len(env)?;
            let mut flags = vec![false; count];
            if trusted.len(env)? == count {
                trusted.get_region(env, 0, &mut flags)?;
            }
            // One list at a time: no combined copy of several megabytes of filter text.
            for (index, trusted) in flags.into_iter().enumerate() {
                let list = lists.get_element(env, index)?;
                builder.add(text(env, &list)?, trusted);
            }
            Ok(into_handle(builder.finish()))
        })
        .resolve::<ThrowRuntimeExAndDefault>()
}

/// Restores a [Blocker] from the cache file at `path`; 0 when it is missing or unusable. The
/// file is read here, so its several megabytes never pass through the Java heap.
#[unsafe(no_mangle)]
pub extern "system" fn Java_com_reiniertutoriales_vireobrowsertv_adblock_RustAdblock_nativeDeserialize<'caller>(
    mut unowned: EnvUnowned<'caller>,
    _class: JClass<'caller>,
    path: JString<'caller>,
    resources: JString<'caller>,
) -> jlong {
    unowned
        .with_env(|env| -> jni::errors::Result<jlong> {
            let Ok(file) = File::open(text(env, &path)?) else { return Ok(0) };
            let Ok(metadata) = file.metadata() else { return Ok(0) };
            let resources = text(env, &resources)?;
            Ok(Blocker::restore(file, metadata.len(), &resources).map_or(0, into_handle))
        })
        .resolve::<ThrowRuntimeExAndDefault>()
}

/// Writes the [Blocker] to the file at `path` (the caller's temporary file, renamed on success).
#[unsafe(no_mangle)]
pub extern "system" fn Java_com_reiniertutoriales_vireobrowsertv_adblock_RustAdblock_nativeSerialize<'caller>(
    mut unowned: EnvUnowned<'caller>,
    _class: JClass<'caller>,
    handle: jlong,
    path: JString<'caller>,
) -> jboolean {
    unowned
        .with_env(|env| -> jni::errors::Result<jboolean> {
            let Some(blocker) = engine(handle) else { return Ok(false) };
            let path = text(env, &path)?;
            Ok(File::create(path).and_then(|file| blocker.write(&mut BufWriter::new(file))).is_ok())
        })
        .resolve::<ThrowRuntimeExAndDefault>()
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_com_reiniertutoriales_vireobrowsertv_adblock_RustAdblock_nativeDestroy<'caller>(
    _unowned: EnvUnowned<'caller>,
    _class: JClass<'caller>,
    handle: jlong,
) {
    if handle != 0 {
        // SAFETY: see `engine`; Kotlin clears its copy of the handle before calling this.
        drop(unsafe { Box::from_raw(handle as *mut Blocker) });
    }
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_com_reiniertutoriales_vireobrowsertv_adblock_RustAdblock_nativeCheck<'caller>(
    mut unowned: EnvUnowned<'caller>,
    _class: JClass<'caller>,
    handle: jlong,
    url: JString<'caller>,
    source: JString<'caller>,
    kind: JString<'caller>,
) -> jint {
    unowned
        .with_env(|env| -> jni::errors::Result<jint> {
            let Some(engine) = engine(handle) else { return Ok(ALLOW) };
            let (url, source, kind) = (text(env, &url)?, text(env, &source)?, text(env, &kind)?);
            let Some(request) = request(&url, &source, &kind, "GET") else { return Ok(ALLOW) };
            let result = engine.check(&request, &source);
            Ok(if !result.should_block() {
                ALLOW
            } else if result.redirect.is_some() {
                BLOCK_REDIRECT
            } else {
                BLOCK
            })
        })
        .resolve::<ThrowRuntimeExAndDefault>()
}

/// One network match for a request: "" to allow it, [`VERDICT_BLOCK`] to block it, or the `data:`
/// URL of its `$redirect` resource. Callers never need a second match for the replacement.
fn verdict(engine: &Blocker, url: &str, source: &str, kind: &str, method: &str) -> String {
    let Some(request) = request(url, source, kind, method) else { return String::new() };
    let result = engine.check(&request, source);
    if !result.should_block() {
        String::new()
    } else {
        result.redirect.unwrap_or_else(|| VERDICT_BLOCK.to_owned())
    }
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_com_reiniertutoriales_vireobrowsertv_adblock_RustAdblock_nativeVerdict<'caller>(
    mut unowned: EnvUnowned<'caller>,
    _class: JClass<'caller>,
    handle: jlong,
    url: JString<'caller>,
    source: JString<'caller>,
    kind: JString<'caller>,
    method: JString<'caller>,
) -> JString<'caller> {
    unowned
        .with_env(|env| -> jni::errors::Result<JString<'caller>> {
            let answer = match engine(handle) {
                Some(engine) => verdict(engine, &text(env, &url)?, &text(env, &source)?, &text(env, &kind)?, &text(env, &method)?),
                None => String::new(),
            };
            // Avoid allocating a Java String for every allowed cache miss.
            if answer.is_empty() { Ok(JString::null()) } else { env.new_string(answer) }
        })
        .resolve::<ThrowRuntimeExAndDefault>()
}

/// Page filters for a document URL as JSON:
/// `{"hide":[selectors],"procedural":[json],"script":"injected scriptlets","generichide":bool}`.
#[unsafe(no_mangle)]
pub extern "system" fn Java_com_reiniertutoriales_vireobrowsertv_adblock_RustAdblock_nativeCosmetic<'caller>(
    mut unowned: EnvUnowned<'caller>,
    _class: JClass<'caller>,
    handle: jlong,
    url: JString<'caller>,
) -> JString<'caller> {
    unowned
        .with_env(|env| -> jni::errors::Result<JString<'caller>> {
            let url = text(env, &url)?;
            let json = match engine(handle) {
                Some(engine) => {
                    let resources = engine.cosmetics(&url);
                    // The page asks for its generic hiding next: keep what that needs.
                    engine.remember(&url, &resources);
                    serde_json::json!({
                        "hide": resources.hide_selectors,
                        "procedural": resources.procedural_actions,
                        "script": resources.injected_script,
                        "generichide": resources.generichide,
                    })
                    .to_string()
                }
                None => String::from("{}"),
            };
            env.new_string(json)
        })
        .resolve::<ThrowRuntimeExAndDefault>()
}

/// Generic hiding selectors for the space-separated `classes` and `ids` found in the page at `url`.
fn hidden_selectors(engine: &Blocker, url: &str, classes: &str, ids: &str) -> Vec<String> {
    // Exceptions (`#@#.class`) and `$generichide` are per page.
    let page = engine.page(url);
    if page.generichide {
        return Vec::new();
    }
    let mut selectors =
        engine.engine.hidden_class_id_selectors(classes.split_ascii_whitespace(), ids.split_ascii_whitespace(), &page.exceptions);
    selectors.retain(|selector| !engine.unhide.contains(selector));
    selectors
}

/// Generic `##.class` / `###id` hiding rules for the classes and ids found in a page, as a JSON
/// array of selectors. `classes` and `ids` are space-separated (neither can contain a space).
#[unsafe(no_mangle)]
pub extern "system" fn Java_com_reiniertutoriales_vireobrowsertv_adblock_RustAdblock_nativeHiddenSelectors<'caller>(
    mut unowned: EnvUnowned<'caller>,
    _class: JClass<'caller>,
    handle: jlong,
    url: JString<'caller>,
    classes: JString<'caller>,
    ids: JString<'caller>,
) -> JString<'caller> {
    unowned
        .with_env(|env| -> jni::errors::Result<JString<'caller>> {
            let (url, classes, ids) = (text(env, &url)?, text(env, &classes)?, text(env, &ids)?);
            let selectors = engine(handle).map_or_else(Vec::new, |engine| hidden_selectors(engine, &url, &classes, &ids));
            // Serialize the strings directly instead of allocating an intermediate JSON value tree.
            env.new_string(serde_json::to_string(&selectors).expect("String arrays always serialize"))
        })
        .resolve::<ThrowRuntimeExAndDefault>()
}

#[cfg(test)]
mod tests {
    use super::*;

    const NOOPJS: &str = r#"[{"name":"noopjs","aliases":[],"kind":{"mime":"application/javascript"},"content":"KGZ1bmN0aW9uKCl7fSkoKQ=="}]"#;

    fn engine_for(rules: &str) -> Blocker {
        let mut builder = Builder::new(parse_resources(NOOPJS));
        builder.add(rules.to_owned(), false);
        builder.finish()
    }

    #[test]
    fn restore_rejects_invalid_section_sizes_and_short_reads() {
        let bytes = engine_for("||ads.test^").serialize();
        let main = MAGIC.len() + 8;
        let end = main + u64::from_le_bytes(bytes[MAGIC.len()..main].try_into().unwrap()) as usize;
        for offset in [MAGIC.len(), end] {
            let mut bad = bytes.clone();
            bad[offset..offset + 8].copy_from_slice(&u64::MAX.to_le_bytes());
            assert!(Blocker::deserialize(&bad, NOOPJS).is_none());
        }
        for length in [0, main - 1, main, end - 1, end, end + 7] {
            assert!(Blocker::restore(&bytes[..length], bytes.len() as u64, NOOPJS).is_none());
        }
    }

    #[test]
    fn one_match_answers_allow_block_or_redirect() {
        let engine = engine_for("||ads.test^\n@@||ads.test/allowed^\n||cdn.test/ads/*$script,redirect=noopjs");
        let page = "https://page.test/";
        assert_eq!(verdict(&engine, "https://page.test/app.js", page, "script", "GET"), "");
        assert_eq!(verdict(&engine, "https://ads.test/banner.js", page, "script", "GET"), VERDICT_BLOCK);
        assert_eq!(verdict(&engine, "https://ads.test/allowed", page, "script", "GET"), "");
        let redirect = verdict(&engine, "https://cdn.test/ads/loader.js", page, "script", "GET");
        assert!(redirect.starts_with("data:application/javascript;base64,"), "{redirect}");
        assert_eq!(verdict(&engine, "not a url", page, "script", "GET"), "");
    }

    #[test]
    fn hostname_rules_decide_as_the_engine_does_and_survive_the_cache() {
        let rules = "||ads.test^\n||tracker.test^$third-party\n||3p.test^$3p\n||off.test^\n||kept.test^$third-party\n\
            ||off.test^$badfilter\n||kept.test^$badfilter\n@@||ads.test/ok^\n@@||free.ads.test^\n||ads.test/vip^$important\n\
            ||under_score.test^\n||127.0.0.1^\n||sub.deep.test^\n||ads.test^$script,redirect-rule=noopjs\n\
            ||pop.test^$popup\n||page.test.evil^$doc\n||doc.test^$document\n||every.test^$all\n@@||every.test/ok^$popup\n\
            ||half.test^$popup\n||half.test^$all\n||half.test^$all,badfilter\n||gone.test^$doc\n||gone.test^$badfilter,doc";
        let engine = engine_for(rules);
        // The same rules inside the engine alone.
        let mut set = FilterSet::new(false);
        set.add_filter_list(rules.to_owned(), options(false));
        let mut plain = Engine::new_with_filter_set(set);
        load_resources(&mut plain, NOOPJS);
        assert_ne!(engine.hosts, Hosts::default());
        let restored = Blocker::deserialize(&engine.serialize(), NOOPJS).unwrap();
        let kinds = ["script", "image", "main_frame", "sub_frame", "popup", "xhr", "ping", "media", "font", "stylesheet",
            "websocket", "object", "other", "csp_report"];
        let mut blocked = 0;
        for host in ["ads.test", "a.b.ads.test", "free.ads.test", "noads.test", "ads.test.evil", "tracker.test", "x.tracker.test",
            "3p.test", "off.test", "kept.test", "under_score.test", "127.0.0.1", "deep.test", "sub.deep.test", "test",
            "pop.test", "page.test.evil", "doc.test", "every.test", "x.every.test", "half.test", "gone.test"] {
            for path in ["", "ok", "vip", "a.js?u=ads.test"] {
                for (page, kind) in ["https://page.test/", "https://www.tracker.test/"].iter().flat_map(|p| kinds.map(|k| (p, k))) {
                    for scheme in ["https", "http", "wss"] {
                        let url = format!("{scheme}://{host}/{path}");
                        let Some(request) = request(&url, page, kind, "GET") else { continue };
                        let wanted = plain.check_network_request(&request);
                        blocked += usize::from(wanted.should_block());
                        for engine in [&engine, &restored] {
                            let got = engine.check(&request, page);
                            assert_eq!((got.should_block(), got.important, got.redirect),
                                (wanted.should_block(), wanted.important, wanted.redirect.clone()), "{url} {kind} on {page}");
                        }
                    }
                }
            }
        }
        assert!(blocked > 0);
    }

    #[test]
    fn popup_rules_match_new_windows_only_and_mixed_rules_keep_both_types() {
        let engine = engine_for("||mixed.test^$document,popup\n@@||mixed.test/ok^$doc,popup\n||popup-only.test^$popup\n\
            @@||popup-only.test/ok^$popup\n||under.test^$popunder,3p\n||network.test^\n||every.test^$all\n\
            ||scoped.test^$popup,denyallow=ok.scoped.test\n/^https:\\/\\/cdn\\.evil\\.test\\/pop$/$popup,domain=page.test");
        for engine in [&engine, &Blocker::deserialize(&engine.serialize(), NOOPJS).unwrap()] {
            let page = "https://page.test/";
            assert_eq!(verdict(engine, "https://mixed.test/blocked", page, "document", "GET"), VERDICT_BLOCK);
            assert_eq!(verdict(engine, "https://mixed.test/ok", page, "document", "GET"), "");
            assert_eq!(verdict(engine, "https://mixed.test/file.js", page, "script", "GET"), "");
            assert_eq!(verdict(engine, "https://popup-only.test/", page, "document", "GET"), "");
            for blocked in ["mixed.test/blocked", "popup-only.test/", "under.test/", "every.test/", "scoped.test/", "cdn.evil.test/pop"] {
                assert_eq!(verdict(engine, &format!("https://{blocked}"), page, "popup", "GET"), VERDICT_BLOCK, "{blocked}");
            }
            for allowed in ["mixed.test/ok", "popup-only.test/ok", "network.test/", "ok.scoped.test/"] {
                assert_eq!(verdict(engine, &format!("https://{allowed}"), page, "popup", "GET"), "", "{allowed}");
            }
            assert_eq!(verdict(engine, "https://cdn.evil.test/pop", "https://other.test/", "popup", "GET"), "");
            assert_eq!(verdict(engine, "https://under.test/", "https://under.test/", "popup", "GET"), "");
        }
    }

    #[test]
    fn generic_exceptions_unhide_selectors_on_every_page_and_survive_the_cache() {
        // Ad blocker detectors plant these classes: the lists hide them and take that back later.
        let mut builder = Builder::new(parse_resources(NOOPJS));
        builder.add("##.ad-slot\n##.real-ad\n##[data-ad-width]\nsite.test##.ad-slot".to_owned(), false);
        builder.add("#@#.ad-slot\n#@#[data-ad-width]".to_owned(), true);
        let engine = builder.finish();
        for engine in [&engine, &Blocker::deserialize(&engine.serialize(), NOOPJS).unwrap()] {
            for url in ["https://other.test/", "https://site.test/"] {
                assert_eq!(hidden_selectors(engine, url, "ad-slot real-ad", ""), [".real-ad"]);
                assert!(engine.cosmetics(url).hide_selectors.is_empty(), "{url}");
            }
        }
    }

    #[test]
    fn options_without_effect_on_matching_do_not_discard_the_rule() {
        let engine = engine_for("||scam.test^$all,reason=malicious\n||plain.test^$reason=\"Not the official site\"\n\
            ://*/*/*.js|$script,3p,to=~safe.test,_____,from=radio.test");
        assert_eq!(verdict(&engine, "https://scam.test/", "https://scam.test/", "document", "GET"), VERDICT_BLOCK);
        assert_eq!(verdict(&engine, "https://plain.test/a.js", "https://page.test/", "script", "GET"), VERDICT_BLOCK);
        assert_eq!(verdict(&engine, "https://ads.test/a/b.js", "https://radio.test/", "script", "GET"), VERDICT_BLOCK);
        assert_eq!(verdict(&engine, "https://safe.test/a/b.js", "https://radio.test/", "script", "GET"), "");
        assert_eq!(verdict(&engine, "https://ads.test/a/b.js", "https://page.test/", "script", "GET"), "");
    }

    #[test]
    fn scriptlet_arguments_with_an_unmatched_quote_are_kept_as_text() {
        for (rule, expected) in [
            ("a.test##+js(nostif, '0x)", r#"a.test##+js(nostif, "'0x")"#),
            ("a.test##+js(aeld, , '\\')", r#"a.test##+js(aeld, , "'\'")"#),
            (r#"a.test##+js(rpnt, script, "wall":true, "wall":false, condition, x)"#,
                r#"a.test##+js(rpnt, script, '"wall":true', '"wall":false', condition, x)"#),
            (r#"a.test##+js(rpnt, script, "a"\,"b"\,, /x/)"#, r#"a.test##+js(rpnt, script, '"a","b",', /x/)"#),
        ] {
            assert_eq!(normalize(rule), expected);
            assert!(adblock::lists::parse_filter(rule, false, options(true)).is_err(), "{rule}");
            assert!(adblock::lists::parse_filter(expected, false, options(true)).is_ok(), "{expected}");
        }
        for unchanged in ["a.test##+js(set, 'x, y', \"z\")", "a.test##+js(acs, atob, it's)", "a.test##.b[c=\"d\"]", "a.test##+js(x, '\"`)"] {
            assert_eq!(normalize(unchanged), unchanged);
        }
    }

    #[test]
    fn trusted_scriptlets_only_run_from_trusted_lists_and_survive_the_cache() {
        // Templates as AdblockResources builds them: base64 of the marker, trusted-* with permission 1.
        let resources = r#"[{"name":"trusted-set.js","aliases":[],"kind":"template","content":"VFJVU1RFRA==","permission":1},
            {"name":"set.js","aliases":[],"kind":"template","content":"UExBSU4=","permission":0}]"#;
        let compile = |trusted: bool| {
            let mut filters = FilterSet::new(false);
            filters.add_filter_list("site.test##+js(trusted-set)\nsite.test##+js(set)".to_owned(), options(trusted));
            let mut engine = Engine::new_with_filter_set(filters);
            load_resources(&mut engine, resources);
            engine
        };
        let script = |engine: &Engine| engine.url_cosmetic_resources("https://site.test/").injected_script;
        let custom = script(&compile(false));
        assert!(custom.contains("PLAIN") && !custom.contains("TRUSTED"), "{custom}");
        let ubo = compile(true);
        assert!(script(&ubo).contains("TRUSTED") && script(&ubo).contains("PLAIN"));
        let mut restored = Engine::default();
        restored.deserialize(&ubo.serialize()).unwrap();
        load_resources(&mut restored, resources);
        assert!(script(&restored).contains("TRUSTED"));
    }

    #[test]
    fn scoped_important_rules_override_main_exceptions_and_other_groups() {
        let normal = "||ads.test^$script\n@@||ads.test^$script\n";
        let scoped = [
            ("||ads.test^$script,to=test,important", true),
            ("||ads.test^$script,to=test", false),
            ("||ads.test^$script,to=org,important", false),
            ("||ads.test^$script,to=test\n*$script,to=test,domain=site.test,important", true),
            ("||ads.test^$script,to=test\n||ads.test^$script,to=test|~allowed.test,important", true),
            ("||ads.test^$script,to=test\n||ads.test^$script,to=~allowed.test,important", true),
        ];
        for (rules, blocked) in scoped {
            let blocker = engine_for(&format!("{normal}{rules}"));
            let restored = Blocker::deserialize(&blocker.serialize(), NOOPJS).unwrap();
            for engine in [&blocker, &restored] {
                assert_eq!(verdict(engine, "https://ads.test/a.js", "https://site.test/", "script", "GET") == VERDICT_BLOCK,
                    blocked, "{rules}");
                assert_eq!(verdict(engine, "https://elsewhere.test/a.js", "https://other.test/", "script", "GET"), "");
            }
        }
    }

    #[test]
    fn to_and_denyallow_limit_the_request_hostname_and_survive_the_cache() {
        let rules = "*$script,3p,denyallow=cdn.jsdelivr.net|cloudflare.com,domain=site.test\n\
            ||track.test^$xhr,to=~ok.track.test\n\
            *$script,3p,to=evil.*,domain=other.test\n\
            @@||allowed.test^$script,domain=site.test\n\
            *$xhr,3p,denyallow=api.test,domain=strict.test,important\n\
            @@||bad.test^$xhr,domain=strict.test\n\
            /^https:\\/\\/ads[0-9]\\.[a-z]+\\.(?:com|org)\\/x\\.js$/$script,to=com\n\
            /^https:\\/\\/m[0-9]\\./$xhr,to=net|~m1.cdn.net\n\
            *$script,3p,denyallow=a.test";
        let blocker = engine_for(rules);
        let restored = Blocker::deserialize(&blocker.serialize(), NOOPJS).unwrap();
        for engine in [&blocker, &restored] {
            let v = |url: &str, page: &str, kind: &str| verdict(engine, url, page, kind, "GET") == VERDICT_BLOCK;
            // denyallow: every third-party script on site.test except the listed hosts and subdomains.
            assert!(v("https://ads.example/a.js", "https://site.test/", "script"));
            assert!(!v("https://cdn.jsdelivr.net/x.js", "https://site.test/", "script"));
            assert!(!v("https://cdnjs.cloudflare.com/x.js", "https://site.test/", "script"));
            assert!(!v("https://ads.example/a.js", "https://elsewhere.test/", "script"));
            // A main-list exception still wins over a non-important scoped rule.
            assert!(!v("https://allowed.test/a.js", "https://site.test/", "script"));
            // to=~host on a specific pattern, and an entity in to=.
            assert!(v("https://track.test/p", "https://any.test/", "xhr"));
            assert!(!v("https://ok.track.test/p", "https://any.test/", "xhr"));
            assert!(v("https://cdn.evil.co.uk/a.js", "https://other.test/", "script"));
            assert!(!v("https://good.example/a.js", "https://other.test/", "script"));
            // $important is not lifted by exceptions; its own denyallow still applies.
            assert!(v("https://bad.test/x", "https://strict.test/", "xhr"));
            assert!(!v("https://api.test/x", "https://strict.test/", "xhr"));
            // Regex rules indexed by to= entry: without (direct) and with negated entries (keyed).
            assert!(v("https://ads1.foo.com/x.js", "https://any.test/", "script"));
            assert!(!v("https://ads1.foo.org/x.js", "https://any.test/", "script"));
            assert!(v("https://m2.cdn.net/p", "https://any.test/", "xhr"));
            assert!(!v("https://m1.cdn.net/p", "https://any.test/", "xhr"));
            // A denyallow rule without a page would block everywhere: ignored, as uBO requires domain=.
            assert!(!v("https://ads.example/a.js", "https://unrelated.test/", "script"));
        }
        // Old caches without the container are rejected so the lists are compiled again.
        assert!(Blocker::deserialize(&blocker.engine.serialize(), NOOPJS).is_none());
    }

    #[test]
    fn a_scoped_match_that_does_not_apply_does_not_hide_another_rule() {
        // Both rules match the URL; only the second allows ok.track.test. Either order.
        for rules in ["||track.test^$xhr,to=~ok.track.test\n/ads/$xhr,to=~other.test",
                      "/ads/$xhr,to=~other.test\n||track.test^$xhr,to=~ok.track.test",
                      "*$xhr,denyallow=ok.track.test,domain=site.test\n*$xhr,denyallow=cdn.test,domain=site.test"] {
            let blocker = engine_for(rules);
            let restored = Blocker::deserialize(&blocker.serialize(), NOOPJS).unwrap();
            for engine in [&blocker, &restored] {
                let page = if rules.contains("site.test") { "https://site.test/" } else { "https://any.test/" };
                assert_eq!(verdict(engine, "https://ok.track.test/ads/x", page, "xhr", "GET"), VERDICT_BLOCK, "{rules}");
            }
        }
    }

    #[test]
    fn scoped_to_match_does_not_hide_an_important_denyallow_redirect() {
        let blocker = engine_for("||ads.test^$script,to=ads.test\n\
            *$script,3p,denyallow=cdn.test,domain=site.test,important,redirect=noopjs");
        let restored = Blocker::deserialize(&blocker.serialize(), NOOPJS).unwrap();
        for engine in [&blocker, &restored] {
            let redirect = verdict(engine, "https://ads.test/a.js", "https://site.test/", "script", "GET");
            assert!(redirect.starts_with("data:application/javascript;base64,"), "{redirect}");
            assert_eq!(verdict(engine, "https://ads.test/a.js", "https://elsewhere.test/", "script", "GET"), VERDICT_BLOCK);
        }
    }

    #[test]
    fn method_rules_match_the_request_method() {
        // From the bundled lists: HEAD probes answered by a redirect, and GET-only rules.
        let engine = engine_for("||ads.test^$xhr,method=head,redirect=noopjs\n||cdn.test/v/$xhr,method=get\n||api.test/log$xhr,method=post");
        let page = "https://page.test/";
        assert!(verdict(&engine, "https://ads.test/probe", page, "xmlhttprequest", "HEAD").starts_with("data:"));
        assert_eq!(verdict(&engine, "https://ads.test/probe", page, "xmlhttprequest", "GET"), "");
        assert_eq!(verdict(&engine, "https://cdn.test/v/1", page, "xmlhttprequest", "GET"), VERDICT_BLOCK);
        assert_eq!(verdict(&engine, "https://cdn.test/v/1", page, "xmlhttprequest", "POST"), "");
        assert_eq!(verdict(&engine, "https://api.test/log", page, "xmlhttprequest", "post"), VERDICT_BLOCK);
        assert_eq!(verdict(&engine, "https://api.test/log", page, "xmlhttprequest", "GET"), "");
    }

    #[test]
    fn generic_hiding_reuses_the_page_exceptions_and_stays_bounded() {
        let engine = engine_for("##.ad\n##.promo\n###banner\nsite.test#@#.promo\n@@||quiet.test^$generichide");
        let hidden = |url: &str| {
            let mut found = hidden_selectors(&engine, url, "ad promo other", "banner");
            found.sort();
            found
        };
        // The answer for each page is the same whether it is computed or remembered.
        for _ in 0..2 {
            assert_eq!(hidden("https://site.test/"), vec!["#banner", ".ad"]);
            assert_eq!(hidden("https://other.test/"), vec!["#banner", ".ad", ".promo"]);
            assert!(hidden("https://quiet.test/").is_empty());
        }
        // The page filters request seeds the same entry, and #fragments reuse it and promote LRU order.
        let url = "https://seeded.test/watch?v=1";
        let seeded = engine.remember(&format!("{url}#t=10"), &engine.engine.url_cosmetic_resources(url));
        assert!(Arc::ptr_eq(&seeded, &engine.page(&format!("{url}#t=20"))));
        for i in 0..PAGES - 1 {
            hidden(&format!("https://p{i}.test/"));
        }
        // Touching the seeded entry promotes it to the front so the next insert does not evict it.
        assert!(Arc::ptr_eq(&seeded, &engine.page(url)));
        hidden("https://overflow.test/");
        assert!(Arc::ptr_eq(&seeded, &engine.page(url)));
        for i in 0..PAGES * 2 {
            hidden(&format!("https://evict{i}.test/"));
        }
        assert_eq!(engine.pages.lock().unwrap().len(), PAGES);
        assert_eq!(hidden("https://site.test/"), vec!["#banner", ".ad"]);
    }

    #[test]
    fn redirect_rule_combines_across_main_and_scoped_engines() {
        let blocker = engine_for(
            "||ads.test/a.js$script\n\
             ||other.test/a.js$script\n\
             ||imp.test/a.js$script,important\n\
             @@||ads.test/allowed.js$script\n\
             @@||imp.test/a.js$script\n\
             *$script,to=ads.test|imp.test,domain=site.test,redirect-rule=noopjs\n\
             ||scoped-block.test/a.js$script,to=scoped-block.test\n\
             ||scoped-block.test/$script,domain=page.test,redirect-rule=noopjs",
        );
        let restored = Blocker::deserialize(&blocker.serialize(), NOOPJS).unwrap();
        for engine in [&blocker, &restored] {
            // Main blocks + scoped $redirect-rule= supplies replacement resource.
            let redirect = verdict(engine, "https://ads.test/a.js", "https://site.test/", "script", "GET");
            assert!(redirect.starts_with("data:application/javascript;base64,"), "expected redirect, got {redirect:?}");
            // Main blocks without matching scoped $to= -> plain block, no redirect.
            assert_eq!(verdict(engine, "https://other.test/a.js", "https://site.test/", "script", "GET"), VERDICT_BLOCK);
            // Scoped $redirect-rule= alone never blocks an unblocked URL.
            assert_eq!(verdict(engine, "https://ads.test/unblocked.js", "https://site.test/", "script", "GET"), "");
            // Exception lifts non-important block + $redirect-rule=.
            assert_eq!(verdict(engine, "https://ads.test/allowed.js", "https://site.test/", "script", "GET"), "");
            // $important block overrides exception and still gets scoped $redirect-rule=.
            let imp_redirect = verdict(engine, "https://imp.test/a.js", "https://site.test/", "script", "GET");
            assert!(imp_redirect.starts_with("data:application/javascript;base64,"), "expected important redirect, got {imp_redirect:?}");
            // Scoped blocks + main $redirect-rule= supplies replacement resource.
            let scoped_redirect = verdict(engine, "https://scoped-block.test/a.js", "https://page.test/", "script", "GET");
            assert!(scoped_redirect.starts_with("data:application/javascript;base64,"), "expected scoped redirect, got {scoped_redirect:?}");
        }
    }

    #[test]
    fn redirect_priority_picks_higher_numeric_priority_across_engines() {
        let resources = r#"[
            {"name":"noopjs","aliases":[],"kind":{"mime":"application/javascript"},"content":"KGZ1bmN0aW9uKCl7fSkoKQ=="},
            {"name":"empty","aliases":[],"kind":{"mime":"text/plain"},"content":""}
        ]"#;
        let compile = |rules: &str| {
            let mut builder = Builder::new(parse_resources(resources));
            builder.add(rules.to_owned(), false);
            builder.finish()
        };
        // Scoped :20 beats main :10; main :20 beats scoped :10; default 0 beats negative -5.
        let rules = "||high-scoped.test/a.js$script,redirect=noopjs:10\n\
             *$script,to=high-scoped.test,domain=site.test,redirect-rule=empty:20\n\
             ||high-main.test/a.js$script,redirect=noopjs:20\n\
             *$script,to=high-main.test,domain=site.test,redirect-rule=empty:10\n\
             ||neg-main.test/a.js$script,redirect=noopjs:-5\n\
             *$script,to=neg-main.test,domain=site.test,redirect-rule=empty";
        let blocker = compile(rules);
        let restored = Blocker::deserialize(&blocker.serialize(), resources).unwrap();
        for engine in [&blocker, &restored] {
            let s1 = verdict(engine, "https://high-scoped.test/a.js", "https://site.test/", "script", "GET");
            assert!(s1.starts_with("data:text/plain;base64,"), "expected scoped :20 empty, got {s1:?}");
            let s2 = verdict(engine, "https://high-main.test/a.js", "https://site.test/", "script", "GET");
            assert!(s2.starts_with("data:application/javascript;base64,"), "expected main :20 noopjs, got {s2:?}");
            let s3 = verdict(engine, "https://neg-main.test/a.js", "https://site.test/", "script", "GET");
            assert!(s3.starts_with("data:text/plain;base64,"), "expected default 0 empty over -5, got {s3:?}");
        }
    }

    #[test]
    fn redirect_priority_is_independent_of_rule_order() {
        let resources = r#"[
            {"name":"noopjs","aliases":[],"kind":{"mime":"application/javascript"},"content":"KGZ1bmN0aW9uKCl7fSkoKQ=="},
            {"name":"empty","aliases":[],"kind":{"mime":"text/plain"},"content":""}
        ]"#;
        let compile = |rules: &str| {
            let mut builder = Builder::new(parse_resources(resources));
            builder.add(rules.to_owned(), false);
            builder.finish()
        };
        let forward = "||both.test/a.js$script,redirect=noopjs:5\n\
             *$script,to=both.test,domain=site.test,redirect-rule=empty:15\n\
             *$script,to=both.test,domain=other.test,redirect-rule=noopjs:25\n\
             *$script,to=both.test,domain=other.test,redirect-rule=empty:15";
        let reversed = forward.lines().rev().collect::<Vec<_>>().join("\n");
        for rules in [forward, &reversed] {
            let engine = compile(rules);
            let win_scoped = verdict(&engine, "https://both.test/a.js", "https://site.test/", "script", "GET");
            assert!(win_scoped.starts_with("data:text/plain;base64,"), "expected :15 empty, got {win_scoped:?}");
            let win_bucket = verdict(&engine, "https://both.test/a.js", "https://other.test/", "script", "GET");
            assert!(win_bucket.starts_with("data:application/javascript;base64,"), "expected :25 noopjs, got {win_bucket:?}");
        }
    }

    #[test]
    fn redirect_exception_survives_priority_ranking_and_cache_restore() {
        let resources = r#"[
            {"name":"noopjs","aliases":[],"kind":{"mime":"application/javascript"},"content":"KGZ1bmN0aW9uKCl7fSkoKQ=="},
            {"name":"empty","aliases":[],"kind":{"mime":"text/plain"},"content":""}
        ]"#;
        let rules = concat!(
            "||ranked.test/a.js$script,important\n",
            "||ranked.test/a.js$script,redirect-rule=noopjs:50\n",
            "||ranked.test/a.js$script,redirect-rule=noopjs:5\n",
            "@@||ranked.test/a.js$script,domain=except.test,redirect-rule=noopjs:50\n",
            "*$script,to=ranked.test,domain=except.test|other.test,redirect-rule=empty:10",
        );
        let mut builder = Builder::new(parse_resources(resources));
        builder.add(rules.to_owned(), false);
        let blocker = builder.finish();
        let restored = Blocker::deserialize(&blocker.serialize(), resources).unwrap();
        for engine in [&blocker, &restored] {
            let without_exception = verdict(engine, "https://ranked.test/a.js", "https://other.test/", "script", "GET");
            assert!(without_exception.starts_with("data:application/javascript;base64,"), "{without_exception:?}");
            let with_exception = verdict(engine, "https://ranked.test/a.js", "https://except.test/", "script", "GET");
            assert!(with_exception.starts_with("data:text/plain;base64,"), "{with_exception:?}");
        }
    }

    #[test]
    fn redirect_important_beats_higher_numeric_priority() {
        let resources = r#"[
            {"name":"noopjs","aliases":[],"kind":{"mime":"application/javascript"},"content":"KGZ1bmN0aW9uKCl7fSkoKQ=="},
            {"name":"empty","aliases":[],"kind":{"mime":"text/plain"},"content":""}
        ]"#;
        let compile = |rules: &str| {
            let mut builder = Builder::new(parse_resources(resources));
            builder.add(rules.to_owned(), false);
            builder.finish()
        };
        // $important (even with default 0 or :5) beats non-$important :50 across either engine.
        let rules = "||imp-main.test/a.js$script,important,redirect=noopjs\n\
             *$script,to=imp-main.test,domain=site.test,redirect-rule=empty:50\n\
             ||imp-scoped.test/a.js$script,redirect=noopjs:50\n\
             *$script,to=imp-scoped.test,domain=site.test,important,redirect-rule=empty:5";
        let blocker = compile(rules);
        let restored = Blocker::deserialize(&blocker.serialize(), resources).unwrap();
        for engine in [&blocker, &restored] {
            let m = verdict(engine, "https://imp-main.test/a.js", "https://site.test/", "script", "GET");
            assert!(m.starts_with("data:application/javascript;base64,"), "expected main $important noopjs over :50, got {m:?}");
            let s = verdict(engine, "https://imp-scoped.test/a.js", "https://site.test/", "script", "GET");
            assert!(s.starts_with("data:text/plain;base64,"), "expected scoped $important:5 empty over :50, got {s:?}");
        }
    }
}
