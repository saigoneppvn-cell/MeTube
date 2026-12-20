package com.metube.app.youtube

import okhttp3.OkHttpClient
import okhttp3.RequestBody.Companion.toRequestBody
import org.schabi.newpipe.extractor.NewPipe
import org.schabi.newpipe.extractor.Page
import org.schabi.newpipe.extractor.search.SearchExtractor
import org.schabi.newpipe.extractor.ServiceList
import org.schabi.newpipe.extractor.downloader.Downloader
import org.schabi.newpipe.extractor.downloader.Request
import org.schabi.newpipe.extractor.downloader.Response
import org.schabi.newpipe.extractor.exceptions.ReCaptchaException
import org.schabi.newpipe.extractor.stream.StreamInfo
import org.schabi.newpipe.extractor.stream.StreamInfoItem
import java.io.IOException
import java.util.LinkedHashMap
import java.util.concurrent.TimeUnit
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong
import kotlin.math.abs

data class YouTubeSearchItem(
    val id: String,
    val title: String,
    val channel: String,
    val thumbnailUrl: String,
    val videoUrl: String,
    val duration: String = "",
    val views: String = "",
    val publishedAt: String = "",
    val channelId: String = ""
)

data class YouTubeFeedPage(val items: List<YouTubeSearchItem>, val nextCursor: String?)

data class ResolvedYouTubeStream(
    val url: String,
    val mimeType: String,
    val quality: String
)

/** NewPipeExtractor is initialized once; network work is called from Dispatchers.IO. */
class YouTubeExtractorRepository {

    init {
        synchronized(INIT_LOCK) {
            if (!initialized) {
                NewPipe.init(OkHttpExtractorDownloader())
                initialized = true
            }
        }
    }

    fun search(query: String, limit: Int = 20): List<YouTubeSearchItem> {
        val key = query.trim().lowercase()
        synchronized(SEARCH_CACHE) { SEARCH_CACHE[key]?.let { return it } }

        val extractor = ServiceList.YouTube.getSearchExtractor(query)
        extractor.fetchPage()
        val results = extractor.initialPage.items
            .filterIsInstance<StreamInfoItem>()
            .take(limit.coerceIn(1, 20))
            .mapNotNull { item ->
                val id = VIDEO_ID.find(item.url)?.groupValues?.getOrNull(1) ?: return@mapNotNull null
                YouTubeSearchItem(
                    id = id,
                    title = item.name,
                    channel = item.uploaderName.orEmpty(),
                    thumbnailUrl = item.thumbnails.firstOrNull()?.url.orEmpty(),
                    videoUrl = item.url
                )
            }

        synchronized(SEARCH_CACHE) {
            SEARCH_CACHE[key] = results
            while (SEARCH_CACHE.size > 16) SEARCH_CACHE.remove(SEARCH_CACHE.keys.first())
        }
        return results
    }

    fun searchPage(query: String, limit: Int = 20): YouTubeFeedPage {
        val extractor = ServiceList.YouTube.getSearchExtractor(query)
        extractor.fetchPage()
        val page = extractor.initialPage
        val items = page.items.filterIsInstance<StreamInfoItem>().take(limit.coerceIn(1, 20)).mapNotNull(::toSearchItem)
        val cursor = page.nextPage?.let { next ->
            val token = "feed-${CURSOR_SEQUENCE.incrementAndGet()}"
            PAGE_SESSIONS[token] = SearchPageSession(extractor, next)
            token
        }
        return YouTubeFeedPage(items, cursor)
    }

    fun loadMore(cursor: String, limit: Int = 20): YouTubeFeedPage {
        val session = PAGE_SESSIONS.remove(cursor) ?: return YouTubeFeedPage(emptyList(), null)
        val page = session.extractor.getPage(session.page)
        val items = page.items.filterIsInstance<StreamInfoItem>().take(limit.coerceIn(1, 20)).mapNotNull(::toSearchItem)
        val nextCursor = page.nextPage?.let { next ->
            val token = "feed-${CURSOR_SEQUENCE.incrementAndGet()}"
            PAGE_SESSIONS[token] = SearchPageSession(session.extractor, next)
            token
        }
        return YouTubeFeedPage(items, nextCursor)
    }

    private fun toSearchItem(item: StreamInfoItem): YouTubeSearchItem? {
        val id = VIDEO_ID.find(item.url)?.groupValues?.getOrNull(1) ?: return null
        return YouTubeSearchItem(id, item.name, item.uploaderName.orEmpty(), item.thumbnails.firstOrNull()?.url.orEmpty(), item.url)
    }

