package com.metube.app

import android.annotation.SuppressLint
import android.app.Activity
import android.graphics.Color
import android.os.Bundle
import android.util.Log
import android.view.Gravity
import android.view.LayoutInflater
import android.view.View
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.FrameLayout
import android.widget.Toast
import androidx.media3.common.MediaItem
import androidx.media3.common.VideoSize
import androidx.media3.common.MimeTypes
import androidx.media3.common.Player
import androidx.media3.datasource.DefaultHttpDataSource
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.ui.PlayerView
import com.metube.app.bridge.MeTubeBridge
import com.metube.app.databinding.ActivityMainBinding
import com.metube.app.youtube.ResolvedYouTubeStream
import com.metube.app.youtube.YouTubeSearchItem
import org.json.JSONArray
import org.json.JSONObject
import org.json.JSONTokener
import java.io.File

class MainActivity : Activity(), MeTubeBridge.Callbacks {
    private lateinit var binding: ActivityMainBinding
    private lateinit var bridge: MeTubeBridge
    private var player: ExoPlayer? = null
    private var playerView: PlayerView? = null
    private var activeVideoId: String? = null
    private var dubbingEnabled = false

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)

        binding.webView.apply {
            settings.javaScriptEnabled = true
            settings.domStorageEnabled = true
            settings.allowFileAccess = false
            settings.allowContentAccess = false
            settings.allowFileAccessFromFileURLs = false
            settings.allowUniversalAccessFromFileURLs = false
            settings.javaScriptCanOpenWindowsAutomatically = false
            settings.setSupportMultipleWindows(false)
            settings.mediaPlaybackRequiresUserGesture = false
            setOnScrollChangeListener { _, _, _, _, _ ->
                playerView?.takeIf { it.visibility == View.VISIBLE }?.let { overlay ->
                    placePlayerOverVideoFrame(overlay) { }
                }
            }
            webViewClient = object : WebViewClient() {
                override fun shouldOverrideUrlLoading(view: WebView?, request: WebResourceRequest?): Boolean {
                    return request?.isForMainFrame == true &&
                        request.url.toString() != "file:///android_asset/index.html"
                }
            }
            webChromeClient = WebChromeClient()
            bridge = MeTubeBridge(this@MainActivity)
            addJavascriptInterface(bridge, "MeTubeBridge")
            loadUrl("file:///android_asset/index.html")
        }
    }

    override fun onPlayVideo(videoId: String, title: String, channel: String, startSec: Int) {
        activeVideoId = videoId
        Log.d(TAG, "Extracting YouTube stream id=$videoId start=$startSec")
    }

    override fun onSearch(query: String) {
        Log.d(TAG, "Searching YouTube queryLength=${query.length}")
    }

    override fun onToggleDub(enabled: Boolean) {
        dubbingEnabled = enabled
        Log.d(TAG, "Bridge toggleDub enabled=$dubbingEnabled")
    }

    override fun onClearHistory() {
        binding.webView.clearHistory()
        binding.webView.evaluateJavascript(
            "localStorage.removeItem('yt_dub_history');" +
                "if (typeof renderHistory === 'function') renderHistory();",
            null
        )
        clearInactiveMediaCache()
        Toast.makeText(this, "Đã dọn lịch sử và cache không hoạt động", Toast.LENGTH_SHORT).show()
    }

    override fun onSearchResults(query: String, results: List<YouTubeSearchItem>) {
        val json = JSONArray()
        results.forEach { item ->
            json.put(
                JSONObject()
                    .put("id", item.id)
                    .put("title", item.title)
                    .put("channel", item.channel)
                    .put("thumbnailUrl", item.thumbnailUrl)
                    .put("videoUrl", item.videoUrl)
            )
        }
        binding.webView.evaluateJavascript(
            "window.MeTubeNative && window.MeTubeNative.onSearchResults(" + JSONObject.quote(query) + ", $json);",
            null
        )
    }

    override fun onStreamResolved(
        videoId: String,
        title: String,
        channel: String,
        startSec: Int,
        stream: ResolvedYouTubeStream
    ) {
        val exo = player ?: ExoPlayer.Builder(this)
            .setMediaSourceFactory(
                DefaultMediaSourceFactory(
                    DefaultHttpDataSource.Factory()
                        .setUserAgent("Mozilla/5.0 (Linux; Android 14) AppleWebKit/537.36 Chrome/120.0 Mobile Safari/537.36")
                        .setAllowCrossProtocolRedirects(true)
                        .setDefaultRequestProperties(
                            mapOf(
                                "Referer" to "https://www.youtube.com/",
                                "Origin" to "https://www.youtube.com"
                            )
                        )
                )
            )
            .build().also { created ->
            created.addListener(object : Player.Listener {
                override fun onVideoSizeChanged(videoSize: VideoSize) {
                    if (videoSize.width > 0 && videoSize.height > 0) {
                        Log.d(TAG, "Video dimensions received: ${videoSize.width}x${videoSize.height}; waiting for first rendered frame")
                    }
                }
            })
            player = created
        }
        val view = playerView ?: LayoutInflater.from(this)
            .inflate(R.layout.player_overlay, binding.root, false)
            .findViewById<PlayerView>(R.id.nativePlayerView)
            .also { created ->
                playerView = created
                created.player = exo
                created.useController = true
                created.setShutterBackgroundColor(Color.TRANSPARENT)
                created.alpha = 0f
                (binding.root as FrameLayout).addView(
                    created,
                    FrameLayout.LayoutParams(1, 1, Gravity.TOP or Gravity.START)
                )
            }

        val mime = when (stream.mimeType) {
            "application/x-mpegURL" -> MimeTypes.APPLICATION_M3U8
            "application/dash+xml" -> MimeTypes.APPLICATION_MPD
            "video/webm" -> MimeTypes.VIDEO_WEBM
            else -> MimeTypes.VIDEO_MP4
        }
        val mediaItem = MediaItem.Builder()
            .setUri(stream.url)
            .setMimeType(mime)
            .build()

        // Keep the existing iframe visible and muted native playback until the
        // TextureView reports an actual video frame. This avoids a black/audio-only screen.
        exo.volume = 0f
        exo.removeListener(renderedFrameListener)
        exo.addListener(renderedFrameListener)
        placePlayerOverVideoFrame(view) {
            exo.setMediaItem(mediaItem, startSec * 1000L)
            exo.prepare()
            exo.playWhenReady = true
        }
        Log.d(TAG, "Media3 preparing videoId=$videoId mime=$mime quality=${stream.quality}; source=H264-preferred")
    }

    private val renderedFrameListener = object : Player.Listener {
        override fun onRenderedFirstFrame() {
            runOnUiThread {
                val overlay = playerView
                if (overlay == null || overlay.visibility != View.VISIBLE ||
                    overlay.width <= 1 || overlay.height <= 1
                ) {
                    Log.e(TAG, "First frame received but player overlay is not visible or has no size")
                    player?.volume = 0f
                    overlay?.visibility = View.GONE
                    binding.webView.evaluateJavascript(
                        "window.MeTubeNative && window.MeTubeNative.onPlaybackFallback && window.MeTubeNative.onPlaybackFallback();",
                        null
                    )
                    return@runOnUiThread
                }
                overlay.alpha = 1f
                player?.volume = 1f
                binding.webView.evaluateJavascript(
                    "window.MeTubeNative && window.MeTubeNative.onStreamReady && window.MeTubeNative.onStreamReady();",
                    null
                )
                Log.d(TAG, "Native video first frame rendered at ${overlay.width}x${overlay.height}")
            }
        }

        override fun onPlayerError(error: androidx.media3.common.PlaybackException) {
            runOnUiThread {
                Log.e(TAG, "Media3 playback error code=${error.errorCodeName}", error)
                player?.volume = 0f
                playerView?.apply {
                    alpha = 0f
                    visibility = View.GONE
                }
                binding.webView.evaluateJavascript(
                    "window.MeTubeNative && window.MeTubeNative.onPlaybackFallback && window.MeTubeNative.onPlaybackFallback();",
                    null
                )
            }
        }
    }

    override fun onExtractionError(action: String, message: String) {
        Log.e(TAG, "YouTube $action failed: $message")
        val safeMessage = JSONObject.quote(message.take(180))
        binding.webView.evaluateJavascript(
            "if (typeof showToast === 'function') showToast($safeMessage, '⚠️');",
            null
        )
    }

    private fun placePlayerOverVideoFrame(view: PlayerView, onReady: () -> Unit) {
        binding.webView.evaluateJavascript(
            "(function(){var e=document.getElementById('yt-iframe');if(!e)return '[]';" +
                "var r=e.getBoundingClientRect();return JSON.stringify([r.left,r.top,r.width,r.height]);})()"
        ) { raw ->
            try {
                // evaluateJavascript returns a JSON-encoded value; unwrap the string
                // before parsing the rectangle. Parsing raw directly left PlayerView at 1x1.
                val decoded = JSONTokener(raw).nextValue()
                val rect = if (decoded is String) JSONArray(decoded) else decoded as JSONArray
                val density = resources.displayMetrics.density
                val cssWidth = rect.getDouble(2)
                val cssHeight = rect.getDouble(3)
                if (cssWidth <= 1.0 || cssHeight <= 1.0) {
                    throw IllegalStateException("Video frame has no visible size")
                }
                val width = (cssWidth * density).toInt()
                val height = (cssHeight * density).toInt()
                val params = FrameLayout.LayoutParams(width, height, Gravity.TOP or Gravity.START)
                params.leftMargin = binding.webView.left + (rect.getDouble(0) * density).toInt()
                params.topMargin = binding.webView.top + (rect.getDouble(1) * density).toInt()
                view.layoutParams = params
                view.visibility = View.VISIBLE
                view.bringToFront()
                view.post {
                    if (view.visibility == View.VISIBLE && view.width > 1 && view.height > 1) {
                        onReady()
                        Log.d(TAG, "Player overlay positioned ${view.width}x${view.height}")
                    } else {
                        view.visibility = View.GONE
                        Log.e(TAG, "Player overlay layout did not produce a visible surface")
                    }
                }
            } catch (error: Exception) {
                Log.e(TAG, "Could not position native player; keeping iframe fallback", error)
                view.visibility = View.GONE
            }
        }
    }


    private fun clearInactiveMediaCache() {
        val mediaCache = File(cacheDir, "metube-media")
        val activeKey = activeVideoId
        mediaCache.listFiles()?.forEach { file ->
            val belongsToActiveVideo = !activeKey.isNullOrBlank() &&
                file.name.contains(activeKey, ignoreCase = true)
            if (!belongsToActiveVideo) {
                if (file.isDirectory) file.deleteRecursively() else file.delete()
            }
        }
    }

    override fun onDestroy() {
        if (::bridge.isInitialized) bridge.shutdown()
        playerView?.player = null
        player?.removeListener(renderedFrameListener)
        player?.release()
        player = null
        binding.webView.apply {
            removeJavascriptInterface("MeTubeBridge")
            stopLoading()
            loadUrl("about:blank")
            clearHistory()
            removeAllViews()
            destroy()
        }
        super.onDestroy()
    }

    private companion object { const val TAG = "MeTube" }
}
