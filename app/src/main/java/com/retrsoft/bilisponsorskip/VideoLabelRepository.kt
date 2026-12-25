package com.retrsoft.bilisponsorskip

import android.app.Application
import java.io.File
import java.util.concurrent.Executors
import org.json.JSONObject

internal data class CachedVideoLabel(val category: String?)

internal data class VideoLabelLookup(
    val labels: Map<String, String?>,
    val failed: Set<String>,
)

/**
 * Persistent cache for the upstream whole-video label API. It is deliberately separate from the
 * skipSegments hash-prefix cache: entries are keyed by BVID, TTL is one hour, and at most 5000
 * small entries / 500 KB are retained, matching upstream.
 */
internal class VideoLabelCache internal constructor(
    private val file: File?,
    serverUrl: String,
    epoch: String,
    private val clock: () -> Long = System::currentTimeMillis,
    private val ttlMs: Long = TTL_MS,
    private val maxEntries: Int = MAX_ENTRIES,
    private val maxSizeBytes: Long = MAX_SIZE_BYTES,
) {
    private data class Entry(val expiresAt: Long, val category: String?)

    private val entries = LinkedHashMap<String, Entry>()
    private var totalSizeBytes = 0L

    var serverUrl: String = serverUrl
        private set
    var epoch: String = epoch
        private set

    init {
        load()
    }

    @Synchronized
    fun get(bvid: String): CachedVideoLabel? {
        val entry = entries[bvid] ?: return null
        if (clock() >= entry.expiresAt) {
            removeEntry(bvid)
            persist()
            return null
        }
        return CachedVideoLabel(entry.category)
    }

    @Synchronized
    fun put(bvid: String, category: String?) {
        if (bvid.isBlank()) return
        val now = clock()
        removeExpired(now)
        removeEntry(bvid)
        val size = (category?.length ?: 0).toLong()
        entries[bvid] = Entry(now + ttlMs, category)
        totalSizeBytes += size
        evictOldestUntilWithinLimits()
        persist()
    }

    @Synchronized
    fun clear() {
        entries.clear()
        totalSizeBytes = 0L
        persist()
    }

    /** Server URL and cache epoch belong to the cache identity, just like skipSegments cache. */
    @Synchronized
    fun rebind(serverUrl: String, epoch: String) {
        if (this.serverUrl == serverUrl && this.epoch == epoch) return
        this.serverUrl = serverUrl
        this.epoch = epoch
        entries.clear()
        totalSizeBytes = 0L
        persist()
    }

    @Synchronized
    fun entryCount(): Int = entries.size

    private fun removeExpired(now: Long) {
        val iterator = entries.entries.iterator()
        while (iterator.hasNext()) {
            val entry = iterator.next().value
            if (now >= entry.expiresAt) {
                totalSizeBytes -= (entry.category?.length ?: 0).toLong()
                iterator.remove()
            }
        }
    }

    private fun evictOldestUntilWithinLimits() {
        while (entries.size > maxEntries || totalSizeBytes > maxSizeBytes) {
            val oldest = entries.entries.minByOrNull { it.value.expiresAt }?.key ?: break
            removeEntry(oldest)
        }
    }

    private fun removeEntry(key: String) {
        val removed = entries.remove(key) ?: return
        totalSizeBytes -= (removed.category?.length ?: 0).toLong()
    }

    private fun load() {
        val source = file ?: return
        if (!source.isFile) return
        try {
            val root = JSONObject(source.readText(Charsets.UTF_8))
            if (root.optInt(FIELD_SCHEMA) != SCHEMA ||
                root.optString(FIELD_SERVER) != serverUrl ||
                root.optString(FIELD_EPOCH) != epoch
            ) {
                persist()
                return
            }
            val stored = root.optJSONObject(FIELD_ENTRIES) ?: JSONObject()
            stored.keys().forEach { key ->
                val item = stored.optJSONObject(key) ?: return@forEach
                val expiresAt = item.optLong(FIELD_EXPIRES_AT, 0L)
                if (key.isBlank() || expiresAt <= 0L) return@forEach
                val category = if (item.isNull(FIELD_CATEGORY)) null else item.optString(FIELD_CATEGORY)
                entries[key] = Entry(expiresAt, category)
            }
            totalSizeBytes = entries.values.sumOf { (it.category?.length ?: 0).toLong() }
            removeExpired(clock())
            evictOldestUntilWithinLimits()
        } catch (error: Exception) {
            entries.clear()
            totalSizeBytes = 0L
            Log.e("failed to read video-label cache; starting empty", error)
        }
    }

    private fun persist() {
        val target = file ?: return
        try {
            val payload = JSONObject().apply {
                put(FIELD_SCHEMA, SCHEMA)
                put(FIELD_SERVER, serverUrl)
                put(FIELD_EPOCH, epoch)
                put(FIELD_ENTRIES, JSONObject().apply {
                    entries.forEach { (key, entry) ->
                        put(key, JSONObject().apply {
                            put(FIELD_EXPIRES_AT, entry.expiresAt)
                            put(FIELD_CATEGORY, entry.category ?: JSONObject.NULL)
                        })
                    }
                })
            }
            target.parentFile?.mkdirs()
            val temp = File(target.parentFile, "${target.name}.tmp")
            temp.writeText(payload.toString(), Charsets.UTF_8)
            if (!temp.renameTo(target)) {
                target.delete()
                if (!temp.renameTo(target)) error("rename failed")
            }
        } catch (error: Exception) {
            Log.e("failed to persist video-label cache", error)
        }
    }

    companion object {
        const val TTL_MS = 60L * 60L * 1000L
        const val MAX_ENTRIES = 5000
        const val MAX_SIZE_BYTES = 500L * 1024L
        private const val SCHEMA = 1
        private const val FIELD_SCHEMA = "schema"
        private const val FIELD_SERVER = "serverUrl"
        private const val FIELD_EPOCH = "epoch"
        private const val FIELD_ENTRIES = "entries"
        private const val FIELD_EXPIRES_AT = "expiresAt"
        private const val FIELD_CATEGORY = "category"

        fun open(application: Application, serverUrl: String, epoch: String): VideoLabelCache {
            val directory = File(application.filesDir, "bilisponsorskip")
            return VideoLabelCache(File(directory, "video-label-cache.json"), serverUrl, epoch)
        }
    }
}

