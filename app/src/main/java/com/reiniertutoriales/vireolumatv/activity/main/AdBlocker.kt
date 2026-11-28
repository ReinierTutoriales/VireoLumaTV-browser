package com.reiniertutoriales.vireolumatv.activity.main

import com.reiniertutoriales.vireolumatv.utils.AppLanguages
import com.reiniertutoriales.vireolumatv.utils.BoundedReader
import android.net.Uri
import android.util.Log
import android.util.LruCache
import android.widget.Toast
import com.reiniertutoriales.vireolumatv.AppContext
import com.reiniertutoriales.vireolumatv.Config
import com.reiniertutoriales.vireolumatv.VireoLumaTVApp
import com.reiniertutoriales.vireolumatv.adblock.BundledFilterLists
import com.reiniertutoriales.vireolumatv.adblock.AdblockCache
import com.reiniertutoriales.vireolumatv.adblock.AdblockFilterListValidator
import com.reiniertutoriales.vireolumatv.adblock.AdblockListDownloader
import com.reiniertutoriales.vireolumatv.R
import com.reiniertutoriales.vireolumatv.adblock.AdblockResources
import com.reiniertutoriales.vireolumatv.adblock.RustAdBlockEngine
import com.reiniertutoriales.vireolumatv.adblock.AdVerdict
import com.reiniertutoriales.vireolumatv.adblock.ContentBlocker
import com.reiniertutoriales.vireolumatv.adblock.ContentBlockerEngine
import com.reiniertutoriales.vireolumatv.adblock.FilterListPreprocessor
import com.reiniertutoriales.vireolumatv.adblock.SubListCache
import com.reiniertutoriales.vireolumatv.adblock.readValidators
import com.reiniertutoriales.vireolumatv.adblock.writeValidators
import com.reiniertutoriales.vireolumatv.utils.activemodel.ScreenModel
import com.reiniertutoriales.vireolumatv.utils.observable.LiveValue
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean

