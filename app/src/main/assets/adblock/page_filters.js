// VireoBrowserTV page filters: element hiding and scriptlets for the current frame.
//
// Registered at document start in every frame. The native engine (adblock-rust) decides which
// rules apply to this URL; scriptlet invocations come back as JSON markers produced by our own
// resource templates, so nothing here uses eval() and page CSP cannot block it. The scriptlets
// below are written for VireoBrowserTV from the behaviour documented in the uBlock Origin wiki
// ("Resources Library"); they accept the same names and arguments as the filter lists.
(function applyPageFilters(attempt, bridge, json) {
    'use strict';
    // Capture the browser's bridge and remove it from the page's global scope, so page scripts can
    // neither detect the browser by it nor query the filter engine. Retries reuse the capture.
    bridge = bridge || window.VireoBrowserTVApp;
    // Native JSON functions, before the page or a scriptlet can wrap them. Retries reuse them too.
    json = json || { parse: JSON.parse, stringify: JSON.stringify };
    try { delete window.VireoBrowserTVApp; } catch (_) {}
    var shared = __VIREO_SHARED__;
    if (shared.pageFilters) return;
    // The download channel of generic_injects.js leaves the page's global scope too.
    if (window.VireoDownload) {
        shared.download = window.VireoDownload;
        try { delete window.VireoDownload; } catch (_) {}
    }
    if (!bridge || typeof bridge.pageFilters !== 'function') return;
    var href = String(location.href);
    if (!/^https?:/.test(href)) return;
    // Tell the browser once that the user is watching media here: popups opened from then on must
    // not replace the player. Muted autoplay (ads, previews) and short clips do not count. Media
    // events do not bubble, so listen in the capture phase.
    if (!shared.mediaTracking && typeof bridge.mediaStarted === 'function' && typeof document.addEventListener === 'function') {
        shared.mediaTracking = true;
        var onMedia = function (event) {
            var media = event && event.target;
            if (!media || media.paused || media.muted || media.volume === 0) return;
            var duration = media.duration;
            if (typeof duration === 'number' && isFinite(duration) && duration < 30) return;
            document.removeEventListener('playing', onMedia, true);
            document.removeEventListener('volumechange', onMedia, true);
            try { bridge.mediaStarted(); } catch (_) {}
        };
        document.addEventListener('playing', onMedia, true);
        document.addEventListener('volumechange', onMedia, true);
    }
    var data;
    try { data = JSON.parse(bridge.pageFilters(href) || '{}'); } catch (_) { return; }
    if (!data || typeof data !== 'object') return;
    if (data.pending === true) {
        // Only an explicit pending response is retried. One timer per document, bounded
        // to twelve retries (about 36 s); a valid empty result is final.
        if (attempt < 12) {
            shared.pageFilters = 'waiting';
            setTimeout(function () {
                shared.pageFilters = '';
                applyPageFilters(attempt + 1, bridge, json);
            }, Math.min(100 * Math.pow(2, attempt), 5000));
        }
        return;
    }
    shared.pageFilters = 'ready';
    var parseJson = json.parse, stringifyJson = json.stringify;
    var Reflect_ = window.Reflect, Proxy_ = window.Proxy;
    var defineProperty = Object.defineProperty, getOwnPropertyDescriptor = Object.getOwnPropertyDescriptor;
    var magic = 'e' + Math.floor(Math.random() * 1e9).toString(36);
    var noopFunc = function () {};

    // ---- helpers -------------------------------------------------------------------------

    function escapeRegex(text) { return text.replace(/[.*+?^${}()|[\]\\]/g, '\\$&'); }

    /** '' matches everything; /re/flags is a regex; anything else is a literal substring. */
    function toRegex(arg, extraFlags) {
        if (arg === undefined || arg === null || arg === '') return /^/;
        var match = /^\/(.+)\/([dgimsuy]*)$/.exec(arg);
        if (match) {
            try { return new RegExp(match[1], (match[2].replace('g', '') + (extraFlags || ''))); } catch (_) { return /(?!)/; }
        }
        return new RegExp(escapeRegex(String(arg)), extraFlags || '');
    }

    /** Like toRegex, with uBO's leading "!" negation. */
    function matcher(arg) {
        var not = false;
        if (typeof arg === 'string' && arg.charAt(0) === '!') { not = true; arg = arg.slice(1); }
        var re = toRegex(arg);
        return function (text) { return re.test(String(text)) !== not; };
    }

    var cloak = shared.cloak;

    function wrapFunction(owner, name, handler) {
        var original = owner && owner[name];
        if (typeof original !== 'function' || !Proxy_ || !Reflect_) return;
        try { owner[name] = cloak(new Proxy_(original, { apply: handler }), original); } catch (_) {}
    }

    /** The same for one side ('get' or 'set') of an accessor property. */
    function wrapAccessor(owner, name, side, handler) {
        var descriptor = owner && getOwnPropertyDescriptor(owner, name);
        var original = descriptor && descriptor[side];
        if (!original || !Proxy_ || !Reflect_) return;
        try {
            descriptor[side] = cloak(new Proxy_(original, { apply: handler }), original);
            defineProperty(owner, name, descriptor);
        } catch (_) {}
    }

    // Constructed sheets are not inline styles: page CSP cannot block them. A page that assigns
    // document.adoptedStyleSheets replaces the whole list, so the hiding sheets are kept in it; and a
    // page that reads it only finds its own, because the text of ours names every rule in use.
    // The browser's own accessors are taken before any page script can replace them.
    var ownSheets = [], pageSheets = [], sheetsView = null;
    var nativeSheets = window.Document && getOwnPropertyDescriptor(Document.prototype, 'adoptedStyleSheets');
    var Sheet = typeof CSSStyleSheet === 'function' && 'adoptedStyleSheets' in document ? CSSStyleSheet : null;
    var insertRule = Sheet && Sheet.prototype.insertRule;
    function setPageSheets(sheets) {
        // The native setter checks the values: when it throws, nothing changes here either.
        nativeSheets.set.call(document, sheets.concat(ownSheets));
        pageSheets.length = 0;
        for (var i = 0; i < sheets.length; i++) pageSheets[i] = sheets[i];
    }
    function guardSheets() {
        if (sheetsView || !nativeSheets || !nativeSheets.set || !Proxy_ || !Reflect_) return;
        pageSheets = Array.from(nativeSheets.get.call(document));
        // As in the browser's own list: push() and splice() work, there are no gaps, only the last
        // entry can be deleted and it cannot be frozen.
        var traps = {
            set: function (target, key, value) { return traps.defineProperty(target, key, { value: value }); },
            preventExtensions: function () { return false; },
            defineProperty: function (target, key, descriptor) {
                var next = target.slice();
                if (key === 'length') {
                    if (!(descriptor.value <= target.length)) return false;
                    if (descriptor.value === target.length) return true;
                    next.length = descriptor.value;
                } else if (typeof key === 'string' && /^\d+$/.test(key)) {
                    if (Number(key) > target.length || !('value' in descriptor)) return false;
                    next[key] = descriptor.value;
                } else {
                    if (getOwnPropertyDescriptor(target, key) || Object.keys(descriptor).length > 1) return Reflect_.defineProperty(target, key, descriptor);
                    target[key] = descriptor.value;
                    return true;
                }
                setPageSheets(next);
                return true;
            },
            deleteProperty: function (target, key) {
                if (typeof key !== 'string' || !/^\d+$/.test(key)) return Reflect_.deleteProperty(target, key);
                if (Number(key) >= target.length) return true;
                if (Number(key) !== target.length - 1) return false;
                setPageSheets(target.slice(0, -1));
                return true;
            }
        };
        sheetsView = new Proxy_(pageSheets, traps);
        wrapAccessor(Document.prototype, 'adoptedStyleSheets', 'get', function (target, self, args) {
            return self === document ? sheetsView : Reflect_.apply(target, self, args);
        });
        wrapAccessor(Document.prototype, 'adoptedStyleSheets', 'set', function (target, self, args) {
            if (self !== document || !args[0] || typeof args[0][Symbol.iterator] !== 'function') return Reflect_.apply(target, self, args);
            setPageSheets(Array.from(args[0]));
        });
    }
    function adopt(sheet) {
        guardSheets();
        ownSheets.push(sheet);
        if (sheetsView) setPageSheets(pageSheets.slice());
        else document.adoptedStyleSheets = document.adoptedStyleSheets.concat([sheet]);
    }

    function stringOf(value) {
        try { return typeof value === 'function' ? Function.prototype.toString.call(value) : String(value); } catch (_) { return ''; }
    }

    var errorFilterInstalled = false;
    function abort() {
        if (!errorFilterInstalled && typeof window.addEventListener === 'function') {
            errorFilterInstalled = true;
            window.addEventListener('error', function (event) {
                if (event && typeof event.message === 'string' && event.message.indexOf(magic) !== -1) {
                    event.preventDefault();
                    event.stopImmediatePropagation();
                }
            }, true);
        }
        throw new ReferenceError(magic);
    }

    function normalizeChain(chain) { return String(chain || '').replace(/^window\./, ''); }

    /** Objects and functions from any frame (instanceof fails across realms). */
    function isObjectLike(value) {
        return value !== null && (typeof value === 'object' || typeof value === 'function');
    }

    /**
     * Applies [leaf] to the last property of [chain], waiting for missing intermediate objects
     * to be assigned (scripts often create them later).
     */
    function trapChain(owner, chain, leaf) {
        var dot = chain.indexOf('.');
        if (dot === -1) { leaf(owner, chain); return; }
        var prop = chain.slice(0, dot), rest = chain.slice(dot + 1);
        var current = owner[prop];
        if (isObjectLike(current)) {
            trapChain(current, rest, leaf);
            return;
        }
        var descriptor = getOwnPropertyDescriptor(owner, prop);
        if (descriptor && descriptor.configurable === false) return;
        try {
            defineProperty(owner, prop, {
                configurable: true,
                get: function () { return current; },
                set: function (value) {
                    current = value;
                    if (isObjectLike(value)) trapChain(value, rest, leaf);
                }
            });
        } catch (_) {}
    }

    var constants = {
        'undefined': function () { return undefined; },
        'false': function () { return false; },
        'true': function () { return true; },
        'null': function () { return null; },
        "''": function () { return ''; },
        '""': function () { return ''; },
        'emptyStr': function () { return ''; },
        'emptyArr': function () { return []; },
        '[]': function () { return []; },
        'emptyObj': function () { return {}; },
        '{}': function () { return {}; },
        'noopFunc': function () { return function () {}; },
        'trueFunc': function () { return function () { return true; }; },
        'falseFunc': function () { return function () { return false; }; },
        'throwFunc': function () { return function () { throw new Error(); }; },
        'noopCallbackFunc': function () { return function () { return function () {}; }; },
        'noopPromiseResolve': function () { return function () { return Promise.resolve(); }; },
        'noopPromiseReject': function () { return function () { return Promise.reject(); }; },
        'yes': function () { return 'yes'; }, 'no': function () { return 'no'; },
        'on': function () { return 'on'; }, 'off': function () { return 'off'; },
        'accept': function () { return 'accept'; }, 'reject': function () { return 'reject'; },
        'ok': function () { return 'ok'; }
    };

    /** uBO set-constant values; returns {value} or null for an unsupported literal. */
    function constant(raw) {
        if (raw === undefined) return null;
        if (Object.prototype.hasOwnProperty.call(constants, raw)) return { value: constants[raw]() };
        if (/^-?\d+$/.test(raw)) {
            var n = parseInt(raw, 10);
            if (Math.abs(n) <= 0x7FFF) return { value: n };
        }
        return null;
    }

    function scriptText(element) {
        if (!element) return '';
        var text = element.textContent || '';
        if (text.trim() !== '') return text;
        var src = element.src || '';
        var match = /^data:[^,]*,(.+)$/.exec(src.trim());
        if (!match) return '';
        try { return /;base64,/.test(src) ? atob(match[1]) : decodeURIComponent(match[1]); } catch (_) { return ''; }
    }

    function onReady(fn) {
        if (document.readyState === 'loading') document.addEventListener('DOMContentLoaded', fn, { once: true });
        else fn();
    }

    // Most frames (ads, embeds, ordinary pages) get no scriptlet. The library below is only
    // built (about 70 closures and their state) when the engine sent at least one call; its body
    // keeps the enclosing indentation so the history of each scriptlet stays readable.
    function installScriptlets() {
    // ---- scriptlets ----------------------------------------------------------------------

    var scriptlets = {};

    scriptlets['set-constant'] = function (chain, rawValue) {
        chain = normalizeChain(chain);
        var parsed = constant(rawValue);
        if (!chain || !parsed) return;
        var value = parsed.value;
        function mismatched(v) {
            return v !== undefined && v !== null && value !== undefined && value !== null && typeof v !== typeof value;
        }
        trapChain(window, chain, function (owner, prop) {
            var descriptor = getOwnPropertyDescriptor(owner, prop);
            if (descriptor && 'value' in descriptor && mismatched(descriptor.value)) return;
            if (descriptor && descriptor.configurable === false) {
                try { owner[prop] = value; } catch (_) {}
                return;
            }
            var getter = descriptor && descriptor.get, setter = descriptor && descriptor.set;
            try {
                defineProperty(owner, prop, {
                    configurable: true,
                    get: function () { if (getter) { try { getter.call(this); } catch (_) {} } return value; },
                    set: function (v) { if (setter) { try { setter.call(this, v); } catch (_) {} } }
                });
            } catch (_) {}
        });
    };

    scriptlets['abort-on-property-read'] = function (chain) {
        chain = normalizeChain(chain);
        if (!chain) return;
        trapChain(window, chain, function (owner, prop) {
            try { defineProperty(owner, prop, { configurable: true, get: abort, set: noopFunc }); } catch (_) {}
        });
    };

    scriptlets['abort-on-property-write'] = function (chain) {
        chain = normalizeChain(chain);
        if (!chain) return;
        trapChain(window, chain, function (owner, prop) {
            var value = owner[prop];
            try {
                defineProperty(owner, prop, {
                    configurable: true,
                    get: function () { return value; },
                    set: function () { abort(); }
                });
            } catch (_) {}
        });
    };

    scriptlets['abort-current-script'] = function (chain, needle, context) {
        chain = normalizeChain(chain);
        if (!chain) return;
        var reNeedle = toRegex(needle), reContext = toRegex(context);
        var thisScript = document.currentScript;
        function check() {
            var element = document.currentScript;
            if (!element || element === thisScript || element.tagName !== 'SCRIPT') return;
            if (context && !reContext.test(element.src || '')) return;
            if (!reNeedle.test(scriptText(element))) return;
            abort();
        }
        trapChain(window, chain, function (owner, prop) {
            var descriptor = getOwnPropertyDescriptor(owner, prop);
            if (descriptor && descriptor.configurable === false) return;
            var value = owner[prop];
            var getter = descriptor && descriptor.get, setter = descriptor && descriptor.set;
            try {
                defineProperty(owner, prop, {
                    configurable: true,
                    get: function () { check(); return getter ? getter.call(this) : value; },
                    set: function (v) { check(); if (setter) setter.call(this, v); else value = v; }
                });
            } catch (_) {}
        });
    };

    scriptlets['abort-on-stack-trace'] = function (chain, needle) {
        chain = normalizeChain(chain);
        if (!chain) return;
        var re;
        if (needle === 'inlineScript') re = new RegExp(escapeRegex(href.split('#')[0]) + ':\\d+:\\d+');
        else if (needle === 'injectedScript') re = /<anonymous>/;
        else re = toRegex(needle);
        function check() {
            var stack = '';
            try { stack = String(new Error().stack); } catch (_) {}
            if (re.test(stack.split('\n').slice(2).join('\n'))) abort();
        }
        trapChain(window, chain, function (owner, prop) {
            var value = owner[prop];
            try {
                defineProperty(owner, prop, {
                    configurable: true,
                    get: function () { check(); return value; },
                    set: function (v) { check(); value = v; }
                });
            } catch (_) {}
        });
    };

    function timerDefuser(name) {
        return function (needle, delay) {
            var matches = matcher(needle);
            var delayNot = typeof delay === 'string' && delay.charAt(0) === '!';
            var wanted = delay ? parseInt(delayNot ? delay.slice(1) : delay, 10) : NaN;
            wrapFunction(window, name, function (target, self, args) {
                var callback = stringOf(args[0]);
                var actualDelay = args[1] | 0;
                var delayOk = isNaN(wanted) || ((actualDelay === wanted) !== delayNot);
                if (delayOk && matches(callback)) args[0] = noopFunc;
                return Reflect_.apply(target, self, args);
            });
        };
    }
    scriptlets['no-setTimeout-if'] = timerDefuser('setTimeout');
    scriptlets['no-setInterval-if'] = timerDefuser('setInterval');

    function timerBooster(name) {
        return function (needle, delay, boost) {
            var re = toRegex(needle);
            var wanted = delay === '*' ? -1 : (delay ? parseInt(delay, 10) : 1000);
            var factor = parseFloat(boost);
            if (isNaN(factor)) factor = 0.05;
            factor = Math.min(50, Math.max(0.001, factor));
            wrapFunction(window, name, function (target, self, args) {
                if ((wanted === -1 || (args[1] | 0) === wanted) && re.test(stringOf(args[0]))) {
                    args[1] = (args[1] | 0) * factor;
                }
                return Reflect_.apply(target, self, args);
            });
        };
    }
    scriptlets['nano-setInterval-booster'] = timerBooster('setInterval');
    scriptlets['nano-setTimeout-booster'] = timerBooster('setTimeout');

    scriptlets['addEventListener-defuser'] = function (type, pattern) {
        var reType = toRegex(type), reHandler = toRegex(pattern);
        var selector = namedArgs([].slice.call(arguments, 2)).elements;
        function defuse(target, self, args) {
            if (selector) {
                var matched = false;
                try { matched = self && typeof self.matches === 'function' && self.matches(selector); } catch (_) {}
                if (!matched) return Reflect_.apply(target, self, args);
            }
            var handler = args[1];
            var text = stringOf(handler && typeof handler === 'object' ? handler.handleEvent : handler);
            if (reType.test(String(args[0])) && reHandler.test(text)) return undefined;
            return Reflect_.apply(target, self, args);
        }
        var proto = window.EventTarget && EventTarget.prototype;
        wrapFunction(proto, 'addEventListener', defuse);
    };

    function decoyElement() {
        return { style: {}, setAttribute: noopFunc, getAttribute: function () { return null; },
            appendChild: noopFunc, removeChild: noopFunc, addEventListener: noopFunc, removeEventListener: noopFunc };
    }

    function decoyWindow(url, delay) {
        var closed = false, href2 = url ? String(url) : 'about:blank';
        var loc = {
            get href() { return href2; },
            set href(v) { href2 = String(v); },
            assign: function (v) { href2 = String(v); },
            replace: function (v) { href2 = String(v); },
            reload: noopFunc,
            toString: function () { return href2; }
        };
        var doc = {
            write: noopFunc, writeln: noopFunc, open: function () { return doc; }, close: noopFunc,
            createElement: decoyElement, createTextNode: function () { return {}; },
            getElementById: function () { return null; }, querySelector: function () { return null; },
            querySelectorAll: function () { return []; },
            body: decoyElement(), head: decoyElement(), documentElement: decoyElement(),
            readyState: 'complete', addEventListener: noopFunc, removeEventListener: noopFunc
        };
        var fake = {
            get closed() { return closed; },
            close: function () { closed = true; },
            focus: noopFunc, blur: noopFunc, postMessage: noopFunc, stop: noopFunc, print: noopFunc,
            moveTo: noopFunc, resizeTo: noopFunc, scrollTo: noopFunc,
            opener: window, name: '', length: 0, frames: [],
            navigator: window.navigator, screen: window.screen,
            history: { back: noopFunc, forward: noopFunc, go: noopFunc, pushState: noopFunc, replaceState: noopFunc },
            get location() { return loc; },
            set location(v) { href2 = String(v); },
            document: doc,
            addEventListener: noopFunc, removeEventListener: noopFunc, dispatchEvent: function () { return true; }
        };
        fake.window = fake; fake.self = fake; fake.top = fake;
        var secs = parseInt(delay, 10);
        if (secs > 0) setTimeout(function () { closed = true; }, secs * 1000);
        return fake;
    }

    scriptlets['no-window-open-if'] = function (pattern, delay) {
        var matches = matcher(pattern);
        wrapFunction(window, 'open', function (target, self, args) {
            if (matches([].slice.call(args).join(' '))) return decoyWindow(args[0], delay);
            return Reflect_.apply(target, self, args);
        });
    };

    // Pages that enforce Trusted Types (YouTube) reject a plain string as a script's text.
    var scriptPolicy = null;
    function setNodeText(node, text) {
        var types = window.trustedTypes;
        if (String(node.nodeName).toLowerCase() === 'script' && types && typeof types.getPropertyType === 'function' &&
            types.getPropertyType('script', 'textContent') === 'TrustedScript') {
            try {
                scriptPolicy = scriptPolicy || types.createPolicy(magic, { createScript: function (s) { return s; } });
                text = scriptPolicy.createScript(text);
            } catch (_) {} // The page's CSP names its allowed policies: the plain text may still be accepted.
        }
        try { node.textContent = text; } catch (_) {}
    }

    function nodeTextRewriter(nodeName, pattern, replacement, extra) {
        var name = String(nodeName || '').toLowerCase();
        if (!name) return;
        var re = toRegex(pattern), global = toRegex(pattern, 'g');
        var named = namedArgs(extra || []);
        var includes = (named.includes || named.condition) ? toRegex(named.includes || named.condition) : null;
        var excludes = named.excludes ? toRegex(named.excludes) : null;
        function handle(node) {
            if (!node) return;
            if (String(node.nodeName || '').toLowerCase() === name) {
                var text = node.textContent;
                if (text && (!includes || includes.test(text)) && !(excludes && excludes.test(text)) && re.test(text)) {
                    setNodeText(node, replacement === null ? '' : text.replace(global, replacement));
                }
            }
            if (typeof node.querySelectorAll === 'function') {
                var children;
                try { children = node.querySelectorAll(name); } catch (_) { children = []; }
                for (var k = 0; k < children.length; k++) handle(children[k]);
            }
        }
        onReady(function () { selectAll(name).forEach(handle); });
        if (typeof MutationObserver !== 'function') return;
        new MutationObserver(function (mutations) {
            for (var i = 0; i < mutations.length; i++) {
                var added = mutations[i].addedNodes;
                for (var j = 0; j < added.length; j++) handle(added[j]);
            }
        }).observe(document, { childList: true, subtree: true });
    }
    scriptlets['remove-node-text'] = function (nodeName, pattern) {
        nodeTextRewriter(nodeName, pattern, null, [].slice.call(arguments, 2));
    };
    scriptlets['replace-node-text'] = function (nodeName, pattern, replacement) {
        nodeTextRewriter(nodeName, pattern, replacement === undefined ? '' : String(replacement), [].slice.call(arguments, 3));
    };

    /** uBO propsToMatch: "url:/re/ method:POST" or a bare URL pattern. */
    function requestMatcher(props) {
        if (props === undefined || props === '' || props === '*') return function () { return true; };
        var tests = [];
        String(props).split(/\s+/).forEach(function (token) {
            if (!token) return;
            var colon = token.indexOf(':');
            var key = 'url', value = token;
            if (colon > 0 && /^[a-zA-Z]+$/.test(token.slice(0, colon))) { key = token.slice(0, colon); value = token.slice(colon + 1); }
            tests.push({ key: key, re: toRegex(value) });
        });
        return function (details) {
            for (var i = 0; i < tests.length; i++) {
                if (!tests[i].re.test(String(details[tests[i].key] === undefined ? '' : details[tests[i].key]))) return false;
            }
            return true;
        };
    }

    var warBodies = {
        'noop.json': '{}', 'noopjson': '{}',
        'noop.js': '(function(){})();', 'noopjs': '(function(){})();',
        'googlesyndication_adsbygoogle.js': '(function(){})();',
        'googletagservices_gpt.js': '(function(){})();',
        'doubleclick_instream_ad_status.js': 'window.google_ad_status = 1;\n',
        'noop-vast2.xml': '<?xml version="1.0" encoding="UTF-8"?><VAST version="2.0"></VAST>',
        'noop-vast3.xml': '<?xml version="1.0" encoding="UTF-8"?><VAST version="3.0"></VAST>',
        'noop-vast4.xml': '<?xml version="1.0" encoding="UTF-8"?><VAST version="4.0"></VAST>',
        'noop-vmap1.xml': '<?xml version="1.0" encoding="UTF-8"?><vmap:VMAP xmlns:vmap="http://www.iab.net/videosuite/vmap" version="1.0"></vmap:VMAP>',
        'noop-vmap1.0.xml': '<?xml version="1.0" encoding="UTF-8"?><vmap:VMAP xmlns:vmap="http://www.iab.net/videosuite/vmap" version="1.0"></vmap:VMAP>'
    };

    function responseBody(kind, trusted) {
        if (!kind) return '';
        if (kind === 'emptyObj' || kind === '{}') return '{}';
        if (kind === 'emptyArr' || kind === '[]') return '[]';
        if (kind === 'true' || kind === 'false') return kind;
        var lenMatch = /^length:(\d+)(?:-(\d+))?$/.exec(kind);
        if (lenMatch) {
            var min = parseInt(lenMatch[1], 10), max = lenMatch[2] ? parseInt(lenMatch[2], 10) : min;
            var size = Math.min(131072, Math.max(0, min + Math.floor(Math.random() * (Math.max(min, max) - min + 1))));
            return new Array(size + 1).join('a');
        }
        if (typeof kind === 'string' && kind.indexOf('war:') === 0) {
            var name = kind.slice(4);
            return Object.prototype.hasOwnProperty.call(warBodies, name) ? warBodies[name] : null;
        }
        return trusted ? String(kind) : '';
    }

    function fetchStubber(trusted) {
        return function (props, body) {
            var matches = requestMatcher(props);
            wrapFunction(window, 'fetch', function (target, self, args) {
                var input = args[0], init = args[1] || {};
                var details = { url: '', method: 'GET' };
                try {
                    if (input && typeof input === 'object' && 'url' in input) {
                        details.url = input.url;
                        details.method = input.method || 'GET';
                        if (input.mode) details.mode = String(input.mode);
                        if (input.credentials) details.credentials = String(input.credentials);
                        if (input.redirect) details.redirect = String(input.redirect);
                        if (input.cache) details.cache = String(input.cache);
                    } else details.url = String(input);
                    if (init.method) details.method = String(init.method);
                    if (init.body !== undefined) details.body = String(init.body);
                    if (init.mode) details.mode = String(init.mode);
                    if (init.credentials) details.credentials = String(init.credentials);
                    if (init.redirect) details.redirect = String(init.redirect);
                    if (init.cache) details.cache = String(init.cache);
                } catch (_) {}
                if (matches(details) && typeof Response === 'function') {
                    var text = responseBody(body, trusted);
                    if (text !== null) return Promise.resolve(new Response(text, { status: 200, statusText: 'OK' }));
                }
                return Reflect_.apply(target, self, args);
            });
        };
    }
    scriptlets['no-fetch-if'] = fetchStubber(false);
    scriptlets['trusted-prevent-fetch'] = fetchStubber(true);

    function xhrStubber(trusted) {
        return function (props, body) {
            var matches = requestMatcher(props);
            var proto = window.XMLHttpRequest && XMLHttpRequest.prototype;
            if (!proto) return;
            var pending = new WeakMap();
            wrapFunction(proto, 'open', function (target, self, args) {
                var details = { method: String(args[0] || 'GET'), url: String(args[1] || '') };
                if (matches(details)) pending.set(self, true); else pending.delete(self);
                return Reflect_.apply(target, self, args);
            });
            wrapFunction(proto, 'send', function (target, self, args) {
                if (!pending.has(self)) return Reflect_.apply(target, self, args);
                var text = responseBody(body, trusted);
                if (text === null) return Reflect_.apply(target, self, args);
                try {
                    defineProperty(self, 'readyState', { value: 4, configurable: true });
                    defineProperty(self, 'status', { value: 200, configurable: true });
                    defineProperty(self, 'statusText', { value: 'OK', configurable: true });
                    defineProperty(self, 'responseText', { value: text, configurable: true });
                    defineProperty(self, 'response', { value: text, configurable: true });
                } catch (_) {}
                setTimeout(function () {
                    ['readystatechange', 'load', 'loadend'].forEach(function (type) {
                        try { self.dispatchEvent(new Event(type)); } catch (_) {}
                    });
                }, 1);
                return undefined;
            });
        };
    }
    scriptlets['no-xhr-if'] = xhrStubber(false);
    scriptlets['trusted-prevent-xhr'] = xhrStubber(true);

    function evalDefuser(needle) {
        var re = toRegex(needle);
        wrapFunction(window, 'eval', function (target, self, args) {
            if (re.test(String(args[0]))) return undefined;
            return Reflect_.apply(target, self, args);
        });
    }
    scriptlets['noeval-if'] = evalDefuser;
    scriptlets['noeval'] = function () { evalDefuser(''); };

    /** Dot paths with "[]" or "*" for any array element / property. */
    function walkPath(root, path, remove) {
        var parts = path.split('.');
        function walk(node, index, remove) {
            if (node === null || typeof node !== 'object') return false;
            var key = parts[index], last = index === parts.length - 1, found = false;
            // uBO "[-]" and "{-}": remove each array item or property that contains the rest of the path.
            if (key === '[-]' || key === '{-}') {
                if (last || (key === '[-]') !== Array.isArray(node)) return false;
                Object.keys(node).reverse().forEach(function (name) {
                    if (!walk(node[name], index + 1, false)) return;
                    found = true;
                    if (!remove) return;
                    if (key === '[-]') node.splice(name, 1); else delete node[name];
                });
                return found;
            }
            if (key === '[]' || key === '*') {
                var keys = Object.keys(node);
                for (var i = 0; i < keys.length; i++) {
                    if (last) { found = true; if (remove) delete node[keys[i]]; }
                    else if (walk(node[keys[i]], index + 1, remove)) found = true;
                }
                return found;
            }
            if (!Object.prototype.hasOwnProperty.call(node, key)) return false;
            if (last) { if (remove) delete node[key]; return true; }
            return walk(node[key], index + 1, remove);
        }
        return walk(root, 0, remove);
    }

    function pruner(prunePaths, requiredPaths) {
        var prune = String(prunePaths || '').split(/\s+/).filter(Boolean);
        var required = String(requiredPaths || '').split(/\s+/).filter(Boolean);
        return function (value) {
            if (!prune.length || value === null || typeof value !== 'object') return value;
            for (var i = 0; i < required.length; i++) if (!walkPath(value, required[i], false)) return value;
            for (var j = 0; j < prune.length; j++) walkPath(value, prune[j], true);
            return value;
        };
    }

    scriptlets['json-prune'] = function (prunePaths, requiredPaths) {
        var prune = pruner(prunePaths, requiredPaths);
        wrapFunction(JSON, 'parse', function (target, self, args) {
            return prune(Reflect_.apply(target, self, args));
        });
        if (window.Response) {
            wrapFunction(Response.prototype, 'json', function (target, self, args) {
                return Reflect_.apply(target, self, args).then(prune);
            });
        }
    };

    function domCleaner(attribute, fn) {
        return function (names, selector, behavior) {
            var list = String(names || '').split('|').map(function (s) { return s.trim(); }).filter(Boolean);
            if (!list.length) return;
            var query = selector || list.map(function (n) { return attribute ? '[' + n + ']' : '.' + n; }).join(',');
            function run() {
                var nodes;
                try { nodes = document.querySelectorAll(query); } catch (_) { return; }
                for (var i = 0; i < nodes.length; i++) for (var k = 0; k < list.length; k++) fn(nodes[i], list[k]);
            }
            var stay = String(behavior || '').indexOf('stay') !== -1;
            if (String(behavior || '').indexOf('asap') !== -1) run();
            onReady(function () {
                run();
                if (stay && typeof MutationObserver === 'function') {
                    var queued = false;
                    new MutationObserver(function () {
                        if (queued) return;
                        queued = true;
                        setTimeout(function () { queued = false; run(); }, 50);
                    }).observe(document.documentElement, { childList: true, subtree: true, attributes: true,
                        attributeFilter: attribute ? list : ['class'] });
                }
            });
        };
    }
    scriptlets['remove-attr'] = domCleaner(true, function (node, name) { node.removeAttribute(name); });
    scriptlets['remove-class'] = domCleaner(false, function (node, name) { node.classList.remove(name); });

    scriptlets['nowebrtc'] = function () {
        var Fake = function () {};
        Fake.prototype = {
            close: noopFunc, createDataChannel: function () { return { close: noopFunc, send: noopFunc }; },
            createOffer: function () { return Promise.reject(new Error('WebRTC disabled')); },
            addEventListener: noopFunc, removeEventListener: noopFunc, setLocalDescription: noopFunc,
            setRemoteDescription: noopFunc
        };
        ['RTCPeerConnection', 'webkitRTCPeerConnection'].forEach(function (name) {
            if (window[name]) { try { window[name] = Fake; } catch (_) {} }
        });
    };

    var safeValues = /^(?:true|false|yes|no|y|n|on|off|ok|accept|accepted|reject|rejected|allow|allowed|deny|denied|necessary|required|hide|hidden|essential|nonessential|checked|unchecked|forbidden|forever|-?\d{1,5}|)$/i;

    scriptlets['set-cookie'] = function (name, value, path) {
        if (!name || value === undefined || !safeValues.test(value)) return;
        var cookie = encodeURIComponent(name) + '=' + encodeURIComponent(value);
        if (document.cookie.split(/;\s*/).indexOf(cookie) !== -1) return;
        document.cookie = cookie + '; path=' + (path === 'none' ? location.pathname : '/') + '; max-age=31536000';
    };

    scriptlets['set-local-storage-item'] = function (key, value) {
        if (!key || value === undefined) return;
        try {
            if (value === '$remove$') { localStorage.removeItem(key); return; }
            var mapped = { 'emptyArr': '[]', 'emptyObj': '{}', 'undefined': 'undefined', 'null': 'null', "''": '' };
            var text = Object.prototype.hasOwnProperty.call(mapped, value) ? mapped[value] : value;
            if (!safeValues.test(text) && text !== '[]' && text !== '{}' && text !== 'undefined' && text !== 'null') return;
            localStorage.setItem(key, text);
        } catch (_) {}
    };

    scriptlets['popads-dummy'] = function () {
        try { delete window.PopAds; delete window.popns; } catch (_) {}
        try { defineProperty(window, 'PopAds', { value: {} }); defineProperty(window, 'popns', { value: {} }); } catch (_) {}
    };

    /** FuckAdBlock / BlockAdBlock detectors always report "not detected". */
    function detectorStub() {
        var stub = {
            setOption: function () { return stub; }, check: function () { return false; },
            emitEvent: function () { return stub; }, clearEvent: noopFunc,
            onDetected: function () { return stub; },
            onNotDetected: function (fn) { if (typeof fn === 'function') setTimeout(fn, 1); return stub; }
        };
        return stub;
    }
    scriptlets['nofab'] = function () {
        var Ctor = function () { return detectorStub(); };
        ['FuckAdBlock', 'BlockAdBlock', 'SniffAdBlock'].forEach(function (name) {
            try { defineProperty(window, name, { value: Ctor, configurable: true }); } catch (_) {}
        });
        ['fuckAdBlock', 'blockAdBlock', 'sniffAdBlock'].forEach(function (name) {
            try { defineProperty(window, name, { value: detectorStub(), configurable: true }); } catch (_) {}
        });
    };
    scriptlets['nobab'] = scriptlets['nofab'];

    // ---- response rewriting shared by the *-response, xml-prune and m3u-prune scriptlets ----

    /** uBO vararg pairs after the positional arguments: ["propsToMatch", "url:/x/", ...]. */
    function namedArgs(list) {
        var out = {};
        for (var i = 0; i + 1 < list.length; i += 2) out[list[i]] = list[i + 1];
        return out;
    }

    var fetchRewriters = [], xhrRewriters = [];
    function requestDetails(input, init) {
        var details = { url: '', method: 'GET' };
        try {
            if (input && typeof input === 'object' && 'url' in input) { details.url = input.url; details.method = input.method || 'GET'; }
            else details.url = String(input);
            if (init && init.method) details.method = String(init.method);
        } catch (_) {}
        return details;
    }
    /** Applies the rewriters whose request matcher accepts [details]; null when none applies. */
    function rewrite(list, details, text) {
        var out = text, touched = false;
        for (var i = 0; i < list.length; i++) {
            if (!list[i].matches(details)) continue;
            touched = true;
            try { out = list[i].text(out); } catch (_) {}
        }
        return touched ? out : null;
    }
    var fetchHooked = false;
    function hookFetch() {
        if (fetchHooked || typeof window.fetch !== 'function' || typeof Response !== 'function') return;
        fetchHooked = true;
        wrapFunction(window, 'fetch', function (target, self, args) {
            var details = requestDetails(args[0], args[1]);
            var applies = fetchRewriters.some(function (r) { return r.matches(details); });
            var promise = Reflect_.apply(target, self, args);
            if (!applies) return promise;
            return promise.then(function (response) {
                // Only text bodies (JSON, XML/VAST, playlists): never buffer video segments.
                var type = (response.headers && response.headers.get('content-type')) || '';
                var length = parseInt((response.headers && response.headers.get('content-length')) || '0', 10);
                if ((type && !/json|xml|text|javascript|mpegurl|vtt/i.test(type)) || length > 8388608) return response;
                return response.clone().text().then(function (text) {
                    var out = rewrite(fetchRewriters, details, text);
                    if (out === null || out === text) return response;
                    var replaced = new Response(out, { status: response.status, statusText: response.statusText, headers: response.headers });
                    ['url', 'type', 'redirected'].forEach(function (key) {
                        try { defineProperty(replaced, key, { value: response[key] }); } catch (_) {}
                    });
                    return replaced;
                }, function () { return response; });
            });
        });
    }
    var xhrHooked = false;
    function hookXhr() {
        var proto = window.XMLHttpRequest && XMLHttpRequest.prototype;
        if (xhrHooked || !proto) return;
        var textDescriptor = getOwnPropertyDescriptor(proto, 'responseText');
        var responseDescriptor = getOwnPropertyDescriptor(proto, 'response');
        if (!textDescriptor || !responseDescriptor || !textDescriptor.get || !responseDescriptor.get) return;
        xhrHooked = true;
        var requests = new WeakMap(), results = new WeakMap();
        wrapFunction(proto, 'open', function (target, self, args) {
            var details = { method: String(args[0] || 'GET'), url: String(args[1] || '') };
            if (xhrRewriters.some(function (r) { return r.matches(details); })) requests.set(self, details);
            else requests.delete(self);
            results.delete(self);
            return Reflect_.apply(target, self, args);
        });
        function rewritten(xhr, raw) {
            var details = requests.get(xhr);
            if (!details || xhr.readyState !== 4) return raw;
            var cached = results.get(xhr);
            if (cached && cached.raw === raw) return cached.out;
            var out;
            if (typeof raw === 'string') out = rewrite(xhrRewriters, details, raw);
            else if (raw !== null && typeof raw === 'object' && xhr.responseType === 'json') {
                var text = rewrite(xhrRewriters, details, stringifyJson(raw));
                try { out = text === null ? null : parseJson(text); } catch (_) { out = null; }
            } else out = null;
            if (out === null) out = raw;
            results.set(xhr, { raw: raw, out: out });
            return out;
        }
        wrapAccessor(proto, 'responseText', 'get', function (target, self) {
            return rewritten(self, Reflect_.apply(target, self, []));
        });
        wrapAccessor(proto, 'response', 'get', function (target, self) {
            var raw = Reflect_.apply(target, self, []), type = self.responseType;
            return type === '' || type === 'text' || type === 'json' ? rewritten(self, raw) : raw;
        });
    }
    function addRewriter(where, matches, text) {
        var rewriter = { matches: matches, text: text };
        if (where !== 'xhr') { fetchRewriters.push(rewriter); hookFetch(); }
        if (where !== 'fetch') { xhrRewriters.push(rewriter); hookXhr(); }
    }
    function jsonTextPruner(prunePaths, requiredPaths) {
        var prune = pruner(prunePaths, requiredPaths);
        return function (text) {
            var value;
            // Not the page's JSON.parse: json-prune may have wrapped it, and an already pruned
            // value would look unchanged and return the original text.
            try { value = parseJson(text); } catch (_) { return text; }
            var before = stringifyJson(value);
            var after = stringifyJson(prune(value));
            return after === before ? text : after;
        };
    }
    function jsonPruneResponse(where) {
        return function (prunePaths, requiredPaths) {
            var props = namedArgs([].slice.call(arguments, 2)).propsToMatch;
            addRewriter(where, requestMatcher(props), jsonTextPruner(prunePaths, requiredPaths));
        };
    }
    scriptlets['json-prune-fetch-response'] = jsonPruneResponse('fetch');
    scriptlets['json-prune-xhr-response'] = jsonPruneResponse('xhr');

    // ---- json-edit: uBO JSON path queries ------------------------------------------------

    /**
     * Compiles a query in the uBO "json-edit" syntax: steps ".key", "..key" (any depth), ".*",
     * "./regex/", "[key,'key',0,-1]", "[*]" and "[?filter]" / "[?!filter]", where a filter is a
     * path relative to the candidate, optionally compared with == != < <= > >= ^= $= *= and a
     * JSON or 'quoted' operand, or matched with =/regex/i. The query may end with "=json"
     * (assign), "+=json" (merge) or "=repl({...})"; without one the matches are removed.
     * A "v2:" prefix makes filters test the children of objects, not the object itself.
     * Returns null for malformed or unsupported queries (such as "=call(...)").
     */
    function compileQuery(source) {
        var q = String(source || ''), pos = 0, v2 = false;
        if (q.indexOf('v2:') === 0) { v2 = true; q = q.slice(3); }
        function fail() { throw 0; }
        function quoted(end) {
            var out = '';
            for (pos++; pos < q.length; pos++) {
                var c = q.charAt(pos);
                if (c === '\\' && q.charAt(pos + 1) === end) { out += end; pos++; continue; }
                if (c === end) { pos++; return out; }
                out += c;
            }
            fail();
        }
        function name() {
            if (q.charAt(pos) === '/') {
                try { return new RegExp(quoted('/')); } catch (_) { fail(); }
            }
            var match = /^(?:\*|[A-Za-z_$][\w$]*)/.exec(q.slice(pos));
            if (!match) fail();
            pos += match[0].length;
            return match[0];
        }
        function bracket(deep) {
            if (q.substr(pos, 2) === '[?') {
                pos += 2;
                var not = q.charAt(pos) === '!';
                if (not) pos++;
                var filter = condition();
                if (q.charAt(pos++) !== ']') fail();
                return { deep: deep, filter: filter, not: not };
            }
            if (q.substr(pos, 3) === '[*]') { pos += 3; return { deep: deep, keys: '*' }; }
            var keys = [];
            pos++;
            for (;;) {
                while (q.charAt(pos) === ' ') pos++;
                var c = q.charAt(pos), index;
                if (c === '"' || c === "'") keys.push(quoted(c));
                else if ((index = /^-?\d+/.exec(q.slice(pos)))) { keys.push(parseInt(index[0], 10)); pos += index[0].length; }
                else if (!v2 && c && c !== ']' && c !== ',') keys.push(name());
                else fail();
                while (q.charAt(pos) === ' ') pos++;
                if (q.charAt(pos) === ',') { pos++; continue; }
                if (q.charAt(pos++) !== ']') fail();
                return { deep: deep, keys: keys.length === 1 ? keys[0] : keys };
            }
        }
        function steps() {
            var list = [];
            if (q.charAt(pos) === '$' || q.charAt(pos) === '@') pos++;
            for (;;) {
                var c = q.charAt(pos);
                if (c === '.') {
                    var deep = q.charAt(pos + 1) === '.';
                    pos += deep ? 2 : 1;
                    if (q.charAt(pos) === '[') { if (!deep) fail(); list.push(bracket(true)); }
                    else list.push({ deep: deep, keys: name() });
                } else if (c === '[') list.push(bracket(false));
                else return list;
            }
        }
        function condition() {
            var path = steps(), rest = q.slice(pos), match;
            if (rest.indexOf('=/') === 0) {
                pos += 1;
                var pattern = quoted('/'), flags = q.charAt(pos) === 'i' ? 'i' : '';
                if (flags) pos++;
                try { return { path: path, op: 're', value: new RegExp(pattern, flags) }; } catch (_) { fail(); }
            }
            if (!(match = /^\s*([!=^$*]=|[<>]=?)\s*/.exec(rest))) return { path: path };
            pos += match[0].length;
            if (q.charAt(pos) === "'") return { path: path, op: match[1], value: quoted("'") };
            var end = q.indexOf(']', pos);
            if (end < 0) fail();
            var value;
            try { value = parseJson(q.slice(pos, end)); } catch (_) { fail(); }
            pos = end;
            return { path: path, op: match[1], value: value };
        }
        var compiled;
        try {
            compiled = { steps: steps(), v2: v2 };
            var tail = q.slice(pos), body = null;
            if (tail === '') compiled.mode = 'remove';
            else if (/^=repl\(.*\)$/.test(tail)) { compiled.mode = 'repl'; body = tail.slice(6, -1); }
            else if (tail.indexOf('+=') === 0) { compiled.mode = 'merge'; body = tail.slice(2); }
            else if (tail.charAt(0) === '=' && !/^=[a-z]+\(/.test(tail)) { compiled.mode = 'assign'; body = tail.slice(1); }
            else return null;
            if (body !== null) compiled.value = parseJson(body);
        } catch (_) { return null; }
        // "$+={...}" edits the root itself; removing the root is meaningless.
        if (!compiled.steps.length && compiled.mode === 'remove') return null;
        if (compiled.mode === 'repl') {
            var r = compiled.value;
            try {
                compiled.re = r && typeof r.regex === 'string' ? new RegExp(r.regex, r.flags || '')
                    : r && typeof r.pattern === 'string' ? new RegExp(escapeRegex(r.pattern)) : null;
            } catch (_) { compiled.re = null; }
            if (!compiled.re || typeof r.replacement !== 'string') return null;
        }
        compiled.assigns = compiled.mode !== 'remove';
        compiled.apply = function (root) { return applyQuery(compiled, root); };
        return compiled;
    }

    function own(node, key) {
        return Object.prototype.hasOwnProperty.call(node, key);
    }

    /** Every {node, key} below [value] (any depth); each object is visited once. */
    function descendants(value) {
        var out = [], stack = [value], seen = typeof Set === 'function' ? new Set() : null;
        while (stack.length) {
            var node = stack.pop();
            if (node === null || typeof node !== 'object' || (seen && seen.has(node))) continue;
            if (seen) seen.add(node);
            var keys = Array.isArray(node) ? node.map(function (_, i) { return i; }) : Object.keys(node);
            for (var i = 0; i < keys.length; i++) {
                out.push({ node: node, key: keys[i] });
                stack.push(node[keys[i]]);
            }
        }
        return out;
    }

    function childKeys(node, keys) {
        if (node === null || typeof node !== 'object') return [];
        if (Array.isArray(keys)) {
            return keys.reduce(function (all, key) { return all.concat(childKeys(node, key)); }, []);
        }
        if (keys === '*') return Array.isArray(node) ? node.map(function (_, i) { return i; }) : Object.keys(node);
        if (keys instanceof RegExp) return Object.keys(node).filter(function (key) { return keys.test(key); });
        if (typeof keys === 'number') {
            if (!Array.isArray(node)) return [];
            keys = keys < 0 ? node.length + keys : keys;
        }
        return own(node, keys) ? [keys] : [];
    }

    function passes(filter, value) {
        var found = runSteps(filter.path, [{ node: { $: value }, key: '$' }], false);
        if (!filter.op) return found.length > 0;
        return found.some(function (match) {
            var v = match.node[match.key];
            switch (filter.op) {
                case '==': return v === filter.value;
                case '!=': return v !== filter.value;
                case '<': return v < filter.value;
                case '<=': return v <= filter.value;
                case '>': return v > filter.value;
                case '>=': return v >= filter.value;
                case '^=': return String(v).indexOf(filter.value) === 0;
                case '$=': var s = String(v), t = String(filter.value); return s.length >= t.length && s.slice(s.length - t.length) === t;
                case '*=': return String(v).indexOf(filter.value) !== -1;
                case 're': return filter.value.test(String(v));
            }
            return false;
        });
    }

    function runSteps(list, matches, v2) {
        for (var s = 0; s < list.length && matches.length; s++) {
            var step = list[s], next = [];
            matches.forEach(function (match) {
                var value = match.node[match.key];
                if (step.filter) {
                    var candidates = step.deep ? descendants(value)
                        : v2 || Array.isArray(value) ? childKeys(value, '*').map(function (key) { return { node: value, key: key }; })
                        : value !== null && typeof value === 'object' ? [match] : [];
                    candidates.forEach(function (candidate) {
                        if (passes(step.filter, candidate.node[candidate.key]) !== step.not) next.push(candidate);
                    });
                    return;
                }
                childKeys(value, step.keys).forEach(function (key) { next.push({ node: value, key: key }); });
                if (!step.deep) return;
                descendants(value).forEach(function (entry) {
                    var inner = entry.node[entry.key];
                    childKeys(inner, step.keys).forEach(function (key) { next.push({ node: inner, key: key }); });
                });
            });
            matches = next;
        }
        return matches;
    }

    /** Edits [root] in place; returns the (possibly replaced) root, or undefined without a match. */
    function applyQuery(query, root) {
        var holder = { $: root };
        var matches = runSteps(query.steps, [{ node: holder, key: '$' }], query.v2);
        if (!matches.length) return undefined;
        var done = typeof Map === 'function' ? new Map() : null;
        var removals;
        for (var i = matches.length - 1; i >= 0; i--) {
            var node = matches[i].node, key = matches[i].key;
            if (done) {
                var keys = done.get(node);
                if (!keys) done.set(node, keys = new Set());
                if (keys.has(key)) continue;
                keys.add(key);
            }
            var value = query.value;
            if (query.mode === 'remove') {
                if (Array.isArray(node) && typeof key === 'number') {
                    if (!removals) removals = [];
                    removals.push({node: node, key: key});
                }
                else delete node[key];
            } else if (query.mode === 'assign') {
                node[key] = typeof value === 'string' ? value.replace('${now}', String(Date.now())) : value;
            } else if (query.mode === 'merge') {
                var target = node[key];
                if (!isObjectLike(target) || !isObjectLike(value)) continue;
                if (Array.isArray(target)) Array.prototype.push.apply(target, Array.isArray(value) ? value : [value]);
                else Object.keys(value).forEach(function (k) { target[k] = value[k]; });
            } else if (query.mode === 'repl' && typeof node[key] === 'string') {
                node[key] = node[key].replace(query.re, value.replacement);
            }
        }
        // Query order is arbitrary. Remove higher indices first so earlier splices cannot
        // change the identity of later matches, including repeated or negative indices.
        if (removals) {
            removals.sort(function (a, b) { return b.key - a.key; });
            removals.forEach(function (entry) { entry.node.splice(entry.key, 1); });
        }
        return holder.$;
    }

    /** Untrusted variants may only remove: assignments come from the trusted-* names. */
    function jsonQuery(source, trusted) {
        var query = compileQuery(source);
        return query && (trusted || !query.assigns) ? query : null;
    }

    function jsonEdit(trusted) {
        return function (source) {
            var query = jsonQuery(source, trusted);
            var matches = namedArgs([].slice.call(arguments, 1)).matches;
            var test = matches ? toRegex(matches) : null;
            if (!query) return;
            wrapFunction(JSON, 'parse', function (target, self, args) {
                var value = Reflect_.apply(target, self, args);
                if (test && !test.test(String(args[0]))) return value;
                var edited = query.apply(value);
                return edited === undefined ? value : edited;
            });
        };
    }
    scriptlets['json-edit'] = jsonEdit(false);
    scriptlets['trusted-json-edit'] = jsonEdit(true);

    function jsonTextEditor(query) {
        return function (text) {
            var value;
            try { value = parseJson(text); } catch (_) { return text; }
            if (value === null || typeof value !== 'object') return text;
            var edited = query.apply(value);
            return edited === undefined ? text : stringifyJson(edited);
        };
    }
    function jsonEditResponse(where, trusted) {
        return function (source) {
            var query = jsonQuery(source, trusted);
            if (!query) return;
            var props = namedArgs([].slice.call(arguments, 1)).propsToMatch;
            addRewriter(where, requestMatcher(props), jsonTextEditor(query));
        };
    }
    scriptlets['json-edit-fetch-response'] = jsonEditResponse('fetch', false);
    scriptlets['trusted-json-edit-fetch-response'] = jsonEditResponse('fetch', true);
    scriptlets['json-edit-xhr-response'] = jsonEditResponse('xhr', false);
    scriptlets['trusted-json-edit-xhr-response'] = jsonEditResponse('xhr', true);

    /** JSON Lines: each line (or the part captured by jsonExtract) is edited on its own. */
    scriptlets['jsonl-edit-xhr-response'] = function (source) {
        var query = jsonQuery(source, false);
        if (!query) return;
        var named = namedArgs([].slice.call(arguments, 1));
        var extract = /^(.*)$/;
        if (named.jsonExtract) { try { extract = new RegExp(named.jsonExtract); } catch (_) { return; } }
        var edit = jsonTextEditor(query);
        addRewriter('xhr', requestMatcher(named.propsToMatch), function (text) {
            var separator = /\r\n/.test(text) ? '\r\n' : '\n';
            return text.split(/\r?\n/).map(function (line) {
                var match = extract.exec(line);
                if (!match || match[1] === undefined) return line;
                var start = line.indexOf(match[1], match.index);
                return line.slice(0, start) + edit(match[1]) + line.slice(start + match[1].length);
            }).join(separator);
        });
    };

    /** Edits a copy of argument [position] before [path] runs. */
    scriptlets['trusted-edit-inbound-object'] = function (path, position, source) {
        var target = path && resolveMethod(path);
        var query = jsonQuery(source, true);
        var index = parseInt(position, 10);
        if (!target || !query || isNaN(index)) return;
        wrapFunction(target.owner, target.name, function (fn, self, args) {
            var at = index < 0 ? args.length + index : index;
            if (at >= 0 && at < args.length && args[at] !== null && typeof args[at] === 'object') {
                var copy;
                try { copy = parseJson(stringifyJson(args[at])); } catch (_) {}
                var edited = copy && typeof copy === 'object' ? query.apply(copy) : undefined;
                if (edited !== undefined) args[at] = edited;
            }
            return Reflect_.apply(fn, self, args);
        });
    };

    /** Edits the object assigned to [chain] (in place), now and on every later assignment. */
    scriptlets['edit-object-on-setter'] = function (chain, source) {
        chain = normalizeChain(chain);
        var query = jsonQuery(source, false);
        if (!chain || !query) return;
        trapChain(window, chain, function (owner, prop) {
            var descriptor = getOwnPropertyDescriptor(owner, prop);
            if (descriptor && descriptor.configurable === false) return;
            var current = owner[prop];
            if (isObjectLike(current)) query.apply(current);
            try {
                defineProperty(owner, prop, {
                    configurable: true,
                    get: function () { return current; },
                    set: function (value) { current = value; if (isObjectLike(value)) query.apply(value); }
                });
            } catch (_) {}
        });
    };

    function textReplacer(pattern, replacement) {
        if (pattern === undefined || pattern === '') return null;
        var all = pattern === '*';
        var re = all ? null : toRegex(pattern, 'g');
        var value = replacement === undefined ? '' : String(replacement);
        return function (text) { return all ? value : text.replace(re, value); };
    }
    function replaceResponse(where) {
        return function (pattern, replacement, props) {
            var replace = textReplacer(pattern, replacement);
            if (replace) addRewriter(where, requestMatcher(props), replace);
        };
    }
    scriptlets['trusted-replace-xhr-response'] = replaceResponse('xhr');
    scriptlets['trusted-replace-fetch-response'] = replaceResponse('fetch');

    /** Removes XML nodes (VAST/VMAP ads) matching a CSS selector or xpath(...) expression. */
    scriptlets['xml-prune'] = function (selector, selectorCheck, urlPattern) {
        if (!selector || typeof DOMParser !== 'function' || typeof XMLSerializer !== 'function') return;
        var urlMatches = toRegex(urlPattern);
        function query(doc, expr) {
            var xpath = /^xpath\((.+)\)$/.exec(expr);
            if (!xpath) { try { return Array.from(doc.querySelectorAll(expr)); } catch (_) { return []; } }
            var out = [];
            try {
                var result = doc.evaluate(xpath[1], doc, null, 7, null);
                for (var i = 0; i < result.snapshotLength; i++) out.push(result.snapshotItem(i));
            } catch (_) {}
            return out;
        }
        addRewriter('both', function (details) { return urlMatches.test(details.url); }, function (text) {
            if (!/^\s*</.test(text)) return text;
            var doc = new DOMParser().parseFromString(text, 'text/xml');
            if (doc.querySelector('parsererror')) return text;
            if (selectorCheck && !query(doc, selectorCheck).length) return text;
            var nodes = query(doc, selector);
            if (!nodes.length) return text;
            nodes.forEach(function (node) {
                if (node.nodeType === 2 && node.ownerElement) node.ownerElement.removeAttribute(node.name);
                else if (node.parentNode) node.parentNode.removeChild(node);
            });
            return new XMLSerializer().serializeToString(doc);
        });
    };

    /** Removes ad segments from HLS playlists (a matching line and the URI that follows it). */
    scriptlets['m3u-prune'] = function (m3uPattern, urlPattern) {
        if (!m3uPattern) return;
        var urlMatches = toRegex(urlPattern);
        var isRegex = /^\/.+\/[a-z]*$/.test(m3uPattern);
        var re = toRegex(m3uPattern, isRegex ? 'gm' : '');
        addRewriter('both', function (details) { return urlMatches.test(details.url); }, function (text) {
            if (text.indexOf('#EXTM3U') === -1) return text;
            if (isRegex && /\\n|\[\\s/.test(m3uPattern)) return text.replace(re, '');
            var lines = text.split('\n'), out = [];
            for (var i = 0; i < lines.length; i++) {
                if (!re.test(lines[i])) { out.push(lines[i]); continue; }
                // A dropped #EXTINF takes its segment URI with it.
                if (/^#EXTINF/.test(lines[i]) && i + 1 < lines.length && !/^#/.test(lines[i + 1])) i++;
            }
            return out.join('\n');
        });
    };

    // ---- values, storage, cookies -------------------------------------------------------

    /** Values of the trusted-* scriptlets: uBO constants, numbers, "json:" or plain JSON, else text. */
    function trustedValue(raw) {
        var parsed = constant(raw);
        if (parsed) return parsed;
        if (raw === undefined) return null;
        var text = String(raw);
        if (/^-?\d+(\.\d+)?$/.test(text)) return { value: parseFloat(text) };
        if (text.indexOf('json:') === 0) text = text.slice(5);
        try { return { value: JSON.parse(text) }; } catch (_) {}
        return { value: String(raw) };
    }
    scriptlets['trusted-set-constant'] = function (chain, rawValue) {
        chain = normalizeChain(chain);
        var parsed = trustedValue(rawValue);
        if (!chain || !parsed) return;
        var value = parsed.value;
        trapChain(window, chain, function (owner, prop) {
            try {
                defineProperty(owner, prop, { configurable: true, get: function () { return value; }, set: noopFunc });
            } catch (_) { try { owner[prop] = value; } catch (__) {} }
        });
    };

    function dynamicValue(text) {
        if (text === '$now$') return String(Date.now());
        if (text === '$currentDate$') return new Date().toISOString();
        if (text === '$currentISODate$') return new Date().toISOString();
        return text;
    }
    function storageSetter(storageName, trusted) {
        return function (key, value) {
            if (!key || value === undefined) return;
            var storage;
            try { storage = window[storageName]; } catch (_) { return; }
            if (!storage) return;
            try {
                if (value === '$remove$') { storage.removeItem(key); return; }
                var mapped = { 'emptyArr': '[]', 'emptyObj': '{}', 'undefined': 'undefined', 'null': 'null', "''": '' };
                var text = Object.prototype.hasOwnProperty.call(mapped, value) ? mapped[value] : dynamicValue(String(value));
                if (!trusted && !safeValues.test(text) && text !== '[]' && text !== '{}' && text !== 'undefined' && text !== 'null') return;
                storage.setItem(key, text);
            } catch (_) {}
        };
    }
    scriptlets['set-session-storage-item'] = storageSetter('sessionStorage', false);
    scriptlets['trusted-set-session-storage-item'] = storageSetter('sessionStorage', true);
    scriptlets['trusted-set-local-storage-item'] = storageSetter('localStorage', true);

    function writeCookie(name, value, maxAgeSeconds, path) {
        var cookie = encodeURIComponent(name) + '=' + value + '; path=' + (path === 'none' ? location.pathname : (path || '/'));
        if (maxAgeSeconds) cookie += '; max-age=' + maxAgeSeconds;
        document.cookie = cookie;
    }
    scriptlets['trusted-set-cookie'] = function (name, value, offsetSeconds, path) {
        if (!name || value === undefined) return;
        var text = dynamicValue(String(value));
        var maxAge = parseInt(offsetSeconds, 10);
        try { writeCookie(name, encodeURIComponent(text), isNaN(maxAge) ? 31536000 : maxAge, path); } catch (_) {}
    };
    function cookieReload(setter) {
        return function (name, value, offsetSeconds, path) {
            if (!name || value === undefined) return;
            var pair = encodeURIComponent(name) + '=' + encodeURIComponent(dynamicValue(String(value)));
            function present() { return (document.cookie || '').split(/;\s*/).indexOf(pair) !== -1; }
            if (present()) return;
            scriptlets[setter](name, value, offsetSeconds, path);
            // Reload once: only when the cookie really changed, so this can never loop.
            if (present()) { try { location.reload(); } catch (_) {} }
        };
    }
    scriptlets['trusted-set-cookie-reload'] = cookieReload('trusted-set-cookie');
    scriptlets['set-cookie-reload'] = cookieReload('set-cookie');
    scriptlets['remove-cookie'] = function (needle) {
        var matches = matcher(needle || '');
        function clear() {
            String(document.cookie || '').split(';').forEach(function (pair) {
                var name = pair.split('=')[0].trim();
                var decoded = name;
                try { decoded = decodeURIComponent(name); } catch (_) {} // A stray "%" is a valid name.
                if (!name || !matches(decoded)) return;
                var host = location.hostname, parts = host.split('.');
                var domains = [''];
                for (var i = 0; i < parts.length - 1; i++) domains.push('; domain=.' + parts.slice(i).join('.'));
                domains.forEach(function (domain) {
                    ['/', location.pathname].forEach(function (path) {
                        try { document.cookie = name + '=; max-age=0; path=' + path + domain; } catch (_) {}
                    });
                });
            });
        }
        clear();
        onReady(clear);
        if (typeof window.addEventListener === 'function') window.addEventListener('beforeunload', clear);
    };

    // ---- DOM helpers ---------------------------------------------------------------------

    /** Runs [fn] now, when the DOM is ready and (throttled) on later DOM changes. */
    function onDomChanges(fn, attributes) {
        fn();
        onReady(function () {
            fn();
            if (typeof MutationObserver !== 'function' || !document.documentElement) return;
            var pending = false;
            var options = { childList: true, subtree: true };
            if (attributes) { options.attributes = true; options.attributeFilter = attributes; }
            new MutationObserver(function () {
                if (pending) return;
                pending = true;
                setTimeout(function () { pending = false; fn(); }, 100);
            }).observe(document.documentElement, options);
        });
    }
    function selectAll(selector) {
        try { return Array.from(document.querySelectorAll(selector)); } catch (_) { return []; }
    }

    var safeAttributeValue = /^(?:|true|false|-?\d+|\[[a-zA-Z0-9_-]+\])$/;
    function attrSetter(trusted) {
        return function (selector, attribute, value) {
            if (!selector || !attribute || /^on/i.test(attribute)) return;
            var text = value === undefined ? '' : String(value);
            if (!trusted && !safeAttributeValue.test(text)) return;
            var copyFrom = /^\[([a-zA-Z0-9_-]+)\]$/.exec(text);
            onDomChanges(function () {
                selectAll(selector).forEach(function (el) {
                    var next = copyFrom ? el.getAttribute(copyFrom[1]) : text;
                    if (next !== null && el.getAttribute(attribute) !== next) el.setAttribute(attribute, next);
                });
            }, copyFrom ? [copyFrom[1]] : [attribute]);
        };
    }
    scriptlets['set-attr'] = attrSetter(false);
    scriptlets['trusted-set-attr'] = attrSetter(true);

    /** Links whose real destination sits in their text, an attribute or a query parameter. */
    scriptlets['href-sanitizer'] = function (selector, source) {
        if (!selector) return;
        var from = source || 'text';
        function destination(el) {
            var value = null;
            if (from === 'text') value = (el.textContent || '').trim();
            else if (/^\[.+\]$/.test(from)) value = el.getAttribute(from.slice(1, -1));
            else if (from.charAt(0) === '?') {
                try { value = new URL(el.href, location.href).searchParams.get(from.slice(1)); } catch (_) {}
            }
            if (!value) return null;
            try {
                var url = new URL(value, location.href);
                return /^https?:$/.test(url.protocol) ? url.href : null;
            } catch (_) { return null; }
        }
        onDomChanges(function () {
            selectAll(selector).forEach(function (el) {
                var target = destination(el);
                if (target && el.href !== target) el.setAttribute('href', target);
            });
        }, ['href']);
    };

    scriptlets['refresh-defuser'] = function () {
        onDomChanges(function () {
            selectAll('meta[http-equiv="refresh" i]').forEach(function (meta) {
                if (meta.parentNode) meta.parentNode.removeChild(meta);
            });
        });
    };

    scriptlets['disable-newtab-links'] = function () {
        if (typeof document.addEventListener !== 'function') return;
        document.addEventListener('click', function (event) {
            var el = event.target;
            while (el && el.tagName !== 'A') el = el.parentElement;
            if (el && el.getAttribute && el.getAttribute('target') && el.getAttribute('target') !== '_self') {
                event.preventDefault();
                event.stopPropagation();
            }
        }, true);
    };

    scriptlets['window-close-if'] = function (needle) {
        if (matcher(needle || '')(location.href)) {
            try { window.close(); } catch (_) {}
        }
    };

    scriptlets['alert-buster'] = function () {
        wrapFunction(window, 'alert', noopFunc);
    };

    scriptlets['no-requestAnimationFrame-if'] = function (needle) {
        var matches = matcher(needle || '');
        wrapFunction(window, 'requestAnimationFrame', function (target, self, args) {
            if (matches(stringOf(args[0]))) args[0] = noopFunc;
            return Reflect_.apply(target, self, args);
        });
    };

    scriptlets['prevent-canvas'] = function (contextType) {
        var matches = matcher(contextType || '');
        var proto = window.HTMLCanvasElement && HTMLCanvasElement.prototype;
        wrapFunction(proto, 'getContext', function (target, self, args) {
            if (matches(args[0])) return null;
            return Reflect_.apply(target, self, args);
        });
    };

    scriptlets['prevent-innerHTML'] = function (selector, pattern) {
        var re = toRegex(pattern);
        wrapAccessor(window.Element && Element.prototype, 'innerHTML', 'set', function (target, self, args) {
            var selected = true;
            if (selector) { try { selected = self.matches(selector); } catch (_) { selected = false; } }
            if (selected && re.test(String(args[0]))) return;
            Reflect_.apply(target, self, args);
        });
    };

    // ---- method and argument overrides ---------------------------------------------------

    /** Owner object and property of a dotted path such as "Element.prototype.append". */
    function resolveMethod(path) {
        var parts = normalizeChain(path).split('.');
        var owner = window;
        for (var i = 0; i < parts.length - 1; i++) {
            if (!isObjectLike(owner)) return null;
            owner = owner[parts[i]];
        }
        if (!isObjectLike(owner)) return null;
        return { owner: owner, name: parts[parts.length - 1] };
    }

    scriptlets['trusted-replace-argument'] = function (path, position, rawValue, condition, pattern) {
        var target = path && resolveMethod(path);
        var index = parseInt(position, 10);
        var parsed = trustedValue(rawValue);
        if (!target || isNaN(index) || !parsed) return;
        var replaceMatch = typeof rawValue === 'string' && /^repl:\/(.+)\/(.*)\/$/.exec(rawValue);
        var test = condition === 'condition' && pattern !== undefined ? toRegex(pattern) : null;
        wrapFunction(target.owner, target.name, function (fn, self, args) {
            var at = index < 0 ? args.length + index : index;
            if (at >= 0 && (!test || test.test(stringOf(args[at])))) {
                if (replaceMatch) {
                    try { args[at] = String(args[at]).replace(new RegExp(replaceMatch[1]), replaceMatch[2]); } catch (_) {}
                } else args[at] = parsed.value;
            }
            return Reflect_.apply(fn, self, args);
        });
    };

    /** Signature: "|"-separated argument matchers; "how" is "abort" (throw) or a return value. */
    scriptlets['trusted-suppress-native-method'] = function (path, signature, how) {
        var target = path && resolveMethod(path);
        if (!target) return;
        var tests = String(signature || '').split('|').map(function (part) {
            return part === '' ? null : matcher(part);
        });
        wrapFunction(target.owner, target.name, function (fn, self, args) {
            for (var i = 0; i < tests.length; i++) {
                if (tests[i] && !tests[i](stringOf(args[i]))) return Reflect_.apply(fn, self, args);
            }
            if (how === 'abort') abort();
            return undefined;
        });
    };

    scriptlets['trusted-override-element-method'] = function (path, selector, disposition) {
        var target = path && resolveMethod(path);
        if (!target) return;
        wrapFunction(target.owner, target.name, function (fn, self, args) {
            if (selector) {
                var selected = false;
                try { selected = self && typeof self.matches === 'function' && self.matches(selector); } catch (_) {}
                if (!selected) return Reflect_.apply(fn, self, args);
            }
            if (disposition === 'throw') abort();
            var parsed = disposition ? trustedValue(disposition) : null;
            return parsed ? parsed.value : undefined;
        });
    };

    /**
     * Detectors take pristine functions from a new same-origin frame (about:blank has no
     * document-start script) to escape the scriptlets. After [methodPath] inserts nodes, every
     * inserted frame gets this window's [property] (a dotted path such as "JSON.parse").
     */
    scriptlets['trusted-prevent-dom-bypass'] = function (methodPath, property) {
        var target = methodPath && resolveMethod(methodPath);
        if (!target) return;
        // Space-separated dotted paths. A constructor's prototype is read-only:
        // "XMLHttpRequest.prototype" shares the constructor itself.
        var paths = String(property || '').split(/\s+/).map(function (chain) {
            var parts = normalizeChain(chain).split('.');
            if (parts.length > 1 && parts[parts.length - 1] === 'prototype') parts.pop();
            return parts;
        }).filter(function (parts) { return parts[0]; });
        if (!paths.length) return;
        function share(frame) {
            try {
                var child = frame.contentWindow;
                if (!child || child === window) return;
                // Only a pristine frame is a bypass (about:blank, or this page again); a
                // same-origin frame with its own page keeps its functions, which resolve URLs
                // and run against that frame's document.
                var url = String(child.location.href);
                if (url !== 'about:blank' && url !== String(location.href)) return;
                paths.forEach(function (parts) {
                    var from = window, to = child, leaf = parts[parts.length - 1];
                    for (var i = 0; i < parts.length - 1; i++) {
                        from = from[parts[i]]; to = to[parts[i]];
                        if (!isObjectLike(from) || !isObjectLike(to)) return;
                    }
                    if (leaf in from && to[leaf] !== from[leaf]) to[leaf] = from[leaf];
                });
            } catch (_) {} // Cross-origin frame: not reachable, and not a bypass of this page.
        }
        function visit(node) {
            if (!node || typeof node !== 'object' || typeof node.nodeType !== 'number') return;
            if (node.nodeName === 'IFRAME') share(node);
            // Inserted containers (fragments, wrappers) may carry the frame inside.
            if (typeof node.getElementsByTagName === 'function') {
                var frames = node.getElementsByTagName('iframe');
                for (var i = 0; i < frames.length; i++) share(frames[i]);
            }
        }
        wrapFunction(target.owner, target.name, function (fn, self, args) {
            // Insertion empties a DocumentFragment. Keep its frame references while they are
            // still in the fragment, then access their windows only after insertion.
            var fragmentFrames;
            for (var i = 0; i < args.length; i++) {
                var node = args[i];
                if (!node || node.nodeType !== 11 || typeof node.querySelectorAll !== 'function') continue;
                try {
                    var frames = node.querySelectorAll('iframe');
                    for (var j = 0; j < frames.length; j++) {
                        if (!fragmentFrames) fragmentFrames = [];
                        fragmentFrames.push(frames[j]);
                    }
                } catch (_) {}
            }
            var result = Reflect_.apply(fn, self, args);
            for (var i = 0; i < args.length; i++) visit(args[i]);
            if (fragmentFrames) fragmentFrames.forEach(share);
            return result;
        });
    };

    /** uBO patterns where the regex flags matter ("g" replaces every match): /re/flags or text. */
    function flaggedRegex(arg) {
        var match = /^\/(.+)\/([gimsu]*)$/.exec(String(arg));
        if (!match) return new RegExp(escapeRegex(String(arg)));
        try { return new RegExp(match[1], match[2]); } catch (_) { return null; }
    }

    /** Rewrites the string returned by [path], optionally base64-decoded and only on [condition]. */
    scriptlets['trusted-replace-outbound-text'] = function (path, pattern, replacement) {
        var target = path && resolveMethod(path);
        if (!target || pattern === undefined || pattern === '') return;
        var re = flaggedRegex(pattern), named = namedArgs([].slice.call(arguments, 3));
        var condition = named.condition ? flaggedRegex(named.condition) : null;
        var base64 = named.encoding === 'base64';
        var value = replacement === undefined ? '' : String(replacement);
        if (value.indexOf('json:') === 0) { try { value = parseJson(value.slice(5)); } catch (_) { return; } }
        if (!re || (named.condition && !condition)) return;
        wrapFunction(target.owner, target.name, function (fn, self, args) {
            var result = Reflect_.apply(fn, self, args);
            if (typeof result !== 'string') return result;
            var text = result;
            if (base64) { try { text = atob(result); } catch (_) { return result; } }
            if (condition) { condition.lastIndex = 0; if (!condition.test(text)) return result; }
            re.lastIndex = 0;
            var replaced = text.replace(re, value);
            if (replaced === text) return result;
            if (!base64) return replaced;
            try { return btoa(replaced); } catch (_) { return result; }
        });
    };

    /** Drops clipboard writes whose text matches (pasted-command lures); excludeMatches spares some. */
    scriptlets['prevent-clipboard-write'] = function (pattern) {
        var test = matcher(pattern || '');
        var exclude = namedArgs([].slice.call(arguments, 1)).excludeMatches;
        var spare = exclude ? matcher(exclude) : null;
        function blocked(text) {
            if (typeof text !== 'string') return false;
            text = text.trim();
            return test(text) && !(spare && spare(text));
        }
        function selectedText() {
            var control = document.activeElement;
            if (control && (control.localName === 'input' || control.localName === 'textarea')) {
                var start = control.selectionStart, end = control.selectionEnd;
                if (typeof control.value === 'string' && typeof start === 'number' && typeof end === 'number')
                    return control.value.slice(start, end);
            }
            var selection = typeof document.getSelection === 'function' ? document.getSelection() : null;
            return selection ? String(selection) : null;
        }
        // The async Clipboard API and the legacy copy/cut command, which copies the selection.
        var proto = window.Clipboard && Clipboard.prototype;
        if (proto) {
            wrapFunction(proto, 'writeText', function (fn, self, args) {
                if (blocked(String(args[0]))) return Promise.resolve();
                return Reflect_.apply(fn, self, args);
            });
        }
        wrapFunction(document, 'execCommand', function (fn, self, args) {
            var command = String(args[0]).toLowerCase();
            if (command === 'copy' || command === 'cut') {
                if (blocked(selectedText())) return true;
            }
            return Reflect_.apply(fn, self, args);
        });
    };

    /** Cancels script-initiated navigations to matching URLs ("location.href": this page). */
    scriptlets['prevent-navigation'] = function (pattern) {
        var navigation = window.navigation;
        if (!pattern || !navigation || typeof navigation.addEventListener !== 'function') return;
        var test = matcher(pattern === 'location.href' ? escapeRegexLiteral(href) : pattern);
        navigation.addEventListener('navigate', function (event) {
            if (event.userInitiated || !event.cancelable || !event.destination) return;
            if (test(String(event.destination.url))) event.preventDefault();
        });
    };
    function escapeRegexLiteral(text) { return '/^' + escapeRegex(text) + '$/'; }

    /** multiup.*: download buttons carry their target in a "link" attribute instead of a form action. */
    scriptlets['multiup'] = function () {
        document.addEventListener('click', function (event) {
            var button = event.target;
            if (!button || typeof button.matches !== 'function' || !button.matches('button[link]')) return;
            var form = button.closest('form');
            var link = String(button.getAttribute('link') || '').trim();
            if (!form || form !== button.parentElement || !link) return;
            event.preventDefault();
            event.stopPropagation();
            location.href = link;
        }, true);
    };

    /** Computed-style answers for elements that pages probe to detect hidden ads. */
    scriptlets['spoof-css'] = function (selector) {
        if (!selector || typeof window.getComputedStyle !== 'function' || !Proxy_) return;
        var overrides = {};
        var rest = [].slice.call(arguments, 1);
        for (var i = 0; i + 1 < rest.length; i += 2) overrides[rest[i]] = rest[i + 1];
        function camel(name) { return name.replace(/-([a-z])/g, function (_, c) { return c.toUpperCase(); }); }
        Object.keys(overrides).forEach(function (key) { overrides[camel(key)] = overrides[key]; });
        wrapFunction(window, 'getComputedStyle', function (target, self, args) {
            var style = Reflect_.apply(target, self, args);
            var el = args[0], selected = false;
            try { selected = el && typeof el.matches === 'function' && el.matches(selector); } catch (_) {}
            if (!selected) return style;
            return new Proxy_(style, {
                get: function (obj, prop) {
                    if (prop === 'getPropertyValue') {
                        return function (name) {
                            return Object.prototype.hasOwnProperty.call(overrides, name) ? overrides[name] : obj.getPropertyValue(name);
                        };
                    }
                    if (typeof prop === 'string' && Object.prototype.hasOwnProperty.call(overrides, prop)) return overrides[prop];
                    var value = obj[prop];
                    return typeof value === 'function' ? value.bind(obj) : value;
                }
            });
        });
    };

    // ---- page actions ----------------------------------------------------------------------

    /** Clicks consent/continue buttons in order, each as soon as it appears (10 s at most). */
    scriptlets['trusted-click-element'] = function (selectors, extraMatch, delay) {
        var queue = String(selectors || '').split(/\s*,\s*/).filter(Boolean);
        if (!queue.length) return;
        var wait = Math.max(0, Math.min(10000, parseInt(delay, 10) || 0));
        var deadline = Date.now() + 10000 + wait;
        function step() {
            if (!queue.length || Date.now() > deadline) return;
            var found = selectAll(queue[0])[0];
            if (found) {
                queue.shift();
                try { found.click(); } catch (_) {}
            }
            if (queue.length) setTimeout(step, found ? 50 : 250);
        }
        onReady(function () { setTimeout(step, wait); });
    };

    scriptlets['trusted-create-html'] = function (parentSelector, html, duration) {
        if (!parentSelector || !html || typeof DOMParser !== 'function') return;
        onReady(function () {
            var parent = selectAll(parentSelector)[0];
            if (!parent) return;
            var doc = new DOMParser().parseFromString(String(html), 'text/html');
            var nodes = Array.from(doc.body.childNodes).map(function (node) { return document.importNode(node, true); });
            nodes.forEach(function (node) { parent.appendChild(node); });
            var ms = parseInt(duration, 10);
            if (ms > 0) setTimeout(function () {
                nodes.forEach(function (node) { if (node.parentNode) node.parentNode.removeChild(node); });
            }, ms);
        });
    };

    return scriptlets;
    }

    // ---- procedural and action filters (uBO "##sel:has-text(..)", ":remove()", ":style()") --

    function textMatcher(arg) {
        var match = /^\/(.+)\/([imsu]*)$/.exec(arg);
        if (match) { try { return new RegExp(match[1], match[2]); } catch (_) { return null; } }
        return new RegExp(escapeRegex(arg));
    }
    function cssMatcher(arg, pseudo) {
        var colon = arg.indexOf(':');
        if (colon <= 0) return null;
        var name = arg.slice(0, colon).trim(), value = textMatcher(arg.slice(colon + 1).trim());
        if (!value) return null;
        return function (el) {
            try { return value.test(getComputedStyle(el, pseudo).getPropertyValue(name)); } catch (_) { return false; }
        };
    }
    /** Compiles one operator into a function from an element list to an element list, or null. */
    function operator(op, first) {
        var arg = op && typeof op.arg === 'string' ? op.arg : '';
        switch (op && op.type) {
            case 'css-selector':
                if (first) return function () { try { return Array.from(document.querySelectorAll(arg)); } catch (_) { return []; } };
                return function (nodes) {
                    var out = [];
                    nodes.forEach(function (n) { try { out.push.apply(out, n.querySelectorAll(':scope ' + arg)); } catch (_) {} });
                    return out;
                };
            case 'has-text':
                var text = textMatcher(arg);
                return text && function (nodes) { return nodes.filter(function (n) { return text.test(n.textContent || ''); }); };
            case 'min-text-length':
                var min = parseInt(arg, 10) || 0;
                return function (nodes) { return nodes.filter(function (n) { return (n.textContent || '').length >= min; }); };
            case 'matches-css': case 'matches-css-before': case 'matches-css-after':
                var test = cssMatcher(arg, op.type === 'matches-css' ? null : op.type === 'matches-css-before' ? '::before' : '::after');
                return test && function (nodes) { return nodes.filter(test); };
            case 'matches-attr':
                var eq = arg.indexOf('='), attrName = textMatcher((eq < 0 ? arg : arg.slice(0, eq)).replace(/^"|"$/g, ''));
                var attrValue = eq < 0 ? null : textMatcher(arg.slice(eq + 1).replace(/^"|"$/g, ''));
                return attrName && function (nodes) {
                    return nodes.filter(function (n) {
                        for (var i = 0; i < n.attributes.length; i++) {
                            var a = n.attributes[i];
                            if (attrName.test(a.name) && (!attrValue || attrValue.test(a.value))) return true;
                        }
                        return false;
                    });
                };
            case 'matches-path':
                var path = textMatcher(arg);
                return path && function (nodes) { return path.test(location.pathname + location.search) ? nodes : []; };
            case 'upward':
                var steps = /^\d+$/.test(arg) ? parseInt(arg, 10) : 0;
                return function (nodes) {
                    var out = [];
                    nodes.forEach(function (n) {
                        var target = null;
                        if (steps) { target = n; for (var i = 0; i < steps && target; i++) target = target.parentElement; }
                        else if (n.parentElement) { try { target = n.parentElement.closest(arg); } catch (_) {} }
                        if (target && out.indexOf(target) === -1) out.push(target);
                    });
                    return out;
                };
            case 'xpath':
                return function (nodes) {
                    var out = [];
                    (first ? [document] : nodes).forEach(function (n) {
                        try {
                            var r = document.evaluate(arg, n, null, 7, null);
                            for (var i = 0; i < r.snapshotLength; i++) out.push(r.snapshotItem(i));
                        } catch (_) {}
                    });
                    return out;
                };
        }
        return null;
    }
    function compileProcedural(entry, cssOut) {
        var filter;
        try { filter = typeof entry === 'string' ? JSON.parse(entry) : entry; } catch (_) { return null; }
        if (!filter || !Array.isArray(filter.selector) || !filter.selector.length) return null;
        var action = filter.action || null;
        var only = filter.selector.length === 1 && filter.selector[0].type === 'css-selector' ? filter.selector[0].arg : null;
        // Pure CSS: a stylesheet rule is cheaper and immediate.
        if (only && (!action || action.type === 'style')) {
            cssOut.push(only + '{' + (action ? action.arg : 'display:none!important') + '}');
            return null;
        }
        if (filter.selector[0].type !== 'css-selector' && filter.selector[0].type !== 'xpath') return null;
        var steps = [];
        for (var i = 0; i < filter.selector.length; i++) {
            var step = operator(filter.selector[i], i === 0);
            if (!step) return null;
            steps.push(step);
        }
        var apply;
        switch (action ? action.type : 'hide') {
            case 'hide': apply = function (el) { el.style.setProperty('display', 'none', 'important'); }; break;
            case 'remove': apply = function (el) { if (el.parentNode) el.parentNode.removeChild(el); }; break;
            case 'style': apply = function (el) { el.style.cssText += ';' + action.arg; }; break;
            case 'remove-attr': apply = function (el) { el.removeAttribute(action.arg); }; break;
            case 'remove-class': apply = function (el) { el.classList.remove(action.arg); }; break;
            default: return null;
        }
        return function () {
            var nodes = [];
            for (var s = 0; s < steps.length; s++) {
                nodes = steps[s](nodes);
                if (!nodes.length) return;
            }
            nodes.forEach(function (el) { try { apply(el); } catch (_) {} });
        };
    }

    // ---- apply ---------------------------------------------------------------------------

    var extraCss = [];
    var procedural = (Array.isArray(data.procedural) ? data.procedural : []).slice(0, 512)
        .map(function (entry) { return compileProcedural(entry, extraCss); }).filter(Boolean);
    if (procedural.length) {
        var procedureIndex = 0, procedureTimer = false, procedureDirty = false;
        var clock = typeof performance === 'object' && typeof performance.now === 'function' ?
            function () { return performance.now(); } : function () { return Date.now(); };
        // Yield between rules; an individual DOM query cannot be interrupted by JavaScript.
        var runProcedural = function () {
            procedureTimer = false;
            var deadline = clock() + 4, count = 0;
            do {
                try { procedural[procedureIndex++](); } catch (_) {}
                count++;
            } while (procedureIndex < procedural.length && count < 16 && clock() < deadline);
            if (procedureIndex < procedural.length) {
                procedureTimer = true;
                setTimeout(runProcedural, 16);
            } else {
                procedureIndex = 0;
                if (procedureDirty) {
                    procedureDirty = false;
                    procedureTimer = true;
                    setTimeout(runProcedural, 200);
                }
            }
        };
        onReady(function () {
            runProcedural();
            if (typeof MutationObserver !== 'function') return;
            // Batched: at most one pass per 200 ms however busy the page is.
            var pending = false;
            new MutationObserver(function () {
                if (procedureTimer) { procedureDirty = true; return; }
                if (pending) return;
                pending = true;
                setTimeout(function () { pending = false; runProcedural(); }, 200);
            }).observe(document.documentElement, { childList: true, subtree: true });
        });
    }

    // uBO-only pseudo-classes are not CSS: the stylesheet parser would only discard them.
    var procedureLike = /:(?:has-text|upward|xpath|matches-css|matches-attr|matches-path|min-text-length|watch-attr|others|-abp-)/;
    var hide = (Array.isArray(data.hide) ? data.hide : []).filter(function (s) { return !procedureLike.test(s); });
    if (hide.length || extraCss.length) {
        // One rule per selector: an unsupported selector must not drop the whole group.
        var css = '';
        for (var h = 0; h < hide.length && h < 2048; h++) css += hide[h] + '{display:none!important}\n';
        for (var x = 0; x < extraCss.length; x++) css += extraCss[x] + '\n';
        var adopted = false;
        try {
            if (Sheet) {
                var sheet = new Sheet();
                sheet.replaceSync(css);
                adopt(sheet);
                adopted = true;
            }
        } catch (_) {}
        if (!adopted) {
            var add = function () {
                var root = document.head || document.documentElement;
                if (!root) return false;
                var style = document.createElement('style');
                style.textContent = css;
                root.appendChild(style);
                return true;
            };
            if (!add() && typeof MutationObserver === 'function') {
                var waiter = new MutationObserver(function () { if (add()) waiter.disconnect(); });
                waiter.observe(document, { childList: true, subtree: true });
            }
        }
    }

    // YouTube also has a dedicated filter (youtube_adblock.js) that hides its ad containers: only the
    // generic survey is skipped there. List scriptlets run, so its fixes arrive with the lists.
    var youtube = /(^|\.)youtube(-nocookie)?\.com$/.test(String(location.hostname).toLowerCase());

    // Generic hiding (EasyList "##.ad-banner", "###sponsor"): like uBO, only the classes and ids
    // that really occur in the page are sent to the engine, in batches, each name once.
    if (!youtube && !data.generichide && typeof bridge.hiddenSelectors === 'function') {
        var seenClasses = new Set(), seenIds = new Set(), seenClassTexts = new Set(), budget = 4000;
        var attributeOf = Element.prototype.getAttribute;
        var newClasses = [], newIds = [], queue = new Set(), scheduled = false, genericSheet = null, genericRules = 0, genericStyle = null;
        var genericWork = [], genericCursor = 0;
        var genericClock = typeof performance === 'object' && typeof performance.now === 'function' ?
            function () { return performance.now(); } : function () { return Date.now(); };
        var collect = function (el) {
            var id = attributeOf.call(el, 'id');
            if (id && !seenIds.has(id) && seenIds.size < budget && !/\s/.test(id)) {
                seenIds.add(id); newIds.push(id);
            }
            // Rows and cards repeat the same class text: it is split once, and no classList object
            // is created for each element of the page.
            var classes = attributeOf.call(el, 'class');
            if (!classes || seenClassTexts.has(classes)) return;
            if (seenClassTexts.size < budget) seenClassTexts.add(classes);
            var list = classes.split(/\s+/);
            for (var i = 0; i < list.length && seenClasses.size < budget; i++) {
                if (list[i] && !seenClasses.has(list[i])) { seenClasses.add(list[i]); newClasses.push(list[i]); }
            }
        };
        var addGeneric = function (selectors) {
            // Created with its first rule: adopting a sheet makes the browser recompute styles, and
            // most frames never need one.
            if (!genericSheet && !genericStyle) {
                try {
                    if (Sheet) { genericSheet = new Sheet(); adopt(genericSheet); }
                } catch (_) { genericSheet = null; }
            }
            for (var i = 0; i < selectors.length; i++) {
                var rule = selectors[i] + '{display:none!important}';
                try {
                    if (genericSheet) { insertRule.call(genericSheet, rule, genericRules); genericRules++; continue; }
                } catch (_) { continue; }
                if (!genericStyle) {
                    var root = document.head || document.documentElement;
                    if (!root) return;
                    genericStyle = document.createElement('style');
                    root.appendChild(genericStyle);
                }
                genericStyle.appendChild(document.createTextNode(rule + '\n'));
            }
        };
        var flushGeneric = function () {
            scheduled = false;
            // Finish the current bounded set before accepting more work; the pending
            // mutation set remains capped while a large subtree is traversed.
            if (genericCursor === genericWork.length && queue.size) {
                var nodes = queue;
                queue = new Set();
                nodes.forEach(function (node) {
                    // An ancestor scan already includes this element and its descendants.
                    for (var parent = node.parentElement; parent; parent = parent.parentElement) {
                        if (nodes.has(parent)) return;
                    }
                    // NodeIterator adjusts its reference when the page removes a node between
                    // batches; TreeWalker would stop at a detached current node.
                    var iterator = typeof document.createNodeIterator === 'function' ?
                        document.createNodeIterator(node, 1) : null;
                    var fallback = !iterator && node.querySelectorAll ? node.querySelectorAll('[id],[class]') : [];
                    genericWork.push({node: iterator ? null : node, iterator: iterator, fallback: fallback, index: 0});
                });
            }
            var deadline = genericClock() + 4, visited = 0;
            // Reading the clock costs more than reading an element, so it is read every 16 elements.
            while (genericCursor < genericWork.length && visited < 256 && (visited % 16 || genericClock() < deadline)) {
                var work = genericWork[genericCursor];
                if (work.node) { collect(work.node); work.node = null; visited++; }
                var next = work.iterator ? work.iterator.nextNode() : work.fallback[work.index++];
                if (next) { collect(next); visited++; }
                else genericCursor++;
                if (seenClasses.size >= budget && seenIds.size >= budget) {
                    genericCursor = genericWork.length;
                    break;
                }
            }
            if (genericCursor < genericWork.length) {
                scheduled = true;
                setTimeout(flushGeneric, 16);
            } else {
                genericWork = []; genericCursor = 0;
                if (queue.size) { scheduled = true; setTimeout(flushGeneric, 16); }
            }
            if (!newClasses.length && !newIds.length) return;
            var result = [];
            try { result = parseJson(bridge.hiddenSelectors(href, newClasses.join(' '), newIds.join(' ')) || '[]'); } catch (_) {}
            newClasses = []; newIds = [];
            if (Array.isArray(result) && result.length) addGeneric(result);
        };
        var enqueue = function (node) {
            if (!node || node.nodeType !== 1) return;
            var root = document.documentElement;
            if (queue.has(node) || queue.has(root)) return;
            // Collapse a mutation burst to a resumable document walk instead of retaining
            // an unbounded number of node references before the next batch.
            if (queue.size >= 256 && root) {
                queue.clear();
                queue.add(root);
                return;
            }
            queue.add(node);
        };
        // The sheet may come much later; the page must not keep an accessor that would show it.
        guardSheets();
        onReady(function () {
            if (!document.documentElement) return;
            enqueue(document.documentElement);
            flushGeneric();
            if (typeof MutationObserver !== 'function') return;
            var observer = new MutationObserver(function (mutations) {
                if (seenClasses.size >= budget && seenIds.size >= budget) { observer.disconnect(); return; }
                var attributeTargets;
                for (var m = 0; m < mutations.length; m++) {
                    var mutation = mutations[m];
                    // One element's class or id: read it now. Queued, frequent class toggles would
                    // reach the 256-node cap and force repeated whole-document walks.
                    if (mutation.type === 'attributes') {
                        var target = mutation.target;
                        if (!target || target.nodeType !== 1) continue;
                        if (mutations.length > 1) {
                            if (!attributeTargets) attributeTargets = new Set();
                            if (attributeTargets.has(target)) continue;
                            attributeTargets.add(target);
                        }
                        collect(target);
                        continue;
                    }
                    var added = mutation.addedNodes;
                    for (var a = 0; a < added.length; a++) enqueue(added[a]);
                }
                if (!scheduled && (queue.size || newClasses.length || newIds.length)) {
                    scheduled = true;
                    setTimeout(flushGeneric, 250);
                }
            });
            observer.observe(document.documentElement, { childList: true, subtree: true, attributes: true, attributeFilter: ['class', 'id'] });
        });
    }

    var scriptlets = null;
    var script = typeof data.script === 'string' ? data.script : '';
    var marker = /\/\*@VIREO@\*\/(\[[\s\S]*?\])\/\*@END@\*\//g, found;
    while ((found = marker.exec(script)) !== null) {
        try {
            var call = JSON.parse(found[1]);
            // Own entries only: a name such as "constructor" must not reach Object.prototype members.
            if (!scriptlets) scriptlets = installScriptlets();
            if (!Object.prototype.hasOwnProperty.call(scriptlets, call[0])) continue;
            var fn = scriptlets[call[0]];
            if (typeof fn !== 'function') continue;
            var args = (call[1] || []).filter(function (arg) { return !/^\{\{\d+\}\}$/.test(arg); });
            fn.apply(null, args);
        } catch (_) {}
    }
})(0);
