package com.reiniertutoriales.vireobrowsertv.webengine.webview

import com.reiniertutoriales.vireobrowsertv.adblock.InjectedScript
import com.reiniertutoriales.vireobrowsertv.utils.AppLanguages
import android.annotation.SuppressLint
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Canvas
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import android.view.MotionEvent
import android.webkit.WebBackForwardList
import android.webkit.WebView
import androidx.core.graphics.createBitmap
import androidx.core.net.toUri
import androidx.webkit.WebViewCompat
import androidx.webkit.WebViewFeature
import com.reiniertutoriales.vireobrowsertv.AppContext
import com.reiniertutoriales.vireobrowsertv.Config
import com.reiniertutoriales.vireobrowsertv.utils.RemoteInput
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/**
 * The page view of one tab: the browser's WebView settings, address handling (home page,
 * certificate warning) and the page features around it. The page's requests are handled by
 * [BrowserChromeClient], loading by [BrowserWebViewClient] and permissions by [PagePermissions].
 */
@SuppressLint("SetJavaScriptEnabled", "ViewConstructor")
open class BrowserWebView(context: Context, internal val engine: WebViewPageEngine) : WebView(context) {
    /** The browser window while the tab is shown, null while it is detached. */
    internal val window get() = engine.window


    internal val config = AppContext.config
    internal val consoleLogBudget = StreamLogBudget { SystemClock.elapsedRealtime() }
    internal val streamLogBudget = StreamLogBudget { SystemClock.elapsedRealtime() }
    internal val permissions = PagePermissions({ window?.activity }, engine::requestPermissions)
    private val chromeClient = BrowserChromeClient(this)
    private val youtubeAdblock by lazy { YouTubeAdblockController(this) }
    private val adblockPage by lazy { AdblockPageController(this) }
    private val mediaPolicy by lazy { MediaPolicyController(this, config) }
    private var pointerMode = true

    /** The address the browser asked for, before redirects; the base for ad and home page rules. */
    @Volatile var currentOriginalUrl: Uri? = null

    private var certificateWarningLoaded = false
    internal val showsCertificateWarning: Boolean
        get() = certificateWarningLoaded && currentOriginalUrl?.toString() == ASSET_BASE

    private val pageClient = BrowserWebViewClient(this)
    private val ui = Handler(Looper.getMainLooper())
    private val destroyed = AtomicBoolean(false)
    private val pendingBlockedAds = AtomicInteger(0)
    private val reportBlockedAds = Runnable {
        val count = pendingBlockedAds.getAndSet(0)
        if (count > 0 && !destroyed.get()) engine.blocking?.onAdsBlocked(count)
    }

    init {
        PageSettings.apply(settings, config)
        // A long press opens the pointer menu instead of WebView's own selection.
        setOnLongClickListener { true }
        webChromeClient = chromeClient
        webViewClient = pageClient
        setDownloadListener { url, userAgent, contentDisposition, mimetype, contentLength ->
            pageClient.onTopLevelLoadEnded()
            // Blob downloads are read by the injected script; everything else goes to the download service.
            if (!url.startsWith("blob:")) window?.onPageDownload(url, userAgent, contentDisposition, mimetype, contentLength)
        }
        // The synchronous all-frame bridge exposes filters only, never privileged actions.
        addJavascriptInterface(FilterBridge(engine), InjectedScript.nameOf("VireoBrowserTVApp"))
        if (WebViewFeature.isFeatureSupported(WebViewFeature.WEB_MESSAGE_LISTENER)) installDownloadMessageListener()
        // Before the first navigation, so the first page already sees the codec policy.
        mediaPolicy.refresh()
    }

    @SuppressLint("RequiresFeature")
    private fun installDownloadMessageListener() {
        // Blob downloads of the visible page's own main frame; see DownloadMessage.
        WebViewCompat.addWebMessageListener(this, InjectedScript.nameOf("VireoDownload"), setOf("*")) {
                _, message, sourceOrigin, isMainFrame, reply ->
            if (destroyed.get() || engine.view !== this) return@addWebMessageListener
            val document = downloadMessageDocument(isMainFrame, sourceOrigin, url?.toUri())
                ?: return@addWebMessageListener
            val request = DownloadMessage.parse(message.data) ?: return@addWebMessageListener
            engine.privileged.onDownloadMessage(request, document,
                { if (engine.view === this) webOrigin(url?.toUri()) else null }) {
                // The asynchronous reply belongs to this WebView, never its replacement.
                if (engine.view === this) reply.postMessage(it)
            }
        }
    }

    override fun loadUrl(url: String) {
        certificateWarningLoaded = false
        val target = if (url == Config.HOME_URL_ALIAS) homeAddress() else url
        if (target == null) return loadBlank()
        // The address asked for, before any redirect: the base for ad and home page rules.
        currentOriginalUrl = target.toUri()
        super.loadUrl(target)
    }

    /** Where "about:home" leads with the current settings; null for a blank page. */
    private fun homeAddress(): String? = when (config.homePageMode) {
        Config.HomePageMode.BLANK -> null
        Config.HomePageMode.HOME_PAGE -> Config.HOME_PAGE_URL
        Config.HomePageMode.CUSTOM, Config.HomePageMode.SEARCH_ENGINE ->
            config.homePage.takeIf { it.isNotBlank() } ?: Config.HOME_PAGE_URL
    }

    private fun loadBlank() = loadDataWithBaseURL(null, "", "text/html", "UTF-8", null)

