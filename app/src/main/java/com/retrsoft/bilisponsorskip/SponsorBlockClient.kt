package com.retrsoft.bilisponsorskip

import org.json.JSONArray
import org.json.JSONObject
import java.net.URLEncoder
import java.net.HttpURLConnection
import java.net.URI
import java.security.MessageDigest

/**
 * New submissions follow the server's supported action for each category: jumpscares are mute
 * segments, exclusive access is a whole-video full label, highlights are point segments and the
 * remaining categories use interval skip segments.
 */
internal fun submissionActionType(category: String): String = when (category) {
    "jumpscare" -> SponsorBlockClient.ACTION_MUTE
    "exclusive_access" -> SponsorBlockClient.ACTION_FULL
    "poi_highlight" -> SponsorBlockClient.ACTION_POI
    else -> SponsorBlockClient.ACTION_SKIP
}

internal class SponsorBlockClient(
    private val serverUrl: () -> String = { ServerConnection.DEFAULT_URL },
) {
    private val server: String get() = ServerConnection.resolve(serverUrl())
    data class UserContributionStats(
        val viewCount: Long,
        val minutesSaved: Double,
    )

    sealed interface UserStatsResult {
        data class Success(val stats: UserContributionStats) : UserStatsResult
        data class Failure(val message: String) : UserStatsResult
    }

    data class Segment(
        val startMs: Int,
        val endMs: Int,
        val uuid: String,
        val category: String,
        val votes: Int = 0,
        val actionType: String = ACTION_SKIP,
    )

    data class MutationResult(
        val successful: Boolean,
        val statusCode: Int,
        val message: String,
    )

    sealed interface Result {
        data class Success(val segments: List<Segment>) : Result
        data class Failure(val retryable: Boolean, val message: String) : Result
    }

    sealed interface RawResult {
        data class Response(val payload: CachedSegmentResponse) : RawResult
        data class Failure(val retryable: Boolean, val message: String) : RawResult
    }

    sealed interface VideoLabelsResult {
        data class Success(val labels: Map<String, String?>) : VideoLabelsResult
        data class Failure(val retryable: Boolean, val message: String) : VideoLabelsResult
    }

    /**
     * Upstream whole-video label batch endpoint. This must not be replaced with per-thumbnail
     * skipSegments requests; at most 100 unique BVIDs are sent in one POST.
     */
    fun fetchVideoLabelsBatch(bvids: List<String>): VideoLabelsResult {
        require(bvids.size in 1..VIDEO_LABEL_BATCH_LIMIT) { "video label batch must contain 1..$VIDEO_LABEL_BATCH_LIMIT BVIDs" }
        val connection = URI.create("$server$VIDEO_LABEL_BATCH_PATH").toURL()
            .openConnection() as HttpURLConnection
        return try {
            connection.requestMethod = "POST"
            connection.connectTimeout = 10_000
            connection.readTimeout = 15_000
            connection.doOutput = true
            connection.setRequestProperty("Accept", "application/json")
            connection.setRequestProperty("Content-Type", "application/json")
            connection.setRequestProperty("Origin", "BiliSponsorSkip")
            connection.setRequestProperty("X-Ext-Version", CLIENT_VERSION)
            val body = JSONObject().put("videoIDs", JSONArray(bvids)).toString()
            connection.outputStream.use { it.write(body.toByteArray(Charsets.UTF_8)) }
            val code = connection.responseCode
            if (code != HttpURLConnection.HTTP_OK) {
                return VideoLabelsResult.Failure(
                    retryable = code >= 500 || code == 408 || code == 429,
                    message = "server returned HTTP $code",
                )
            }
            val json = connection.inputStream.bufferedReader(Charsets.UTF_8).use { it.readText() }
            runCatching { VideoLabelsResult.Success(parseVideoLabelsBatch(json)) }.getOrElse {
                VideoLabelsResult.Failure(true, it.message ?: it.javaClass.name)
            }
        } catch (error: Throwable) {
            VideoLabelsResult.Failure(true, error.message ?: error.javaClass.name)
        } finally {
            connection.disconnect()
        }
    }

    /** Upstream picks a non-group label first and only falls back to the AIGC group. */
    internal fun parseVideoLabelsBatch(json: String): Map<String, String?> {
        val response = JSONArray(json)
        val categoriesByVideo = LinkedHashMap<String, MutableList<String>>()
        for (index in 0 until response.length()) {
            val video = response.optJSONObject(index) ?: continue
            val videoId = video.optString("videoID").trim()
            if (videoId.isEmpty()) continue
            val categories = categoriesByVideo.getOrPut(videoId) { mutableListOf() }
            val items = video.optJSONArray("segments") ?: continue
            for (itemIndex in 0 until items.length()) {
                val category = items.optJSONObject(itemIndex)?.optString("category").orEmpty().trim()
                if (category.isNotEmpty()) categories += category
            }
        }
        return categoriesByVideo.mapValues { (_, categories) ->
            pickPreferredFullVideoCategory(categories)
        }
    }

    /**
     * Network-only fetch. The controller owns caching so it can discard responses that arrive
     * after a server switch or cache clear. 200 and 404 bodies are the only cacheable payloads,
     * matching the upstream extension.
     */
    fun fetchRawSegments(bvid: String): RawResult {
        val prefix = hashPrefix(bvid)
        val connection = URI.create("$server/api/skipSegments/$prefix").toURL().openConnection() as HttpURLConnection
        return try {
            connection.requestMethod = "GET"
            connection.connectTimeout = 10_000
            connection.readTimeout = 15_000
            connection.setRequestProperty("Accept", "application/json")
            connection.setRequestProperty("Origin", "BiliSponsorSkip")
            connection.setRequestProperty("X-Ext-Version", "0.13.0")

            when (val code = connection.responseCode) {
                HttpURLConnection.HTTP_OK -> {
                    val json = connection.inputStream.bufferedReader(Charsets.UTF_8).use { it.readText() }
                    RawResult.Response(CachedSegmentResponse(HttpURLConnection.HTTP_OK, json))
                }

                HttpURLConnection.HTTP_NOT_FOUND -> RawResult.Response(
                    CachedSegmentResponse(HttpURLConnection.HTTP_NOT_FOUND, ""),
                )
                in 500..599 -> RawResult.Failure(true, "server returned HTTP $code")
                else -> RawResult.Failure(false, "server returned HTTP $code")
            }
        } catch (error: Throwable) {
            RawResult.Failure(true, error.message ?: error.javaClass.name)
        } finally {
            connection.disconnect()
        }
    }

    fun parsePayload(payload: CachedSegmentResponse, bvid: String, cid: String): Result = when (payload.statusCode) {
        HttpURLConnection.HTTP_OK -> runCatching {
            Result.Success(parseSegments(payload.body, bvid, cid))
        }.getOrElse { error ->
            Result.Failure(true, error.message ?: error.javaClass.name)
        }
        HttpURLConnection.HTTP_NOT_FOUND -> Result.Success(emptyList())
        else -> Result.Failure(false, "server returned HTTP ${payload.statusCode}")
    }

    fun getSponsorSegments(bvid: String, cid: String): Result = when (val raw = fetchRawSegments(bvid)) {
        is RawResult.Response -> parsePayload(raw.payload, bvid, cid)
        is RawResult.Failure -> Result.Failure(raw.retryable, raw.message)
    }

    fun submitSegment(
        bvid: String,
        cid: String,
        userId: String,
        category: String,
        startMs: Int,
        endMs: Int,
        durationMs: Int,
    ): MutationResult {
        val body = createSubmitPayload(bvid, cid, userId, category, startMs, endMs, durationMs)
        val actionType = submissionActionType(category)
        return executeMutation("$server/api/skipSegments", body.toString()).also { result ->
            if (!result.successful) {
                Log.e(
                    "segment submission rejected: status=${result.statusCode}; category=$category; " +
                        "actionType=$actionType; startMs=$startMs; endMs=$endMs; durationMs=$durationMs",
                )
            }
        }
    }

    internal fun createSubmitPayload(
        bvid: String,
        cid: String,
        userId: String,
        category: String,
        startMs: Int,
        endMs: Int,
        durationMs: Int,
    ): JSONObject {
        val localUuid = Identity.generate()
        val actionType = submissionActionType(category)
        val startSeconds: Double
        val endSeconds: Double
        when (actionType) {
            ACTION_FULL -> {
                startSeconds = 0.0
                endSeconds = 0.0
            }
            ACTION_POI -> {
                startSeconds = millisecondsToSeconds(startMs)
                endSeconds = startSeconds
            }
            else -> {
                startSeconds = millisecondsToSeconds(startMs)
                endSeconds = millisecondsToSeconds(endMs)
            }
        }
        val segment = JSONObject().apply {
            put("cid", cid)
            put("segment", JSONArray().put(startSeconds).put(endSeconds))
            put("UUID", localUuid)
            put("category", category)
            put("actionType", actionType)
            put("source", 1)
        }
        return JSONObject().apply {
            put("videoID", bvid)
            put("cid", cid)
            put("userID", userId)
            put("segments", JSONArray().put(segment))
            put("videoDuration", millisecondsToSeconds(durationMs))
            put("userAgent", "BiliSponsorSkip/$CLIENT_VERSION")
        }
    }

    fun vote(uuid: String, userId: String, type: Int): MutationResult {
        val url = "$server/api/voteOnSponsorTime" +
            "?UUID=${urlEncode(uuid)}&userID=${urlEncode(userId)}&type=$type"
        return executeMutation(url, body = null)
    }

    fun setUsername(userId: String, username: String): MutationResult {
        val url = "$server/api/setUsername" +
            "?userID=${urlEncode(userId)}&username=${urlEncode(username)}"
        return executeMutation(url, body = null)
    }

    fun getUserContributionStats(userId: String): UserStatsResult {
        val server = this.server
        val encoded = urlEncode(userId)
        val views = executeUserStatRequest("$server/api/getViewsForUser?userID=$encoded", "viewCount")
        if (views is NumericStatResult.Failure) return UserStatsResult.Failure(views.message)
        val saved = executeUserStatRequest("$server/api/getSavedTimeForUser?userID=$encoded", "timeSaved")
        if (saved is NumericStatResult.Failure) return UserStatsResult.Failure(saved.message)
        return UserStatsResult.Success(UserContributionStats(
            viewCount = (views as NumericStatResult.Success).value.toLong().coerceAtLeast(0L),
            minutesSaved = (saved as NumericStatResult.Success).value.coerceAtLeast(0.0),
        ))
    }

    private sealed interface NumericStatResult {
        data class Success(val value: Double) : NumericStatResult
        data class Failure(val message: String) : NumericStatResult
    }

    private fun executeUserStatRequest(url: String, field: String): NumericStatResult {
        val connection = URI.create(url).toURL().openConnection() as HttpURLConnection
        return try {
            connection.requestMethod = "GET"
            connection.connectTimeout = 10_000
            connection.readTimeout = 15_000
            connection.setRequestProperty("Accept", "application/json")
            connection.setRequestProperty("Origin", "BiliSponsorSkip")
            connection.setRequestProperty("X-Ext-Version", CLIENT_VERSION)
            when (val status = connection.responseCode) {
                HttpURLConnection.HTTP_OK -> {
                    val json = connection.inputStream.bufferedReader(Charsets.UTF_8).use { it.readText() }
                    NumericStatResult.Success(JSONObject(json).optDouble(field, 0.0))
                }
                HttpURLConnection.HTTP_NOT_FOUND -> NumericStatResult.Success(0.0)
                else -> NumericStatResult.Failure("HTTP $status")
            }
        } catch (error: Throwable) {
            NumericStatResult.Failure(error.message ?: error.javaClass.simpleName)
        } finally {
            connection.disconnect()
        }
    }

    internal fun parseSegments(json: String, bvid: String, cid: String): List<Segment> {
        val response = JSONArray(json)
        for (index in 0 until response.length()) {
            val video = response.optJSONObject(index) ?: continue
            if (video.optString("videoID") != bvid) continue

            val items = video.optJSONArray("segments") ?: return emptyList()
            return buildList {
                for (itemIndex in 0 until items.length()) {
                    val item = items.optJSONObject(itemIndex) ?: continue
                    if (item.optString("cid") != cid) continue
                    val category = item.optString("category")
                    if (category.isBlank()) continue

                    val actionType = item.optString("actionType", ACTION_SKIP)
                    if (actionType !in SUPPORTED_ACTIONS) continue

                    val range = item.optJSONArray("segment") ?: continue
                    if (range.length() < 1) continue
                    val rawStart = range.optDouble(0, Double.NaN)
                    if (rawStart.isNaN() || rawStart < 0.0) continue
                    val rawEnd = if (range.length() >= 2) range.optDouble(1, Double.NaN) else rawStart
                    val startMs = (rawStart * 1000.0).toInt()
                    val rawEndMs = if (rawEnd.isNaN()) -1 else (rawEnd * 1000.0).toInt()
                    val (start, end) = when (actionType) {
                        // Whole-video labels cover the entire video and are never seek intervals.
                        ACTION_FULL -> 0 to 0
                        // Highlights are point targets; an optional raw end is intentionally ignored.
                        ACTION_POI -> startMs to startMs
                        else -> {
                            if (rawEndMs <= startMs) continue
                            startMs to rawEndMs
                        }
                    }

                    add(Segment(start, end, item.optString("UUID"), category, item.optInt("votes", 0), actionType))
                }
            }.sortedBy(Segment::startMs)
        }
        return emptyList()
    }

    private fun executeMutation(url: String, body: String?): MutationResult {
        val connection = URI.create(url).toURL().openConnection() as HttpURLConnection
        return try {
            connection.requestMethod = "POST"
            connection.connectTimeout = 10_000
            connection.readTimeout = 15_000
            connection.setRequestProperty("Accept", "application/json")
            connection.setRequestProperty("Origin", "BiliSponsorSkip")
            connection.setRequestProperty("X-Ext-Version", CLIENT_VERSION)
            if (body != null) {
                connection.doOutput = true
                connection.setRequestProperty("Content-Type", "application/json")
                connection.outputStream.use { it.write(body.toByteArray(Charsets.UTF_8)) }
            }
            val status = connection.responseCode
            val response = (if (status in 200..299) connection.inputStream else connection.errorStream)
                ?.bufferedReader(Charsets.UTF_8)?.use { it.readText() }.orEmpty()
            MutationResult(
                successful = status in 200..299,
                statusCode = status,
                message = response.ifBlank { "HTTP $status" },
            )
        } catch (error: Throwable) {
            MutationResult(false, -1, error.message ?: error.javaClass.simpleName)
        } finally {
            connection.disconnect()
        }
    }

    private fun millisecondsToSeconds(value: Int): Double =
        kotlin.math.round(value.coerceAtLeast(0) / 1000.0 * 1000.0) / 1000.0

    private fun urlEncode(value: String): String = URLEncoder.encode(value, Charsets.UTF_8.name())

    companion object {
        private const val CLIENT_VERSION = "0.2.4"
        const val ACTION_SKIP = "skip"
        const val ACTION_MUTE = "mute"
        const val ACTION_FULL = "full"
        const val ACTION_POI = "poi"
        const val VIDEO_LABEL_BATCH_LIMIT = 100
        private const val VIDEO_LABEL_BATCH_PATH = "/api/videoLabels/batch"
        private val SUPPORTED_ACTIONS = setOf(ACTION_SKIP, ACTION_MUTE, ACTION_FULL, ACTION_POI)

        fun hashPrefix(bvid: String): String = MessageDigest.getInstance("SHA-256")
            .digest(bvid.trim().toByteArray(Charsets.UTF_8))
            .joinToString("") { byte -> "%02x".format(byte) }
            .take(4)
    }
}

/**
 * Mirrors upstream getCategoryDisplayPriority: configured group subcategories (currently AIGC)
 * yield to ordinary whole-video labels when both exist.
 */
internal fun pickPreferredFullVideoCategory(categories: List<String>): String? {
    val cleaned = categories.map(String::trim).filter(String::isNotEmpty)
    return cleaned.firstOrNull { !it.startsWith("aigc_") } ?: cleaned.firstOrNull()
}
