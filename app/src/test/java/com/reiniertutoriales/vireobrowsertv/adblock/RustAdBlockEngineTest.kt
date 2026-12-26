package com.reiniertutoriales.vireobrowsertv.adblock

import android.net.Uri
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.io.File
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/** Runs the real adblock-rust engine (host build of native/adblock-jni) through the JNI bridge. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28])
class RustAdBlockEngineTest {
    private val rules = """
        ||ads.example^
        @@||ads.example/allowed^
        ||cdn.example/ads/*${'$'}script,redirect=noopjs
        ||video.example/vast/*${'$'}xhr,3p,redirect=noop-vast4.xml
        ||tracker.example^${'$'}3p
        stream.*##.player-overlay
        example.test##.ad-box
        stream.*##+js(nostif, adblock)
        example.test##+js(set, canRunAds, true)
        example.test#@#+js(set, canRunAds, true)
        example.test##+js(acs, document.createElement, popunder)
    """.trimIndent()

    private val engine = RustAdBlockEngine { AdblockResources.json(RuntimeEnvironment.getApplication()) }
    private val page = Uri.parse("https://stream.example/watch")

    private fun ContentBlocker.decision(url: String, type: String) = check(Uri.parse(url), type, page)

    @Test fun nativeAllowReturnsANullReference() {
        assertTrue(RustAdblock.isAvailable)
        val handle = RustAdblock.nativeCompile(arrayOf("||ads.example^"), booleanArrayOf(false), "[]")
        assertNotEquals(0L, handle)
        try {
            assertNull(RustAdblock.nativeVerdict(handle, "https://cdn.example/app.js", page.toString(), "script", "GET"))
            assertEquals("!", RustAdblock.nativeVerdict(handle, "https://ads.example/ad.js", page.toString(), "script", "GET"))
        } finally { RustAdblock.nativeDestroy(handle) }
    }

    @Test fun pingRuleLeavesOrdinaryPostsToTheSameUrlAlone() {
        val blocker = engine.compile("||audit.example^\$ping")!!
        val url = Uri.parse("https://audit.example/click")
        try {
            assertTrue(blocker.verdict(url, "ping", page, "POST").blocked)
            assertFalse(blocker.verdict(url, "xhr", page, "POST").blocked)
        } finally { blocker.release() }
    }

    @Test fun shouldBlockMatchesCheckForSiteContextAndAfterRelease() {
        val blocker = engine.compile("||tracker.example^\\$3p")!!
        val target = Uri.parse("https://tracker.example/pixel.gif")
        val sameSite = Uri.parse("https://tracker.example/")
        val thirdParty = Uri.parse("https://stream.example/")
        try {
            assertEquals(blocker.check(target, "image", thirdParty) != ContentBlocker.ALLOW,
                blocker.shouldBlock(target, "image", "stream.example"))
            assertEquals(blocker.check(target, "image", sameSite) != ContentBlocker.ALLOW,
                blocker.shouldBlock(target, "image", "tracker.example"))
        } finally { blocker.release() }
        assertFalse(blocker.shouldBlock(target, "image", "stream.example"))
    }

    @Test fun regexPopupRuleAndExceptionOnlyScreenNewWindows() {
        val blocker = engine.compile("""
            /^https?:\/\/([a-z0-9]+\.)?evil\.test\/pop\?id=[0-9]+${'$'}/${'$'}popup,domain=stream.example
            @@/^https?:\/\/ok\.evil\.test\/pop\?id=[0-9]+${'$'}/${'$'}popup,domain=stream.example
            ||evil.test^${'$'}popunder,domain=under.example
        """.trimIndent())!!
        try {
            assertTrue(blocker.shouldBlock(Uri.parse("https://cdn.evil.test/pop?id=42"), "popup", "stream.example"))
            assertFalse(blocker.shouldBlock(Uri.parse("https://ok.evil.test/pop?id=42"), "popup", "stream.example"))
            assertFalse(blocker.shouldBlock(Uri.parse("https://cdn.evil.test/pop?id=42"), "popup", "other.example"))
            assertTrue(blocker.shouldBlock(Uri.parse("https://cdn.evil.test/"), "popup", "under.example"))
            assertFalse(blocker.shouldBlock(Uri.parse("https://cdn.evil.test/pop?id=42"), "document", "stream.example"))
        } finally {
            blocker.release()
        }
    }

    @Test fun uBlockSyntaxBlocksRedirectsAndHonoursExceptions() {
        assertTrue("host library must be loaded", RustAdblock.isAvailable)
        val blocker = engine.compile(rules)!!
        try {
            assertEquals(ContentBlocker.BLOCK, blocker.decision("https://ads.example/banner.js", "script"))
            assertEquals(ContentBlocker.ALLOW, blocker.decision("https://ads.example/allowed", "script"))
            assertEquals(ContentBlocker.ALLOW, blocker.decision("https://stream.example/app.js", "script"))
            // "3p" only applies to third-party requests.
            assertEquals(ContentBlocker.BLOCK, blocker.decision("https://tracker.example/t.gif", "image"))
            assertEquals(ContentBlocker.ALLOW, blocker.check(Uri.parse("https://tracker.example/t.gif"), "image",
                Uri.parse("https://tracker.example/")))
            assertFalse(blocker.verdict(Uri.parse("https://tracker.example/t.gif"), "image",
                Uri.parse("https://tracker.example/watch?v=123&list=abc#t=10")).blocked)
            assertTrue(blocker.verdict(Uri.parse("https://tracker.example/t.gif"), "image",
                Uri.parse("https://stream.example/watch?v=123&list=abc#t=10")).blocked)
            // $redirect: blocked, but the page gets a harmless resource instead of an error.
            assertEquals(ContentBlocker.BLOCK_REDIRECT, blocker.decision("https://cdn.example/ads/loader.js", "script"))
            val js = blocker.verdict(Uri.parse("https://cdn.example/ads/loader.js"), "script", page).redirect!!
            assertTrue(js, js.startsWith("data:application/javascript;base64,"))
            val vast = blocker.verdict(Uri.parse("https://video.example/vast/1.xml"), "xhr", page).redirect!!
            assertTrue(String(android.util.Base64.decode(vast.substringAfter(','), 0)).contains("<VAST version=\"4.0\">"))
        } finally { blocker.release() }
    }

    @Test fun trustedScriptletsRunOnlyFromTrustedListsAndSurviveTheCache() {
        val list = "site.test##+js(trusted-set-constant, adsOff, 1)\nsite.test##+js(trusted-rpnt, script, ad, x)\n" +
            "site.test##+js(set, canRunAds, true)\nsite.test##+js(rpnt, script, ad, y)"
        fun names(blocker: ContentBlocker) = Regex("""/\*@VIREO@\*/\["([^"]+)"""")
            .findAll(JSONObject(blocker.pageFilters("https://site.test/")).optString("script")).map { it.groupValues[1] }.toList()
        val custom = engine.compile(listOf(list), listOf(false))!!
        val ubo = engine.compile(listOf(list), listOf(true))!!
        val unflagged = engine.compile(list)!!
        val file = File.createTempFile("trusted", ".dat")
        try {
            // A custom subscription keeps the plain scriptlets but cannot reach trusted-* ones.
            assertEquals(listOf("set-constant", "replace-node-text"), names(custom).sorted().reversed())
            assertEquals(listOf("trusted-set-constant", "set-constant", "replace-node-text", "replace-node-text"),
                names(ubo).sortedDescending())
            assertEquals(names(custom).sorted(), names(unflagged).sorted())
            assertTrue(ubo.serialize(file))
            val restored = engine.deserialize(file)!!
            assertEquals(names(ubo).sorted(), names(restored).sorted())
            restored.release()
        } finally { custom.release(); ubo.release(); unflagged.release(); file.delete() }
    }

    @Test fun denyallowAndToRulesApplyThroughTheBridgeAndCache() {
        val blocker = engine.compile("*${'$'}script,3p,denyallow=cdn.test,domain=site.test\n||track.test^${'$'}xhr,to=~ok.track.test")!!
        val file = File.createTempFile("scoped", ".dat")
        try {
            assertTrue(blocker.serialize(file))
            val restored = engine.deserialize(file)!!
            try {
                for (b in listOf(blocker, restored)) {
                    val site = Uri.parse("https://www.site.test/")
                    assertEquals(ContentBlocker.BLOCK, b.check(Uri.parse("https://ads.example/a.js"), "script", site))
                    assertEquals(ContentBlocker.ALLOW, b.check(Uri.parse("https://x.cdn.test/a.js"), "script", site))
                    assertEquals(ContentBlocker.ALLOW, b.check(Uri.parse("https://ads.example/a.js"), "script", page))
                    assertTrue(b.verdict(Uri.parse("https://track.test/p"), "xhr", page).blocked)
                    assertFalse(b.verdict(Uri.parse("https://ok.track.test/p"), "xhr", page).blocked)
                }
            } finally { restored.release() }
        } finally { blocker.release(); file.delete() }
    }

    @Test fun methodRulesMatchTheRequestMethodThroughTheBridge() {
        val blocker = engine.compile("||probe.example^${'$'}xhr,method=head,redirect=noopjs\n||api.example/log${'$'}xhr,method=post")!!
        try {
            fun verdict(url: String, method: String) = blocker.verdict(Uri.parse(url), "xhr", page, method)
            assertTrue(verdict("https://probe.example/ad.js", "HEAD").redirect!!.startsWith("data:"))
            assertFalse(verdict("https://probe.example/ad.js", "GET").blocked)
            assertTrue(verdict("https://api.example/log", "POST").blocked)
            assertFalse("Callers without a method keep GET", blocker.verdict(Uri.parse("https://api.example/log"), "xhr", page).blocked)
        } finally { blocker.release() }
    }

    @Test fun oneVerdictCarriesBlockRedirectAndExceptionsLikeCheck() {
        val blocker = engine.compile(rules)!!
        try {
            fun verdict(url: String, type: String) = blocker.verdict(Uri.parse(url), type, page)
            val blocked = verdict("https://ads.example/banner.js", "script")
            assertTrue(blocked.blocked); assertNull(blocked.redirect)
            assertFalse("@@ exception", verdict("https://ads.example/allowed", "script").blocked)
            assertFalse(verdict("https://stream.example/app.js", "script").blocked)
            val redirected = verdict("https://cdn.example/ads/loader.js", "script")
            assertTrue(redirected.blocked)
            assertTrue(redirected.redirect!!.startsWith("data:application/javascript;base64,"))
            // The verdict and check agree on every case.
            listOf("https://ads.example/banner.js" to "script", "https://ads.example/allowed" to "script",
                "https://cdn.example/ads/loader.js" to "script", "https://tracker.example/t.gif" to "image",
                "https://video.example/vast/1.xml" to "xhr").forEach { (url, type) ->
                val code = blocker.check(Uri.parse(url), type, page)
                val v = verdict(url, type)
                assertEquals(url, code != ContentBlocker.ALLOW, v.blocked)
                assertEquals(url, code == ContentBlocker.BLOCK_REDIRECT, v.redirect != null)
            }
        } finally { blocker.release() }
        assertFalse("A released engine allows", blocker.verdict(Uri.parse("https://ads.example/x"), "script", page).blocked)
    }

    @Test fun infixHostnameBoundariesUseThePositionOfTheActualMatch() {
        val blocker = engine.compile("||foo.bar")!!
        try {
            assertEquals(ContentBlocker.BLOCK, blocker.decision("https://a.foo.bar.baz/asset.js", "script"))
            assertEquals(ContentBlocker.ALLOW, blocker.decision("https://abc.foo.barx.test/asset.js", "script"))
        } finally { blocker.release() }
    }

    @Test fun pageFiltersResolveEntitiesAliasesAndScriptletExceptions() {
        val blocker = engine.compile(rules)!!
        try {
            val stream = JSONObject(blocker.pageFilters("https://stream.example/watch"))
            assertEquals(".player-overlay", stream.getJSONArray("hide").getString(0))
            // The uBO alias "nostif" resolves to our canonical template.
            assertTrue(stream.getString("script"), stream.getString("script").contains("[\"no-setTimeout-if\",[\"adblock\""))
            val example = JSONObject(blocker.pageFilters("https://www.example.test/"))
            val script = example.getString("script")
            assertFalse("#@#+js exception removes set-constant", script.contains("set-constant"))
            assertTrue(script, script.contains("[\"abort-current-script\",[\"document.createElement\",\"popunder\""))
            assertEquals("{\"generichide\":false,\"hide\":[],\"procedural\":[],\"script\":\"\"}",
                blocker.pageFilters("https://unrelated.example/"))
        } finally { blocker.release() }
    }

    @Test fun redirectRulesWithoutAShippedResourceAreDroppedLikeInUBlockOrigin() {
        // uBO discards a filter whose redirect resource it lacks; blocking without a replacement
        // would break players waiting for e.g. the IMA SDK.
        val blocker = engine.compile(listOf(
            "||ima.example/sdk.js\$script,redirect=unknown-sdk.js\n||media.example/ad.mp4\$media,redirect=noop-9s.mp4:5\n" +
                "||imasdk.example/ima3.js\$script,redirect=google-ima.js\n||media.example/ad.mp3\$media,redirect=noopmp3-0.1s\n" +
                "||popads.example/pop.js\$script,redirect=popads.net.js\n||bab.example/ad.js\$script,redirect=nobab2.js:10\n" +
                "||dc.example/ad_status.js\$script,redirect=doubleclick_instream_ad_status.js:5\n" +
                "||vmap.example/vmap.xml\$xhr,redirect=noop-vmap1.0.xml:5",
            "||known.example/ad.js\$script,redirect=noopjs:5\n||blocked.example^\nexample.test##.redirect-banner\nexample.test##+js(nobab2)"
        ))!!
        try {
            assertEquals(ContentBlocker.ALLOW, blocker.decision("https://ima.example/sdk.js", "script"))
            assertEquals(ContentBlocker.ALLOW, blocker.decision("https://media.example/ad.mp4", "media"))
            // Shipped stand-ins: the IMA SDK, silent media, and dual scriptlet/redirect resources.
            assertEquals(ContentBlocker.BLOCK_REDIRECT, blocker.decision("https://imasdk.example/ima3.js", "script"))
            val ima = blocker.verdict(Uri.parse("https://imasdk.example/ima3.js"), "script", page).redirect!!
            assertTrue(String(android.util.Base64.decode(ima.substringAfter(','), 0)).contains("AdsLoader"))
            val mp3 = blocker.verdict(Uri.parse("https://media.example/ad.mp3"), "media", page).redirect!!
            assertTrue(mp3, mp3.startsWith("data:audio/mp3;base64,"))
            assertNotNull(blocker.verdict(Uri.parse("https://popads.example/pop.js"), "script", page).redirect)
            assertNotNull(blocker.verdict(Uri.parse("https://bab.example/ad.js"), "script", page).redirect)
            assertNotNull(blocker.verdict(Uri.parse("https://dc.example/ad_status.js"), "script", page).redirect)
            assertNotNull(blocker.verdict(Uri.parse("https://vmap.example/vmap.xml"), "xhr", page).redirect)
            assertEquals(ContentBlocker.BLOCK_REDIRECT, blocker.decision("https://known.example/ad.js", "script"))
            assertEquals(ContentBlocker.BLOCK, blocker.decision("https://blocked.example/x.js", "script"))
            // Cosmetic lines that merely contain the word are kept, and dual resources still inject scriptlet markers.
            val cosmetic = blocker.pageFilters("https://example.test/")
            assertTrue(cosmetic.contains(".redirect-banner"))
            assertTrue(org.json.JSONObject(cosmetic).getString("script").contains("[\"nobab\""))
        } finally { blocker.release() }
    }

    @Test fun adLoadersThatSitesUseAsDetectorsAreReplaced() {
        val names = listOf("nitropay_ads.js", "adthrive_abd.js", "hd-main.js", "sensors-analytics.js")
        val blocker = engine.compile(names.joinToString("\n") { "||cdn.example/$it\$script,redirect=$it" })!!
        try {
            for (name in names) {
                val answer = blocker.verdict(Uri.parse("https://cdn.example/$name"), "script", page)
                assertTrue(name, answer.redirect.orEmpty().startsWith("data:application/javascript;base64,"))
            }
        } finally { blocker.release() }
    }

    @Test fun rulesForAnEmbeddedPlayerApplyToItsOwnFrame() {
        val blocker = engine.compile("||cdn.example/ads.js\$script,domain=player.example\n*/own-ad.js\$script,1p,domain=player.example")!!
        try {
            val site = Uri.parse("https://site.example/")
            val headers = mapOf("Referer" to "https://player.example/")
            for (ad in listOf("https://cdn.example/ads.js", "https://player.example/own-ad.js").map(Uri::parse)) {
                val frame = AdblockRequestClassifier.pageContext(ad, site, false, headers)
                assertTrue("$ad", blocker.verdict(ad, "script", frame).blocked)
                assertFalse("The embedding page is not the rule's site", blocker.verdict(ad, "script", site).blocked)
            }
        } finally { blocker.release() }
    }

    @Test fun genericClassAndIdHidingHonoursExceptionsAndGenerichide() {
        val blocker = engine.compile("##.ad-banner\n###sponsor\nexample.test#@#.ad-banner\n@@||plain.test^\$generichide")!!
        try {
            val selectors = JSONArray(blocker.hiddenSelectors("https://news.example/", "ad-banner content", "sponsor main"))
            val list = (0 until selectors.length()).map { selectors.getString(it) }.toSet()
            assertEquals(setOf(".ad-banner", "#sponsor"), list)
            assertEquals("[\"#sponsor\"]", blocker.hiddenSelectors("https://example.test/", "ad-banner", "sponsor"))
            assertEquals("[]", blocker.hiddenSelectors("https://plain.test/", "ad-banner", "sponsor"))
        } finally { blocker.release() }
    }

    @Test fun replacementsEchoTheOriginOfCredentialedRequests() {
        val headers = AdblockSurrogates.replacementHeaders(mapOf("origin" to "https://stream.example"))
        assertEquals("https://stream.example", headers["Access-Control-Allow-Origin"])
        assertEquals("true", headers["Access-Control-Allow-Credentials"])
        assertEquals("*", AdblockSurrogates.replacementHeaders(emptyMap())["Access-Control-Allow-Origin"])
        assertEquals("*", AdblockSurrogates.replacementHeaders(mapOf("Origin" to "null"))["Access-Control-Allow-Origin"])
    }

    @Test fun serializedRulesRestoreAndAnswerFromManyThreads() {
        val compiled = engine.compile(rules)!!
        val file = File.createTempFile("adblock", ".dat")
        try {
            assertTrue(compiled.serialize(file))
            compiled.release()
            assertEquals("released rules allow everything", ContentBlocker.ALLOW,
                compiled.decision("https://ads.example/banner.js", "script"))
            val restored = engine.deserialize(file)!!
            val urls = (0 until 400).map { if (it % 2 == 0) "https://ads.example/$it.js" else "https://stream.example/$it.js" }
            val pool = Executors.newFixedThreadPool(4)
            try {
                val results = (0 until 4).map { pool.submit<List<Int>> { urls.map { restored.decision(it, "script") } } }
                    .map { it.get(10, TimeUnit.SECONDS) }
                results.forEach { list ->
                    list.forEachIndexed { i, r -> assertEquals(if (i % 2 == 0) ContentBlocker.BLOCK else ContentBlocker.ALLOW, r) }
                }
            } finally {
                pool.shutdownNow()
                restored.release()
            }
        } finally { file.delete() }
    }
}
