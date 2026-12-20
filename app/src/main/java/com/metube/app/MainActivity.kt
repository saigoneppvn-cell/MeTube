package com.metube.app

import android.annotation.SuppressLint
import android.app.Activity
import android.content.Intent
import android.content.pm.ActivityInfo
import android.content.res.Configuration
import android.graphics.Color
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.view.Gravity
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.FrameLayout
import android.widget.ImageButton
import android.widget.PopupMenu
import android.widget.Toast
import androidx.core.view.WindowCompat
import com.google.android.gms.auth.api.identity.AuthorizationRequest
import com.google.android.gms.auth.api.identity.Identity
import com.google.android.gms.common.api.Scope
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.media3.common.MediaItem
import androidx.media3.common.MimeTypes
import androidx.media3.common.Player
import androidx.media3.common.VideoSize
import androidx.media3.datasource.DefaultHttpDataSource
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.ui.PlayerView
import com.metube.app.bridge.MeTubeBridge
import com.metube.app.databinding.ActivityMainBinding
import com.metube.app.youtube.ResolvedYouTubeStream
import com.metube.app.youtube.YouTubeSearchItem
import org.json.JSONArray
import org.json.JSONObject
import org.json.JSONTokener
import java.io.File
import okhttp3.OkHttpClient
import okhttp3.Request
import java.util.concurrent.TimeUnit

class MainActivity : Activity(), MeTubeBridge.Callbacks {
    private lateinit var binding: ActivityMainBinding
    private lateinit var bridge: MeTubeBridge
    private var player: ExoPlayer? = null
    private var playerView: PlayerView? = null
    private var activeVideoId: String? = null
    private var dubbingEnabled = false
    private var isFullscreen = false
    private var selectedQuality = "auto"
    private var selectedSpeed = 1.0f
    @Volatile private var youtubeAccessToken: String? = null

    private val mainHandler = Handler(Looper.getMainLooper())
    private val progressRunnable = object : Runnable {
        override fun run() {
            dispatchPlaybackProgress()
            if (player != null && !isFinishing && !isDestroyed) {
                mainHandler.postDelayed(this, 500L)
            }
        }
    }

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
                if (!isFullscreen) {
                    playerView?.takeIf { it.visibility == View.VISIBLE }?.let { overlay ->
                        placePlayerOverVideoFrame(overlay) { }
                    }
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

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        if (!isFullscreen) {
            schedulePlayerOverlayRelayout()
        }
    }

    /**
     * The Activity handles orientation changes without recreation. Wait until the
     * WebView has received its new viewport before measuring the iframe rectangle
     * and moving the native Media3 overlay back over it.
     */
    private fun schedulePlayerOverlayRelayout() {
        val delays = longArrayOf(80L, 220L, 450L)
        delays.forEach { delay ->
            mainHandler.postDelayed({
                val view = playerView
                if (isFinishing || isDestroyed || isFullscreen ||
                    view == null || view.visibility != View.VISIBLE
                ) return@postDelayed

                binding.webView.requestLayout()
                binding.webView.invalidate()
                binding.webView.evaluateJavascript(
                    "(function(){var root=document.documentElement;" +
                        "void root.clientWidth;" +
                        "var frame=document.getElementById('yt-iframe');" +
                        "if(frame){void frame.getBoundingClientRect().width;}" +
                        "return true;})()",
                    null
                )
                placePlayerOverVideoFrame(view) { }
            }, delay)
        }
    }

    override fun getYouTubeAccessToken(): String? = youtubeAccessToken

