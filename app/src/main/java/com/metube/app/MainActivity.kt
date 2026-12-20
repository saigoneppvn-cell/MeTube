package com.metube.app

import android.annotation.SuppressLint
import android.os.Bundle
import android.util.Log
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import com.metube.app.bridge.MeTubeBridge
import com.metube.app.databinding.ActivityMainBinding
import java.io.File

class MainActivity : AppCompatActivity(), MeTubeBridge.Callbacks {
    private lateinit var binding: ActivityMainBinding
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
            addJavascriptInterface(MeTubeBridge(this@MainActivity), "MeTubeBridge")
            loadUrl("file:///android_asset/index.html")
        }
    }

    override fun onPlayVideo(videoId: String, title: String, channel: String, startSec: Int) {
        activeVideoId = videoId
        Log.d(TAG, "Bridge playVideo id=" + videoId + " start=" + startSec + " title=" + title.take(80))
    }

    override fun onSearch(query: String) {
        Log.d(TAG, "Bridge search received (" + query.length + " chars)")
    }

    override fun onToggleDub(enabled: Boolean) {
        dubbingEnabled = enabled
        Log.d(TAG, "Bridge toggleDub enabled=" + dubbingEnabled)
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
