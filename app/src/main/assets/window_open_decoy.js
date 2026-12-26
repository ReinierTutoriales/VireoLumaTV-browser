// When the browser blocks a popup, window.open() returns null. Players use that to claim they are
// "sandboxed" and refuse to play (embed.st: window.open('about:blank') on click, null => overlay
// cached for one hour). Return an inert window instead; no real window is opened. Same idea as
// uBlock Origin's no-window-open-if decoy.
(function () {
    'use strict';
    var shared = __VIREO_SHARED__;
    if (shared.openDecoy) return;
    var original = window.open;
    if (typeof original !== 'function' || typeof Proxy !== 'function' || typeof Reflect !== 'object') return;
    shared.openDecoy = true;
    function noop() {}
    function decoyElement() {
        return { style: {}, setAttribute: noop, getAttribute: function () { return null; },
            appendChild: noop, removeChild: noop, addEventListener: noop, removeEventListener: noop };
    }
    function decoy(url) {
        var closed = false;
        var href = url ? String(url) : 'about:blank';
        var loc = {
            get href() { return href; },
            set href(v) { href = String(v); },
            assign: function (v) { href = String(v); },
            replace: function (v) { href = String(v); },
            reload: noop,
            toString: function () { return href; }
        };
        var doc = {
            write: noop, writeln: noop, open: function () { return doc; }, close: noop,
            createElement: decoyElement, createTextNode: function () { return {}; },
            getElementById: function () { return null; }, querySelector: function () { return null; },
            querySelectorAll: function () { return []; },
            body: decoyElement(), head: decoyElement(), documentElement: decoyElement(),
            readyState: 'complete', addEventListener: noop, removeEventListener: noop
        };
        var fake = {
            get closed() { return closed; },
            close: function () { closed = true; },
            focus: noop, blur: noop, postMessage: noop, stop: noop, print: noop,
            moveTo: noop, resizeTo: noop, scrollTo: noop,
            opener: window, name: '', length: 0, frames: [],
            navigator: window.navigator, screen: window.screen,
            history: { back: noop, forward: noop, go: noop, pushState: noop, replaceState: noop },
            get location() { return loc; },
            set location(v) { href = String(v); },
            document: doc,
            addEventListener: noop, removeEventListener: noop, dispatchEvent: function () { return true; }
        };
        fake.window = fake;
        fake.self = fake;
        fake.top = fake;
        return fake;
    }
    try {
        window.open = shared.cloak(new Proxy(original, { apply: function (target, self, args) {
            var opened = null;
            try { opened = Reflect.apply(target, self, args); } catch (_) {}
            return opened || decoy(args[0]);
        } }), original);
    } catch (_) {}
})();
