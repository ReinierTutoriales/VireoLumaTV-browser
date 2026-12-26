package com.reiniertutoriales.vireobrowsertv.webengine.webview

import com.reiniertutoriales.vireobrowsertv.adblock.InjectedScript
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.net.Uri
import android.os.Bundle
import android.util.Log
import android.view.View
import android.view.ViewGroup
import android.webkit.WebResourceRequest
import android.webkit.WebView
import androidx.webkit.WebViewCompat
import com.reiniertutoriales.vireobrowsertv.AppContext
import com.reiniertutoriales.vireobrowsertv.adblock.AdVerdict
import com.reiniertutoriales.vireobrowsertv.adblock.AdblockRequestClassifier
import com.reiniertutoriales.vireobrowsertv.model.BrowserTab
import com.reiniertutoriales.vireobrowsertv.utils.BundleBytes
import com.reiniertutoriales.vireobrowsertv.webengine.PageEngine
import com.reiniertutoriales.vireobrowsertv.webengine.EngineBackend
import com.reiniertutoriales.vireobrowsertv.webengine.MediaCommand
import com.reiniertutoriales.vireobrowsertv.webengine.PagePoint
import com.reiniertutoriales.vireobrowsertv.webengine.PageWindow
import com.reiniertutoriales.vireobrowsertv.widgets.cursor.PointerLayout
import org.json.JSONTokener

/**
 * [tab]'s engine on Android WebView. It owns the tab's [BrowserWebView] while one exists and is the
 * link between the page and the browser [window] it is shown in, which is null while detached.
 * Page fullscreen (video) replaces the WebView in the window and is always undone on detach.
 */
class WebViewPageEngine(val tab: BrowserTab) : PageEngine {
    private var webView: BrowserWebView? = null
        set(value) {
            field = value
            if (value == null) blocking = null
        }
    /** The window the tab is shown in; JavaScript bridge calls use it as well. */
    internal var window: PageWindow? = null
    /**
     * The window whose blocker answers for this page, read on WebView's worker threads. It outlives
     * [window] while the page does: a pop-up's opener keeps running behind it, and that is when
     * pages send their own tab to an ad.
     */
    @Volatile internal var blocking: PageWindow? = null
        private set
    private var container: PointerLayout? = null
    private var fullscreenView: View? = null
    /** The page's pointer mode before fullscreen, restored after it (D-pad mode stays D-pad mode). */
    private var pointerBeforeFullscreen = true
    /** Pending Android permission requests: code to "is it the location request". */
    private val permissionRequests = HashMap<Int, Pair<Boolean, Long>>()
    /** Blob downloads requested through [BrowserWebView]. */
    internal val privileged = PrivilegedPageActions(this)

    private val adblockEnabled get() = tab.adblock ?: AppContext.config.adBlockEnabled

    override val url: String? get() = webView?.url
    override val showsCertificateWarning get() = webView?.showsCertificateWarning == true

    override var userAgent: String? = null
        set(value) {
            field = value
            // Null restores the WebView's own agent, on a live WebView too.
            webView?.settings?.userAgentString = value
        }

    override val view: View? get() = webView
    override val canGoBack get() = webView?.let { meaningfulBackOffset(it) != null } == true
    override val canGoForward get() = webView?.canGoForward() == true

    override fun ownsView(view: Any): Boolean = view === webView

    override fun saveHistory(): Any? = Bundle().takeIf { webView?.saveState(it) != null }

    override fun restoreHistory(history: Any): Boolean {
        require(history is Bundle) { "WebView history is a Bundle" }
        return webView?.restoreState(history) != null
    }

    override fun readHistory(bytes: ByteArray): Any? = BundleBytes.decode(bytes)

    override fun createView(context: Context): View =
        webView ?: BrowserWebView(context, this).also {
            // Before the first navigation, with this tab's choice even before it is attached.
            it.onBlockerToggled(adblockEnabled)
            webView = it
        }

    private fun invalidateHistoryRestore() {
        tab.navigationRevision++
        tab.historyRestorePending = false
    }