    /** Shows the local warning after WebView has cancelled the failing load. */
    internal fun showCertificateErrorPage(url: String, primaryError: Int, details: String) {
        val template = context.assets.open(CERTIFICATE_WARNING_ASSET).bufferedReader().use { it.readText() }
        val page = CertificateWarningPage.render(AppLanguages.localized(context), template, url, primaryError, details)
        certificateWarningLoaded = true
        loadDataWithBaseURL(ASSET_BASE, page, "text/html", "UTF-8", url)
    }

    /** One blocked request; a burst is reported to the window once, after [BLOCKED_ADS_REPORT_DELAY_MS]. */
    internal fun countBlockedAd() {
        if (destroyed.get()) return
        if (pendingBlockedAds.getAndIncrement() == 0 && !destroyed.get())
            ui.postDelayed(reportBlockedAds, BLOCKED_ADS_REPORT_DELAY_MS)
    }

    internal fun onDocumentStarted(url: String) {
        if (url != ASSET_BASE) certificateWarningLoaded = false
        chromeClient.cancelFileChooser()
        currentOriginalUrl = url.toUri()
        // Refresh cached policy before the fallback injection, so a changed setting
        // cannot inject the previous document policy on older WebView providers.
        mediaPolicy.refresh()
        mediaPolicy.onPageStarted()
    }

    internal fun onDocumentStartReported(url: String) = youtubeAdblock.onPage(url)

    internal fun onDocumentFinished(url: String?) {
        adblockPage.onPageFinished(url)
        // The static home page and the certificate warning need no media or link scripts; other pages get them.
        if (!BridgePagePolicy.isPackagedHomePage(currentOriginalUrl) && !showsCertificateWarning) {
            evaluateJavascript(genericJsInjects(), null)
        }
        youtubeAdblock.onPage(url)
    }

    private fun genericJsInjects(): String = pageScript ?: synchronized(Companion) {
        pageScript ?: InjectedScript.prepare(
            context.assets.open(GENERIC_INJECTS_ASSET).bufferedReader().use { it.readText() }
        ).also { pageScript = it }
    }

    override fun restoreState(inState: Bundle): WebBackForwardList? {
        certificateWarningLoaded = false
        return super.restoreState(inState).also { currentOriginalUrl = url?.toUri() }
    }

    /** In pointer mode the stick and D-pad drive the pointer, not the page. */
    override fun dispatchGenericMotionEvent(event: MotionEvent): Boolean =
        if (pointerMode && RemoteInput.isNavigationSource(event)) false else super.dispatchGenericMotionEvent(event)

    fun usePointer(enabled: Boolean) {
        pointerMode = enabled
    }

    /** A preview of the visible page, at most [PREVIEW_MAX_SIDE] px on its long side; [bitmap] is reused if it fits. */
    fun drawPreview(bitmap: Bitmap?): Bitmap? {
        if (width == 0 || height == 0) return null
        val scale = minOf(1f, PREVIEW_MAX_SIDE / maxOf(width, height))
        val previewWidth = maxOf(1, (width * scale).toInt())
        val previewHeight = maxOf(1, (height * scale).toInt())
        val preview = bitmap?.takeIf { !it.isRecycled && it.width == previewWidth && it.height == previewHeight }
            ?: try {
                createBitmap(previewWidth, previewHeight, Bitmap.Config.RGB_565)
            } catch (error: Throwable) {
                Log.w(TAG, "No memory for the tab preview", error)
                return null
            }
        synchronized(preview) {
            val canvas = Canvas(preview)
            val factor = preview.width / width.toFloat()
            canvas.scale(factor, factor)
            canvas.translate(-scrollX.toFloat(), -scrollY.toFloat())
            super.draw(canvas)
        }
        return preview
    }

    fun hideCustomView() = chromeClient.onHideCustomView()

    fun onFilePicked(resultCode: Int, data: Intent?) = chromeClient.onFilePicked(resultCode, data)

    fun onPermissionsResult(permissions: Array<String>, grantResults: IntArray, typeGeo: Boolean, generation: Long) =
        this.permissions.onAndroidPermissionsResult(permissions, grantResults, typeGeo, generation)

    fun onBlockerToggled(adblockEnabled: Boolean) {
        // Document-start scripts run in this order: list scriptlets need the native JSON functions,
        // which the YouTube filter wraps.
        adblockPage.setEnabled(adblockEnabled)
        youtubeAdblock.setEnabled(adblockEnabled)
    }

    internal fun dismissAuthPrompt() = pageClient.dismissAuthPrompt()

    override fun destroy() {
        chromeClient.cancelFileChooser()
        pageClient.dismissAuthPrompt()
        engine.privileged.invalidateTransfers()
        destroyed.set(true)
        pendingBlockedAds.set(0)
        permissions.destroy()
        ui.removeCallbacks(reportBlockedAds)
        youtubeAdblock.destroy()
        adblockPage.destroy()
        mediaPolicy.destroy()
        super.destroy()
    }

    companion object {
        const val TAG = "BrowserWebView"
        const val LOG_TAG = "VireoBrowserTV WebView"
        private const val ASSET_BASE = "file:///android_asset/"
        private const val CERTIFICATE_WARNING_ASSET = "pages/warning-certificate.html"
        private const val GENERIC_INJECTS_ASSET = "generic_injects.js"
        private const val BLOCKED_ADS_REPORT_DELAY_MS = 250L
        private const val PREVIEW_MAX_SIDE = 480f
        @Volatile private var pageScript: String? = null
    }
}
