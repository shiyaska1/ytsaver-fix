package com.mobicareapp.ui.quickplay

import android.net.Uri
import androidx.media3.common.C
import androidx.media3.datasource.BaseDataSource
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.DefaultHttpDataSource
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

    override fun open(dataSpec: DataSpec): Long {
        this.dataSpec = dataSpec
        position = dataSpec.position
        transferInitializing(dataSpec)
        openNextChunk()
        opened = true
        val result = when {
            dataSpec.length != C.LENGTH_UNSET.toLong() -> dataSpec.length
            knownTotalLength != C.LENGTH_UNSET.toLong() -> knownTotalLength - position
            bytesRemainingInChunk > 0 -> bytesRemainingInChunk
            else -> C.LENGTH_UNSET.toLong()
        }
        transferStarted(dataSpec)
        return result
    }

    private fun openNextChunk() {
        current?.close()
        val spec = dataSpec!!
        val remainingKnown = if (knownTotalLength != C.LENGTH_UNSET.toLong()) {
            knownTotalLength - position
        } else {
            null
        }
        val wanted = if (remainingKnown != null) min(CHUNK_SIZE, remainingKnown) else CHUNK_SIZE
        val chunkSpec = spec.subrange(position - spec.position, wanted)
        val sub = upstreamFactory.createDataSource()
        val available = sub.open(chunkSpec)
        current = sub
        if (knownTotalLength == C.LENGTH_UNSET.toLong()) {
            val total = contentRangeTotal(sub)
            if (total != null) knownTotalLength = total
        }
        bytesRemainingInChunk = if (available != C.LENGTH_UNSET.toLong()) available else wanted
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
    }
}
