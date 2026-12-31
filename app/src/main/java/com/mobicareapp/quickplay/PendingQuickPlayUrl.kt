package com.mobicareapp.quickplay

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * Set by MainActivity when a link is shared to this app from another app's Share menu (YouTube's
 * own "Share" button, a browser's "Share link", etc.) — AppRoot consumes this once to jump
 * straight to [com.mobicareapp.ui.quickplay.QuickPlayScreen], which starts streaming the video
 * immediately rather than requiring the user to open the app, paste the link, pick a quality, and
 * wait for a download first. The manual paste box on the Save tab is unaffected by this — it's
 * only the OS share path that skips straight to watching.
 */
object PendingQuickPlayUrl {
    private val _pending = MutableStateFlow<String?>(null)
    val pending = _pending.asStateFlow()

    fun set(url: String) {
        _pending.value = url
    }

    fun consume() {
        _pending.value = null
    }
}
