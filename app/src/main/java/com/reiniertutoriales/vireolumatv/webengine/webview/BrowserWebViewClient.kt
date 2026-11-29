package com.reiniertutoriales.vireolumatv.webengine.webview

import com.reiniertutoriales.vireolumatv.utils.AppLanguages
import android.graphics.Bitmap
import android.net.Uri
import android.net.http.SslError
import android.util.Log
import android.webkit.HttpAuthHandler
import android.webkit.RenderProcessGoneDetail
import android.webkit.SslErrorHandler
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.core.net.toUri
import com.reiniertutoriales.vireolumatv.Config
import com.reiniertutoriales.vireolumatv.R
import com.reiniertutoriales.vireolumatv.adblock.AdblockSurrogates
import java.io.IOException
import java.net.URLConnection

/**
 * Navigation and loading of one page: popup and tab-under guards, the packaged home page,
 * ad blocking, page lifecycle, certificate errors and HTTP authentication ([HttpAuthPrompts]).
 */
internal class BrowserWebViewClient(private val view: BrowserWebView) : WebViewClient() {
    // Capture on construction; request interception runs off the WebView UI thread.
    private val resourceContext = view.context.applicationContext
    private val window get() = view.window
    private val engine get() = view.engine
    private val authPrompts = HttpAuthPrompts { this.view.context }
    private val topLevel = TopLevelLoad()

    /** The top-level load became a download: no page will be shown for it. */
    fun onTopLevelLoadEnded() = topLevel.ended()

    override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean {
        if (request.isForMainFrame) {
            // A popunder's redirect chain (ad network, then advertiser) arrives here.
            if (engine.onPopupNavigation(request.url)) return true
            // Links, scripts and redirects only: loadUrl() from the address bar never comes here.
            if (engine.isTabUnderAd(request.url)) return true
        }
        val handled = window?.interceptNavigation(request.url.toString()) == true
        if (!handled && request.isForMainFrame) topLevel.requested(request.url)
        return handled
    }

    override fun shouldInterceptRequest(view: WebView, request: WebResourceRequest): WebResourceResponse? {
        // window.open(url) loads its first document without shouldOverrideUrlLoading.
        if (request.isForMainFrame && engine.onPopupNavigation(request.url)) return BlockedResponses.blocked()
        if (request.isForMainFrame) {
            topLevel.requested(request.url)
            engine.networkFailure.requested()
        }
        val page = this.view.currentOriginalUrl
        val fromHome = BridgePagePolicy.isPackagedHomePage(page)
        if (fromHome) StartPageAssets.shouldInterceptRequest(request)?.let { return it }
        // A history request can reach interception before onPageStarted updates the current page.
        if (fromHome || request.isForMainFrame) {
            val homeAsset = safeHomeAssetPath(request.url.toString())
            if (homeAsset != null && (fromHome || homeAsset == HomePage.FILE)) {
                return homePageAsset(homeAsset) ?: super.shouldInterceptRequest(view, request)
            }
        }
        if (page == null || window?.blocksAds != true) return super.shouldInterceptRequest(view, request)
        val verdict = engine.adVerdict(request, page)
        if (!verdict.blocked) return super.shouldInterceptRequest(view, request)
        this.view.countBlockedAd()
        verdict.redirect?.let { BlockedResponses.dataUrl(it, request.requestHeaders) }?.let { return it }
        return AdblockSurrogates.responseFor(resourceContext, request.url, request.requestHeaders) ?: BlockedResponses.blocked()
    }

    /** The packaged home page is served from assets/pages/home under its own https address. */
    private fun homePageAsset(relative: String): WebResourceResponse? {
        if (relative == HomeFavorites.PATH) return HomeFavorites.response()
        val path = "pages/home/$relative"
        if (relative == HomePage.FILE) return HomePage.response(AppLanguages.localized(resourceContext), path)
        return try {
            WebResourceResponse(URLConnection.guessContentTypeFromName(path) ?: "application/octet-stream", "UTF-8", resourceContext.assets.open(path))
        } catch (_: IOException) {
            Log.w(BrowserWebView.TAG, "Home page asset not found: $path")
            null
        }
    }

