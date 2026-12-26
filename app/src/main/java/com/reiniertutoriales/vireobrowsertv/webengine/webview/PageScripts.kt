package com.reiniertutoriales.vireobrowsertv.webengine.webview

object PageScripts {
    const val HOLD_SCRIPT = """
(function() {
    var element = __VIREO_SHARED__.activeElement;
    if (!element || !element.isConnected) return null;
    var link = typeof element.closest === 'function' ? element.closest('a[href]') : null;
    if (link) return link.href;
    return element.src || null;
})()
"""

    /**
     * Whether a window that has requested no page shows something its opener wrote or generated
     * (a ticket, a print view, a blob document): text, a control, an image or an embedded document
     * of the opener's own. A frame from another site does not count, as that is how ads fill one.
     */
    const val OWN_CONTENT_SCRIPT = """
(function() {
    var body = document.body;
    if (!body) return false;
    if ((body.innerText || '').trim()) return true;
    if (body.querySelector('img,svg,canvas,video,audio,input,button,textarea,select,embed,object')) return true;
    return Array.prototype.some.call(body.querySelectorAll('iframe'), function(frame) {
        if (frame.srcdoc) return true;
        if (!frame.src || /^(about|javascript):/i.test(frame.src)) return false;
        try { return !/^https?:/i.test(frame.src) || new URL(frame.src).origin === self.origin; } catch (e) { return false; }
    });
})()
"""
}