    override fun load(url: String) { invalidateHistoryRestore(); webView?.loadUrl(url) }
    override fun reload() {
        val view = webView ?: return
        invalidateHistoryRestore()
        // Reload can be requested while the disk history is still being read.
        if (view.url == null) view.loadUrl(tab.url) else view.reload()
    }
    override fun back() { webView?.let { view -> meaningfulBackOffset(view)?.let { offset ->
        invalidateHistoryRestore()
        view.goBackOrForward(offset)
    } } }
    override fun forward() { webView?.takeIf { it.canGoForward() }?.let {
        invalidateHistoryRestore()
        it.goForward()
    } }
    override fun zoom(closer: Boolean) { webView?.run { if (closer) zoomIn() else zoomOut() } }
    override fun setOnline(online: Boolean) { webView?.setNetworkAvailable(online) }
    internal val networkFailure = NetworkFailure()
    override fun onNetworkRestored() {
        val view = webView ?: return
        if (networkFailure.takeReload(view.url)) view.reload()
    }
    override fun onFilePicked(resultCode: Int, data: Intent?) { webView?.onFilePicked(resultCode, data) }
    override fun setAdBlocking(enabled: Boolean) { webView?.onBlockerToggled(enabled) }
    override suspend fun preview(reuse: Bitmap?): Bitmap? = webView?.drawPreview(reuse)

    override fun resume() {
        webView?.apply {
            onBlockerToggled(adblockEnabled)
            resumeTimers()
            onResume()
        }
    }

    // The app leaves the screen. pauseTimers() is global: it stops every WebView's timers, layout and
    // parsing, so it belongs here and never to a tab that is only set aside or closed.
    override fun pause() {
        webView?.apply {
            onPause()
            pauseTimers()
        }
    }

    /** Calls the function generic_injects.js defines for the page's main video. */
    override fun media(command: MediaCommand) {
        val call = when (command) {
            MediaCommand.PLAY_PAUSE -> "togglePlayback"
            MediaCommand.PLAY -> "play"
            MediaCommand.PAUSE -> "pause"
            MediaCommand.STOP -> "stopPlayback"
            MediaCommand.REWIND -> "rewind"
            MediaCommand.FAST_FORWARD -> "fastForward"
        }
        webView?.evaluateJavascript(InjectedScript.prepare("__VIREO_SHARED__.$call()"), null)
    }

    override fun attach(window: PageWindow, parent: ViewGroup) {
        val view = checkNotNull(webView) { "The WebView must exist before it is attached" }
        val cursor = parent as PointerLayout
        this.window = window
        blocking = window
        container = cursor
        cursor.removeAllViews()
        cursor.addView(view)
        cursor.resetInput()
        cursor.pointerEnabled = true
        view.usePointer(true)
        view.isFocusableInTouchMode = true
        view.requestFocus()
        cursor.pointerController.onHold = ::openPointerMenuAt
        cursor.pointerController.fadeIn()
        resume()
    }

    override fun detach(destroyView: Boolean) {
        // Detaching a popup opener must also notify Chromium that fullscreen ended.
        // Keep browser controls untouched while the tab is being switched.
        exitFullscreen(restoreBrowserControls = false)
        webView?.hideCustomView()
        // This view only: closing a popup or a background tab must not freeze the page on screen.
        webView?.onPause()
        (webView?.parent as? ViewGroup)?.removeView(webView)
        window = null
        webView?.dismissAuthPrompt()
        container?.pointerController?.onHold = null
        container = null
        if (destroyView) {
            permissionRequests.clear()
            webView?.destroy()
            webView = null
        }
    }

    override fun releaseHiddenView() {
        val view = webView ?: return
        if (view.isAttachedToWindow) return
        exitFullscreen(restoreBrowserControls = false)
        view.destroy()
        webView = null
    }

    /**
     * The remote closes the video: the window brings back its controls. Chromium is told after the
     * view is gone, so its own end-of-fullscreen report finds nothing left to restore.
     */
    override fun closeFullscreen() {
        if (fullscreenView != null) exitFullscreen(restoreBrowserControls = true)
        webView?.hideCustomView()
    }

    /**
     * The page left fullscreen by itself (its player's button pressed with the pointer, or the video
     * ended): back to the page as it was, without opening the browser's controls.
     */
    internal fun onPageLeftFullscreen() {
        exitFullscreen(restoreBrowserControls = false)
    }

    override fun setPointerMode(enabled: Boolean) {
        container?.pointerEnabled = enabled
        if (enabled) container?.pointerController?.fadeIn()
        webView?.usePointer(enabled)
    }

    override fun onPermissionsResult(requestCode: Int, permissions: Array<String>, grantResults: IntArray): Boolean {
        val (location, generation) = permissionRequests.remove(requestCode) ?: return false
        webView?.onPermissionsResult(permissions, grantResults, location, generation)
        return true
    }

