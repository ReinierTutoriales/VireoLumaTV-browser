package com.reiniertutoriales.vireobrowsertv.adblock

import android.net.Uri
import java.util.Locale

/** WebView exposes request headers, not the response MIME type. Prefer destination over Accept. */
internal object AdblockRequestClassifier {
    /**
     * The document a request belongs to. Filter options such as `domain=` and `third-party` refer to
     * the frame that made it, not to the tab: WebView names that frame only in the Referer. Without
     * one (`no-referrer`) the tab's page is used.
     */
    fun pageContext(url: Uri, currentPage: Uri, mainFrame: Boolean, headers: Map<String, String>): Uri =
        if (mainFrame) url else webReferer(headers) ?: currentPage

    /**
     * A service worker's request belongs to no tab: its site is the web Referer (the worker or the
     * page that started the fetch). Without one the site is unknown (null); guessing would decide
     * first- or third-party rules wrongly.
     */
    fun serviceWorkerContext(headers: Map<String, String>): Uri? = webReferer(headers)

    private fun webReferer(headers: Map<String, String>): Uri? {
        val referer = headers.entries.firstOrNull { it.key.equals("Referer", true) }?.value
            ?.let(Uri::parse)
        return referer?.takeIf { (it.scheme == "https" || it.scheme == "http") && !it.host.isNullOrEmpty() }
    }

    private fun String.matchesMimeAt(start: Int, mime: String): Boolean {
        var index = start
        while (index < length && this[index].isWhitespace()) index++
        if (!regionMatches(index, mime, 0, mime.length, ignoreCase = true)) return false
        index += mime.length
        while (index < length && this[index].isWhitespace()) index++
        return index == length || this[index] == ';' || this[index] == ','
    }

    fun classify(url: Uri, headers: Map<String, String>, mainFrame: Boolean, method: String = "GET"): String {
        if (mainFrame) return "document"
        fun header(name: String): String? = headers.entries.firstOrNull { it.key.equals(name, true) }?.value
        // Explicit destination takes precedence; avoid parsing Accept on the common path.
        val destination = header("Sec-Fetch-Dest")
        // An HTML hyperlink audit is a POST with Ping-To and text/ping. A generic
        // empty destination alone also covers fetch and XHR, so it cannot identify a ping.
        if (method.equals("POST", true) && (destination.isNullOrBlank() || destination.equals("empty", true)) &&
            header("Content-Type")?.substringBefore(';')?.trim().equals("text/ping", true) &&
            !header("Ping-To").isNullOrBlank()
        ) return "ping"
        when (destination?.lowercase(Locale.ROOT)) {
            "document", "iframe", "frame" -> return "subdocument"
            "script", "worker", "sharedworker", "serviceworker" -> return "script"
            "style" -> return "style"
            "image" -> return "image"
            "font" -> return "font"
            "audio", "video", "track" -> return "media"
            "object", "embed" -> return "object"
            "empty" -> return "xhr"
        }
        // Navigation Accept overrides misleading URL extensions without token allocation.
        val acceptHeader = header("Accept")
        if (destination.isNullOrBlank() && acceptHeader != null && acceptHeader.matchesMimeAt(0, "text/html")) {
            val comma = acceptHeader.indexOf(',')
            if (comma >= 0 && acceptHeader.matchesMimeAt(comma + 1, "application/xhtml+xml")) {
                return "subdocument"
            }
        }
        if (header("X-Requested-With").equals("XMLHttpRequest", true)) return "xhr"
        // URL extensions are cheaper to inspect than splitting and normalizing Accept.
        val extension = url.lastPathSegment?.substringAfterLast('.', "")?.lowercase(Locale.ROOT)
        when (extension) {
            "js", "mjs" -> return "script"
            "css" -> return "style"
            "png", "jpg", "jpeg", "webp", "svg", "gif", "bmp", "tiff", "ico", "avif" -> return "image"
            "woff", "woff2", "ttf", "otf", "eot" -> return "font"
            "mp4", "mov", "avi", "webm", "mp3", "m4a", "ogg", "wav", "m3u8", "mpd" -> return "media"
        }
        // Accept can mix HTML, images and wildcards; parse only on ambiguous requests.
        if (acceptHeader == null) return "unknown"
        var result: String? = null
        for (entry in acceptHeader.splitToSequence(',')) {
            val mime = entry.substringBefore(';').trim().lowercase(Locale.ROOT)
            if (mime == "*/*") continue
            val type = when {
                mime == "application/json" || mime.endsWith("+json") -> "xhr"
                mime.startsWith("image/") -> "image"
                mime == "text/css" -> "style"
                mime == "application/javascript" || mime == "text/javascript" -> "script"
                mime.startsWith("audio/") || mime.startsWith("video/") -> "media"
                mime == "text/html" || mime == "application/xhtml+xml" -> "subdocument"
                else -> return "unknown"
            }
            if (result != null && result != type) return "unknown"
            result = type
        }
        return result ?: "unknown"
    }
}
