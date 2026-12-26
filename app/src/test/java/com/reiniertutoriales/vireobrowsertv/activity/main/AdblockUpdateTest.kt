package com.reiniertutoriales.vireobrowsertv.activity.main

import android.net.Uri
import android.os.Looper
import com.reiniertutoriales.vireobrowsertv.VireoBrowserTVApp
import com.reiniertutoriales.vireobrowsertv.adblock.*
import com.sun.net.httpserver.HttpServer
import kotlinx.coroutines.Job
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.io.File
import java.net.InetSocketAddress
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

@RunWith(RobolectricTestRunner::class)
@Config(application = VireoBrowserTVApp::class, sdk = [28])
class AdblockUpdateTest {
    @Test fun configuredListNamesReflectActualSources() {
        val model = AdBlocker(autoLoad = false)
        try {
            assertEquals(listOf("EasyList", "EasyPrivacy", "EasyList Spanish", "uBlock filters",
                "uBlock Quick fixes", "uBlock Unbreak", "uBlock Badware risks",
                "AdGuard Base", "AdGuard Spanish/Portuguese"),
                model.configuredListNames(com.reiniertutoriales.vireobrowsertv.Config.DEFAULT_ADBLOCK_LIST_URL))
            assertEquals(listOf("Custom"), model.configuredListNames("https://example.com/custom.txt"))
        } finally {
            model.clear()
        }
    }