    /** OK held on the page: asks the page for the link under it, then opens the pointer menu there. */
    internal fun openPointerMenuAt(x: Int, y: Int) {
        // Over the video there is no link to act on, and the menu would hand focus back to the
        // hidden page when it closes.
        if (fullscreenView != null) return
        val view = webView ?: return
        view.evaluateJavascript(InjectedScript.prepare(PageScripts.HOLD_SCRIPT)) { json ->
            if (webView !== view || container == null) return@evaluateJavascript
            // The answer is JSON, not a raw address.
            val link = runCatching { JSONTokener(json).nextValue() as? String }.getOrNull()
            showPointerMenu(view.currentOriginalUrl.toString(), link, x, y)
        }
    }

    private fun showPointerMenu(baseUrl: String?, href: String?, x: Int, y: Int) {
        val cursor = container ?: return
        window?.openPointerMenu(cursor.pointerController, PagePoint(baseUrl, href, x, y))
    }

    // The page's side, called by BrowserWebView and its clients.

    /** Element hiding and scriptlets for a document of this tab, any frame (JavaBridge thread). */
    fun pageFilters(url: String): String {
        val filters = if (adblockEnabled) pageFiltersProvider?.invoke(url).orEmpty() else ""
        return if (AppContext.config.youtubeListRules || !YouTubeAdblockController.isYouTube(url)) filters
        else YouTubeAdblockController.withoutScriptlets(filters)
    }

    fun hiddenSelectors(url: String, classes: String, ids: String): String =
        if (adblockEnabled) hiddenSelectorsProvider?.invoke(url, classes, ids) ?: "[]" else "[]"

    internal fun onPageStarted(url: String?) {
        tab.mediaStarted = false
        window?.onPageStarted(url)
    }

    internal fun requestPermissions(permissions: Array<String>, location: Boolean) {
        val generation = webView?.permissions?.generation ?: return
        val code = window?.requestPermissions(permissions) ?: return
        permissionRequests[code] = location to generation
    }

    /** The request classified once and matched once (or found in the decision cache). */
    internal fun adVerdict(request: WebResourceRequest, page: Uri): AdVerdict {
        val target = blocking ?: return AdVerdict.ALLOW
        val url = request.url
        val mainFrame = request.isForMainFrame
        val method = request.method ?: "GET"
        val headers = request.requestHeaders.orEmpty()
        return target.adVerdict(
            url,
            AdblockRequestClassifier.classify(url, headers, mainFrame, method),
            AdblockRequestClassifier.pageContext(url, page, mainFrame, headers),
            method,
        )
    }

    internal fun onCreateWindow(dialog: Boolean, userGesture: Boolean): BrowserWebView? =
        window?.createWindow(dialog, userGesture) as? BrowserWebView

    internal fun onPopupNavigation(url: Uri): Boolean = tab.popupGuard?.onNavigation(url) ?: false

    internal fun onPopupPageFinished(url: String?) { tab.popupGuard?.onPageFinished(url) }

    internal fun isTabUnderAd(url: Uri): Boolean = blocking?.isTabUnderAd(url, webView?.currentOriginalUrl) ?: false

    /** The renderer died: the dead view goes, and the tab reloads its address instead of its history. */
    internal fun onRenderProcessGone(affectedView: WebView): Boolean {
        // A callback from an obsolete WebView must not tear down its replacement.
        if (webView !== affectedView) return true
        Log.i(TAG, "Renderer gone (fullscreen: ${fullscreenView != null})")
        exitFullscreen(restoreBrowserControls = false)
        val dead = webView ?: return true
        tab.rendererLost = true
        (dead.parent as? ViewGroup)?.removeView(dead)
        dead.destroy()
        webView = null
        window?.onRendererGone()
        return true
    }

