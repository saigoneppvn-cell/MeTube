package com.metube.app.youtube

import okhttp3.OkHttpClient
import okhttp3.RequestBody.Companion.toRequestBody
import org.schabi.newpipe.extractor.NewPipe
import org.schabi.newpipe.extractor.ServiceList
import org.schabi.newpipe.extractor.downloader.Downloader
import org.schabi.newpipe.extractor.downloader.Request
import org.schabi.newpipe.extractor.downloader.Response
import org.schabi.newpipe.extractor.exceptions.ReCaptchaException
import org.schabi.newpipe.extractor.stream.StreamInfo
import org.schabi.newpipe.extractor.stream.StreamInfoItem
import java.io.IOException
import java.util.concurrent.TimeUnit

data class YouTubeSearchItem(
    val id: String,
    val title: String,
    val channel: String,
    val thumbnailUrl: String,
    val videoUrl: String
)

data class ResolvedYouTubeStream(
    val url: String,
    val mimeType: String
)

/**
 * NewPipeExtractor access is always invoked from Dispatchers.IO by MeTubeBridge.
 * The extractor is initialized once with an OkHttp-backed downloader.
 */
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
        val extractor = ServiceList.YouTube.getSearchExtractor(query)
        extractor.fetchPage()
        return extractor.initialPage.items
            .filterIsInstance<StreamInfoItem>()
            .take(limit.coerceIn(1, 30))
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
    }

    fun resolve(videoId: String): ResolvedYouTubeStream {
        require(VIDEO_ID_ONLY.matches(videoId)) { "Video ID YouTube không hợp lệ" }
        val info = StreamInfo.getInfo(ServiceList.YouTube, "https://www.youtube.com/watch?v=$videoId")

        // Prefer adaptive manifests; they preserve separate audio/video tracks.
        info.hlsUrl?.takeIf { it.isNotBlank() }?.let {
            return ResolvedYouTubeStream(it, "application/x-mpegURL")
        }
        info.dashMpdUrl?.takeIf { it.isNotBlank() }?.let {
            return ResolvedYouTubeStream(it, "application/dash+xml")
        }

        // Fallback to a progressive stream containing both audio and video.
        val progressive = info.videoStreams.firstOrNull { !it.isVideoOnly && it.isUrl }
            ?: info.videoStreams.firstOrNull { it.isUrl }
            ?: throw IOException("YouTube không trả về luồng phát tương thích")
        val mime = when (progressive.format?.suffix?.lowercase()) {
            "webm" -> "video/webm"
            "3gp" -> "video/3gpp"
            else -> "video/mp4"
        }
        return ResolvedYouTubeStream(progressive.content, mime)
    }

    private class OkHttpExtractorDownloader : Downloader() {
        private val client = OkHttpClient.Builder()
            .connectTimeout(20, TimeUnit.SECONDS)
            .readTimeout(30, TimeUnit.SECONDS)
            .writeTimeout(20, TimeUnit.SECONDS)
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
        val INIT_LOCK = Any()
        @Volatile var initialized = false
        val VIDEO_ID = Regex("(?:v=|youtu\\.be/|/shorts/|/embed/)([A-Za-z0-9_-]{11})")
        val VIDEO_ID_ONLY = Regex("^[A-Za-z0-9_-]{11}$")
    }
}