    @Test fun expiredCacheBlocksWhileDownloadingAndFailedRefreshKeepsWorkingRules() {
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val failedDownload = AtomicBoolean(false)
        var compiles = 0
        var restores = 0
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/") { exchange ->
            entered.countDown()
            release.await(5, TimeUnit.SECONDS)
            val text = if (failedDownload.get()) "<html>error</html>" else "||new-ads.test^"
            val bytes = text.toByteArray()
            exchange.sendResponseHeaders(200, bytes.size.toLong())
            exchange.responseBody.use { it.write(bytes) }
        }
        server.start()
        fun blocker(host: String) = object : ContentBlocker {
            override fun shouldBlock(url: Uri, type: String?, baseHost: String) = url.host == host
            override fun serialize(file: File): Boolean { file.writeText(host); return true }
        }
        val engine = object : ContentBlockerEngine {
            override val cacheFileName = "update-test.dat"
            override fun compile(filterLists: List<String>): ContentBlocker {
                compiles++
                return blocker("new-ads.test")
            }
            override fun deserialize(file: File): ContentBlocker? {
                restores++
                return if (file.exists()) blocker(file.readText()) else null
            }
        }
        val model = AdBlocker(engine, autoLoad = false)
        val source = "http://127.0.0.1:${server.address.port}/"
        model.config.blockListUrl.value = source
        model.config.blockListUpdatedAt = 0
        model.config.blockListRetryAt = 0
        val cache = AdblockCache.fileFor(VireoBrowserTVApp.instance.filesDir, engine, source)
        cache.writeText("old-ads.test")
        fun blocks(host: String) = model.isAd(Uri.parse("https://$host/banner"), "image", Uri.parse("https://page.test"))
        try {
            val job = model.loadBlockList(true)
            shadowOf(Looper.getMainLooper()).idle()
            assertTrue("Download must start", entered.await(5, TimeUnit.SECONDS))
            assertTrue("Cached blocker must be installed before the response arrives", blocks("old-ads.test"))
            release.countDown()
            finish(job)
            assertTrue(blocks("new-ads.test"))
            assertFalse(blocks("old-ads.test"))
            assertEquals(1, compiles)
            assertEquals(1, restores)
            assertTrue("A downloaded list is not reported as unavailable", model.unavailableLists.value.isEmpty())
            val successTime = model.config.blockListUpdatedAt
            failedDownload.set(true)
            finish(model.loadBlockList(true))
            assertTrue(blocks("new-ads.test"))
            assertEquals("Failed downloads should not recompile cached rules", 1, compiles)
            assertEquals("An existing native client should not be deserialized again", 1, restores)
            assertFalse(model.listLoading.value)
            assertEquals(successTime, model.config.blockListUpdatedAt)
            assertEquals(AdBlocker.UpdateResult.CACHED, model.updateResult.value)
            assertEquals(listOf("Custom"), model.unavailableLists.value)
            assertTrue(model.config.blockListRetryAt > System.currentTimeMillis())
        } finally {
            release.countDown()
            model.clear()
            server.stop(0)
            cache.delete()
            File(VireoBrowserTVApp.instance.filesDir, "adblock_list_custom_${AdblockCache.sourceKey(source)}.txt").delete()
        }
    }

    @Test fun reconnectDoesNotBypassTheRetryDelayAfterAnHttpError() =
        assertReconnectKeepsBackoff(listOf("/backoff.txt"))

    @Test fun reconnectKeepsBackoffWhenA503PrecedesATransportFailure() =
        assertReconnectKeepsBackoff(listOf("/backoff.txt", "/disconnect"))

    @Test fun reconnectKeepsBackoffWhenATransportFailurePrecedesA503() =
        assertReconnectKeepsBackoff(listOf("/disconnect", "/backoff.txt"))

    private fun assertReconnectKeepsBackoff(paths: List<String>) {
        val requests = java.util.concurrent.atomic.AtomicInteger()
        val release = CountDownLatch(1)
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/") { exchange ->
            if (requests.incrementAndGet() > 1) release.await(5, TimeUnit.SECONDS)
            exchange.sendResponseHeaders(503, -1)
            exchange.close()
        }
        server.createContext("/disconnect") { it.close() }
        server.start()
        val model = AdBlocker(autoLoad = false)
        val base = "http://127.0.0.1:${server.address.port}"
        val source = "$base/backoff.txt"
        model.fetchList = { _, header, validators ->
            AdblockListDownloader.fetch(paths.map { base + it }, header, validators)
        }
        val config = model.config
        val previousUrl = config.blockListUrl.value
        val previousRetry = config.blockListRetryAt
        try {
            config.blockListUrl.value = source
            config.blockListRetryAt = 0
            finish(model.loadBlockList(true))
            assertEquals(1, requests.get())
            assertTrue(config.blockListRetryAt > System.currentTimeMillis())

            model.updateIfDue(networkRestored = true)
            shadowOf(Looper.getMainLooper()).idle()
            assertFalse("An HTTP response is not a lost connection", model.listLoading.value)
            assertEquals(1, requests.get())
        } finally {
            release.countDown()
            model.clear()
            server.stop(0)
            config.blockListUrl.value = previousUrl
            config.blockListRetryAt = previousRetry
        }
    }

    @Test fun incompatibleV6NativeCacheRebuildsFromSavedTextWithoutNetwork() =
        incompatibleCacheRebuildsFromSavedTextWithoutNetwork(useViro1 = false)

    @Test fun incompatibleViro1CacheRebuildsFromSavedTextWithoutNetwork() =
        incompatibleCacheRebuildsFromSavedTextWithoutNetwork(useViro1 = true)

    @Test fun incompatibleV9ContainerRebuildsFromSavedTextWithoutNetwork() =
        incompatibleCacheRebuildsFromSavedTextWithoutNetwork(useViro1 = false, useV9 = true)

    private fun incompatibleCacheRebuildsFromSavedTextWithoutNetwork(useViro1: Boolean, useV9: Boolean = false) {
        assertTrue("The real native engine must be loaded", RustAdblock.isAvailable)
        val native = RustAdBlockEngine { AdblockResources.json(VireoBrowserTVApp.instance) }
        var compiles = 0
        val engine = object : ContentBlockerEngine {
            override val cacheFileName = native.cacheFileName
            override fun compile(filterLists: List<String>): ContentBlocker? {
                compiles++
                return native.compile(filterLists)
            }
            override fun deserialize(file: File) = native.deserialize(file)
        }
        val requests = java.util.concurrent.atomic.AtomicInteger()
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/") { response ->
            requests.incrementAndGet()
            response.sendResponseHeaders(503, -1)
            response.close()
        }
        server.start()
        val source = "http://127.0.0.1:${server.address.port}/list.txt"
        val cache = AdblockCache.fileFor(VireoBrowserTVApp.instance.filesDir, engine, source)
        val savedText = File(VireoBrowserTVApp.instance.filesDir,
            "adblock_list_custom_${AdblockCache.sourceKey(source)}.txt")
        val model = AdBlocker(engine, autoLoad = false)
        model.config.blockListUrl.value = source
        model.config.blockListUpdatedAt = System.currentTimeMillis()
        model.config.blockListRetryAt = 0
        try {
            if (useViro1) {
                val oldBlocker = requireNotNull(native.compile(listOf("||obsolete.test^")))
                try {
                    assertTrue(oldBlocker.serialize(cache))
                } finally {
                    oldBlocker.release()
                }
                val current = cache.readBytes()
                val header = java.nio.ByteBuffer.wrap(current).order(java.nio.ByteOrder.LITTLE_ENDIAN)
                val mainEnd = 5 + Long.SIZE_BYTES + header.getLong(5).toInt()
                val exceptions = mainEnd + Long.SIZE_BYTES + header.getLong(mainEnd).toInt()
                val scopedStart = exceptions + Long.SIZE_BYTES + header.getLong(exceptions).toInt()
                cache.writeBytes("VIRO1".toByteArray(Charsets.US_ASCII) +
                    current.copyOfRange(5, mainEnd) + current.copyOfRange(scopedStart, current.size))
            } else if (useV9) {
                val dat = requireNotNull(javaClass.getResourceAsStream("/adblock/0.13.9.dat")).use { it.readBytes() }
                val container = java.nio.ByteBuffer.allocate(5 + 48 + dat.size).order(java.nio.ByteOrder.LITTLE_ENDIAN)
                container.put("VIRO4".toByteArray(Charsets.US_ASCII)).putLong(dat.size.toLong()).put(dat)
                    .putLong(0L).putLong(0L)
                // Two empty hostname tables: only the engine payload is out of date.
                container.putLong(16L).putLong(0L).putLong(0L)
                cache.writeBytes(container.array())
            } else {
                cache.writeBytes(requireNotNull(javaClass.getResourceAsStream("/adblock/0.13.3.dat")).use { it.readBytes() })
                assertEquals("Fixture was serialized by adblock 0.13.3", 6, cache.readBytes()[4].toInt())
            }
            savedText.writeText("||old-cache.test^")
            assertNull("The new engine must reject the old format", native.deserialize(cache))
            finish(model.loadBlockList(false))
            assertEquals(0, requests.get())
            assertEquals(1, compiles)
            assertTrue(model.isAd(Uri.parse("https://old-cache.test/banner.js"), "script", Uri.parse("https://page.test")))
            assertFalse(model.listLoading.value)
            assertEquals(AdBlocker.UpdateResult.CACHED, model.updateResult.value)
            assertEquals("||old-cache.test^", savedText.readText())
            // The VIRO4 container retains the engine payload at the same offset as VIRO1.
            val written = cache.readBytes()
            assertEquals("The replacement cache uses the current container", "VIRO4", String(written, 0, 5, Charsets.US_ASCII))
            assertEquals("The replacement cache uses the current engine format", 11, written[5 + 8 + 4].toInt())
            val restored = requireNotNull(native.deserialize(cache))
            try {
                assertEquals(ContentBlocker.BLOCK, restored.check(Uri.parse("https://old-cache.test/banner.js"),
                    "script", Uri.parse("https://page.test")))
            } finally { restored.release() }
            model.clear()
            val nextSession = AdBlocker(engine, autoLoad = false)
            try {
                finish(nextSession.loadBlockList(false))
                assertEquals("The rewritten cache needs no second compilation", 1, compiles)
                assertEquals("The next session restores without another request", 0, requests.get())
                assertTrue(nextSession.isAd(Uri.parse("https://old-cache.test/banner.js"), "script", Uri.parse("https://page.test")))
            } finally { nextSession.clear() }
        } finally {
            model.clear()
            server.stop(0)
            cache.delete()
            savedText.delete()
        }
    }

    @Test fun savedTextBlocksBeforeTheNetworkAnswersWhenBinaryCacheIsRejected() {
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/") { response ->
            entered.countDown()
            release.await(5, TimeUnit.SECONDS)
            response.sendResponseHeaders(503, -1)
            response.close()
        }
        server.start()
        val source = "http://127.0.0.1:${server.address.port}/list.txt"
        val engine = object : ContentBlockerEngine {
            override val cacheFileName = "recovery-test.dat"
            override fun deserialize(file: File): ContentBlocker? = null
            override fun compile(filterLists: List<String>) = object : ContentBlocker {
                override fun shouldBlock(url: Uri, type: String?, baseHost: String) = url.host == "saved-ad.test"
                override fun serialize(file: File): Boolean { file.writeText("compiled"); return true }
            }
        }
        val model = AdBlocker(engine, autoLoad = false)
        model.config.blockListUrl.value = source
        val saved = File(VireoBrowserTVApp.instance.filesDir, "adblock_list_custom_${AdblockCache.sourceKey(source)}.txt")
        saved.writeText("||saved-ad.test^")
        try {
            val job = model.loadBlockList(true)
            shadowOf(Looper.getMainLooper()).idle()
            assertTrue(entered.await(5, TimeUnit.SECONDS))
            assertTrue("Saved rules must already block while the server is stalled",
                model.isAd(Uri.parse("https://saved-ad.test/a"), "script", Uri.parse("https://page.test")))
            release.countDown()
            finish(job)
        } finally {
            release.countDown(); model.clear(); server.stop(0)
            saved.delete()
            AdblockCache.fileFor(VireoBrowserTVApp.instance.filesDir, engine, source).delete()
        }
    }

    @Test fun refreshWithMissingListKeepsTheActiveGeneration() {
        var compiles = 0
        val engine = object : ContentBlockerEngine {
            override val cacheFileName = "partial-generation-test.dat"
            override fun deserialize(file: File): ContentBlocker? = null
            override fun compile(filterLists: List<String>): ContentBlocker {
                compiles++
                val host = if (compiles == 1) "old-ad.test" else "new-ad.test"
                return object : ContentBlocker {
                    override fun shouldBlock(url: Uri, type: String?, baseHost: String) = url.host == host
                    override fun serialize(file: File): Boolean { file.writeText(host); return true }
                }
            }
        }
        val model = AdBlocker(engine, autoLoad = false)
        val source = com.reiniertutoriales.vireobrowsertv.Config.DEFAULT_ADBLOCK_LIST_URL
        model.bundledList = { null } // This fixture deliberately tests an incomplete saved generation.
        model.config.blockListUrl.value = source
        var fail = false
        model.fetchList = { urls, _, _ ->
            if (fail && urls.first() == source) throw java.io.IOException("EasyList unavailable")
            val text = "[Adblock Plus 2.0]\n! Title: uBlock test\n" +
                (1..110).joinToString("\n") { "||${if (fail) "new" else "old"}-$it.test^" }
            AdblockListDownloader.Result.Downloaded(text, null, urls.first())
        }
        val dir = VireoBrowserTVApp.instance.filesDir
        val names = listOf("adblock_list_easylist.txt", "adblock_list_easyprivacy.txt", "adblock_list_easylist_spanish.txt",
            "adblock_list_ubo_filters.txt", "adblock_list_ubo_quick-fixes.txt", "adblock_list_ubo_unbreak.txt", "adblock_list_ubo_badware.txt")
        try {
            names.forEach { File(dir, it).delete() }
            finish(model.loadBlockList(true))
            assertEquals(1, compiles)
            File(dir, names.first()).delete()
            fail = true
            finish(model.loadBlockList(true))
            assertEquals("A refresh missing EasyList must not replace the active engine", 1, compiles)
            assertTrue(model.isAd(Uri.parse("https://old-ad.test/a"), "script", Uri.parse("https://page.test")))
            assertTrue(model.unavailableLists.value.contains("EasyList"))
            assertTrue(model.config.blockListRetryAt > System.currentTimeMillis())
        } finally {
            model.clear()
            names.forEach { name -> File(dir, name).delete(); File(dir, "$name.main").delete(); File(dir, "$name.meta").delete() }
            AdblockCache.fileFor(dir, engine, source).delete()
        }
    }

    @Test fun a304StillCompilesNewRulesAfterAnEarlierCompilationFailed() {
        val source = "https://generation.test/rules.txt"
        var attempt = 0
        var compiles = 0
        val engine = object : ContentBlockerEngine {
            override val cacheFileName = "generation-retry-test.dat"
            override fun deserialize(file: File): ContentBlocker? = null
            override fun compile(filterLists: List<String>): ContentBlocker? {
                compiles++
                if (attempt == 1) return null
                val host = if (filterLists.any { it.contains("new-ad.test") }) "new-ad.test" else "old-ad.test"
                return object : ContentBlocker {
                    override fun shouldBlock(url: Uri, type: String?, baseHost: String) = url.host == host
                    override fun serialize(file: File): Boolean { file.writeText(host); return true }
                }
            }
        }
        val model = AdBlocker(engine, autoLoad = false)
        model.config.blockListUrl.value = source
        val page = Uri.parse("https://page.test/")
        val dir = VireoBrowserTVApp.instance.filesDir
        model.fetchList = { urls, _, validators ->
            if (attempt == 2) {
                assertEquals("new", validators?.etag)
                AdblockListDownloader.Result.NotModified
            } else {
                val label = if (attempt == 0) "old" else "new"
                AdblockListDownloader.Result.Downloaded("||${label}-ad.test^\n",
                    AdblockListDownloader.Validators(urls.first(), label, null), urls.first())
            }
        }
        try {
            finish(model.loadBlockList(true))
            attempt = 1
            finish(model.loadBlockList(true))
            assertTrue(model.isAd(Uri.parse("https://old-ad.test/a"), "script", page))
            assertEquals(AdBlocker.UpdateResult.CACHED, model.updateResult.value)
            attempt = 2
            finish(model.loadBlockList(true))
            assertEquals(3, compiles)
            assertFalse(model.isAd(Uri.parse("https://old-ad.test/a"), "script", page))
            assertTrue(model.isAd(Uri.parse("https://new-ad.test/a"), "script", page))
            assertEquals(AdBlocker.UpdateResult.UPDATED, model.updateResult.value)
        } finally {
            model.clear()
            val prefix = AdblockCache.sourceKey(source)
            dir.listFiles()?.filter { it.name.contains(prefix) }?.forEach { it.delete() }
        }
    }

    @Test fun freshOfflineInstallBlocksBeforeNetworkReturnsAndNextStartReusesItsCache() {
        assertTrue(RustAdblock.isAvailable)
        val native = RustAdBlockEngine { AdblockResources.json(VireoBrowserTVApp.instance) }
        var baseCompiles = 0
        val engine = object : ContentBlockerEngine {
            override val cacheFileName = "bundled-baseline-test.dat"
            override fun compile(filterLists: List<String>): ContentBlocker? {
                if (filterLists.size == 7) baseCompiles++
                return native.compile(filterLists)
            }
            override fun deserialize(file: File) = native.deserialize(file)
        }
        val dir = VireoBrowserTVApp.instance.filesDir
        val source = com.reiniertutoriales.vireobrowsertv.Config.DEFAULT_ADBLOCK_LIST_URL
        val manifest = org.json.JSONObject(VireoBrowserTVApp.instance.assets.open("adblock/baseline/manifest.json")
            .bufferedReader().use { it.readText() }).getJSONArray("lists")
        val names = (0 until manifest.length()).map { manifest.getJSONObject(it).getString("cache") }
        val cache = AdblockCache.fileFor(dir, engine, source)
        fun cleanup() {
            names.forEach { File(dir, it).delete() }
            cache.delete()
        }
        cleanup()
        val model = AdBlocker(engine, autoLoad = false)
        model.config.blockListUrl.value = source
        model.config.blockListRetryAt = 0
        model.config.blockListUpdatedAt = 0
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        model.fetchList = { _, _, _ ->
            entered.countDown()
            release.await(10, TimeUnit.SECONDS)
            throw java.io.IOException("Offline")
        }
        try {
            val job = model.loadBlockList(false)
            shadowOf(Looper.getMainLooper()).idle()
            assertTrue("A complete local engine must precede the first download", entered.await(10, TimeUnit.SECONDS))
            assertTrue(model.hasActiveRules)
            assertTrue(model.initialRulesReady.isCompleted)
            assertTrue(model.isAd(Uri.parse("https://ad.doubleclick.net/pagead/ads"), "image", Uri.parse("https://example.com/")))
            assertFalse(model.isAd(Uri.parse("https://www.wikipedia.org/"), "document", Uri.parse("https://www.wikipedia.org/")))
            assertEquals(1, baseCompiles)
            release.countDown()
            finish(job)
            assertEquals(AdBlocker.UpdateResult.CACHED, model.updateResult.value)
            assertEquals(9, model.unavailableLists.value.size)
            assertEquals(0L, model.config.blockListUpdatedAt)
            assertTrue(model.config.blockListRetryAt > System.currentTimeMillis())
            model.clear()
            val next = AdBlocker(engine, autoLoad = false)
            var bundledReads = 0
            var networkCalls = 0
            next.bundledList = { bundledReads++; null }
            next.fetchList = { _, _, _ -> networkCalls++; throw java.io.IOException("Unexpected refresh") }
            try {
                finish(next.loadBlockList(false))
                assertTrue(next.hasActiveRules)
                assertEquals(1, baseCompiles)
                assertEquals(0, bundledReads)
                assertEquals(0, networkCalls)
                assertTrue(next.isAd(Uri.parse("https://ad.doubleclick.net/pagead/ads"), "image", Uri.parse("https://example.com/")))
            } finally { next.clear() }
        } finally {
            release.countDown()
            model.clear()
            cleanup()
        }
    }

    @Test fun theEightHourCheckOnlyRevalidatesQuickFixes() {
        val source = com.reiniertutoriales.vireobrowsertv.Config.DEFAULT_ADBLOCK_LIST_URL
        val dir = VireoBrowserTVApp.instance.filesDir
        val model = AdBlocker(autoLoad = false)
        val priorFull = System.currentTimeMillis() - 9 * 60 * 60_000L
        model.config.blockListUrl.value = source
        model.config.blockListUpdatedAt = priorFull
        model.config.blockQuickCheckedAt = priorFull
        model.config.blockListRetryAt = 0
        model.config.blockQuickRetryAt = 0
        val paths = org.json.JSONObject(VireoBrowserTVApp.instance.assets.open("adblock/baseline/manifest.json")
            .bufferedReader().use { it.readText() }).getJSONArray("lists")
        val names = (0 until paths.length()).map { paths.getJSONObject(it).getString("cache") }
        val requests = mutableListOf<String>()
        try {
            // Seed a complete small offline generation without a network refresh.
            val payload = "[Adblock Plus 2.0]\n! Title: uBlock fixture\n" +
                (1..110).joinToString("\n") { "||ads-$it.test^" }
            names.forEach { File(dir, it).writeText(payload) }
            model.fetchList = { urls, _, _ ->
                requests += urls.first()
                AdblockListDownloader.Result.Downloaded(payload,
                    AdblockListDownloader.Validators(urls.first(), "\"quick\"", null), urls.first())
            }
            finish(model.loadBlockList(false))
            assertEquals(listOf("https://ublockorigin.github.io/uAssets/filters/quick-fixes.txt"), requests)
            assertEquals(priorFull, model.config.blockListUpdatedAt)
            assertTrue(model.config.blockQuickCheckedAt > priorFull)
            finish(model.loadBlockList(false))
            assertEquals(1, requests.size)

            // An unchanged quick list must not depend on reading the other six text files.
            File(dir, names.first()).writeText("invalid")
            model.config.blockQuickCheckedAt = priorFull
            model.fetchList = { urls, _, validators ->
                requests += urls.first()
                assertEquals("\"quick\"", validators?.etag)
                AdblockListDownloader.Result.NotModified
            }
            finish(model.loadBlockList(false))
            assertEquals(AdBlocker.UpdateResult.UPDATED, model.updateResult.value)
            assertEquals(2, requests.size)

            // A failed quick check must not defer or convert the next full scan into an early one.
            requests.clear()
            model.config.blockQuickCheckedAt = priorFull
            model.fetchList = { urls, _, _ ->
                requests += urls.first()
                throw java.io.IOException("HTTP 503")
            }
            finish(model.loadBlockList(false))
            assertEquals(0L, model.config.blockListRetryAt)
            assertTrue(model.config.blockQuickRetryAt > System.currentTimeMillis())
            model.updateIfDue(networkRestored = true)
            assertFalse(model.listLoading.value)
            assertEquals(1, requests.size)
            model.config.blockQuickRetryAt = System.currentTimeMillis() - 1
            model.fetchList = { urls, _, _ ->
                requests += urls.first()
                AdblockListDownloader.Result.NotModified
            }
            finish(model.loadBlockList(false))
            assertEquals(List(2) { "https://ublockorigin.github.io/uAssets/filters/quick-fixes.txt" }, requests)
            assertEquals(0L, model.config.blockQuickRetryAt)
            assertEquals(priorFull, model.config.blockListUpdatedAt)
            assertTrue(model.hasActiveRules)
        } finally {
            model.clear()
            val prefixes = names + "${AdblockCache.REVISION}-${AdblockCache.sourceKey(source)}-"
            dir.listFiles()?.filter { file -> prefixes.any(file.name::startsWith) }?.forEach { it.delete() }
            model.config.blockListRetryAt = 0
            model.config.blockQuickRetryAt = 0
            model.config.blockListUpdatedAt = 0
            model.config.blockQuickCheckedAt = 0
        }
    }

    @Test fun customSubscriptionDoesNotSilentlyInstallTheDefaultBundledLists() {
        val model = AdBlocker(autoLoad = false)
        model.config.blockListUrl.value = "https://custom.test/no-offline-list.txt"
        model.config.blockListUpdatedAt = 0
        model.config.blockListRetryAt = 0
        var bundledReads = 0
        model.bundledList = { bundledReads++; null }
        model.fetchList = { _, _, _ -> throw java.io.IOException("Offline") }
        try {
            finish(model.loadBlockList(false))
            assertFalse(model.hasActiveRules)
            assertEquals(AdBlocker.UpdateResult.ERROR, model.updateResult.value)
            assertEquals(0, bundledReads)
            assertTrue(model.initialRulesReady.isCompleted)
        } finally { model.clear() }
    }

    @Test fun localCompilationFailureStillAllowsTheNormalNetworkUpdate() {
        var compiles = 0
        var requests = 0
        val engine = object : ContentBlockerEngine {
            override val cacheFileName = "local-rejection-test.dat"
            override fun deserialize(file: File): ContentBlocker? = null
            override fun compile(filterLists: List<String>): ContentBlocker {
                if (++compiles == 1) throw IllegalStateException("Local input rejected")
                return object : ContentBlocker {
                    override fun shouldBlock(url: Uri, type: String?, baseHost: String) = url.host == "fresh.test"
                    override fun serialize(file: File): Boolean { file.writeText("fresh"); return true }
                }
            }
        }
        val model = AdBlocker(engine, autoLoad = false)
        val source = "https://custom.test/recovery.txt"
        model.config.blockListUrl.value = source
        model.config.blockListUpdatedAt = 0
        model.config.blockListRetryAt = 0
        val dir = VireoBrowserTVApp.instance.filesDir
        val saved = File(dir, "adblock_list_custom_${AdblockCache.sourceKey(source)}.txt")
        saved.writeText("||saved.test^")
        model.fetchList = { _, _, _ ->
            requests++
            AdblockListDownloader.Result.Downloaded("||fresh.test^", null, source)
        }
        try {
            finish(model.loadBlockList(false))
            assertEquals(2, compiles)
            assertEquals(1, requests)
            assertTrue(model.hasActiveRules)
            assertTrue(model.initialRulesReady.isCompleted)
            assertEquals(AdBlocker.UpdateResult.UPDATED, model.updateResult.value)
        } finally {
            model.clear()
            saved.delete()
            File(saved.path + ".main").delete()
            File(saved.path + ".meta").delete()
            AdblockCache.fileFor(dir, engine, source).delete()
        }
    }

    @Test fun uboIncludedSubListFallsBackToConfiguredMirrors() {
        var subListUrls: List<String>? = null
        val engine = object : ContentBlockerEngine {
            override val cacheFileName = "sublist-mirror-test.dat"
            override fun deserialize(file: File): ContentBlocker? = null
            override fun compile(filterLists: List<String>): ContentBlocker {
                val combined = filterLists.joinToString("\n")
                return object : ContentBlocker {
                    override fun shouldBlock(url: Uri, type: String?, baseHost: String) =
                        combined.contains("||included-sublist.test^") && url.host == "included-sublist.test"
                    override fun serialize(file: File): Boolean { file.writeText("ok"); return true }
                }
            }
        }
        val model = AdBlocker(engine, autoLoad = false)
        val source = com.reiniertutoriales.vireobrowsertv.Config.DEFAULT_ADBLOCK_LIST_URL
        model.bundledList = { null }
        model.config.blockListUrl.value = source
        model.fetchList = { urls, _, _ ->
            val first = urls.first()
            when {
                first.endsWith("/filters.txt") -> {
                    val body = "! Title: uBlock filters\n!#include sub-part.txt\n" +
                        (1..110).joinToString("\n") { "||ubo-main-$it.test^" }
                    AdblockListDownloader.Result.Downloaded(body, null, first)
                }
                first.endsWith("/sub-part.txt") -> {
                    subListUrls = urls
                    AdblockListDownloader.Result.Downloaded("||included-sublist.test^\n", null, urls.last())
                }
                else -> {
                    val body = "[Adblock Plus 2.0]\n! Title: uBlock test\n" +
                        (1..110).joinToString("\n") { "||list-$it.test^" }
                    AdblockListDownloader.Result.Downloaded(body, null, first)
                }
            }
        }
        val dir = VireoBrowserTVApp.instance.filesDir
        val names = listOf("adblock_list_easylist.txt", "adblock_list_easyprivacy.txt", "adblock_list_easylist_spanish.txt",
            "adblock_list_ubo_filters.txt", "adblock_list_ubo_quick-fixes.txt", "adblock_list_ubo_unbreak.txt", "adblock_list_ubo_badware.txt")
        try {
            names.forEach { File(dir, it).delete() }
            finish(model.loadBlockList(true))
            val candidates = requireNotNull(subListUrls)
            assertEquals(
                listOf(
                    "https://ublockorigin.github.io/uAssets/filters/sub-part.txt",
                    "https://ublockorigin.pages.dev/filters/sub-part.txt",
                    "https://cdn.jsdelivr.net/gh/uBlockOrigin/uAssets@latest/filters/sub-part.txt"
                ),
                candidates
            )
            assertTrue(model.isAd(Uri.parse("https://included-sublist.test/ad.js"), "script", Uri.parse("https://page.test")))
        } finally {
            model.clear()
            names.forEach { name ->
                File(dir, name).delete()
                File(dir, "$name.main").delete()
                File(dir, "$name.meta").delete()
            }
            File(dir, "adblock_list_ubo_filters.txt.inc.sub-part.txt").delete()
            File(dir, "adblock_list_ubo_filters.txt.inc.sub-part.txt.meta").delete()
            AdblockCache.fileFor(dir, engine, source).delete()
        }
    }

    @Test fun aMissingOptionalListDoesNotHoldBackTheOthers() {
        var compiled = emptyList<String>()
        val engine = object : ContentBlockerEngine {
            override val cacheFileName = "optional-list-test.dat"
            override fun deserialize(file: File): ContentBlocker? = null
            override fun compile(filterLists: List<String>): ContentBlocker {
                compiled = filterLists
                return object : ContentBlocker {
                    override fun shouldBlock(url: Uri, type: String?, baseHost: String) = false
                    override fun serialize(file: File): Boolean { file.writeText("ok"); return true }
                }
            }
        }
        val model = AdBlocker(engine, autoLoad = false)
        val source = com.reiniertutoriales.vireobrowsertv.Config.DEFAULT_ADBLOCK_LIST_URL
        val dir = VireoBrowserTVApp.instance.filesDir
        fun cleanup() = dir.listFiles()?.filter {
            it.name.startsWith("adblock_list_") || it.name.contains(AdblockCache.sourceKey(source))
        }?.forEach { it.delete() }
        cleanup()
        model.bundledList = { null }
        model.config.blockListUrl.value = source
        var adguardFails = true
        var round = 0
        model.fetchList = { urls, _, _ ->
            val url = urls.first()
            val adguard = url.contains("adtidy.org")
            if (adguard && adguardFails) throw java.io.IOException("Unavailable")
            val title = when {
                url.endsWith("/9.txt") -> "AdGuard Spanish/Portuguese filter"
                adguard -> "AdGuard Base filter"
                else -> "uBlock test"
            }
            AdblockListDownloader.Result.Downloaded("[Adblock Plus 2.0]\n! Title: $title\n##.hidden\n" +
                (1..110).joinToString("\n") { "||round$round-$it.test^" }, null, url)
        }
        try {
            finish(model.loadBlockList(true))
            assertEquals(7, compiled.size)
            assertEquals(AdBlocker.UpdateResult.PARTIAL, model.updateResult.value)
            assertEquals(listOf("AdGuard Base", "AdGuard Spanish/Portuguese"), model.unavailableLists.value)
            assertTrue("The missing lists are tried again", model.config.blockListRetryAt > System.currentTimeMillis())

            round = 1
            finish(model.loadBlockList(true))
            assertEquals(7, compiled.size)
            assertTrue("The other lists still update", compiled.first().contains("||round1-1.test^"))

            adguardFails = false
            finish(model.loadBlockList(true))
            assertEquals(9, compiled.size)
            assertEquals(AdBlocker.UpdateResult.UPDATED, model.updateResult.value)
            assertTrue("The complete list is used", compiled[7].contains("##.hidden"))
        } finally {
            model.clear()
            cleanup()
            model.config.blockListRetryAt = 0
            model.config.blockListUpdatedAt = 0
        }
    }

    private fun finish(job: Job) {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10)
        while (!job.isCompleted && System.nanoTime() < deadline) {
            shadowOf(Looper.getMainLooper()).idle()
            Thread.sleep(10)
        }
        assertTrue("Adblock update timed out", job.isCompleted)
        assertFalse("Adblock update failed", job.isCancelled)
    }
}