    override fun onSignInGoogle() {
        val request = AuthorizationRequest.builder()
            .setRequestedScopes(
                listOf(
                    Scope("openid"),
                    Scope("https://www.googleapis.com/auth/userinfo.email"),
                    Scope("https://www.googleapis.com/auth/userinfo.profile")
                )
            )
            .build()
        Identity.getAuthorizationClient(this)
            .authorize(request)
            .addOnSuccessListener { result ->
                if (result.hasResolution()) {
                    val pendingIntent = result.pendingIntent
                    if (pendingIntent == null) {
                        showGoogleAuthError("Google không trả về yêu cầu cấp quyền.")
                    } else {
                        try {
                            startIntentSenderForResult(
                                pendingIntent.intentSender,
                                REQUEST_AUTHORIZE_YOUTUBE,
                                null, 0, 0, 0
                            )
                        } catch (error: Exception) {
                            showGoogleAuthError(error.message ?: "Không mở được màn hình cấp quyền Google.")
                        }
                    }
                } else {
                    acceptGoogleAuthorization(result.accessToken)
                }
            }
            .addOnFailureListener { error ->
                showGoogleAuthError(error.message ?: "Không thể kết nối Google.")
            }
    }

    override fun onSignOutGoogle() {
        youtubeAccessToken = null
        binding.webView.evaluateJavascript(
            "window.MeTubeNative && window.MeTubeNative.onGoogleAccountChanged(null);",
            null
        )
        Toast.makeText(this, "Đã ngắt kết nối Google trên thiết bị", Toast.LENGTH_SHORT).show()
    }

    override fun onSyncGoogleAccount() {
        if (youtubeAccessToken.isNullOrBlank()) {
            onSignInGoogle()
        } else {
            binding.webView.evaluateJavascript(
                "if (typeof requestHomeFeed === 'function') requestHomeFeed(true);",
                null
            )
        }
    }

    private fun acceptGoogleAuthorization(accessToken: String?) {
        if (accessToken.isNullOrBlank()) {
            showGoogleAuthError("Google chưa cấp quyền đăng nhập. Vui lòng thử lại.")
            return
        }
        youtubeAccessToken = accessToken
        Thread {
            try {
                val request = Request.Builder()
                    .url("https://www.googleapis.com/oauth2/v3/userinfo")
                    .header("Authorization", "Bearer $accessToken")
                    .get()
                    .build()
                val client = OkHttpClient.Builder()
                    .connectTimeout(10, TimeUnit.SECONDS)
                    .readTimeout(10, TimeUnit.SECONDS)
                    .build()
                val profile = client.newCall(request).execute().use { response ->
                    if (!response.isSuccessful) throw IllegalStateException("Google profile HTTP ${response.code}")
                    JSONObject(response.body?.string().orEmpty())
                }
                val account = JSONObject()
                    .put("name", profile.optString("name", "Tài khoản Google"))
                    .put("email", profile.optString("email"))
                    .put("photoUrl", profile.optString("picture"))
                runOnUiThread {
                    binding.webView.evaluateJavascript(
                        "window.MeTubeNative && window.MeTubeNative.onGoogleAccountChanged($account);",
                        null
                    )
                    Toast.makeText(this, "Đăng nhập Google thành công", Toast.LENGTH_SHORT).show()
                }
            } catch (error: Exception) {
                youtubeAccessToken = null
                runOnUiThread { showGoogleAuthError(error.message ?: "Không đọc được hồ sơ Google.") }
            }
        }.start()
    }

    private fun showGoogleAuthError(message: String) {
        val safe = JSONObject.quote(message.take(180))
        binding.webView.evaluateJavascript(
            "if (typeof showToast === 'function') showToast($safe, '⚠');",
            null
        )
        Log.e(TAG, "Google authorization failed: $message")
    }

