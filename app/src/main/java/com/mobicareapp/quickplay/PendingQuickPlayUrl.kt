package com.mobicareapp.quickplay

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow

/** A link to open in [com.mobicareapp.ui.quickplay.QuickPlayScreen], and where to resume it from (0 for a fresh share). */
data class QuickPlayRequest(
    val url: String,
    val resumePositionMs: Long = 0,
    // Not used for anything but forcing every request to compare unequal to the last one — a
    // Watch Later tap for the exact same video at the exact same saved position (the common
    // case, since the position only changes when explicitly re-saved) would otherwise build an
    // identical QuickPlayRequest to one already sitting in [PendingQuickPlayUrl], and
    // MutableStateFlow skips emitting a value that equals the current one. If the screen for
    // that earlier request had been left (system back, not the in-app Close button) without
    // consuming it, the identical new request silently produced no emission at all — tapping
    // Watch Later just did nothing, with no error to explain why.
    private val requestId: Long = System.nanoTime()
)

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
