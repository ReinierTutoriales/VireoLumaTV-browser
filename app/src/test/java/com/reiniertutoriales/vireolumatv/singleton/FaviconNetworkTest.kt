package com.reiniertutoriales.vireolumatv.singleton

import android.app.Application
import com.reiniertutoriales.vireolumatv.AppContext
import com.reiniertutoriales.vireolumatv.Config
import com.reiniertutoriales.vireolumatv.utils.IconFinder
import com.sun.net.httpserver.HttpServer
import kotlinx.coroutines.async
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config as RobolectricConfig
import java.net.InetSocketAddress
import java.net.URL
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

@RunWith(RobolectricTestRunner::class)
@RobolectricConfig(application = Application::class, sdk = [28])
class FaviconNetworkTest {
    @Test fun repeatedAndConcurrentMissingIconsHaveAFixedRequestBudget() = runBlocking {
        val app = RuntimeEnvironment.getApplication()
        val config = Config(app.getSharedPreferences("favicon-network-test", 0)).apply { privateBrowsing = true }
        AppContext.init(app, config)
        Favicons.clear()
        val requests = AtomicInteger()
        val manifests = AtomicInteger()
        val html = buildString {
            append("<head><link rel=\"manifest\" href=\"/manifest.json\">")
            repeat(100) { append("<link rel=\"icon\" href=\"/icon${it % 20}.png\" sizes=\"120x120\">") }
            append("</head>")
        }.toByteArray()
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/") { exchange ->
            requests.incrementAndGet()
            if (exchange.requestURI.path == "/manifest.json") manifests.incrementAndGet()
            val page = exchange.requestURI.path == "/"
            exchange.sendResponseHeaders(if (page) 200 else 404, if (page) html.size.toLong() else -1)
            exchange.responseBody.use { if (page) it.write(html) }
        }
        server.start()
        try {
            val url = "http://127.0.0.1:${server.address.port}/"
            (1..16).map { async { assertNull(Favicons.get(url)) } }.awaitAll()
            Favicons.trimMemory()
            repeat(10) { assertNull(Favicons.get(url)) }
            assertEquals("One HTML request and at most three distinct icon attempts", 4, requests.get())
            assertEquals("Do not fetch a manifest when HTML supplies usable candidates", 0, manifests.get())
        } finally { server.stop(0); Favicons.clear() }
    }

    @Test
    @org.robolectric.annotation.GraphicsMode(org.robolectric.annotation.GraphicsMode.Mode.NATIVE)
    fun appIconLoaderWorksWithoutWebViewFaviconCallbacks() = runBlocking {
        val app = RuntimeEnvironment.getApplication()
        AppContext.init(app, Config(app.getSharedPreferences("favicon-independent-test", 0)).apply {
            privateBrowsing = true
        })
        Favicons.clear()
        val bitmap = android.graphics.Bitmap.createBitmap(4, 4, android.graphics.Bitmap.Config.ARGB_8888)
        bitmap.eraseColor(android.graphics.Color.RED)
        val bytes = java.io.ByteArrayOutputStream().also { bitmap.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, it) }.toByteArray()
        bitmap.recycle()
        val icons = AtomicInteger()
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/") { exchange ->
            val payload = if (exchange.requestURI.path == "/own.png") {
                icons.incrementAndGet()
                exchange.responseHeaders.add("Content-Type", "image/png")
                bytes
            } else "<head><link rel=\"icon\" href=\"/own.png\"></head>".toByteArray()
            exchange.sendResponseHeaders(200, payload.size.toLong())
            exchange.responseBody.use { it.write(payload) }
        }
        server.start()
        try {
            val url = "http://127.0.0.1:${server.address.port}/"
            val icon = requireNotNull(Favicons.get(url))
            assertEquals(4, icon.width)
            assertEquals(4, icon.height)
            assertEquals(android.graphics.Color.RED, icon.getPixel(0, 0))
            assertSame(icon, Favicons.get(url))
            assertEquals("Only the app loader fetched the icon once", 1, icons.get())
        } finally { server.stop(0); Favicons.clear() }
    }

    @Test
    @org.robolectric.annotation.GraphicsMode(org.robolectric.annotation.GraphicsMode.Mode.NATIVE)
    fun redirectedPageAndIconPersistAndReloadOfflineAfterMemoryTrim() = runBlocking {
        val app = RuntimeEnvironment.getApplication()
        AppContext.init(app, Config(app.getSharedPreferences("favicon-redirect-offline-test", 0)).apply {
            privateBrowsing = false
        })
        Favicons.clear()
        val directory = Favicons.directory
        directory.deleteRecursively()
        directory.mkdirs()
        val rows = HashMap<String, com.reiniertutoriales.vireolumatv.model.SiteSettings>()
        val previousStore = Favicons.store
        Favicons.store = object : Favicons.Store {
            override suspend fun find(host: String) = rows[host]
            override suspend fun insert(row: com.reiniertutoriales.vireolumatv.model.SiteSettings) { rows[row.hostName] = row }
            override suspend fun update(row: com.reiniertutoriales.vireolumatv.model.SiteSettings) { rows[row.hostName] = row }
        }
        val bitmap = android.graphics.Bitmap.createBitmap(8, 8, android.graphics.Bitmap.Config.ARGB_8888)
        bitmap.eraseColor(android.graphics.Color.BLUE)
        val pngBytes = java.io.ByteArrayOutputStream().also {
            bitmap.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, it)
        }.toByteArray()
        bitmap.recycle()

        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/start") { exchange ->
            exchange.responseHeaders.add("Location", "/app/home.html")
            exchange.sendResponseHeaders(302, -1)
            exchange.close()
        }
        server.createContext("/app/home.html") { exchange ->
            // Relative icon href that must resolve against /app/home.html, not /start
            val html = "<head><link rel=\"icon\" href=\"assets/logo.png\" sizes=\"120x120\"></head>".toByteArray()
            exchange.sendResponseHeaders(200, html.size.toLong())
            exchange.responseBody.use { it.write(html) }
        }
        server.createContext("/app/assets/logo.png") { exchange ->
            exchange.responseHeaders.add("Location", "/cdn/final-logo.png")
            exchange.sendResponseHeaders(301, -1)
            exchange.close()
        }
        server.createContext("/cdn/final-logo.png") { exchange ->
            exchange.responseHeaders.add("Content-Type", "image/png")
            exchange.sendResponseHeaders(200, pngBytes.size.toLong())
            exchange.responseBody.use { it.write(pngBytes) }
        }
        server.start()
        val port = server.address.port
        try {
            val url = "http://127.0.0.1:$port/start"
            val fetched = requireNotNull(Favicons.get(url))
            assertEquals(android.graphics.Color.BLUE, fetched.getPixel(0, 0))
            assertEquals("127.0.0.1", rows.keys.single())
            assertSame(fetched, Favicons.cached("127.0.0.1."))
            assertEquals("xn--bcher-kva.test", Favicons.normalizeHost("BÜCHER.test."))

            // Simulate app restart + offline (server stopped and memory cache cleared).
            server.stop(0)
            Favicons.clear()
            assertNull(Favicons.cached("127.0.0.1"))
            val offlineReloaded = requireNotNull(Favicons.get("http://127.0.0.1:$port/another-path"))
            assertEquals(android.graphics.Color.BLUE, offlineReloaded.getPixel(0, 0))
            assertSame(offlineReloaded, Favicons.cached("127.0.0.1"))
        } finally {
            runCatching { server.stop(0) }
            Favicons.store = previousStore
            Favicons.clear()
            directory.deleteRecursively()
        }
    }

    @Test fun htmlAndManifestCandidateStorageIsBounded() {
        val extractor = IconFinder()
        val html = "<head>" + (1..1000).joinToString("") { "<link rel=\"icon\" href=\"/$it.png\">" } + "</head>"
        assertEquals(32, extractor.iconsFromDocument(URL("https://test.example"), html.reader().buffered()).first.size)
        val manifest = "{\"icons\":[" + (1..1000).joinToString(",") { "{\"src\":\"/$it.png\"}" } + "]}"
        assertEquals(32, extractor.iconsFromManifest(URL("https://test.example/manifest.json"), manifest.reader()).size)
    }

    @Test fun aCallerThatCannotResumeDoesNotKeepANetworkPermit() = runBlocking {
        val app = RuntimeEnvironment.getApplication()
        AppContext.init(app, Config(app.getSharedPreferences("favicon-permit-test", 0)).apply { privateBrowsing = true })
        Favicons.clear()
        val pages = AtomicInteger()
        // Any loopback host reaches it, so each lookup below is a different site.
        val server = HttpServer.create(InetSocketAddress(0), 0)
        server.createContext("/") { exchange ->
            if (exchange.requestURI.path == "/") pages.incrementAndGet()
            exchange.sendResponseHeaders(404, -1)
            exchange.close()
        }
        server.start()
        val port = server.address.port
        val caller = Executors.newSingleThreadExecutor()
        val release = CountDownLatch(1)
        try {
            // Two lookups, one per network permit, whose caller is then kept busy, as a stopped
            // composition or a blocked main thread would be.
            val stalled = CoroutineScope(caller.asCoroutineDispatcher())
            for (host in listOf("127.0.0.1", "localhost")) stalled.launch { Favicons.get("http://$host:$port/") }
            caller.execute { release.await() }
            while (pages.get() < 2) Thread.sleep(10)
            withTimeout(10_000) { assertNull(Favicons.get("http://127.0.0.2:$port/")) }
        } finally {
            release.countDown(); caller.shutdown(); caller.awaitTermination(10, TimeUnit.SECONDS)
            server.stop(0); Favicons.clear()
        }
    }
}
