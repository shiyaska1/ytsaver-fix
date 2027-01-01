package com.mobicareapp.ui.quickplay

import android.net.Uri
import androidx.media3.common.C
import androidx.media3.datasource.BaseDataSource
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.DefaultHttpDataSource
import androidx.media3.datasource.HttpDataSource
import kotlin.math.min

/**
 * googlevideo.com throttles a single long-lived HTTP connection down toward the video's own
 * real-time playback speed after an initial fast burst — the same CDN behavior
 * HighQualityMuxDownloader/DownloadService already dodge for downloads, by re-requesting in
 * ranged chunks instead of reading one continuous response (each fresh connection gets its own
 * fast burst before the throttle has a chance to kick in). ExoPlayer's own DefaultHttpDataSource
 * keeps one connection open for the whole stream, so playback eventually settles into the
 * throttled rate and stalls once the buffer set up in StreamingPlayer runs dry.
 *
 * This re-opens a fresh ranged request every CHUNK_SIZE bytes instead — each one still through a
 * plain DefaultHttpDataSource underneath, so redirects/headers/error handling are the same
 * tested code ExoPlayer already uses, just never let any single connection live long enough to be
 * throttled.
 */
class ChunkedHttpDataSource(
    private val upstreamFactory: DefaultHttpDataSource.Factory
) : BaseDataSource(/* isNetwork = */ true) {

    private var dataSpec: DataSpec? = null
    private var current: DataSource? = null
    private var position: Long = 0
    private var bytesRemainingInChunk: Long = 0

    // Discovered from the first chunk's own "Content-Range: bytes x-y/TOTAL" response header —
    // not known upfront since the dataSpec ExoPlayer hands a progressive source rarely carries an
    // explicit length. Needed so later chunks never request past the real end of the file (which
    // a CDN can answer with a hard 416 instead of clipping, unlike the mid-file case).
    private var knownTotalLength: Long = C.LENGTH_UNSET.toLong()
    private var opened = false
    // True only until the very first chunk has been opened — see its use in openNextChunk().
    private var isFirstChunk = true

    // Set once a chunk request past byte 0 doesn't come back 206 Partial Content — the server
    // doesn't honor Range at all and just resent the whole file from the start every time
    // (DefaultHttpDataSource quietly discards the leading bytes so what we read is still
    // correctly positioned, so this isn't a correctness problem). The problem is cost: every
    // further scheduled re-chunk would have to re-download-and-discard an ever-growing prefix
    // just to reach where the last one left off, making playback progressively SLOWER the deeper
    // into the file it gets — on a slow link that shows up as "plays fine for a bit, then
    // buffers and never recovers." Once detected, stop re-chunking and drain the one connection
    // already open for the rest of the file instead, same as an unchunked data source would.
    private var rangesUnsupported = false

    override fun open(dataSpec: DataSpec): Long {
        this.dataSpec = dataSpec
        position = dataSpec.position
        transferInitializing(dataSpec)
        openNextChunk()
        opened = true
        // bytesRemainingInChunk is never a safe stand-in here, whatever it happens to hold — it's
        // only ever this one 6MB-or-less chunk's own size (DefaultHttpDataSource.open() returns
        // back whatever length WE asked for, not the server's true Content-Length, once we pass
        // an explicit length of our own). Reporting that as the resource's whole length, on the
        // one run where the real total genuinely couldn't be read from Content-Range, would tell
        // the player a multi-hour video is only a few megabytes long — it loads that much, decides
        // the file is now fully read, and shows a stuck, blank "finished" frame a couple of
        // seconds in. Reporting C.LENGTH_UNSET (genuinely unknown) instead is what every other
        // Media3 DataSource does when it can't determine a length up front, and just keeps
        // reading via read() until the real end of the file turns up.
        val result = when {
            dataSpec.length != C.LENGTH_UNSET.toLong() -> dataSpec.length
            knownTotalLength != C.LENGTH_UNSET.toLong() -> knownTotalLength - position
            else -> C.LENGTH_UNSET.toLong()
        }
        transferStarted(dataSpec)
        return result
    }

    private fun openNextChunk() {
        current?.close()
        val spec = dataSpec!!
        val requestedOffset = position - spec.position
        val remainingKnown = if (knownTotalLength != C.LENGTH_UNSET.toLong()) {
            knownTotalLength - position
        } else {
            null
        }
        // The very first request is a small PROBE, not a full-size chunk — the same fix already
        // proven for downloads (HighQualityMuxDownloader.fetchToFile, after "Merging…" once hung
        // forever with no error on a throttled connection): probe small, read the real total off
        // this probe's own Content-Range, THEN start chunking at full size with that total
        // already confirmed. Discovering the total only as a side effect of a full 6MB chunk left
        // a real gap — on the one run where that parsing didn't land in time, a multi-hour video
        // could get reported as only a few megabytes long (see open()'s own comment).
        val sizeForThisChunk = if (isFirstChunk) PROBE_SIZE else CHUNK_SIZE
        val wanted = if (remainingKnown != null) min(sizeForThisChunk, remainingKnown) else sizeForThisChunk
        val chunkSpec = spec.subrange(requestedOffset, wanted)
        val sub = upstreamFactory.createDataSource()
        val available = sub.open(chunkSpec)
        current = sub
        if (knownTotalLength == C.LENGTH_UNSET.toLong()) {
            val total = contentRangeTotal(sub)
            if (total != null) knownTotalLength = total
        }
        if ((sub as? HttpDataSource)?.responseCode != 206) {
            rangesUnsupported = true
        }
        isFirstChunk = false
        bytesRemainingInChunk = when {
            rangesUnsupported -> Long.MAX_VALUE
            available != C.LENGTH_UNSET.toLong() -> available
            else -> wanted
        }
    }

    private fun contentRangeTotal(source: DataSource): Long? {
        val headers = source.responseHeaders
        for ((key, values) in headers) {
            if (key.equals("Content-Range", ignoreCase = true)) {
                return values.firstOrNull()?.substringAfterLast('/')?.toLongOrNull()
            }
        }
        return null
    }

    override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
        if (length == 0) return 0
        if (bytesRemainingInChunk <= 0) {
            if (knownTotalLength != C.LENGTH_UNSET.toLong() && position >= knownTotalLength) {
                return C.RESULT_END_OF_INPUT
            }
            openNextChunk()
            if (bytesRemainingInChunk <= 0) return C.RESULT_END_OF_INPUT
        }
        val toRead = min(length.toLong(), bytesRemainingInChunk).toInt()
        val read = current!!.read(buffer, offset, toRead)
        if (read == C.RESULT_END_OF_INPUT) {
            // Reached the real end of the file before this chunk's own boundary — remember that
            // so the position check above catches it cleanly instead of requesting again.
            if (knownTotalLength == C.LENGTH_UNSET.toLong()) knownTotalLength = position
            bytesRemainingInChunk = 0
            return C.RESULT_END_OF_INPUT
        }
        if (read > 0) {
            position += read
            bytesRemainingInChunk -= read
            bytesTransferred(read)
        }
        return read
    }

    override fun getUri(): Uri? = current?.uri ?: dataSpec?.uri

    override fun close() {
        try {
            current?.close()
        } finally {
            current = null
            if (opened) {
                opened = false
                transferEnded()
            }
        }
    }

    companion object {
        private const val CHUNK_SIZE = 6L * 1024 * 1024 // 6MB per connection
        private const val PROBE_SIZE = 256L * 1024 // same probe size as HighQualityMuxDownloader's own fix
    }
}
