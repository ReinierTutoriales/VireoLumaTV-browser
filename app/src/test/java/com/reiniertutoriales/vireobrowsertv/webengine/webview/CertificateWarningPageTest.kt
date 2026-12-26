package com.reiniertutoriales.vireobrowsertv.webengine.webview

import android.net.http.SslError
import com.reiniertutoriales.vireobrowsertv.R
import com.reiniertutoriales.vireobrowsertv.VireoBrowserTVApp
import com.reiniertutoriales.vireobrowsertv.model.BrowserTab
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(application = VireoBrowserTVApp::class, sdk = [28])
class CertificateWarningPageTest {

    @Test fun theAddressWarningTracksOnlyTheActiveCertificatePage() {
        val engine = WebViewPageEngine(BrowserTab())
        val url = "https://example.test/"
        val assetBase = "file:///android_asset/"
        try {
            val page = engine.createView(RuntimeEnvironment.getApplication()) as BrowserWebView
            page.onDocumentStarted(assetBase)
            assertFalse("The asset base alone is not a warning", engine.showsCertificateWarning)
            page.showCertificateErrorPage(url, SslError.SSL_UNTRUSTED, "Untrusted issuer")
            page.onDocumentStarted(assetBase)
            assertTrue("The toolbar shows the active warning", engine.showsCertificateWarning)
            page.loadUrl(url)
            assertFalse("Starting a new navigation clears the previous warning", engine.showsCertificateWarning)
            page.showCertificateErrorPage(url, SslError.SSL_UNTRUSTED, "Untrusted issuer")
            page.onDocumentStarted(assetBase)
            assertTrue(engine.showsCertificateWarning)
            page.onDocumentStarted("https://another.test/")
            assertFalse("Navigating away clears the warning", engine.showsCertificateWarning)
        } finally {
            engine.detach(destroyView = true)
        }
    }

    @Test fun theWarningPageGetsNoMediaOrLinkScripts() {
        val engine = WebViewPageEngine(BrowserTab())
        val assetBase = "file:///android_asset/"
        try {
            val page = engine.createView(RuntimeEnvironment.getApplication()) as BrowserWebView
            page.onDocumentStarted("https://example.test/")
            page.onDocumentFinished("https://example.test/")
            assertTrue("A web page gets them", shadowOf(page).lastEvaluatedJavascript.orEmpty().contains(MEDIA_SCRIPT))

            page.showCertificateErrorPage("https://bad.test/", SslError.SSL_UNTRUSTED, "Untrusted issuer")
            page.onDocumentStarted(assetBase)
            // Shadow WebView keeps only the last script: a marker shows whether anything followed.
            page.evaluateJavascript("void 0", null)
            page.onDocumentFinished(assetBase)
            assertFalse(shadowOf(page).lastEvaluatedJavascript.orEmpty().contains(MEDIA_SCRIPT))
        } finally {
            engine.detach(destroyView = true)
        }
    }

    @Test fun warningsMatchTheFailingNavigationNotOtherResourcesOnTheSameHost() {
        val url = "https://example.test/watch?v=1"
        assertTrue(CertificateWarningPage.matchesPage(url, "$url#details"))
        assertFalse(CertificateWarningPage.matchesPage("https://example.test/image.jpg", url))
        assertFalse(CertificateWarningPage.matchesPage("https://example.test/watch?v=2", url))
        assertFalse(CertificateWarningPage.matchesPage("https://other.test/watch?v=1", url))
        assertFalse(CertificateWarningPage.matchesPage(url, "https://example.test:8443/watch?v=1"))
        assertFalse(CertificateWarningPage.matchesPage(null, null))
    }

    @Test fun valuesAreEscapedAndUnknownPlaceholdersEmpty() {
        assertEquals("<p>&lt;b&gt;x&lt;/b&gt; &amp; </p>",
            CertificateWarningPage.fill("<p>{{a}} &amp; {{missing}}</p>", mapOf("a" to "<b>x</b>")))
    }

    @Test fun everyErrorHasItsOwnOrAGenericDescription() {
        assertEquals(R.string.cert_expired, CertificateWarningPage.describe(SslError.SSL_EXPIRED))
        assertEquals(R.string.cert_wrong_site, CertificateWarningPage.describe(SslError.SSL_IDMISMATCH))
        assertEquals(R.string.cert_bad_date, CertificateWarningPage.describe(SslError.SSL_NOTYETVALID))
        assertEquals(R.string.cert_bad_date, CertificateWarningPage.describe(SslError.SSL_DATE_INVALID))
        assertEquals(R.string.cert_untrusted, CertificateWarningPage.describe(SslError.SSL_UNTRUSTED))
        assertEquals(R.string.cert_invalid, CertificateWarningPage.describe(SslError.SSL_INVALID))
    }

    @Test fun thePackagedTemplateIsFilledCompletely() {
        val context = RuntimeEnvironment.getApplication()
        val template = context.assets.open("pages/warning-certificate.html").bufferedReader().use { it.readText() }
        val page = CertificateWarningPage.render(context, template, "https://bad.example/<x>", SslError.SSL_UNTRUSTED,
            "Issued by: <Evil CA>")
        assertFalse("Every placeholder is filled", page.contains("{{"))
        assertTrue(page.contains(">bad.example<"))
        assertTrue(page.contains(context.getString(R.string.cert_untrusted)))
        assertTrue("Certificate details are escaped", page.contains("&lt;Evil CA&gt;") && !page.contains("<Evil CA>"))
        assertTrue("The safe exit stays focusable", page.contains("id=\"back\" autofocus"))
        assertTrue("The fallback is the app-owned home document",
            page.contains("data-home=\"${com.reiniertutoriales.vireobrowsertv.Config.HOME_PAGE_URL}\""))
        assertFalse("A warning cannot approve a certificate", page.contains("VireoCertificate") || page.contains("id=\"proceed\""))
    }

    private companion object {
        /** Defined only by generic_injects.js. */
        const val MEDIA_SCRIPT = "shared.togglePlayback"
    }
}
