package com.metube.app.bridge

import android.os.Handler
import android.os.Looper
import android.webkit.JavascriptInterface
import com.metube.app.youtube.ResolvedYouTubeStream
import com.metube.app.youtube.YouTubeExtractorRepository
import com.metube.app.youtube.YouTubeSearchItem
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.concurrent.atomic.AtomicLong

/** JavaScript bridge. Network extraction never runs on the WebView/main thread. */
class MeTubeBridge(
    private val callbacks: Callbacks,
    private val repository: YouTubeExtractorRepository = YouTubeExtractorRepository()
) {
    private val mainHandler = Handler(Looper.getMainLooper())
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val playRequestSequence = AtomicLong(0L)

    interface Callbacks {
        fun onPlayVideo(videoId: String, title: String, channel: String, startSec: Int)
        fun onSearch(query: String)
        fun onToggleDub(enabled: Boolean)
        fun onClearHistory()
        fun onSearchResults(query: String, results: List<YouTubeSearchItem>)
        fun onHomeFeedPage(results: List<YouTubeSearchItem>, nextCursor: String?)
        fun onMoreFeedPage(results: List<YouTubeSearchItem>, nextCursor: String?)
        fun onStreamResolved(videoId: String, title: String, channel: String, startSec: Int, stream: ResolvedYouTubeStream)
        fun onExtractionError(action: String, message: String)
        fun onSetPlayerVisible(visible: Boolean)
        fun onSetVideoQuality(qualityId: String)
        fun onSetPlaybackSpeed(speed: Float)
        fun onSetFullscreen(fullscreen: Boolean)
        fun onSeekTo(positionSec: Long)
        fun onSetPlaying(playing: Boolean)
    }

    @JavascriptInterface
    fun playVideo(videoId: String, title: String, channel: String, startSec: Int) {
        val safeId = videoId.takeIf { VIDEO_ID.matches(it) } ?: return
        val safeTitle = title.take(300)
        val safeChannel = channel.take(200)
        val safeStart = startSec.coerceAtLeast(0)
        val requestId = playRequestSequence.incrementAndGet()
        mainHandler.post { callbacks.onPlayVideo(safeId, safeTitle, safeChannel, safeStart) }

        scope.launch {
            try {
                val stream = repository.resolve(safeId)
                withContext(Dispatchers.Main) {
                    if (requestId == playRequestSequence.get()) callbacks.onStreamResolved(safeId, safeTitle, safeChannel, safeStart, stream)
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                withContext(Dispatchers.Main) {
                    if (requestId == playRequestSequence.get()) callbacks.onExtractionError("playVideo", error.message ?: "Không lấy được luồng video")
                }
            }
        }
    }

    @JavascriptInterface
    fun search(query: String) {
        val safeQuery = query.trim().take(200)
        if (safeQuery.isEmpty()) return
        mainHandler.post { callbacks.onSearch(safeQuery) }

        scope.launch {
            try {
                val results = repository.search(safeQuery)
                withContext(Dispatchers.Main) { callbacks.onSearchResults(safeQuery, results) }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                withContext(Dispatchers.Main) {
                    callbacks.onExtractionError("search", error.message ?: "Không tìm được video")
                }
            }
        }
    }


    @JavascriptInterface
    fun loadHomeFeed(category: String, force: Boolean) {
        val safeCategory = category.trim().take(80)
        val query = safeCategory.ifBlank { "thịnh hành Việt Nam" }
        scope.launch {
            try {
                val page = repository.searchPage(query)
                withContext(Dispatchers.Main) { callbacks.onHomeFeedPage(page.items, page.nextCursor) }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                withContext(Dispatchers.Main) { callbacks.onExtractionError("homeFeed", error.message ?: "Không tải được video") }
            }
        }
    }

    @JavascriptInterface
    fun loadMoreFeed(cursor: String) {
        val safeCursor = cursor.take(100)
        if (safeCursor.isBlank()) return
        scope.launch {
            try {
                val page = repository.loadMore(safeCursor)
                withContext(Dispatchers.Main) { callbacks.onMoreFeedPage(page.items, page.nextCursor) }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                withContext(Dispatchers.Main) { callbacks.onExtractionError("loadMoreFeed", error.message ?: "Không tải thêm được video") }
            }
        }
    }

    @JavascriptInterface
    fun toggleDub(enabled: Boolean) {
        mainHandler.post { callbacks.onToggleDub(enabled) }
    }

    @JavascriptInterface
    fun clearHistory() {
        mainHandler.post { callbacks.onClearHistory() }
    }

    @JavascriptInterface
    fun setPlayerVisible(visible: Boolean) {
        mainHandler.post { callbacks.onSetPlayerVisible(visible) }
    }

    @JavascriptInterface
    fun setVideoQuality(qualityId: String) {
        val safe = qualityId.trim().lowercase().take(16)
        mainHandler.post { callbacks.onSetVideoQuality(safe) }
    }

    @JavascriptInterface
    fun setPlaybackSpeed(speed: Double) {
        val safe = speed.toFloat().takeIf { it.isFinite() }?.coerceIn(0.25f, 2.0f) ?: 1.0f
        mainHandler.post { callbacks.onSetPlaybackSpeed(safe) }
    }

    @JavascriptInterface
    fun setFullscreen(fullscreen: Boolean) {
        mainHandler.post { callbacks.onSetFullscreen(fullscreen) }
    }

    @JavascriptInterface
    fun seekTo(positionSec: Long) {
        val safe = positionSec.coerceAtLeast(0L)
        mainHandler.post { callbacks.onSeekTo(safe) }
    }

    @JavascriptInterface
    fun setPlaying(playing: Boolean) {
        mainHandler.post { callbacks.onSetPlaying(playing) }
    }

    fun shutdown() {
        scope.cancel()
    }

    private companion object {
        val VIDEO_ID = Regex("^[A-Za-z0-9_-]{11}$")
    }
}