    override fun onPageStarted(view: WebView, url: String, favicon: Bitmap?) {
        super.onPageStarted(view, url, favicon)
        topLevel.committed(url.toUri())
        this.view.onDocumentStarted(url)
        engine.onPageStarted(url)
        this.view.onDocumentStartReported(url)
    }

    override fun onPageFinished(view: WebView, url: String?) {
        super.onPageFinished(view, url)
        window?.onPageFinished(url)
        engine.onPopupPageFinished(url)
        this.view.onDocumentFinished(url)
    }

    override fun onReceivedError(view: WebView, request: WebResourceRequest, error: WebResourceError) {
        logStream(request.url) { "transport=${error.errorCode}" }
        if (request.isForMainFrame) {
            topLevel.ended()
            val url = request.url.toString()
            if (engine.networkFailure.failed(url, error.errorCode)) window?.onMainFrameNetworkError(url)
        }
        super.onReceivedError(view, request, error)
    }

    override fun onReceivedHttpError(view: WebView, request: WebResourceRequest, response: WebResourceResponse) {
        logStream(request.url) { "http=${response.statusCode}" }
        super.onReceivedHttpError(view, request, response)
    }

    /** Video stream failures are the ones worth a log line, within a budget. */
    private inline fun logStream(url: Uri, detail: () -> String) {
        val kind = StreamDiagnostics.kind(url) ?: return
        if (view.streamLogBudget.allow()) Log.w(BrowserWebView.LOG_TAG, "Stream $kind ${detail()} host=${url.host}")
    }

    override fun onRenderProcessGone(view: WebView, detail: RenderProcessGoneDetail): Boolean = engine.onRenderProcessGone(view)

    /**
     * A certificate error stops the load. Only the certificate the user accepted on the warning page,
     * for that same host and only once, may proceed. Errors of other hosts' resources are not shown
     * as a page warning.
     */
    override fun onReceivedSslError(view: WebView, handler: SslErrorHandler, error: SslError) {
        Log.e(BrowserWebView.TAG, "Certificate error for ${error.url?.toUri()?.host}")
        val owner = this.view
        val trusted = owner.trustedCertificate
        if (trusted != null && CertificateTrust.mayProceed(trusted, error)) {
            owner.trustedCertificate = null
            owner.lastSSLError = null
            owner.onCertificateProceeded(error.url)
            handler.proceed()
            return
        }
        handler.cancel()
        val page = owner.currentOriginalUrl ?: return
        if (error.url?.toUri()?.host == page.host) owner.showCertificateErrorPage(error)
    }

    override fun onScaleChanged(view: WebView?, oldScale: Float, newScale: Float) {
        super.onScaleChanged(view, oldScale, newScale)
        window?.onScale(newScale)
    }

    override fun doUpdateVisitedHistory(view: WebView?, url: String, isReload: Boolean) {
        if (!isReload) window?.onVisited(url)
    }

    override fun onReceivedHttpAuthRequest(view: WebView?, handler: HttpAuthHandler?, host: String?, realm: String?) {
        handler ?: return
        authPrompts.request(host, realm, topLevel.shown, topLevel.loading, object : HttpAuthPrompts.Answer {
            override fun proceed(user: String, password: String) = handler.proceed(user, password)
            override fun cancel() = handler.cancel()
        })
    }
}

/** Reject traversal, encoded separators, queries and fragments before addressing local assets. */
internal fun safeHomeAssetPath(address: String): String? {
    val uri = runCatching { address.toUri() }.getOrNull() ?: return null
    val base = Config.HOME_PAGE_URL.toUri()
    if (!uri.scheme.equals(base.scheme, true) || !uri.host.equals(base.host, true) ||
        uri.port != base.port || uri.encodedUserInfo != null ||
        uri.encodedQuery != null || uri.encodedFragment != null) return null
    val basePath = base.encodedPath.orEmpty()
    val path = uri.encodedPath.orEmpty()
    if (!path.startsWith(basePath)) return null
    val encoded = path.removePrefix(basePath)
    if (encoded.isEmpty() || encoded == "/") return "index.html"
    if (encoded.startsWith("/") || encoded.contains('%') || encoded.contains('\\') ||
        encoded.split('/').any { it.isEmpty() || it == "." || it == ".." }) return null
    return encoded
}

