# Adblock verification

The application uses the Rust engine pinned in `native/adblock-jni/Cargo.lock`
through `RustAdblock` and the JNI bridge in `native/adblock-jni/src/lib.rs`.
The engine and bridge retain their MPL 2.0 terms; see `NOTICE.md`.

Request classification, filter downloads, cache publication, per-tab settings,
redirect resources and page injections must be checked against the current source
and tests. Dated reports under `docs/audit/` describe their recorded source revisions;
they are not a list of changes to apply again.

CI runs unit tests, lint, debug and minified release builds, and APK content audits.
The package audit checks retired resources, namespace residue and agreement between
reviewed source assets and packaged files. It does not measure blocking performance
or determine authorship.

Validate the released APK across Android TV, Google TV and compatible TV boxes: legitimate playback and downloads,
blocking on/off, per-site exceptions, offline startup after list updates, D-pad
focus and renderer recovery. Record device, WebView provider, APK/source SHA,
page conditions, load times and app/renderer memory before comparing results.
Previous device measurements remain evidence only for their measured builds and conditions.

## Rule updates and budgets

HTTP validators track downloaded text, not compiled rules. The compiled cache
records the generation of its ordered text and trust flags. A later HTTP 304
retries a generation that failed to compile, and the previous rules stay active
meanwhile. If the cache is unusable, saved text rebuilds it without network access.
Sub-list composition enforces the same per-list limit as recovery
and shares a combined budget across subscriptions.