    @Deprecated("Use Activity Result APIs when refactoring authorization flow")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode != REQUEST_AUTHORIZE_YOUTUBE) return
        if (resultCode != RESULT_OK || data == null) {
            showGoogleAuthError("Bạn chưa cấp quyền đăng nhập Google.")
            return
        }
        try {
            val result = Identity.getAuthorizationClient(this).getAuthorizationResultFromIntent(data)
            acceptGoogleAuthorization(result.accessToken)
        } catch (error: Exception) {
            showGoogleAuthError(error.message ?: "Không hoàn tất được cấp quyền Google.")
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

    override fun onSetPlayerVisible(visible: Boolean) {
        val view = playerView ?: return
        if (!visible) {
            if (isFullscreen) onSetFullscreen(false)
            view.visibility = View.GONE
            return
        }
        if (activeVideoId.isNullOrBlank()) return
        if (isFullscreen) {
            view.visibility = View.VISIBLE
            view.bringToFront()
        } else {
            placePlayerOverVideoFrame(view) { }
        }
    }

    override fun onSetVideoQuality(qualityId: String) {
        val safeQuality = qualityId.takeIf {
            it in setOf("auto", "1080p", "720p", "480p", "360p", "240p")
        } ?: "auto"
        selectedQuality = safeQuality
        val exo = player ?: return
        val maxHeight = when (safeQuality) {
            "1080p" -> 1080
            "720p" -> 720
            "480p" -> 480
            "360p" -> 360
            "240p" -> 240
            else -> Int.MAX_VALUE
        }
        val params = exo.trackSelectionParameters.buildUpon().apply {
            if (maxHeight == Int.MAX_VALUE) {
                clearVideoSizeConstraints()
            } else {
                setMaxVideoSize(Int.MAX_VALUE, maxHeight)
            }
        }.build()
        exo.trackSelectionParameters = params
        Log.d(TAG, "Applied quality cap=$safeQuality maxHeight=$maxHeight")
    }

    override fun onSetPlaybackSpeed(speed: Float) {
        selectedSpeed = speed.coerceIn(0.25f, 2.0f)
        player?.setPlaybackSpeed(selectedSpeed)
        Log.d(TAG, "Applied playback speed=$selectedSpeed")
    }

    override fun onSetFullscreen(fullscreen: Boolean) {
        val view = playerView ?: run {
            isFullscreen = false
            return
        }
        if (isFullscreen == fullscreen) return
        isFullscreen = fullscreen
        view.findViewById<ImageButton>(R.id.btn_player_fullscreen)?.setImageResource(
            if (fullscreen) R.drawable.ic_apple_collapse else R.drawable.ic_apple_expand
        )
        val controller = WindowCompat.getInsetsController(window, binding.root)

        if (fullscreen) {
            controller.systemBarsBehavior =
                WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
            controller.hide(WindowInsetsCompat.Type.systemBars())
            requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
            view.layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT,
                Gravity.TOP or Gravity.START
            )
            view.visibility = View.VISIBLE
            view.alpha = 1f
            view.bringToFront()
        } else {
            controller.show(WindowInsetsCompat.Type.systemBars())
            requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_PORTRAIT
            schedulePlayerOverlayRelayout()
        }

        binding.webView.evaluateJavascript(
            "window.MeTubeNative && window.MeTubeNative.onFullscreenChanged && " +
                "window.MeTubeNative.onFullscreenChanged($fullscreen);",
            null
        )
    }

    override fun onSeekTo(positionSec: Long) {
        player?.seekTo(positionSec.coerceAtLeast(0L) * 1000L)
    }

    override fun onSetPlaying(playing: Boolean) {
        player?.playWhenReady = playing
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
                    .put("duration", item.duration)
                    .put("views", item.views)
                    .put("publishedAt", item.publishedAt)
                    .put("channelId", item.channelId)
            )
        }
        binding.webView.evaluateJavascript(
            "window.MeTubeNative && window.MeTubeNative.onSearchResults(" +
                JSONObject.quote(query) + ", $json);",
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
            .setSeekBackIncrementMs(10_000L)
            .setSeekForwardIncrementMs(10_000L)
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
            .build()
            .also { created ->
                created.addListener(object : Player.Listener {
                    override fun onVideoSizeChanged(videoSize: VideoSize) {
                        if (videoSize.width > 0 && videoSize.height > 0) {
                            Log.d(TAG, "Video dimensions: ${videoSize.width}x${videoSize.height}")
                        }
                    }

                    override fun onIsPlayingChanged(isPlaying: Boolean) {
                        dispatchPlaybackProgress()
                    }

                    override fun onPlaybackStateChanged(playbackState: Int) {
                        dispatchPlaybackProgress()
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
                created.setShutterBackgroundColor(Color.BLACK)
                created.alpha = 0f
                bindNativeOverlayControls(created)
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

        exo.volume = 0f
        exo.setPlaybackSpeed(selectedSpeed)
        onSetVideoQuality(selectedQuality)
        exo.removeListener(renderedFrameListener)
        exo.addListener(renderedFrameListener)

        if (isFullscreen) {
            exo.setMediaItem(mediaItem, startSec * 1000L)
            exo.prepare()
            exo.playWhenReady = true
        } else {
            placePlayerOverVideoFrame(view) {
                exo.setMediaItem(mediaItem, startSec * 1000L)
                exo.prepare()
                exo.playWhenReady = true
            }
        }
        mainHandler.removeCallbacks(progressRunnable)
        mainHandler.post(progressRunnable)
        Log.d(TAG, "Media3 preparing videoId=$videoId mime=$mime quality=${stream.quality}")
    }

    private fun bindNativeOverlayControls(view: PlayerView) {
        view.findViewById<ImageButton>(R.id.btn_player_fullscreen)?.setOnClickListener {
            onSetFullscreen(!isFullscreen)
        }
        view.findViewById<ImageButton>(R.id.btn_player_settings)?.setOnClickListener { anchor ->
            showNativeSettingsMenu(anchor)
        }
    }

    private fun showNativeSettingsMenu(anchor: View) {
        val rootMenu = PopupMenu(this, anchor)
        val qualitySub = rootMenu.menu.addSubMenu("Chất lượng ($selectedQuality)")
        listOf("auto", "1080p", "720p", "480p", "360p", "240p").forEachIndexed { index, quality ->
            val label = if (quality == "auto") "Tự động" else quality
            qualitySub.add(1, 100 + index, index, label).setOnMenuItemClickListener {
                onSetVideoQuality(quality)
                Toast.makeText(this, "Giới hạn chất lượng: $label", Toast.LENGTH_SHORT).show()
                true
            }
        }

        val speedSub = rootMenu.menu.addSubMenu("Tốc độ (${selectedSpeed}x)")
        listOf(0.5f, 0.75f, 1.0f, 1.25f, 1.5f, 1.75f, 2.0f).forEachIndexed { index, speed ->
            val label = if (speed == 1.0f) "1× (Chuẩn)" else "${speed}×"
            speedSub.add(2, 200 + index, index, label).setOnMenuItemClickListener {
                onSetPlaybackSpeed(speed)
                Toast.makeText(this, "Tốc độ: $label", Toast.LENGTH_SHORT).show()
                true
            }
        }
        rootMenu.show()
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

    private fun dispatchPlaybackProgress() {
        val exo = player ?: return
        val position = (exo.currentPosition.coerceAtLeast(0L) / 1000L)
        val duration = if (exo.duration > 0L && exo.duration != androidx.media3.common.C.TIME_UNSET) {
            exo.duration / 1000L
        } else {
            0L
        }
        val js = "window.MeTubeNative && window.MeTubeNative.onPlaybackProgress && " +
            "window.MeTubeNative.onPlaybackProgress($position, $duration, ${exo.isPlaying});"
        binding.webView.evaluateJavascript(js, null)
    }

    override fun onExtractionError(action: String, message: String) {
        Log.e(TAG, "YouTube $action failed: $message")
        val safeMessage = JSONObject.quote(message.take(180))
        binding.webView.evaluateJavascript(
            "if (typeof showToast === 'function') showToast($safeMessage, '⚠');",
            null
        )
    }

    private fun placePlayerOverVideoFrame(view: PlayerView, onReady: () -> Unit) {
        binding.webView.evaluateJavascript(
            "(function(){var e=document.getElementById('yt-iframe');if(!e)return '[]';" +
                "var r=e.getBoundingClientRect();return JSON.stringify([r.left,r.top,r.width,r.height]);})()"
        ) { raw ->
            try {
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
                view.requestLayout()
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

    override fun onBackPressed() {
        if (isFullscreen) {
            onSetFullscreen(false)
            return
        }
        super.onBackPressed()
    }

    override fun onDestroy() {
        mainHandler.removeCallbacks(progressRunnable)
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

    private companion object {
        const val TAG = "MeTube"
        const val REQUEST_AUTHORIZE_YOUTUBE = 9201
    }
}