class AdBlocker @JvmOverloads constructor(
    private val engine: ContentBlockerEngine = RustAdBlockEngine { AdblockResources.json(VireoLumaTVApp.instance) },
    autoLoad: Boolean = true
) : ScreenModel() {
    companion object {
        const val TAG: String = "AdBlocker"

        // uBlock "Quick fixes" expire in 8 hours, the others in 4-5 days. With conditional
        // requests an unchanged list costs one HTTP 304, and adblock-rust recompiles in about a second.
        const val BLOCK_LIST_REFRESH_MINUTES = 60 * 24
        // Some lists failed or could not be cached: retry the same day, not the next one.
        private const val PARTIAL_UPDATE_RETRY_MINUTES = 60 * 6
        // No server reached (TV started before Wi-Fi, DNS down): retry soon. Regaining the network
        // also retries immediately, see updateIfDue().
        private const val FAILURE_RETRY_MINUTES = 60
        private const val EASY_PRIVACY_URL = "https://easylist.to/easylist/easyprivacy.txt"
        private const val EASY_LIST_SPANISH_URL = "https://easylist-downloads.adblockplus.org/easylistspanish.txt"
        private const val UBO_PRIMARY = "https://ublockorigin.github.io/uAssets/filters/"
        private val UBO_MIRRORS = listOf(
            "https://ublockorigin.pages.dev/filters/",
            "https://cdn.jsdelivr.net/gh/uBlockOrigin/uAssets@latest/filters/"
        )
        // Brave ad-block 0.0.4 caches left by earlier versions.
        private val LEGACY_CACHE_SUFFIXES = listOf("-adblock_ser.dat", "-adblock_ser.dat.popup", "-adblock_ser.dat.cosmetic")
        // Compiled-cache files of an earlier AdblockCache.REVISION (see AdblockCache.fileFor).
        private val OTHER_REVISION = Regex("v\\d+-[0-9a-f]{64}-.*")
    }

    private data class FilterList(
        val name: String,
        val url: String,
        val cacheFileName: String,
        val requiresAdblockHeader: Boolean,
        val mirrors: List<String> = emptyList(),
        /** uBlock Origin lists: required "! Title:" prefix and `!#include` sub-lists to fetch. */
        val uboTitle: String? = null
    ) {
        /** uBlock Origin's own lists may use `trusted-*` scriptlets; other lists, as in uBO, may not. */
        val isTrusted: Boolean get() = uboTitle != null
    }

    private enum class FilterListSource {
        DOWNLOAD,
        /** HTTP 304: the server confirmed the saved copy is current. */
        NOT_MODIFIED,
        CACHE
    }

    private data class ResolvedFilterList(
        val filterList: FilterList,
        val content: String,
        val source: FilterListSource
    )

    private data class DecisionKey(val url: String, val type: String?, val baseHost: String, val method: String)
    private class InstalledClient(val blocker: ContentBlocker, val source: String) {
        val lock = Any()
        // A broken native matcher can fail for every resource on a busy page.
        val failureLogged = AtomicBoolean(false)
        // ~256 KiB: several hundred URLs, enough for a heavy page plus its media playlist. A verdict
        // carries its redirect, so a repeated redirected request needs no native match at all.
        // The key is everything the match depends on; the rules' generation is this client itself.
        val decisions = object : LruCache<DecisionKey, AdVerdict>(256 * 1024) {
            override fun sizeOf(key: DecisionKey, value: AdVerdict): Int =
                64 + 2 * (key.url.length + (key.type?.length ?: 0) + key.baseHost.length + key.method.length +
                    (value.redirect?.length ?: 0))
        }
        // Page filters of recent frame URLs (ad iframes and reloads repeat them): ~1 MiB of text.
        val pageFilters = object : LruCache<String, String>(512 * 1024) {
            override fun sizeOf(key: String, value: String): Int = key.length + value.length
        }
    }
    // Publishing a new generation must not make Main wait for a WebView request/native matcher.
    @Volatile private var installedClient: InstalledClient? = null
    // Installs from the IO loader and onClear() on Main: nothing may be installed after clearing.
    private val installLock = Any()
    @Volatile private var cleared = false
    private fun installClient(value: ContentBlocker, source: String) = synchronized(installLock) {
        val current = installedClient
        if (cleared) {
            if (current?.blocker !== value) value.release()
            return@synchronized
        }
        if (current == null || current.blocker !== value || current.source != source) {
            installedClient = InstalledClient(value, source)
            // Native rules are freed once in-flight checks on them have finished.
            if (current != null && current.blocker !== value) current.blocker.release()
        }
    }
    /** `$popup` rules, compiled into their own small engine (no popup request type exists). */
    private class Auxiliary(val source: String, val popup: ContentBlocker?) {
        val lock = Any()
    }
    @Volatile private var auxiliary: Auxiliary? = null
    @Volatile private var lastAttemptUnreachable = false

    enum class UpdateResult { IDLE, UPDATED, PARTIAL, CACHED, ERROR }
    val updateResult = LiveValue(UpdateResult.IDLE)
    fun configuredListNames(url: String = config.blockListUrl.value): List<String> =
        getConfiguredFilterLists(url).map { it.name }
    // Lists the last attempt did not refresh: saved text was used, or no usable text existed.
    val unavailableLists = LiveValue<List<String>>(emptyList())
    val listLoading = LiveValue(false)
    /** First local recovery attempt, never the network refresh; startup may await it without blocking Main. */
    val initialRulesReady = CompletableDeferred<Unit>()
    val config = AppContext.config
    val hasActiveRules: Boolean get() = hasCurrentClient(config.blockListUrl.value)

    // Open assets only on the IO recovery path; normal cached starts never decode the baseline.
    private val bundledFilters by lazy {
        BundledFilterLists { VireoLumaTVApp.instance.assets.open("adblock/baseline/$it") }
    }
    internal var bundledList: (String) -> String? = { bundledFilters.read(it) }

    private val sourceObserver: (String) -> Unit = { loadBlockList(true) }

    init {
        if (autoLoad) {
            config.blockListUrl.observe(sourceObserver, sendCurrent = false)
            loadBlockList(false)
        }
    }

    /** Cheap check for callers that run often (Activity resume, network regained). */
    fun updateIfDue(networkRestored: Boolean = false) {
        if (listLoading.value) return
        val retryNow = networkRestored && lastAttemptUnreachable
        if (retryNow || isUpdateDue(System.currentTimeMillis())) loadBlockList(retryNow)
    }

    private fun isUpdateDue(now: Long): Boolean {
        val retryAt = config.blockListRetryAt
        return if (retryAt != 0L) now >= retryAt
        else now >= config.blockListUpdatedAt + BLOCK_LIST_REFRESH_MINUTES * 60_000L
    }

    fun loadBlockList(forceReload: Boolean): Job = workScope.launch {
        if (listLoading.value) return@launch
        val configuredUrl = config.blockListUrl.value
        val now = System.currentTimeMillis()
        val needUpdate = forceReload || isUpdateDue(now)
        listLoading.value = true
        var loadedClient: ContentBlocker? = null
        var downloadAttempted = false
        var updated = false
        var partialUpdate = false
        var reachedServer = false
        var unavailable: List<String> = emptyList()
        try {
            withContext(Dispatchers.IO) ioContext@ {
                val filesDir = VireoLumaTVApp.instance.filesDir
                val cachedList = AdblockCache.fileFor(filesDir, engine, configuredUrl)
                val filterLists = getConfiguredFilterLists(configuredUrl)
                loadedClient = restoreLocalRules(configuredUrl, filterLists, filesDir, cachedList)
                initialRulesReady.complete(Unit)
                if (!needUpdate && loadedClient != null) {
                    Log.i(TAG, "Loaded cached adblock list")
                    return@ioContext
                }
                if (!needUpdate && hasCurrentClient(configuredUrl)) return@ioContext
                downloadAttempted = true
                try {
                    val resolvedLists = resolveFilterLists(filterLists)
                    reachedServer = resolvedLists.any { it.source != FilterListSource.CACHE }
                    val missingLists = resolvedLists.size < filterLists.size
                    val usedCacheFallback = resolvedLists.any { it.source == FilterListSource.CACHE }
                    unavailable = filterLists.filter { list ->
                        resolvedLists.none { it.filterList == list && it.source != FilterListSource.CACHE }
                    }.map { it.name }
                    if (missingLists && hasCurrentClient(configuredUrl)) {
                        // A smaller refresh must not discard rules from the active generation.
                        // Retry later; downloaded text is saved for the next complete refresh.
                        Log.w(TAG, "Keeping active rules because the refresh is missing lists")
                        return@ioContext
                    }
                    if (resolvedLists.isEmpty()) {
                        Log.w(TAG, "No usable adblock filter list text available")
                    } else {
                        // Nothing new (HTTP 304 or failed downloads): keep the compiled rules.
                        if (resolvedLists.none { it.source == FilterListSource.DOWNLOAD }) {
                            val cachedClient = loadedClient ?: if (hasCurrentClient(configuredUrl)) null else deserializeCachedList(cachedList)
                            if (cachedClient != null || hasCurrentClient(configuredUrl)) {
                                loadedClient = cachedClient
                                updated = true
                                partialUpdate = missingLists || usedCacheFallback
                                if (!hasAuxiliary(configuredUrl)) {
                                    buildAuxiliary(configuredUrl, resolvedLists.map { it.content })
                                }
                                Log.i(TAG, "Adblock lists unchanged. Not modified: " +
                                        "${resolvedLists.namesFrom(FilterListSource.NOT_MODIFIED)}; " +
                                        "cached: ${resolvedLists.namesFrom(FilterListSource.CACHE)}")
                                return@ioContext
                            }
                            Log.w(TAG, "Serialized adblock list unavailable; compiling saved filter list text")
                        }
                        val freshClient = engine.compile(filterTexts(resolvedLists), resolvedLists.map { it.filterList.isTrusted })
                        if (freshClient != null) {
                            val cacheWritten = AdblockCache.write(cachedList, freshClient)
                            if (!cacheWritten) Log.w(TAG, "Compiled rules active but cache write failed; will retry")
                            else deleteLegacyCaches(filterLists)
                            loadedClient = freshClient
                            updated = true
                            partialUpdate = !cacheWritten || missingLists || usedCacheFallback
                            buildAuxiliary(configuredUrl, resolvedLists.map { it.content })
                            Log.i(
                                TAG,
                                "Compiled adblock lists. Downloaded: ${resolvedLists.namesFrom(FilterListSource.DOWNLOAD)}; " +
                                        "not modified: ${resolvedLists.namesFrom(FilterListSource.NOT_MODIFIED)}; " +
                                        "cached: ${resolvedLists.namesFrom(FilterListSource.CACHE)}"
                            )
                            return@ioContext
                        }
                        Log.w(TAG, "Adblock engine rejected filter lists: ${resolvedLists.joinToString { it.filterList.name }}")
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    Log.w(TAG, "Can not prepare adblock filter lists", e)
                }
                //update failed: keep blocking with the last serialized list that worked
                loadedClient = loadedClient ?: if (hasCurrentClient(configuredUrl)) null else deserializeCachedList(cachedList)
                if (loadedClient != null) {
                    Log.i(TAG, "Using cached adblock list after update failure")
                } else if (hasCurrentClient()) {
                    Log.i(TAG, "Keeping the active blocker after update failure")
                } else {
                    Log.w(TAG, "No usable adblock list available")
                }
            }
            // A client that is not installed below is freed in the finally block.
            if (config.blockListUrl.value != configuredUrl) return@launch
            //if nothing could be loaded keep the current client (if any) instead of replacing it with an empty one
            loadedClient?.let {
                installClient(it, configuredUrl)
            }
            // HTTP 304 is a successful check: the saved copy is the current list.
            if (updated && reachedServer) config.blockListUpdatedAt = now
            if (downloadAttempted) {
                lastAttemptUnreachable = !reachedServer
                config.blockListRetryAt = when {
                    !reachedServer -> now + FAILURE_RETRY_MINUTES * 60_000L
                    !updated || partialUpdate -> now + PARTIAL_UPDATE_RETRY_MINUTES * 60_000L
                    else -> 0L
                }
            }
            if (downloadAttempted) unavailableLists.value = unavailable
            updateResult.value = when {
                updated && reachedServer && !partialUpdate -> UpdateResult.UPDATED
                updated && reachedServer -> UpdateResult.PARTIAL
                hasCurrentClient() -> UpdateResult.CACHED
                else -> UpdateResult.ERROR
            }
            if (downloadAttempted && !hasCurrentClient()) {
                Toast.makeText(AppLanguages.localized(VireoLumaTVApp.instance), R.string.blocker_update_failed, Toast.LENGTH_SHORT).show()
            }
        } finally {
            initialRulesReady.complete(Unit)
            // Compiled or restored but not installed (list URL changed, model cleared, cancelled
            // while the native compile ran): free its native memory now.
            loadedClient?.let { if (it !== installedClient?.blocker) it.release() }
            listLoading.value = false
            if (!cleared && config.blockListUrl.value != configuredUrl) loadBlockList(true)
        }
    }

    /** Local text buffers belong to this call only; they are not held through the network refresh. */
    private fun restoreLocalRules(
        configuredUrl: String,
        filterLists: List<FilterList>,
        filesDir: File,
        cachedList: File
    ): ContentBlocker? {
        var loadedClient: ContentBlocker? = null
        // The same text serves network and popup recovery; do not read/decompress it twice.
        val savedLists by lazy {
            filterLists.mapNotNull { list ->
                val file = File(filesDir, list.cacheFileName)
                val text = readCachedFilterList(list, file) ?: if (configuredUrl == Config.DEFAULT_ADBLOCK_LIST_URL) {
                    try {
                        bundledList(list.cacheFileName)?.takeIf { isValidFilterList(list, it) }?.also {
                            AdblockCache.writeText(file, it)
                        }
                    } catch (error: Exception) {
                        Log.w(TAG, "Can not read bundled filters: ${list.name}", error)
                        null
                    }
                } else null
                text?.let { list to it }
            }
        }
        val savedTexts by lazy { savedLists.map { it.second } }
        // Protect initial page requests while expired lists download in the background.
        // A refresh of an already active blocker does not allocate another cached native client.
        if (!hasCurrentClient(configuredUrl)) {
            loadedClient = deserializeCachedList(cachedList)
            loadedClient?.let { cached ->
                if (config.blockListUrl.value == configuredUrl) {
                    installClient(cached, configuredUrl)
                }
            }
        }
        // An engine upgrade can invalidate the binary cache. Recover from saved text
        // before waiting on any server, so existing rules protect the initial page.
        if (!hasCurrentClient(configuredUrl)) {
            val saved = savedTexts
            if (saved.isNotEmpty()) {
                require(saved.sumOf { it.length.toLong() } <= 16L * 1024 * 1024)
                loadedClient = try {
                    engine.compile(saved, savedLists.map { it.first.isTrusted })
                } catch (error: CancellationException) {
                    throw error
                } catch (error: Exception) {
                    Log.w(TAG, "Local filter compilation failed; trying the normal update", error)
                    null
                }
                loadedClient?.let { recovered ->
                    if (config.blockListUrl.value == configuredUrl) {
                        installClient(recovered, configuredUrl)
                        AdblockCache.write(cachedList, recovered)
                    }
                }
            }
        }
        // Popup and element hiding rules: from their own caches, or once from the saved list text.
        if (!hasAuxiliary(configuredUrl)) {
            restoreAuxiliary(configuredUrl) ?: run {
                val texts = savedTexts
                if (texts.isNotEmpty()) buildAuxiliary(configuredUrl, texts)
            }
        }
        return loadedClient
    }

    private fun getConfiguredFilterLists(configuredUrl: String): List<FilterList> {
        if (configuredUrl != Config.DEFAULT_ADBLOCK_LIST_URL) {
            val customCacheSuffix = AdblockCache.sourceKey(configuredUrl)
            return listOf(
                FilterList(
                    "Custom",
                    configuredUrl,
                    "adblock_list_custom_$customCacheSuffix.txt",
                    requiresAdblockHeader = false
                )
            )
        }
        return listOf(
            FilterList(
                "EasyList",
                Config.DEFAULT_ADBLOCK_LIST_URL,
                "adblock_list_easylist.txt",
                requiresAdblockHeader = true,
                mirrors = listOf("https://easylist-downloads.adblockplus.org/easylist.txt")
            ),
            FilterList(
                "EasyPrivacy",
                EASY_PRIVACY_URL,
                "adblock_list_easyprivacy.txt",
                requiresAdblockHeader = true,
                mirrors = listOf("https://easylist-downloads.adblockplus.org/easyprivacy.txt")
            ),
            FilterList(
                "EasyList Spanish",
                EASY_LIST_SPANISH_URL,
                "adblock_list_easylist_spanish.txt",
                requiresAdblockHeader = true
            ),
            // Anti-adblock and stream-site fixes, exceptions for broken sites, scam/malware hosts.
            uboList("uBlock filters", "filters.txt"),
            uboList("uBlock Quick fixes", "quick-fixes.txt"),
            uboList("uBlock Unbreak", "unbreak.txt"),
            uboList("uBlock Badware risks", "badware.txt")
        )
    }

    private fun uboList(name: String, file: String) = FilterList(
        name,
        UBO_PRIMARY + file,
        "adblock_list_ubo_$file",
        requiresAdblockHeader = false,
        mirrors = UBO_MIRRORS.map { it + file },
        uboTitle = "uBlock"
    )

    internal var fetchList: (List<String>, Boolean, AdblockListDownloader.Validators?) -> AdblockListDownloader.Result =
        AdblockListDownloader::fetch

    private fun resolveFilterLists(filterLists: List<FilterList>): List<ResolvedFilterList> {
        return filterLists.mapNotNull { filterList ->
            val cacheFile = File(VireoLumaTVApp.instance.filesDir, filterList.cacheFileName)
            val validatorsFile = File(cacheFile.path + ".meta")
            val mainFile = mainFileFor(cacheFile)
            var previous: String? = null
            try {
                Log.i(TAG, "Downloading adblock list: ${filterList.name}")
                // The last complete generation (composed text). It stays in place until a new one is saved.
                previous = readCachedFilterList(filterList, cacheFile)
                // Validators are only sent together with the un-composed main text they describe.
                val savedValidators = readValidators(validatorsFile)
                val savedMain = if (previous != null && savedValidators != null) readCachedFilterList(filterList, mainFile) else null
                val validators = if (savedMain != null) savedValidators else null
                when (val result = fetchList(listOf(filterList.url) + filterList.mirrors,
                    filterList.requiresAdblockHeader, validators)) {
                    AdblockListDownloader.Result.NotModified -> {
                        // The main list is current; its sub-lists are still checked against their own validators.
                        val main = checkNotNull(savedMain)
                        val composed = composeSubLists(filterList, cacheFile, main, checkNotNull(validators).url)
                        Log.i(TAG, "Adblock list not modified: ${filterList.name}")
                        if (composed == previous) {
                            ResolvedFilterList(filterList, composed, FilterListSource.NOT_MODIFIED)
                        } else {
                            saveGeneration(mainFile, cacheFile, validatorsFile, main, composed, validators)
                            ResolvedFilterList(filterList, composed, FilterListSource.DOWNLOAD)
                        }
                    }
                    is AdblockListDownloader.Result.Downloaded -> {
                        if (!isValidFilterList(filterList, result.text)) {
                            throw IllegalArgumentException("Invalid adblock list content: ${filterList.name}")
                        }
                        // Sub-lists first: if one fails, the previous generation and its validators stay untouched.
                        val composed = composeSubLists(filterList, cacheFile, result.text, result.url)
                        if (!saveGeneration(mainFile, cacheFile, validatorsFile, result.text, composed, result.validators)) {
                            Log.w(TAG, "Valid download available, but the list could not be saved: ${filterList.name}")
                        }
                        Log.i(TAG, "Downloaded valid adblock list: ${filterList.name}")
                        // Same rules as the saved generation: validators moved on, the compiled engine is kept.
                        val source = if (composed == previous) FilterListSource.NOT_MODIFIED else FilterListSource.DOWNLOAD
                        ResolvedFilterList(filterList, composed, source)
                    }
                }
            } catch (e: Exception) {
                Log.w(TAG, "Can not download valid adblock list: ${filterList.name}", e)
                val cachedText = previous ?: readCachedFilterList(filterList, cacheFile)
                if (cachedText != null) {
                    Log.i(TAG, "Using cached adblock list text: ${filterList.name}")
                    ResolvedFilterList(filterList, cachedText, FilterListSource.CACHE)
                } else {
                    Log.w(TAG, "No usable adblock list text: ${filterList.name}")
                    null
                }
            }
        }
    }

    /** Un-composed main text of a list; its sub-lists are composed on top when it is downloaded. */
    private fun mainFileFor(cacheFile: File) = File(cacheFile.path + ".main")

    /** uBO lists get their `!#include` sub-lists, each revalidated; other lists have none. */
    private fun composeSubLists(filterList: FilterList, cacheFile: File, mainText: String, sourceUrl: String): String {
        if (filterList.uboTitle == null) return mainText
        val base = sourceUrl.substringBeforeLast('/') + "/"
        val candidateBases = (listOf(sourceUrl, filterList.url) + filterList.mirrors)
            .map { it.substringBeforeLast('/') + "/" }
            .distinct()
        return SubListCache(cacheFile.parentFile!!, cacheFile.name).refresh(mainText, base) { url, cached ->
            val urls = if (url.startsWith(base)) {
                val relative = url.removePrefix(base)
                candidateBases.map { it + relative }
            } else {
                listOf(url)
            }
            fetchList(urls, false, cached)
        }
    }

    /** Writes main text, composed text and validators; a partial write leaves no validators behind. */
    private fun saveGeneration(
        mainFile: File,
        cacheFile: File,
        validatorsFile: File,
        mainText: String,
        composed: String,
        validators: AdblockListDownloader.Validators?
    ): Boolean {
        val saved = AdblockCache.writeText(mainFile, mainText) && AdblockCache.writeText(cacheFile, composed)
        writeValidators(validatorsFile, if (saved) validators else null)
        return saved
    }

    private fun popupFileFor(source: String) =
        File(VireoLumaTVApp.instance.filesDir, AdblockCache.fileFor(VireoLumaTVApp.instance.filesDir, engine, source).name + ".popup")

    /** Marks a list generation without popup rules, so it is not rebuilt on every start. */
    private fun noPopupMarkerFor(source: String) = File(popupFileFor(source).path + ".none")

    private fun hasAuxiliary(source: String): Boolean = auxiliary?.source == source

    /** Loads the popup engine saved by the last [buildAuxiliary]. */
    private fun restoreAuxiliary(source: String): Auxiliary? {
        val popupFile = popupFileFor(source)
        return try {
            when {
                popupFile.exists() -> engine.deserialize(popupFile)?.let { Auxiliary(source, it) }
                noPopupMarkerFor(source).exists() -> Auxiliary(source, null)
                else -> null
            }?.also { installAuxiliary(it) }
        } catch (e: Exception) {
            Log.w(TAG, "Can not restore popup rules", e)
            null
        }
    }

    private fun buildAuxiliary(source: String, texts: List<String>) {
        try {
            val popupRules = StringBuilder()
            for (text in texts) FilterListPreprocessor.appendPopupRules(text, popupRules)
            val popup = if (popupRules.isEmpty()) null else engine.compile(popupRules.toString())
            val popupFile = popupFileFor(source)
            val marker = noPopupMarkerFor(source)
            if (popup != null && AdblockCache.write(popupFile, popup)) marker.delete()
            else {
                popupFile.delete()
                if (popup == null) AdblockCache.writeText(marker, "\n")
            }
            installAuxiliary(Auxiliary(source, popup))
            Log.i(TAG, "Prepared popup rules: ${popupRules.count { it == '\n' }}")
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w(TAG, "Can not prepare popup rules", e)
        }
    }

    private fun installAuxiliary(value: Auxiliary) = synchronized(installLock) {
        if (cleared || config.blockListUrl.value != value.source) {
            value.popup?.release()
            return@synchronized
        }
        val previous = auxiliary
        auxiliary = value
        if (previous != null && previous.popup !== value.popup) previous.popup?.release()
    }

    /** Removes caches of the former ad-block 0.0.4 engine once the new engine saved its own. */
    private fun deleteLegacyCaches(filterLists: List<FilterList>) {
        val configured = filterLists.mapTo(HashSet()) { it.cacheFileName }
        VireoLumaTVApp.instance.filesDir.listFiles()?.forEach { file ->
            val otherRevision = OTHER_REVISION.matches(file.name) && !file.name.startsWith("${AdblockCache.REVISION}-")
            // Temporaries left by a write that was interrupted (see AdblockCache.write).
            val interruptedWrite = file.name.startsWith("adblock-") && file.name.endsWith(".tmp")
            // Text of lists no longer configured (e.g. an earlier custom URL), with its .meta and sub-list files.
            val unconfiguredList = file.name.startsWith("adblock_list_") &&
                file.name.removeSuffix(".meta").removeSuffix(".main").substringBefore(".inc.") !in configured
            if (otherRevision || interruptedWrite || unconfiguredList || LEGACY_CACHE_SUFFIXES.any { file.name.endsWith(it) }) file.delete()
        }
    }

    private fun readCachedFilterList(filterList: FilterList, cacheFile: File): String? {
        if (!cacheFile.exists()) return null
        return try {
            val cachedText = BoundedReader(cacheFile.bufferedReader(), 8 * 1024 * 1024).use { it.readText() }
            if (isValidFilterList(filterList, cachedText)) cachedText else null
        } catch (e: Exception) {
            Log.w(TAG, "Can not read cached adblock list text: ${filterList.name}", e)
            null
        }
    }

    private fun isValidFilterList(filterList: FilterList, content: String): Boolean {
        if (!AdblockFilterListValidator.isValid(content = content, requiresAdblockHeader = filterList.requiresAdblockHeader)) {
            return false
        }
        val title = filterList.uboTitle ?: return true
        // An error page or a captive portal must not replace a uBlock Origin list.
        return content.lineSequence().take(8).any { it.startsWith("! Title: $title") }
    }

    /** Each list is handed to the engine on its own: no combined multi-megabyte copy is built. */
    private fun filterTexts(resolvedLists: List<ResolvedFilterList>): List<String> {
        require(resolvedLists.sumOf { it.content.length.toLong() } <= 16L * 1024 * 1024) {
            "Combined adblock text exceeds the low-memory budget"
        }
        return resolvedLists.map { it.content }
    }

    private fun List<ResolvedFilterList>.namesFrom(source: FilterListSource): String {
        return filter { it.source == source }
            .joinToString { it.filterList.name }
            .ifBlank { "none" }
    }

    private fun deserializeCachedList(cachedList: File): ContentBlocker? {
        return try {
            engine.deserialize(cachedList)
        } catch (e: Exception) {
            Log.w(TAG, "Can not restore compiled adblock cache", e)
            null
        }
    }

    private fun hasCurrentClient(source: String? = null): Boolean {
        val current = installedClient ?: return false
        return source == null || current.source == source
    }

    override fun onClear() {
        initialRulesReady.complete(Unit)
        config.blockListUrl.forget(sourceObserver)
        synchronized(installLock) {
            cleared = true
            installedClient?.blocker?.release()
            installedClient = null
            auxiliary?.popup?.release()
            auxiliary = null
        }
        super.onClear()
    }

    fun isAd(url: Uri, type: String?, baseUri: Uri): Boolean = verdict(url, type, baseUri).blocked

    /**
     * Whether a request is blocked and, when the lists name one, the `data:` URL of its `$redirect`
     * resource (uBO `noopjs`, `1x1.gif`, empty VAST...), so the page sees a harmless answer instead of
     * an error it can detect. One native match for a new request, none for a cached one.
     * [method] is the request's HTTP method: `$method=` rules (HEAD probes, GET-only media) use it.
     */
    fun verdict(url: Uri, type: String?, baseUri: Uri, method: String = "GET"): AdVerdict {
        val baseHost = baseUri.host?.lowercase(Locale.ROOT)?.trimEnd('.')?.takeIf { it.isNotEmpty() }
            ?: return AdVerdict.ALLOW
        val current = installedClient ?: return AdVerdict.ALLOW
        val text = url.toString()
        val normalizedMethod = method.trim().uppercase(Locale.ROOT).ifEmpty { "GET" }
        // Methods are short tokens; anything else is not cached.
        val key = if (text.length <= 2048 && baseHost.length <= 255 && normalizedMethod.length <= 16)
            DecisionKey(text, type, baseHost, normalizedMethod) else null
        // LruCache is internally synchronized: cached answers never wait for a native match that
        // another WebView thread is running.
        key?.let { current.decisions.get(it) }?.let { return it }
        val result = try {
            // adblock-rust is Sync: no lock here. It serializes checks internally, which the
            // decision cache above keeps off the path of repeated requests.
            if (current.blocker.isConcurrent) current.blocker.verdict(url, type, baseUri, normalizedMethod)
            else synchronized(current.lock) { current.blocker.verdict(url, type, baseUri, normalizedMethod) }
        } catch (e: Exception) {
            if (current.failureLogged.compareAndSet(false, true)) {
                Log.e(TAG, "Adblock matcher failed; later requests can retry", e)
            }
            return AdVerdict.ALLOW
        }
        if (key != null) current.decisions.put(key, result)
        return result
    }

    /** Memory pressure: decisions are rebuilt on demand, rules stay loaded. */
    fun trimMemory() {
        installedClient?.decisions?.evictAll()
        installedClient?.pageFilters?.evictAll()
    }

    /**
     * "Tab-under": a click opens the content elsewhere and sends this tab to a popunder network.
     * Only the dedicated popup rules are used, and only for third-party destinations.
     */
    fun isTabUnderAd(url: Uri, page: Uri?): Boolean {
        if (url.scheme != "http" && url.scheme != "https") return false
        val host = url.host?.lowercase(Locale.ROOT) ?: return false
        val pageHost = page?.host?.lowercase(Locale.ROOT)?.takeIf { it.isNotEmpty() } ?: return false
        if (isSameSite(host, pageHost)) return false
        val aux = auxiliary ?: return false
        val popup = aux.popup ?: return false
        return try {
            if (popup.isConcurrent) popup.shouldBlock(url, "document", pageHost)
            else synchronized(aux.lock) { popup.shouldBlock(url, "document", pageHost) }
        } catch (e: Exception) {
            false
        }
    }

    /**
     * New window opened from [opener]. Popup rules ignored by the native engine come first; a
     * third-party popup whose address is on the ad server lists is blocked as well (PopAds-style
     * popunders open on the user's first click, so they always carry a user gesture).
     */
    fun isPopupAd(url: Uri, opener: Uri?): Boolean {
        val host = url.host?.lowercase(Locale.ROOT) ?: return false
        if (url.scheme != "http" && url.scheme != "https") return false
        val openerHost = opener?.host?.lowercase(Locale.ROOT)?.takeIf { it.isNotEmpty() }
        val aux = auxiliary
        val popup = aux?.popup
        if (popup != null) {
            val blocked = try {
                if (popup.isConcurrent) popup.shouldBlock(url, "document", openerHost ?: host)
                else synchronized(aux.lock) { popup.shouldBlock(url, "document", openerHost ?: host) }
            } catch (e: Exception) {
                Log.w(TAG, "Popup matcher failed", e)
                false
            }
            if (blocked) return true
        }
        if (openerHost == null || isSameSite(host, openerHost)) return false
        return isAd(url, "subdocument", opener)
    }

    private fun isSameSite(a: String, b: String): Boolean =
        a == b || a.endsWith(".$b") || b.endsWith(".$a")

    /**
     * Element hiding selectors and scriptlets for a document (any frame) as JSON, or "". Called
     * from the JavaBridge thread by assets/adblock/page_filters.js.
     */
    fun pageFilters(pageUrl: String): String {
        val current = installedClient ?: return "{\"pending\":true}"
        val key = pageUrl.substringBefore('#')
        current.pageFilters.get(key)?.let { return it }
        return try {
            (if (current.blocker.isConcurrent) current.blocker.pageFilters(key)
            else synchronized(current.lock) { current.blocker.pageFilters(key) })
                .also { if (key.length <= 2048) current.pageFilters.put(key, it) }
        } catch (e: Exception) {
            ""
        }
    }

    fun hiddenSelectors(pageUrl: String, classes: String, ids: String): String {
        val current = installedClient ?: return "[]"
        return try {
            if (current.blocker.isConcurrent) current.blocker.hiddenSelectors(pageUrl, classes, ids)
            else synchronized(current.lock) { current.blocker.hiddenSelectors(pageUrl, classes, ids) }
        } catch (e: Exception) {
            "[]"
        }
    }
}
