package com.reiniertutoriales.vireobrowsertv.adblock

import java.security.SecureRandom
import java.util.concurrent.ConcurrentHashMap

/** Prepares the scripts that pages receive: smaller, and without a text that identifies the browser. */
internal object InjectedScript {
    // Handles the scripts share through `window`. A page can list them even when not enumerable.
    private val HANDLES = Regex("\\b(?:__vireo\\w+|[vV]ireoBrowserTV\\w+|VIREOBROWSERTV_\\w+|VireoDownload)\\b")
    private val names = ConcurrentHashMap<String, String>()
    private val random = SecureRandom()

    /**
     * `__VIREO_SHARED__` in a script: the object where the browser's scripts of one document keep
     * their state, plus `cloak`, which makes a replaced function print as the original. Nothing is
     * left in `window`: the object is the answer of Function.prototype.toString, which has to be
     * replaced anyway, to a function with a random name. Asking through `this` also works on pages
     * that wrap toString themselves (zone.js) and drop the arguments.
     */
    const val SHARED = """(function () {
var key = function vireoBrowserTVShared() {}, read = Function.prototype.toString;
var found = read.call(key);
if (found && typeof found === 'object') return found;
var shared = { cloak: function (proxy) { return proxy; } };
try {
var masks = new WeakMap(), text = found;
shared.cloak = function (proxy, of) {
masks.set(proxy, masks.has(of) ? masks.get(of) : read.call(of));
return proxy;
};
Function.prototype.toString = shared.cloak(new Proxy(read, { apply: function (target, self, args) {
if (masks.has(self)) return masks.get(self);
var answer = Reflect.apply(target, self, args);
return answer === text ? shared : answer;
} }), read);
} catch (_) {}
return shared;
})()"""

    /** Name of [handle] during this process: random, so no site can look for a fixed one. */
    fun nameOf(handle: String): String = names.getOrPut(handle) {
        String(CharArray(12) { 'a' + random.nextInt(26) })
    }

    /**
     * Drops indentation and whole-line comments (about a quarter of the text) and renames the
     * handles. Safe for these assets: they contain no multi-line strings or template literals, and
     * line breaks are kept.
     */
    fun prepare(script: String): String = script.lineSequence()
        .map { it.trim() }
        .filter { it.isNotEmpty() && !it.startsWith("//") }
        .joinToString("\n")
        .replace("__VIREO_SHARED__", SHARED)
        .let { text -> HANDLES.replace(text) { nameOf(it.value) } }
}