The two AdGuard lists are the builds uBlock Origin subscribes to in its
[assets.json](https://github.com/gorhill/uBlock/blob/master/assets/assets.json), with
their source repository as mirror. They are optional: not bundled, last in the shared
budget, and their absence never holds back the other seven. Reasons and measurements are in the 2026-12-26
section of `REGRESSION_POLICY.md`.

The default lists are refreshed daily; Quick fixes alone can be revalidated
after eight hours. No fetch is scheduled in the background. Changing blocking
globally applies to new requests immediately; reloading to clear an existing
document's styles and scriptlets is an explicit choice.

The VIRO4 container holds the generic exceptions and the hostname tables; its engine
payload is DAT v11. Rules that block a whole hostname (`||host^`, alone or
with `$third-party`, `$popup`, `$all` or `$document`) are more than half of the default network rules. `hosts.rs` keeps each one as a
64-bit number and reports a match to the engine as an already matched rule, so
exceptions, `$important` and redirects are still decided there.
The bridge reads the main section into an owned buffer and transfers it
to the engine, which can use aligned data directly. Earlier DAT versions
require rebuilding from saved rules.

## Filter syntax and upstream

- The pinned engine is **adblock-rust 0.14.0**; the APK includes a generated
  license inventory for the Android build graph, with runtime and build entries
  labeled separately. The source version comes from Cargo.lock, not from a
  second version string in the notice.
- [Hostname anchors](https://github.com/brave/adblock-rust/pull/783) now check later
  occurrences after a partial label match. `hostname_boundary.rs` covers both cases.
- New windows are matched by the main engine through the
  [native popup type](https://github.com/brave/adblock-rust/pull/759), stable
  since 0.14.0. The bridge renames `$popunder`, which the engine does not know,
  to `$popup`. Untyped rules do not apply to popups; `$all` rules do. A
  popup-only exception never changes document filtering.
- Scoped rules preserve precedence across the main and auxiliary engines.
  The parser routes lines in one pass and shares one redirect/scriptlet
  resource table across the native engines of a generation.
- Chrome WebView does not expose the response-rewriting surface of an extension.
  The bridge returns allow/block/local replacement, not rewritten URLs, modified
  CSP or response headers. It does not apply HTML filters or every uBO scriptlet.
  The dedicated YouTube script also covers `get_watch`, which the lists clean with
  `$replace`. List scriptlets run on YouTube beside it and can be turned off in
  Settings; no blanket blocking or speed claim
  follows from a passing build.

- Subresource rules use the requesting frame's site, taken from the `Referer` that
  [WebView adds to intercepted requests](https://github.com/chromium/chromium/blob/main/android_webview/browser/network_service/aw_proxying_url_loader_factory.cc).
  A request without a web Referer uses the tab's page. A cross-origin stylesheet is the
  Referer of its own images and fonts, so those are matched against the stylesheet's site.
- The bridge keeps valid uBlock Origin syntax that adblock-rust 0.14.0 rejects: generic
  `#@#selector` exceptions, `reason=`, the `_` separator and scriptlet arguments with an
  unmatched quote.

## Upstream review, 2026-12-26

The default lists (uAssets `master` of that date, EasyList files of the bundled baseline)
hold 171,709 rules after `!#if`. Leaving out `$denyallow=`, which `scoped.rs` handles,
adblock-rust rejected 567 of them before this change and 454 after it. The rest need
response bodies, response headers, the server's IP address or URL rewriting
(`##^`, `replace=`, `header=`, `ipaddress=`, `removeparam=`, `urlskip=`), which
WebView interception does not provide, or are malformed.

Of the 10,144 scriptlet rules, three name a scriptlet that is not implemented:
`mpegdash-prune`, `zee-media-video` and `fingerprint2`, one rule each.

Unreleased upstream work, not adopted:

- adblock-rust `fix/hostkeys` and `fix/network-domain-collisions` compare the hostname
  after a hash match, so a crafted hostname cannot receive another site's rules.
- adblock-rust `replace_option` parses `$replace`, which needs response bodies.
- uBlock Origin 1.78.3 betas change its extension matcher and static network engine.

## DOM regression coverage

`scripts/test-page-filters.cjs` covers frames moved out of a consumed `DocumentFragment`,
preserving legitimate same-origin frames and skipping inaccessible cross-origin frames.
Clipboard copy/cut checks the selected substring of a focused input or textarea, with
document selection as fallback; partial selections and `excludeMatches` remain covered.
These are deterministic fixtures, not physical WebView validation.

DOM behavior: https://dom.spec.whatwg.org/#concept-node-insert
Text selections: https://html.spec.whatwg.org/multipage/form-control-infrastructure.html#textFieldSelection

## WebView and uBlock Origin review, 2026-11-28

In uBlock Origin 1.77.4 the DOM surveyor queues a scan when work is pending,
deduplicates nodes and queries new names in batches. VireoBrowserTV already splits
subtree walks into bounded slices and caches native request verdicts per rule
generation. The local surveyor now reads each changed element once per observer
delivery and schedules a timer only for queued roots or previously unseen names.
Duplicate notifications cannot exhaust the 256-root queue.

In the synthetic regression, 100 attribute records for one element require one
class read instead of 100. The bridge still receives one lookup for the new class
and ID. Initialization and a later delivery containing only known names each go
from one queued timer to zero. The fixture also checks that a duplicate at 256
queued roots avoids a document walk while a 257th distinct root still triggers
the bounded fallback. These counts describe work in the fixture.

uBlock Origin can stop surveying after five minutes and 256 consecutive misses.
VireoBrowserTV keeps its observer active so advertisements added later in long-lived
pages can still be found. The extension captures requests through
`webRequest`. Android WebView exposes interception callbacks with different
coverage, including callback delivery only for the initial URL of a redirect.
The extension's network path is therefore outside this port.

The existing async WebView startup, single live tab, renderer recovery and
memory-pressure cache eviction remain the baseline. Measure cold and warm
navigation, renderer and host PSS, and DOM activity on the same WebView provider
before attributing any end-to-end speed or memory change. Speculative loading
would also need an origin policy and a joint app-plus-renderer memory budget.

- [uBlock Origin 1.77.4 DOM surveyor](https://github.com/gorhill/uBlock/blob/1.77.4/src/js/contentscript.js)
- [uBlock Origin 1.77.4 network interception](https://github.com/gorhill/uBlock/blob/1.77.4/src/js/traffic.js)
- [Android WebView interception contract](https://developer.android.com/reference/android/webkit/WebViewClient#shouldInterceptRequest(android.webkit.WebView,%20android.webkit.WebResourceRequest))
- [Android WebView startup](https://developer.android.com/develop/ui/views/layout/webapps/optimize-webview-startup)
- [Android WebView memory](https://developer.android.com/develop/ui/views/layout/webapps/manage-webview-memory)
- [Android WebView speculative loading](https://developer.android.com/develop/ui/views/layout/webapps/speculative-loading)
