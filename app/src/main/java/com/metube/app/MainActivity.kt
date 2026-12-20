package com.metube.app

import android.annotation.SuppressLint
import android.app.Activity
import android.graphics.Color
import android.os.Bundle
import android.util.Log
import android.view.Gravity
import android.view.ViewGroup
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.FrameLayout
import android.widget.Toast
import androidx.media3.common.MediaItem
import androidx.media3.common.MimeTypes
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.ui.PlayerView
import com.metube.app.bridge.MeTubeBridge
import com.metube.app.databinding.ActivityMainBinding
import com.metube.app.youtube.ResolvedYouTubeStream
import com.metube.app.youtube.YouTubeSearchItem
import org.json.JSONArray
import org.json.JSONObject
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
        val exo = player ?: ExoPlayer.Builder(this).build().also { player = it }
        val view = playerView ?: PlayerView(this).apply {
            useController = true
            setBackgroundColor(Color.BLACK)
            player = exo
        }.also {
            playerView = it
            (binding.root as FrameLayout).addView(
                it,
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

        exo.setMediaItem(mediaItem, startSec * 1000L)
        exo.prepare()
        exo.playWhenReady = true
        placePlayerOverVideoFrame(view)
        binding.webView.evaluateJavascript(
            "window.MeTubeNative && window.MeTubeNative.onStreamReady && window.MeTubeNative.onStreamReady();",
            null
        )
        Log.d(TAG, "Media3 prepared videoId=$videoId mime=$mime")
    }

    override fun onExtractionError(action: String, message: String) {
        Log.e(TAG, "YouTube $action failed: $message")
        val safeMessage = JSONObject.quote(message.take(180))
        binding.webView.evaluateJavascript(
            "if (typeof showToast === 'function') showToast($safeMessage, '⚠️');",
            null
        )
    }

    private fun placePlayerOverVideoFrame(view: PlayerView) {
        binding.webView.evaluateJavascript(
            "(function(){var e=document.getElementById('yt-iframe');if(!e)return '[]';" +
                "var r=e.getBoundingClientRect();return JSON.stringify([r.left,r.top,r.width,r.height]);})()"
        ) { raw ->
            try {
                val rect = JSONArray(raw)
                val density = resources.displayMetrics.density
                val width = (rect.getDouble(2) * density).toInt().coerceAtLeast(1)
                val height = (rect.getDouble(3) * density).toInt().coerceAtLeast(1)
                val params = FrameLayout.LayoutParams(width, height, Gravity.TOP or Gravity.START)
                params.leftMargin = (rect.getDouble(0) * density).toInt()
                params.topMargin = (rect.getDouble(1) * density).toInt()
                view.layoutParams = params
                view.visibility = android.view.View.VISIBLE
                view.bringToFront()
            } catch (error: Exception) {
                Log.e(TAG, "Could not position native player", error)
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
