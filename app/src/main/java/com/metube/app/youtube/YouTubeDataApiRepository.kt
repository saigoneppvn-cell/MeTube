package com.metube.app.youtube

import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import java.io.IOException
import java.time.Duration
import java.util.Locale
import java.util.concurrent.TimeUnit

/** Uses YouTube Data API v3 with a short-lived OAuth access token. */
class YouTubeDataApiRepository {
    private val client = OkHttpClient.Builder()
        .connectTimeout(12, TimeUnit.SECONDS)
        .readTimeout(18, TimeUnit.SECONDS)
        .callTimeout(25, TimeUnit.SECONDS)
        .build()

    fun search(query: String, accessToken: String, limit: Int = 20): List<YouTubeSearchItem> {
        require(accessToken.isNotBlank()) { "Bạn cần kết nối Google để tìm kiếm bằng YouTube API." }
        val safeQuery = query.trim().take(180)
        require(safeQuery.isNotEmpty()) { "Vui lòng nhập từ khóa tìm kiếm." }

        val searchJson = getJson(
            "https://www.googleapis.com/youtube/v3/search?part=snippet&type=video" +
                "&maxResults=${limit.coerceIn(1, 20)}&regionCode=VN&relevanceLanguage=vi" +
                "&safeSearch=moderate&q=${encode(safeQuery)}",
            accessToken
        )
        val ids = mutableListOf<String>()
        val snippets = mutableMapOf<String, JSONObject>()
        val searchItems = searchJson.optJSONArray("items") ?: return emptyList()
        for (i in 0 until searchItems.length()) {
            val item = searchItems.optJSONObject(i) ?: continue
            val id = item.optJSONObject("id")?.optString("videoId").orEmpty()
            if (id.isBlank()) continue
            ids += id
            snippets[id] = item.optJSONObject("snippet") ?: JSONObject()
        }
        if (ids.isEmpty()) return emptyList()

        val videosJson = getJson(
            "https://www.googleapis.com/youtube/v3/videos?part=snippet,contentDetails,statistics" +
                "&id=${ids.joinToString(",") { encode(it) }}",
            accessToken
        )
        val details = videosJson.optJSONArray("items")
        val byId = mutableMapOf<String, JSONObject>()
        if (details != null) {
            for (i in 0 until details.length()) {
                val item = details.optJSONObject(i) ?: continue
                byId[item.optString("id")] = item
            }
        }

        return ids.mapNotNull { id ->
            val detail = byId[id] ?: return@mapNotNull null
            val snippet = detail.optJSONObject("snippet") ?: snippets[id] ?: JSONObject()
            val statistics = detail.optJSONObject("statistics") ?: JSONObject()
            val contentDetails = detail.optJSONObject("contentDetails") ?: JSONObject()
            val thumbnail = snippet.optJSONObject("thumbnails")
            val thumbnailUrl = listOf("high", "medium", "default")
                .firstNotNullOfOrNull { key -> thumbnail?.optJSONObject(key)?.optString("url")?.takeIf { url -> url.isNotBlank() } }
                .orEmpty()
            YouTubeSearchItem(
                id = id,
                title = snippet.optString("title", "Video YouTube"),
                channel = snippet.optString("channelTitle", "YouTube"),
                thumbnailUrl = thumbnailUrl,
                videoUrl = "https://www.youtube.com/watch?v=$id",
                duration = formatDuration(contentDetails.optString("duration")),
                views = formatViews(statistics.optString("viewCount")),
                publishedAt = snippet.optString("publishedAt"),
                channelId = snippet.optString("channelId")
            )
        }
    }

    private fun getJson(url: String, token: String): JSONObject {
        val request = Request.Builder()
            .url(url)
            .header("Authorization", "Bearer $token")
            .header("Accept", "application/json")
            .get()
            .build()
        client.newCall(request).execute().use { response ->
            val body = response.body?.string().orEmpty()
            if (!response.isSuccessful) {
                val message = runCatching {
                    JSONObject(body).optJSONObject("error")?.optString("message")
                }.getOrNull().orEmpty()
                throw IOException("YouTube API ${response.code}: ${message.ifBlank { response.message }}")
            }
            return JSONObject(body)
        }
    }

    private fun encode(value: String): String =
        java.net.URLEncoder.encode(value, Charsets.UTF_8.name())

    private fun formatDuration(raw: String): String = runCatching {
        val seconds = Duration.parse(raw).seconds
        val h = seconds / 3600
        val m = (seconds % 3600) / 60
        val s = seconds % 60
        if (h > 0) String.format(Locale.US, "%d:%02d:%02d", h, m, s)
        else String.format(Locale.US, "%d:%02d", m, s)
    }.getOrDefault("")

    private fun formatViews(raw: String): String {
        val count = raw.toLongOrNull() ?: return ""
        return when {
            count >= 1_000_000_000 -> String.format(Locale.US, "%.1f tỷ lượt xem", count / 1_000_000_000.0)
            count >= 1_000_000 -> String.format(Locale.US, "%.1f triệu lượt xem", count / 1_000_000.0)
            count >= 1_000 -> String.format(Locale.US, "%.1f nghìn lượt xem", count / 1_000.0)
            else -> "$count lượt xem"
        }
    }
}
