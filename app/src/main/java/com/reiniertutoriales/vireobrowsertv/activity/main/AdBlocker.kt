package com.reiniertutoriales.vireobrowsertv.activity.main

import com.reiniertutoriales.vireobrowsertv.utils.AppLanguages
import com.reiniertutoriales.vireobrowsertv.utils.BoundedReader
import android.net.Uri
import android.util.Log
import android.util.LruCache
import android.widget.Toast
import com.reiniertutoriales.vireobrowsertv.AppContext
import com.reiniertutoriales.vireobrowsertv.Config
import com.reiniertutoriales.vireobrowsertv.VireoBrowserTVApp
import com.reiniertutoriales.vireobrowsertv.adblock.BundledFilterLists
import com.reiniertutoriales.vireobrowsertv.adblock.AdblockCache
import com.reiniertutoriales.vireobrowsertv.adblock.AdblockFilterListValidator
import com.reiniertutoriales.vireobrowsertv.adblock.AdblockListDownloader
import com.reiniertutoriales.vireobrowsertv.R
import com.reiniertutoriales.vireobrowsertv.adblock.AdblockResources
import com.reiniertutoriales.vireobrowsertv.adblock.RustAdBlockEngine
import com.reiniertutoriales.vireobrowsertv.adblock.AdVerdict
import com.reiniertutoriales.vireobrowsertv.adblock.ContentBlocker
import com.reiniertutoriales.vireobrowsertv.adblock.ContentBlockerEngine
import com.reiniertutoriales.vireobrowsertv.adblock.SubListCache
import com.reiniertutoriales.vireobrowsertv.adblock.readValidators
import com.reiniertutoriales.vireobrowsertv.adblock.writeValidators
import com.reiniertutoriales.vireobrowsertv.utils.activemodel.ScreenModel
import com.reiniertutoriales.vireobrowsertv.utils.observable.LiveValue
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
    private val engine: ContentBlockerEngine = RustAdBlockEngine { AdblockResources.json(VireoBrowserTVApp.instance) },
    autoLoad: Boolean = true
) : ScreenModel() {
    companion object {
        const val TAG: String = "AdBlocker"

        const val BLOCK_LIST_REFRESH_MINUTES = 60 * 24
        private const val QUICK_REFRESH_MS = 8 * 60 * 60_000L
        private const val QUICK_LIST = "adblock_list_ubo_quick-fixes.txt"
        // Some lists failed or could not be cached: retry the same day, not the next one.
        private const val PARTIAL_UPDATE_RETRY_MINUTES = 60 * 6
        // No server reached (TV started before Wi-Fi, DNS down): retry soon. Regaining the network
        // also retries immediately, see updateIfDue().
        private const val FAILURE_RETRY_MINUTES = 60
        private const val BAIT_HOST = "adblockanalytics.com"
        private const val EASY_PRIVACY_URL = "https://easylist.to/easylist/easyprivacy.txt"
        private const val EASY_LIST_SPANISH_URL = "https://easylist-downloads.adblockplus.org/easylistspanish.txt"
        private const val UBO_PRIMARY = "https://ublockorigin.github.io/uAssets/filters/"
        private val UBO_MIRRORS = listOf(
            "https://ublockorigin.pages.dev/filters/",
            "https://cdn.jsdelivr.net/gh/uBlockOrigin/uAssets@latest/filters/"
        )
        // The builds uBlock Origin itself subscribes to (uAssets assets.json), and their source repository.
        private const val ADGUARD_PRIMARY = "https://filters.adtidy.org/extension/ublock/filters/"
        private const val ADGUARD_MIRROR =
            "https://raw.githubusercontent.com/AdguardTeam/FiltersRegistry/master/platforms/extension/ublock/filters/"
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
        val uboTitle: String? = null,
        /** Required "! Title:" prefix: an error page or a captive portal must not replace the list. */
        val title: String? = uboTitle,
        /** Not bundled: rules work without it, and its absence never holds back the other lists. */
        val optional: Boolean = false
    ) {
        /** uBlock Origin's own lists may use `trusted-*` scriptlets; other lists, as in uBO, may not. */
        val isTrusted: Boolean get() = uboTitle != null
    }

    private enum class FilterListSource {
        DOWNLOAD,
        /** HTTP 304: the server confirmed the saved copy is current. */
        NOT_MODIFIED,
        NOT_REQUESTED,
        CACHE
    }

    private data class ResolvedFilterList(
        val filterList: FilterList,
        val content: String,
        val source: FilterListSource,
        val persisted: Boolean = true
    )

    private data class DecisionKey(val url: String, val type: String?, val baseHost: String, val method: String)
    private class InstalledClient(val blocker: ContentBlocker, val source: String, val generation: String?) {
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
    @androidx.annotation.VisibleForTesting(otherwise = androidx.annotation.VisibleForTesting.PRIVATE)
    @JvmName("installClient")
    internal fun installClient(value: ContentBlocker, source: String, generation: String?) = synchronized(installLock) {
        val current = installedClient
        if (cleared) {
            if (current?.blocker !== value) value.release()
            return@synchronized
        }
        if (current == null || current.blocker !== value || current.source != source) {
            installedClient = InstalledClient(value, source, generation)
            // Native rules are freed once in-flight checks on them have finished.
            if (current != null && current.blocker !== value) current.blocker.release()
        }
    }
    @Volatile private var lastAttemptUnreachable = false
    private var lastAttemptWasQuick = false
    // Only a generation assembled in this process proves which Quick fixes text is active.
    private var appliedQuick: Pair<String, String>? = null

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
        BundledFilterLists { VireoBrowserTVApp.instance.assets.open("adblock/baseline/$it") }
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
        val now = System.currentTimeMillis()
        if (retryNow && !lastAttemptWasQuick) loadBlockList(true)
        else if (retryNow || isFullUpdateDue(now) || isQuickUpdateDue(now)) startLoad(false, retryNow)
    }

    private fun isFullUpdateDue(now: Long): Boolean {
        val retryAt = config.blockListRetryAt
        val last = config.blockListUpdatedAt
        return if (retryAt != 0L) now >= retryAt
        else now < last || now - last >= BLOCK_LIST_REFRESH_MINUTES * 60_000L
    }

    private fun isQuickUpdateDue(now: Long): Boolean {
        val last = config.blockQuickCheckedAt
        val retryAt = config.blockQuickRetryAt
        return config.blockListRetryAt == 0L && config.blockListUrl.value == Config.DEFAULT_ADBLOCK_LIST_URL &&
            if (retryAt != 0L) now >= retryAt else (last == 0L || now < last || now - last >= QUICK_REFRESH_MS)
    }

    fun loadBlockList(forceReload: Boolean): Job = startLoad(forceReload, retryQuick = false)

    private fun startLoad(forceReload: Boolean, retryQuick: Boolean): Job = workScope.launch {
        if (listLoading.value) return@launch
        val configuredUrl = config.blockListUrl.value
        val now = System.currentTimeMillis()
        val fullUpdate = forceReload || isFullUpdateDue(now)
        val quickDue = !fullUpdate && (isQuickUpdateDue(now) ||
            (retryQuick && config.blockQuickRetryAt != 0L && configuredUrl == Config.DEFAULT_ADBLOCK_LIST_URL))
        val needUpdate = fullUpdate || quickDue
        listLoading.value = true
        var loadedClient: ContentBlocker? = null
        var loadedGeneration: String? = null
        var downloadAttempted = false
        var updated = false
        var partialUpdate = false
        var reachedServer = false
        var transportFailed = false
        var quickOnly = false
        var quickReachedServer = false
        var nextAppliedQuick: Pair<String, String>? = null
        var unavailable: List<String> = emptyList()
        try {
            withContext(Dispatchers.IO) ioContext@ {
                val filesDir = VireoBrowserTVApp.instance.filesDir
                val cachedList = AdblockCache.fileFor(filesDir, engine, configuredUrl)
                val filterLists = getConfiguredFilterLists(configuredUrl)
                restoreLocalRules(configuredUrl, filterLists, filesDir, cachedList)
                installedClient?.takeIf { it.source == configuredUrl }?.let {
                    loadedClient = it.blocker
                    loadedGeneration = it.generation
                }
                initialRulesReady.complete(Unit)
                if (!needUpdate && loadedClient != null) {
                    Log.i(TAG, "Loaded cached adblock list")
                    return@ioContext
                }
                if (!needUpdate && hasCurrentClient(configuredUrl)) return@ioContext
                downloadAttempted = true
                try {
                    quickOnly = quickDue && hasCurrentClient(configuredUrl)
                    val quick = if (quickOnly) {
                        val list = filterLists.single { it.cacheFileName == QUICK_LIST }
                        val checked = resolveFilterLists(listOf(list), false) { transportFailed = true }.singleOrNull()
                        if (checked == null || checked.source == FilterListSource.CACHE) {
                            unavailable = listOf(list.name)
                            return@ioContext
                        }
                        reachedServer = true
                        quickReachedServer = true
                        val generation = loadedGeneration
                        if (checked.persisted && generation != null &&
                            appliedQuick == (generation to AdblockCache.sourceKey(checked.content))) {
                            updated = true
                            return@ioContext
                        }
                        checked
                    } else null
                    val resolvedLists = resolveFilterLists(filterLists, quickOnly, quick) { transportFailed = true }
                    val verifiedOnline = resolvedLists.filter {
                        it.source == FilterListSource.DOWNLOAD || it.source == FilterListSource.NOT_MODIFIED
                    }
                    reachedServer = verifiedOnline.isNotEmpty()
                    quickReachedServer = verifiedOnline.any { it.filterList.cacheFileName == QUICK_LIST }
                    val missing = filterLists.filter { list -> resolvedLists.none { it.filterList == list } }
                    val missingLists = missing.any { !it.optional }
                    // The quick check does not request the other lists, so it cannot report one as failed.
                    val missingOptional = !quickOnly && missing.any { it.optional }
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
                        val texts = resolvedLists.map { it.content }
                        val trusted = resolvedLists.map { it.filterList.isTrusted }
                        val generation = AdblockCache.generation(texts, trusted)
                        val active = installedClient?.takeIf {
                            it.source == configuredUrl && it.generation == generation
                        }
                        val freshClient = active?.blocker ?: engine.compile(texts, trusted)
                        if (freshClient != null) {
                            loadedClient = freshClient
                            loadedGeneration = generation
                            val cacheWritten = AdblockCache.readGeneration(cachedList) == generation ||
                                AdblockCache.writeGeneration(cachedList, generation) {
                                    AdblockCache.write(cachedList, freshClient)
                                }
                            if (!cacheWritten) Log.w(TAG, "Compiled rules active but cache write failed; will retry")
                            else deleteLegacyCaches(filterLists)
                            if (cacheWritten && !missingLists && !usedCacheFallback &&
                                resolvedLists.all { it.persisted }) {
                                resolvedLists.firstOrNull { it.filterList.cacheFileName == QUICK_LIST }?.let {
                                    nextAppliedQuick = generation to AdblockCache.sourceKey(it.content)
                                }
                            }
                            updated = true
                            partialUpdate = !cacheWritten || missingLists || missingOptional ||
                                usedCacheFallback || resolvedLists.any { !it.persisted }
                            Log.i(TAG, "Adblock rules ready. Downloaded: " +
                                "${resolvedLists.namesFrom(FilterListSource.DOWNLOAD)}; not modified: " +
                                "${resolvedLists.namesFrom(FilterListSource.NOT_MODIFIED)}; cached: " +
                                resolvedLists.namesFrom(FilterListSource.CACHE))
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
                if (loadedClient == null && !hasCurrentClient(configuredUrl)) {
                    loadedClient = deserializeCachedList(cachedList)
                    loadedGeneration = AdblockCache.readGeneration(cachedList)
                }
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
                installClient(it, configuredUrl, loadedGeneration)
            }
            // HTTP 304 is a successful check: the saved copy is the current list.
            if (updated && reachedServer && !quickOnly) config.blockListUpdatedAt = now
            nextAppliedQuick?.let { appliedQuick = it }
            if (updated && quickReachedServer) config.blockQuickCheckedAt = now
            if (downloadAttempted) {
                lastAttemptUnreachable = !reachedServer && transportFailed
                lastAttemptWasQuick = quickOnly
                val retryAt = when {
                    !reachedServer -> now + FAILURE_RETRY_MINUTES * 60_000L
                    !updated || partialUpdate -> now + PARTIAL_UPDATE_RETRY_MINUTES * 60_000L
                    else -> 0L
                }
                if (quickOnly) config.blockQuickRetryAt = retryAt
                else {
                    config.blockListRetryAt = retryAt
                    config.blockQuickRetryAt = 0L
                }
            }
            if (downloadAttempted) unavailableLists.value = unavailable
            updateResult.value = when {
                updated && reachedServer && !partialUpdate -> UpdateResult.UPDATED
                reachedServer && (updated || partialUpdate) -> UpdateResult.PARTIAL
                hasCurrentClient() -> UpdateResult.CACHED
                else -> UpdateResult.ERROR
            }
            if (downloadAttempted && !hasCurrentClient()) {
                Toast.makeText(AppLanguages.localized(VireoBrowserTVApp.instance), R.string.blocker_update_failed, Toast.LENGTH_SHORT).show()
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
    ) {
        if (hasCurrentClient(configuredUrl)) return
        val cached = deserializeCachedList(cachedList)
        if (cached != null) {
            if (config.blockListUrl.value == configuredUrl) {
                installClient(cached, configuredUrl, AdblockCache.readGeneration(cachedList))
                return
            }
            cached.release()
        }

        // Decode local sources only when a compiled engine was unavailable.
        var remaining = AdblockCache.MAX_GENERATION_CHARS
        val saved = filterLists.mapNotNull { list ->
            val file = File(filesDir, list.cacheFileName)
            val text = readCachedFilterList(list, file, remaining) ?: if (configuredUrl == Config.DEFAULT_ADBLOCK_LIST_URL) {
                try {
                    bundledList(list.cacheFileName)?.takeIf { it.length <= remaining && isValidFilterList(list, it) }?.also {
                        AdblockCache.writeText(file, it)
                    }
                } catch (error: Exception) {
                    Log.w(TAG, "Can not read bundled filters: ${list.name}", error)
                    null
                }
            } else null
            text?.also { remaining -= it.length }?.let { list to it }
        }
        if (saved.isEmpty() || config.blockListUrl.value != configuredUrl) return
        val texts = saved.map { it.second }
        val trusted = saved.map { it.first.isTrusted }
        val generation = AdblockCache.generation(texts, trusted)
        val recovered = try {
            engine.compile(texts, trusted)
        } catch (error: CancellationException) {
            throw error
        } catch (error: Exception) {
            Log.w(TAG, "Local filter compilation failed; trying the normal update", error)
            null
        } ?: return
        if (config.blockListUrl.value != configuredUrl) {
            recovered.release()
            return
        }
        val stored = AdblockCache.writeGeneration(cachedList, generation) { AdblockCache.write(cachedList, recovered) }
        if (!stored) Log.w(TAG, "Local rules recovered but cache was not saved")
        installClient(recovered, configuredUrl, generation)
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
            uboList("uBlock Badware risks", "badware.txt"),
            // Last, so the size limit never costs a rule of the lists above.
            adguardList("AdGuard Base", "2_without_easylist.txt", "AdGuard Base filter"),
            adguardList("AdGuard Spanish/Portuguese", "9.txt", "AdGuard Spanish/Portuguese filter")
        )
    }

    private fun adguardList(name: String, file: String, title: String) = FilterList(
        name,
        ADGUARD_PRIMARY + file,
        "adblock_list_adguard_$file",
        requiresAdblockHeader = false,
        mirrors = listOf(ADGUARD_MIRROR + file),
        title = title,
        optional = true
    )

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

    private fun resolveFilterLists(
        filterLists: List<FilterList>,
        quickOnly: Boolean,
        onTransportFailure: () -> Unit,
    ): List<ResolvedFilterList> = resolveFilterLists(filterLists, quickOnly, null, onTransportFailure)

    private fun resolveFilterLists(
        filterLists: List<FilterList>,
        quickOnly: Boolean,
        checkedQuick: ResolvedFilterList?,
        onTransportFailure: () -> Unit,
    ): List<ResolvedFilterList> {
        var remaining = AdblockCache.MAX_GENERATION_CHARS - (checkedQuick?.content?.length ?: 0)
        var transportOnly: Boolean? = null
        val lists = filterLists.mapNotNull { filterList ->
            if (checkedQuick?.filterList == filterList) return@mapNotNull checkedQuick
            val budget = minOf(AdblockCache.MAX_LIST_CHARS, remaining)
            val cacheFile = File(VireoBrowserTVApp.instance.filesDir, filterList.cacheFileName)
            val validatorsFile = File(cacheFile.path + ".meta")
            val mainFile = mainFileFor(cacheFile)
            if (quickOnly && filterList.cacheFileName != QUICK_LIST) {
                val saved = readCachedFilterList(filterList, cacheFile, budget) ?: return@mapNotNull null
                remaining -= saved.length
                return@mapNotNull ResolvedFilterList(filterList, saved, FilterListSource.NOT_REQUESTED)
            }
            var previous: String? = null
            val resolved = try {
                Log.i(TAG, "Downloading adblock list: ${filterList.name}")
                // The last complete generation (composed text). It stays in place until a new one is saved.
                previous = readCachedFilterList(filterList, cacheFile, budget)
                // Validators are only sent together with the un-composed main text they describe.
                val savedValidators = readValidators(validatorsFile)
                val savedMain = if (previous != null && savedValidators != null) readCachedFilterList(filterList, mainFile) else null
                val validators = if (savedMain != null) savedValidators else null
                when (val result = fetchList(listOf(filterList.url) + filterList.mirrors,
                    filterList.requiresAdblockHeader, validators)) {
                    AdblockListDownloader.Result.NotModified -> {
                        // The main list is current; its sub-lists are still checked against their own validators.
                        val main = checkNotNull(savedMain)
                        val composed = composeSubLists(filterList, cacheFile, main, checkNotNull(validators).url, budget)
                        Log.i(TAG, "Adblock list not modified: ${filterList.name}")
                        if (composed == previous) {
                            ResolvedFilterList(filterList, composed, FilterListSource.NOT_MODIFIED)
                        } else {
                            val saved = saveGeneration(mainFile, cacheFile, validatorsFile, main, composed, validators)
                            ResolvedFilterList(filterList, composed, FilterListSource.DOWNLOAD, saved)
                        }
                    }
                    is AdblockListDownloader.Result.Downloaded -> {
                        if (!isValidFilterList(filterList, result.text)) {
                            throw IllegalArgumentException("Invalid adblock list content: ${filterList.name}")
                        }
                        // Sub-lists first: if one fails, the previous generation and its validators stay untouched.
                        val composed = composeSubLists(filterList, cacheFile, result.text, result.url, budget)
                        val saved = saveGeneration(mainFile, cacheFile, validatorsFile, result.text, composed, result.validators)
                        if (!saved) {
                            Log.w(TAG, "Valid download available, but the list could not be saved: ${filterList.name}")
                        }
                        Log.i(TAG, "Downloaded valid adblock list: ${filterList.name}")
                        // Same rules as the saved generation: validators moved on, the compiled engine is kept.
                        val source = if (composed == previous) FilterListSource.NOT_MODIFIED else FilterListSource.DOWNLOAD
                        ResolvedFilterList(filterList, composed, source, saved)
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                transportOnly = transportOnly != false && AdblockListDownloader.isTransportFailure(e)
                Log.w(TAG, "Can not download valid adblock list: ${filterList.name}", e)
                val cachedText = previous ?: readCachedFilterList(filterList, cacheFile, budget)
                if (cachedText != null) {
                    Log.i(TAG, "Using cached adblock list text: ${filterList.name}")
                    ResolvedFilterList(filterList, cachedText, FilterListSource.CACHE)
                } else {
                    Log.w(TAG, "No usable adblock list text: ${filterList.name}")
                    null
                }
            }
            remaining -= resolved?.content?.length ?: 0
            resolved
        }
        if (transportOnly == true) onTransportFailure()
        return lists
    }

    /** Un-composed main text of a list; its sub-lists are composed on top when it is downloaded. */
    private fun mainFileFor(cacheFile: File) = File(cacheFile.path + ".main")

    /** uBO lists get their `!#include` sub-lists, each revalidated; other lists have none. */
    private fun composeSubLists(filterList: FilterList, cacheFile: File, mainText: String, sourceUrl: String, budget: Int): String {
        if (mainText.length > budget) throw java.io.IOException("Filter list exceeds the remaining budget")
        if (filterList.uboTitle == null) return mainText
        val base = sourceUrl.substringBeforeLast('/') + "/"
        val candidateBases = (listOf(sourceUrl, filterList.url) + filterList.mirrors)
            .map { it.substringBeforeLast('/') + "/" }
            .distinct()
        return SubListCache(cacheFile.parentFile!!, cacheFile.name).refresh(mainText, base, budget) { url, cached ->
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

    /** Removes caches of the former ad-block 0.0.4 engine once the new engine saved its own. */
    private fun deleteLegacyCaches(filterLists: List<FilterList>) {
        val configured = filterLists.mapTo(HashSet()) { it.cacheFileName }
        VireoBrowserTVApp.instance.filesDir.listFiles()?.forEach { file ->
            val otherRevision = OTHER_REVISION.matches(file.name) && !file.name.startsWith("${AdblockCache.REVISION}-")
            // Temporaries left by a write that was interrupted (see AdblockCache.write).
            val interruptedWrite = file.name.startsWith("adblock-") && file.name.endsWith(".tmp")
            // Text of lists no longer configured (e.g. an earlier custom URL), with its .meta and sub-list files.
            val unconfiguredList = file.name.startsWith("adblock_list_") &&
                file.name.removeSuffix(".meta").removeSuffix(".main").substringBefore(".inc.") !in configured
            if (otherRevision || interruptedWrite || unconfiguredList || LEGACY_CACHE_SUFFIXES.any { file.name.endsWith(it) }) file.delete()
        }
    }

    private fun readCachedFilterList(
        filterList: FilterList, cacheFile: File, budget: Int = AdblockCache.MAX_LIST_CHARS
    ): String? {
        if (budget < 1 || !cacheFile.isFile) return null
        return try {
            val cachedText = BoundedReader(cacheFile.bufferedReader(), minOf(budget, AdblockCache.MAX_LIST_CHARS)).use { it.readText() }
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
        val title = filterList.title ?: return true
        return content.lineSequence().take(8).any { it.startsWith("! Title: $title") }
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
        if (isDetectorBait(url)) return AdVerdict.ALLOW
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
            current.blocker.verdict(url, type, baseUri, normalizedMethod)
        } catch (e: Exception) {
            if (current.failureLogged.compareAndSet(false, true)) {
                Log.e(TAG, "Adblock matcher failed; later requests can retry", e)
            }
            return AdVerdict.ALLOW
        }
        if (key != null) current.decisions.put(key, result)
        return result
    }

    /**
     * Adblock Analytics' own server holds no ads: its files are named like ads only to see whether
     * they are blocked, and the page then checks what they left behind.
     */
    private fun isDetectorBait(url: Uri): Boolean = url.host?.let {
        it.equals(BAIT_HOST, ignoreCase = true) || it.endsWith(".$BAIT_HOST", ignoreCase = true)
    } == true

    /** Memory pressure: decisions are rebuilt on demand, rules stay loaded. */
    fun trimMemory() {
        installedClient?.decisions?.evictAll()
        installedClient?.pageFilters?.evictAll()
    }

    /**
     * "Tab-under": a click opens the content elsewhere and sends this tab to a popunder network.
     * Only `$popup` and `$all` rules are used, and only for third-party destinations.
     */
    fun isTabUnderAd(url: Uri, page: Uri?): Boolean {
        if (url.scheme != "http" && url.scheme != "https") return false
        val host = url.host?.lowercase(Locale.ROOT) ?: return false
        val pageHost = page?.host?.lowercase(Locale.ROOT)?.takeIf { it.isNotEmpty() } ?: return false
        if (isSameSite(host, pageHost)) return false
        return matchesPopupRule(url, pageHost)
    }

    /**
     * New window opened from [opener]. `$popup` rules come first; a third-party popup whose address
     * is on the ad server lists is blocked as well (PopAds-style popunders open on the user's first
     * click, so they always carry a user gesture).
     */
    fun isPopupAd(url: Uri, opener: Uri?): Boolean {
        val host = url.host?.lowercase(Locale.ROOT) ?: return false
        if (url.scheme != "http" && url.scheme != "https") return false
        val openerHost = opener?.host?.lowercase(Locale.ROOT)?.takeIf { it.isNotEmpty() }
        if (matchesPopupRule(url, openerHost ?: host)) return true
        if (openerHost == null || isSameSite(host, openerHost)) return false
        return isAd(url, "subdocument", opener)
    }

    private fun matchesPopupRule(url: Uri, openerHost: String): Boolean = try {
        installedClient?.blocker?.shouldBlock(url, "popup", openerHost) == true
    } catch (e: Exception) {
        Log.w(TAG, "Popup matcher failed", e)
        false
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
            current.blocker.pageFilters(key)
                .also { if (key.length <= 2048) current.pageFilters.put(key, it) }
        } catch (e: Exception) {
            ""
        }
    }

    fun hiddenSelectors(pageUrl: String, classes: String, ids: String): String {
        val current = installedClient ?: return "[]"
        return try {
            current.blocker.hiddenSelectors(pageUrl, classes, ids)
        } catch (e: Exception) {
            "[]"
        }
    }
}