    internal fun enterFullscreen(view: View) {
        if (fullscreenView != null) {
            Log.i(TAG, "Fullscreen refused: one is already shown")
            (view.parent as? ViewGroup)?.removeView(view)
            return
        }
        pointerBeforeFullscreen = container?.pointerEnabled ?: true
        // A press, hover or held direction on the page ends here: its release must not reach the video.
        container?.resetInput()
        window?.onEnterFullscreen()
        webView?.visibility = View.GONE
        webView?.usePointer(false)
        // The user's mode carries into the video. With the pointer, OK taps the player's own controls,
        // which players such as YouTube draw without Android focus targets; the pointer is drawn above
        // the fullscreen view and its taps reach it, the top child under the pointer. In D-pad mode
        // the keys go to the fullscreen view, for players that handle arrow keys.
        container?.pointerEnabled = pointerBeforeFullscreen
        (view.parent as? ViewGroup)?.removeView(view)
        container?.addView(view, ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        fullscreenView = view
        if (pointerBeforeFullscreen) container?.pointerController?.fadeIn()
        // Chromium's fullscreen view may be a container without a focus target of its own: its
        // focusable descendants come first, then the view itself, never the hidden page.
        view.isFocusableInTouchMode = true
        if (!view.hasFocus() && !view.requestFocus(View.FOCUS_DOWN)) view.requestFocus()
    }

    /**
     * Puts the page back. With [restoreBrowserControls] the window restores its controls, navigation
     * state and focus in one step, so no separate visibility change can race a later menu transition.
     */
    internal fun exitFullscreen(restoreBrowserControls: Boolean) {
        // Idempotent: WebView may report the end of fullscreen after the browser already closed it.
        val shown = fullscreenView ?: return
        fullscreenView = null
        // Nothing pressed over the video may be released on the page: the mode can be unchanged,
        // so the reset that a mode change performs cannot be relied on.
        container?.resetInput()
        (shown.parent as? ViewGroup)?.removeView(shown)
        webView?.visibility = View.VISIBLE
        webView?.usePointer(pointerBeforeFullscreen)
        container?.pointerEnabled = pointerBeforeFullscreen
        window?.onExitFullscreen(restoreBrowserControls)
        // On a page-initiated exit, focus must return to the visible page rather than
        // remaining on a detached video surface or escaping into browser chrome.
        if (!restoreBrowserControls && container != null && webView?.visibility == View.VISIBLE) {
            webView?.requestFocus()
        }
    }

    companion object {
        private const val TAG = "WebViewPageEngine"

        /** Installed by the window owner (the ad block model); read from the JavaBridge thread. */
        @Volatile var pageFiltersProvider: ((String) -> String)? = null
        @Volatile var hiddenSelectorsProvider: ((String, String, String) -> String)? = null

        /** The WebView backend the app installs in Engines at start-up. */
        val Backend = object : EngineBackend {
            override fun create(tab: BrowserTab): PageEngine = WebViewPageEngine(tab)

            // The disk cache belongs to the shared WebView profile, so a short-lived WebView clears it.
            override suspend fun clearCache(context: Context) {
                val webView = WebView(context)
                try {
                    webView.clearCache(true)
                } finally {
                    webView.destroy()
                }
            }

            override fun setPageDebugging(enabled: Boolean) {
                // Loading the provider can fail on a device without a usable WebView; nothing is open then.
                runCatching { WebView.setWebContentsDebuggingEnabled(enabled) }
                    .onFailure { Log.w(TAG, "Page debugging could not be changed", it) }
            }

            override val version: String
                get() {
                    val webViewPackage = WebViewCompat.getCurrentWebViewPackage(AppContext.context)
                    return (webViewPackage?.packageName ?: "unknown") + ":" + (webViewPackage?.versionName ?: "unknown")
                }
        }
    }
}


/**
 * The TV Back key moves to the previous distinct history URL instead of replaying
 * consecutive reloads or duplicate same-URL history entries. Hash changes remain
 * distinct, since they can represent in-page navigation.
 * A missing WebView history entry must not be skipped speculatively.
 */
internal fun meaningfulBackOffset(view: WebView): Int? {
    val history = view.copyBackForwardList()
    val current = history.currentIndex
    if (current <= 0) return null
    return meaningfulBackOffset(current) { index -> history.getItemAtIndex(index)?.url }
}

/** Returns a negative WebView history offset; null means no distinct older URL. */
internal fun meaningfulBackOffset(urls: List<String?>, currentIndex: Int): Int? =
    if (currentIndex in urls.indices) meaningfulBackOffset(currentIndex, urls::get) else null

/** Scan only as far as the previous distinct entry, without allocating a history URL list. */
private inline fun meaningfulBackOffset(currentIndex: Int, urlAt: (Int) -> String?): Int? {
    if (currentIndex <= 0) return null
    val currentUrl = urlAt(currentIndex) ?: return -1
    for (index in currentIndex - 1 downTo 0) {
        val previousUrl = urlAt(index) ?: return index - currentIndex
        if (previousUrl != currentUrl) return index - currentIndex
    }
    return null
}
