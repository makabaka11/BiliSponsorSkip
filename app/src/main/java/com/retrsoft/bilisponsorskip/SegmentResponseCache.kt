package com.retrsoft.bilisponsorskip

import android.app.Application
import android.util.Log
import org.json.JSONObject
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** Raw payload cached before filtering, mirroring the upstream extension's hash-prefix cache. */
internal data class CachedSegmentResponse(
    val statusCode: Int,
    val body: String,
)

internal data class SegmentCacheStats(
    val entryCount: Int,
    val sizeBytes: Long,
    val maxEntries: Int,
    val maxSizeBytes: Long,
    val dailyHits: Long,
    val dailyBytesRead: Long,
    val day: String,
)

/**
 * Persistent response cache modeled after BilibiliSponsorBlock's PersistentTTLCache:
 * absolute TTL, entry/size caps, oldest-creation eviction, daily hit statistics and bulk clear.
 *
 * One instance belongs to one host process. Reads/writes are serialized on this object; the
 * controller only calls it from its network executor or its main-thread cache management path.
 */
internal class SegmentResponseCache internal constructor(
    private val file: File?,
    serverUrl: String,
    epoch: String,
    private val clock: () -> Long = System::currentTimeMillis,
    private val dayOf: (Long) -> String = ::localDayKey,
    private val ttlMs: Long = TTL_MS,
    private val maxEntries: Int = MAX_ENTRIES,
    private val maxSizeBytes: Long = MAX_SIZE_BYTES,
    private val onError: (String, Throwable) -> Unit = { _, _ -> },
) {
    private data class Entry(
        val expiresAt: Long,
        val sizeBytes: Long,
        val value: CachedSegmentResponse,
    )

    private val entries = LinkedHashMap<String, Entry>()
    private var totalSizeBytes = 0L
    private var dailyHits = 0L
    private var dailyBytesRead = 0L
    private var dailyDay = dayOf(clock())

    var serverUrl: String = serverUrl
        private set
    var epoch: String = epoch
        private set

    init {
        load()
    }

    @Synchronized
    fun get(key: String, countAsHit: Boolean = false): CachedSegmentResponse? {
        val entry = entries[key] ?: return null
        val now = clock()
        if (now >= entry.expiresAt) {
            removeEntry(key)
            return null
        }
        if (countAsHit) {
            checkDay(now)
            dailyHits++
            dailyBytesRead += entry.sizeBytes
        }
        return entry.value
    }

    @Synchronized
    fun put(key: String, value: CachedSegmentResponse) {
        if (key.isBlank() || (value.statusCode != 200 && value.statusCode != 404)) return
        val now = clock()
        removeExpired(now)
        removeEntry(key)
        val size = value.body.toByteArray(Charsets.UTF_8).size.toLong()
        entries[key] = Entry(now + ttlMs, size, value)
        totalSizeBytes += size
        checkDay(now)
        evictOldestUntilWithinLimits()
        persist()
    }

    @Synchronized
    fun remove(key: String) {
        if (entries.containsKey(key)) {
            removeEntry(key)
            persist()
        }
    }

    /** Keeps the configured server/epoch header so the same clear request is not applied twice. */
    @Synchronized
    fun rebind(serverUrl: String, epoch: String) {
        if (this.serverUrl == serverUrl && this.epoch == epoch) return
        this.serverUrl = serverUrl
        this.epoch = epoch
        entries.clear()
        totalSizeBytes = 0L
        resetDaily()
        persist()
    }

    @Synchronized
    fun clear(): Boolean {
        entries.clear()
        totalSizeBytes = 0L
        resetDaily()
        return persist()
    }

    @Synchronized
    fun stats(): SegmentCacheStats {
        val now = clock()
        removeExpired(now)
        checkDay(now)
        persist()
        return SegmentCacheStats(
            entryCount = entries.size,
            sizeBytes = totalSizeBytes,
            maxEntries = maxEntries,
            maxSizeBytes = maxSizeBytes,
            dailyHits = dailyHits,
            dailyBytesRead = dailyBytesRead,
            day = dailyDay,
        )
    }

    private fun removeExpired(now: Long) {
        val iterator = entries.entries.iterator()
        while (iterator.hasNext()) {
            val entry = iterator.next().value
            if (now >= entry.expiresAt || entry.value.statusCode !in listOf(200, 404)) {
                totalSizeBytes -= entry.sizeBytes
                iterator.remove()
            }
        }
    }

    private fun evictOldestUntilWithinLimits() {
        while (entries.size > maxEntries || totalSizeBytes > maxSizeBytes) {
            val oldestKey = entries.entries.minByOrNull { it.value.expiresAt }?.key ?: break
            removeEntry(oldestKey)
        }
    }

    private fun removeEntry(key: String) {
        val removed = entries.remove(key) ?: return
        totalSizeBytes -= removed.sizeBytes
    }

    private fun checkDay(now: Long) {
        val today = dayOf(now)
        if (today != dailyDay) {
            dailyDay = today
            dailyHits = 0L
            dailyBytesRead = 0L
        }
    }

    private fun resetDaily() {
        dailyDay = dayOf(clock())
        dailyHits = 0L
        dailyBytesRead = 0L
    }

    private fun load() {
        val source = file ?: return
        if (!source.isFile) return
        try {
            val root = JSONObject(source.readText(Charsets.UTF_8))
            if (root.optInt(FIELD_SCHEMA) != SCHEMA) {
                persist()
                return
            }
            val storedServer = root.optString(FIELD_SERVER)
            val storedEpoch = root.optString(FIELD_EPOCH)
            if (storedServer != serverUrl || storedEpoch != epoch) {
                persist()
                return
            }
            val storedEntries = root.optJSONObject(FIELD_ENTRIES) ?: JSONObject()
            storedEntries.keys().forEach { key ->
                val item = storedEntries.optJSONObject(key) ?: return@forEach
                val status = item.optInt(FIELD_STATUS, 0)
                val expiresAt = item.optLong(FIELD_EXPIRES_AT, 0L)
                if (key.isBlank() || expiresAt <= 0L || status !in listOf(200, 404)) return@forEach
                val body = item.optString(FIELD_BODY, "")
                entries[key] = Entry(
                    expiresAt = expiresAt,
                    sizeBytes = body.toByteArray(Charsets.UTF_8).size.toLong(),
                    value = CachedSegmentResponse(status, body),
                )
            }
            val storedStats = root.optJSONObject(FIELD_STATS)
            if (storedStats != null) {
                dailyHits = storedStats.optLong(FIELD_HITS, 0L).coerceAtLeast(0L)
                dailyBytesRead = storedStats.optLong(FIELD_BYTES_READ, 0L).coerceAtLeast(0L)
                dailyDay = dayOf(clock())
                if (storedStats.optString(FIELD_DAY) != dailyDay) {
                    dailyHits = 0L
                    dailyBytesRead = 0L
                }
            }
            totalSizeBytes = entries.values.sumOf(Entry::sizeBytes)
            removeExpired(clock())
            evictOldestUntilWithinLimits()
        } catch (error: Exception) {
            entries.clear()
            totalSizeBytes = 0L
            onError("failed to read segment response cache; starting empty", error)
        }
    }

    private fun persist(): Boolean {
        val target = file ?: return true
        return try {
            val payload = JSONObject().apply {
                put(FIELD_SCHEMA, SCHEMA)
                put(FIELD_SERVER, serverUrl)
                put(FIELD_EPOCH, epoch)
                put(FIELD_STATS, JSONObject().apply {
                    put(FIELD_DAY, dailyDay)
                    put(FIELD_HITS, dailyHits)
                    put(FIELD_BYTES_READ, dailyBytesRead)
                })
                put(FIELD_ENTRIES, JSONObject().apply {
                    entries.forEach { (key, entry) ->
                        put(key, JSONObject().apply {
                            put(FIELD_STATUS, entry.value.statusCode)
                            put(FIELD_EXPIRES_AT, entry.expiresAt)
                            put(FIELD_BODY, entry.value.body)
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
            true
        } catch (error: Exception) {
            onError("failed to persist segment response cache", error)
            false
        }
    }

    companion object {
        const val TTL_MS = 60L * 60L * 1000L
        const val MAX_ENTRIES = 1000
        const val MAX_SIZE_BYTES = 500L * 1024L
        private const val SCHEMA = 1
        private const val CACHE_DIRECTORY = "bilisponsorskip"
        private const val CACHE_FILE_NAME = "segment-response-cache.json"
        private const val FIELD_SCHEMA = "schema"
        private const val FIELD_SERVER = "serverUrl"
        private const val FIELD_EPOCH = "epoch"
        private const val FIELD_STATS = "stats"
        private const val FIELD_DAY = "day"
        private const val FIELD_HITS = "hits"
        private const val FIELD_BYTES_READ = "bytesRead"
        private const val FIELD_ENTRIES = "entries"
        private const val FIELD_STATUS = "statusCode"
        private const val FIELD_EXPIRES_AT = "expiresAt"
        private const val FIELD_BODY = "body"

        fun open(application: Application, serverUrl: String, epoch: String): SegmentResponseCache {
            val directory = File(application.filesDir, CACHE_DIRECTORY)
            return SegmentResponseCache(
                file = File(directory, CACHE_FILE_NAME),
                serverUrl = serverUrl,
                epoch = epoch,
                onError = { message, error -> Log.e("BiliSponsorSkip", message, error) },
            )
        }
    }
}

private fun localDayKey(millis: Long): String =
    SimpleDateFormat("yyyy-MM-dd", Locale.US).format(Date(millis))
