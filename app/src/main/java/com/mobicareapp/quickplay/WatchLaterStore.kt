package com.mobicareapp.quickplay

import android.content.Context
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

data class WatchLaterEntry(
    val url: String,
    val title: String,
    val thumbnailUrl: String?,
    val positionMs: Long,
    val durationSeconds: Long,
    val addedAt: Long
)

/**
 * "Watch Later" keeps just enough to pick a shared link back up where playback stopped: the link
 * itself, the title/thumbnail for the Library row, and the position — never the video file (that
 * stays a separate, explicit "Save to my device" opt-in in QuickPlayScreen). Resuming re-resolves
 * the link from scratch, since a googlevideo.com stream URL is signed and expires, then seeks
 * straight to the saved position rather than re-watching from the start.
 */
object WatchLaterStore {
    private const val FILE_NAME = "watch_later.json"

    private val _entries = MutableStateFlow<List<WatchLaterEntry>>(emptyList())
    val entries = _entries.asStateFlow()
    private var loaded = false

    /** Loads from disk the first time this is called in the process; a no-op after that (the in-memory list is the source of truth from then on). */
    fun load(context: Context): List<WatchLaterEntry> {
        if (!loaded) {
            loaded = true
            val file = File(context.filesDir, FILE_NAME)
            if (file.exists()) {
                _entries.value = runCatching {
                    val array = JSONArray(file.readText())
                    (0 until array.length()).map { i ->
                        val o = array.getJSONObject(i)
                        WatchLaterEntry(
                            url = o.getString("url"),
                            title = o.getString("title"),
                            thumbnailUrl = o.optString("thumbnailUrl").ifBlank { null },
                            positionMs = o.optLong("positionMs"),
                            durationSeconds = o.optLong("durationSeconds"),
                            addedAt = o.optLong("addedAt")
                        )
                    }
                }.getOrDefault(emptyList())
            }
        }
        return _entries.value
    }

    private fun persist(context: Context) {
        val array = JSONArray()
        _entries.value.forEach { e ->
            array.put(
                JSONObject()
                    .put("url", e.url)
                    .put("title", e.title)
                    .put("thumbnailUrl", e.thumbnailUrl ?: "")
                    .put("positionMs", e.positionMs)
                    .put("durationSeconds", e.durationSeconds)
                    .put("addedAt", e.addedAt)
            )
        }
        File(context.filesDir, FILE_NAME).writeText(array.toString())
    }

    /** Adds or updates (by url, moved to the front) the saved position for a link. */
    fun save(context: Context, url: String, title: String, thumbnailUrl: String?, positionMs: Long, durationSeconds: Long) {
        load(context)
        _entries.value = listOf(WatchLaterEntry(url, title, thumbnailUrl, positionMs, durationSeconds, System.currentTimeMillis())) +
            _entries.value.filterNot { it.url == url }
        persist(context)
    }

    fun remove(context: Context, url: String) {
        load(context)
        _entries.value = _entries.value.filterNot { it.url == url }
        persist(context)
    }
}
