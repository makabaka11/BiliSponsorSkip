package com.retrsoft.bilisponsorskip

import org.json.JSONArray
import org.json.JSONObject
import java.net.URLEncoder
import java.net.HttpURLConnection
import java.net.URI
import java.security.MessageDigest

/**
 * New submissions follow the server's supported action for each category. Jumpscares can only be
 * muted; sending the default "skip" action for them is rejected with HTTP 400.
 */
internal fun submissionActionType(category: String): String = when (category) {
    "jumpscare" -> SponsorBlockClient.ACTION_MUTE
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
        val segment = JSONObject().apply {
            put("cid", cid)
            put("segment", JSONArray().put(millisecondsToSeconds(startMs)).put(millisecondsToSeconds(endMs)))
            put("UUID", localUuid)
            put("category", category)
            put("actionType", submissionActionType(category))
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
                    if (actionType != ACTION_SKIP && actionType != ACTION_MUTE) continue

                    val range = item.optJSONArray("segment") ?: continue
                    if (range.length() < 2) continue
                    val startMs = (range.optDouble(0, -1.0) * 1000).toInt()
                    val endMs = (range.optDouble(1, -1.0) * 1000).toInt()
                    if (startMs < 0 || endMs <= startMs) continue

                    add(Segment(startMs, endMs, item.optString("UUID"), category, item.optInt("votes", 0), actionType))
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

        fun hashPrefix(bvid: String): String = MessageDigest.getInstance("SHA-256")
            .digest(bvid.trim().toByteArray(Charsets.UTF_8))
            .joinToString("") { byte -> "%02x".format(byte) }
            .take(4)
    }
}
