package com.mobicareapp.quickplay

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow

/** A link to open in [com.mobicareapp.ui.quickplay.QuickPlayScreen], and where to resume it from (0 for a fresh share). */
data class QuickPlayRequest(val url: String, val resumePositionMs: Long = 0)

/**
 * Set by MainActivity when a link is shared to this app from another app's Share menu (YouTube's
 * own "Share" button, a browser's "Share link", etc.) — AppRoot consumes this once to jump
 * straight to [com.mobicareapp.ui.quickplay.QuickPlayScreen], which starts streaming the video
 * immediately rather than requiring the user to open the app, paste the link, pick a quality, and
 * wait for a download first. The manual paste box on the Save tab is unaffected by this — it's
 * only the OS share path that skips straight to watching.
 *
 * Also set by the Library's Watch Later row (with a saved [QuickPlayRequest.resumePositionMs])
 * to resume a link exactly where it was left off.
 */
object PendingQuickPlayUrl {
    private val _pending = MutableStateFlow<QuickPlayRequest?>(null)
    val pending = _pending.asStateFlow()

    fun set(url: String, resumePositionMs: Long = 0) {
        _pending.value = QuickPlayRequest(url, resumePositionMs)
    }

    fun consume() {
        _pending.value = null
    }
}
