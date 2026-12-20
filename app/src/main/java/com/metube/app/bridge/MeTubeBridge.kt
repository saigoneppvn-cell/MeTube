package com.metube.app.bridge

import android.os.Handler
import android.os.Looper
import android.webkit.JavascriptInterface

/** Minimal bridge. Never transfer media or base64 payloads through JavaScriptInterface. */
class MeTubeBridge(private val callbacks: Callbacks) {
    private val mainHandler = Handler(Looper.getMainLooper())

    interface Callbacks {
        fun onPlayVideo(videoId: String, title: String, channel: String, startSec: Int)
        fun onSearch(query: String)
        fun onToggleDub(enabled: Boolean)
        fun onClearHistory()
    }

    @JavascriptInterface
    fun playVideo(videoId: String, title: String, channel: String, startSec: Int) {
        val safeId = videoId.takeIf { VIDEO_ID.matches(it) } ?: return
        val safeTitle = title.take(300)
        val safeChannel = channel.take(200)
        mainHandler.post { callbacks.onPlayVideo(safeId, safeTitle, safeChannel, startSec.coerceAtLeast(0)) }
    }

    @JavascriptInterface
    fun search(query: String) {
        val safeQuery = query.trim().take(200)
        if (safeQuery.isNotEmpty()) mainHandler.post { callbacks.onSearch(safeQuery) }
    }

    @JavascriptInterface
    fun toggleDub(enabled: Boolean) {
        mainHandler.post { callbacks.onToggleDub(enabled) }
    }

    @JavascriptInterface
    fun clearHistory() {
        mainHandler.post { callbacks.onClearHistory() }
    }

    private companion object {
        val VIDEO_ID = Regex("^[A-Za-z0-9_-]{11}$")
    }
}