    fun resolve(videoId: String): ResolvedYouTubeStream {
        require(VIDEO_ID_ONLY.matches(videoId)) { "Video ID YouTube không hợp lệ" }
        synchronized(STREAM_CACHE) { STREAM_CACHE[videoId]?.let { return it } }

        val info = StreamInfo.getInfo(ServiceList.YouTube, "https://www.youtube.com/watch?v=$videoId")

        // Prefer a single muxed stream: one request, one decoder, lower startup cost,
        // and guaranteed audio + picture in the same media resource.
        val muxed = info.videoStreams
            .asSequence()
            .filter { !it.isVideoOnly && it.isUrl }
            .toList()

        // Redmi Note 11's hardware decoder is most reliable with AVC/H.264.
        // Prefer MP4 + avc1 at 360p/480p; avoid AV1/VP9 when an AVC stream exists.
        val progressive = muxed
            .filter { it.codec.orEmpty().contains("avc1", ignoreCase = true) }
            .minByOrNull { stream ->
                val height = stream.height
                if (height in 240..480) abs(height - 360) else 1000 + abs(height - 360)
            }
            ?: muxed
                .filterNot { it.codec.orEmpty().contains("av01", ignoreCase = true) }
                .minByOrNull { stream ->
                    val height = stream.height
                    if (height in 240..480) abs(height - 360) else 1000 + abs(height - 360)
                }

        val resolved = if (progressive != null) {
            ResolvedYouTubeStream(
                url = progressive.content,
                mimeType = progressive.format?.mimeType?.takeIf { it.isNotBlank() } ?: "video/mp4",
                quality = progressive.resolution
            )
        } else {
            // Adaptive fallback only when YouTube exposes no muxed audio/video stream.
            val manifest = info.dashMpdUrl?.takeIf { it.isNotBlank() }
                ?: info.hlsUrl?.takeIf { it.isNotBlank() }
                ?: throw IOException("YouTube không trả về luồng có cả hình và tiếng")
            val mime = if (manifest == info.dashMpdUrl) "application/dash+xml" else "application/x-mpegURL"
            ResolvedYouTubeStream(manifest, mime, "adaptive")
        }

        synchronized(STREAM_CACHE) {
            STREAM_CACHE[videoId] = resolved
            while (STREAM_CACHE.size > 24) STREAM_CACHE.remove(STREAM_CACHE.keys.first())
        }
        return resolved
    }

    private class OkHttpExtractorDownloader : Downloader() {
        private val client = OkHttpClient.Builder()
            .connectTimeout(12, TimeUnit.SECONDS)
            .readTimeout(18, TimeUnit.SECONDS)
            .writeTimeout(12, TimeUnit.SECONDS)
            .callTimeout(25, TimeUnit.SECONDS)
            .followRedirects(true)
            .followSslRedirects(true)
            .build()

        @Throws(IOException::class, ReCaptchaException::class)
        override fun execute(request: Request): Response {
            val body = request.dataToSend()?.toRequestBody(null)
            val builder = okhttp3.Request.Builder().url(request.url()).method(
                request.httpMethod(),
                when (request.httpMethod().uppercase()) {
                    "GET", "HEAD" -> null
                    else -> body
                }
            )
            request.headers().forEach { (name, values) ->
                values.forEach { value -> builder.addHeader(name, value) }
            }

            client.newCall(builder.build()).execute().use { response ->
                val responseBody = if (request.httpMethod().equals("HEAD", ignoreCase = true)) {
                    ""
                } else {
                    response.body?.string().orEmpty()
                }
                return Response(
                    response.code,
                    response.message,
                    response.headers.toMultimap(),
                    responseBody,
                    response.request.url.toString()
                )
            }
        }
    }

    private companion object {
        private data class SearchPageSession(val extractor: SearchExtractor, val page: Page)
        val PAGE_SESSIONS = ConcurrentHashMap<String, SearchPageSession>()
        val CURSOR_SEQUENCE = AtomicLong(0L)
        val INIT_LOCK = Any()
        @Volatile var initialized = false
        val SEARCH_CACHE = LinkedHashMap<String, List<YouTubeSearchItem>>(16, 0.75f, true)
        val STREAM_CACHE = LinkedHashMap<String, ResolvedYouTubeStream>(24, 0.75f, true)
        val VIDEO_ID = Regex("(?:v=|youtu\\.be/|/shorts/|/embed/)([A-Za-z0-9_-]{11})")
        val VIDEO_ID_ONLY = Regex("^[A-Za-z0-9_-]{11}$")
    }
}