/**
 * Coalesces visible BVIDs into upstream batches. Cache hits are resolved first; misses are sent as
 * POST /api/videoLabels/batch in chunks of at most 100. Failures never poison the cache and are
 * returned separately so the card observer can retry when the card becomes visible again.
 */
internal class VideoLabelRepository(
    private val client: SponsorBlockClient,
    private val settings: SettingsRepository,
    private val cache: VideoLabelCache,
) {
    private val executor = Executors.newSingleThreadExecutor { task ->
        Thread(task, "BiliSponsorSkip-video-labels").apply { isDaemon = true }
    }

    fun fetch(bvids: List<String>, callback: (VideoLabelLookup) -> Unit) {
        val unique = bvids.map(String::trim).filter { it.startsWith("BV") }.distinct()
        if (unique.isEmpty()) {
            callback(VideoLabelLookup(emptyMap(), emptySet()))
            return
        }
        executor.execute { callback(query(unique)) }
    }

    private fun query(bvids: List<String>): VideoLabelLookup {
        val preferences = settings.current
        synchronized(cache) {
            cache.rebind(preferences.serverUrl, preferences.cacheEpoch)
            if (!preferences.cacheEnabled) cache.clear()
        }
        val labels = LinkedHashMap<String, String?>()
        val failed = LinkedHashSet<String>()
        val toFetch = ArrayList<String>()
        for (bvid in bvids) {
            val cached = if (preferences.cacheEnabled) cache.get(bvid) else null
            if (cached != null) {
                labels[bvid] = enabledLabel(cached.category, preferences)
            } else {
                toFetch += bvid
            }
        }
        for (chunk in toFetch.chunked(SponsorBlockClient.VIDEO_LABEL_BATCH_LIMIT)) {
            when (val result = client.fetchVideoLabelsBatch(chunk)) {
                is SponsorBlockClient.VideoLabelsResult.Success -> {
                    for (bvid in chunk) {
                        val rawCategory = result.labels[bvid]
                        if (preferences.cacheEnabled) cache.put(bvid, rawCategory)
                        labels[bvid] = enabledLabel(rawCategory, preferences)
                    }
                }
                is SponsorBlockClient.VideoLabelsResult.Failure -> failed += chunk
            }
        }
        return VideoLabelLookup(labels, failed)
    }

    private fun enabledLabel(category: String?, preferences: SettingsSnapshot): String? =
        category?.takeIf {
            it in SettingsContract.CATEGORIES && preferences.categoryMode(it) != CategoryMode.DISABLED
        }

    fun clearCache() {
        synchronized(cache) { cache.clear() }
    }
}
