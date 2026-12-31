package com.mobicareapp.download

import android.content.Context
import android.os.Environment
import com.arthenica.ffmpegkit.FFmpegKit
import com.arthenica.ffmpegkit.ReturnCode
import com.mobicareapp.YtSaverApp
import com.mobicareapp.data.MediaType
import com.mobicareapp.data.SavedMedia
import com.mobicareapp.edit.ffmpegErrorDetail
import com.mobicareapp.extract.BROWSER_USER_AGENT
import com.mobicareapp.extract.MediaOption
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.File
import java.io.IOException
import java.io.RandomAccessFile
import java.util.concurrent.TimeUnit

/**
 * Downloads a YouTube video-only DASH stream and its matching audio stream, then muxes them into
 * one MP4 with ffmpeg — for resolutions beyond what a "progressive" stream (video+audio already
 * combined, which [DownloadService] normally saves directly) ever offers.
 *
 * Both streams are fetched to local temp files with OkHttp first, and ffmpeg only ever sees local
 * file paths as -i inputs, never the googlevideo.com URLs directly. That's not just for
 * consistency with the rest of the app's networking (headers, retries) — this build of FFmpegKit
 * (com.moizhassan.ffmpeg:ffmpeg-kit-16kb, the community continuation of the retired
 * arthenica/ffmpeg-kit) ships with no TLS backend at all (no OpenSSL/GnuTLS/mbedTLS .so anywhere
 * in the AAR), so an `-i https://...` input always fails with "Protocol not found" — an
 * unconditional limitation of this native build, not something fixable by how the command is
 * passed in. Muxing two already-local files needs only ffmpeg's "file" protocol, which every
 * build supports, so this sidesteps the gap entirely instead of working around it.
 *
 * Bypasses [DownloadService]'s own queue for the two fetches (rather than extending it to report
 * into this function) since they need no progress/notification UI of their own — this whole
 * operation already has just a single "this is happening" flag upstream in HomeViewModel.
 */
object HighQualityMuxDownloader {

    private val client = OkHttpClient.Builder()
        .connectTimeout(30, TimeUnit.SECONDS)
        .readTimeout(0, TimeUnit.MILLISECONDS)
        .build()

    private const val PROBE_BYTES = 256L * 1024
    private const val CHUNK_SIZE_BYTES = 5L * 1024 * 1024

    suspend fun downloadAndMux(
        context: Context,
        videoOption: MediaOption,
        audioOption: MediaOption,
        caption: String,
        sourceUrl: String,
        thumbnailUrl: String?,
        durationSeconds: Long,
        // Lets the caller (QuickPlayScreen) surface this into the same Library "Downloading…"
        // card DownloadService's own queue shows — without this, saving a muxed quality looked
        // like nothing had happened until the whole thing finished.
        onProgress: (bytesDone: Long, totalBytes: Long) -> Unit = { _, _ -> }
    ): Result<SavedMedia> = withContext(Dispatchers.IO) {
        runCatching {
            val dir = context.getExternalFilesDir(Environment.DIRECTORY_MOVIES) ?: context.filesDir
            dir.mkdirs()
            val baseName = sanitizeFileName(caption)
            val outFile = uniqueFile(dir, baseName, "mp4")

            val cacheDir = context.cacheDir
            val videoTemp = File(cacheDir, "mux_video_${System.nanoTime()}.tmp")
            val audioTemp = File(cacheDir, "mux_audio_${System.nanoTime()}.tmp")
            try {
                var videoTotal = 0L
                var audioTotal = 0L
                var videoDone = 0L
                var audioDone = 0L
                fun reportCombined() = onProgress(videoDone + audioDone, videoTotal + audioTotal)

                fetchToFile(videoOption, videoTemp, onTotalKnown = { videoTotal = it }, onProgress = { done -> videoDone = done; reportCombined() })
                fetchToFile(audioOption, audioTemp, onTotalKnown = { audioTotal = it }, onProgress = { done -> audioDone = done; reportCombined() })

                val args = arrayOf(
                    "-y",
                    "-i", videoTemp.absolutePath,
                    "-i", audioTemp.absolutePath,
                    "-map", "0:v:0", "-map", "1:a:0", "-c:v", "copy", "-c:a", "copy",
                    "-movflags", "+faststart",
                    outFile.absolutePath
                )
                val session = FFmpegKit.executeWithArguments(args)
                if (!ReturnCode.isSuccess(session.returnCode)) {
                    outFile.delete()
                    throw IOException(ffmpegErrorDetail(session))
                }
            } finally {
                videoTemp.delete()
                audioTemp.delete()
            }

            val sizeBytes = outFile.length()
            if (sizeBytes <= 0L) {
                outFile.delete()
                throw IOException("Download produced an empty file — the link may have expired, try fetching it again")
            }

            val app = context.applicationContext as YtSaverApp
            SavedMedia(
                caption = caption,
                sourceUrl = sourceUrl,
                type = MediaType.VIDEO,
                filePath = outFile.absolutePath,
                fileName = outFile.name,
                thumbnailUrl = thumbnailUrl,
                sizeBytes = sizeBytes,
                durationSeconds = durationSeconds,
                createdAt = System.currentTimeMillis()
            ).let { it.copy(id = app.database.savedMediaDao().insert(it)) }
        }
    }

    /**
     * A single plain GET here looked like it had just hung with no error at all: googlevideo.com
     * throttles one long-lived connection down toward real-time playback speed after an initial
     * burst (the same CDN behavior [DownloadService]'s own normal-quality path already works
     * around with ranged parallel chunks, and the reason yt-dlp/NewPipe do the same) — a karaoke
     * video's video-only stream at that point crawls for many minutes instead of erroring out, so
     * "Merging…" just sat there. Re-requesting in ranged chunks (a fresh connection each time)
     * resets that throttle window the same way.
     */
    private fun fetchToFile(
        option: MediaOption,
        target: File,
        onTotalKnown: (Long) -> Unit = {},
        onProgress: (bytesDone: Long) -> Unit = {}
    ) {
        fun request(range: LongRange?) = Request.Builder().url(option.streamUrl)
            .header("User-Agent", BROWSER_USER_AGENT)
            .apply {
                if (range != null) header("Range", "bytes=${range.first}-${range.last}")
                if (!option.referer.isNullOrBlank()) header("Referer", option.referer)
                if (!option.cookie.isNullOrBlank()) header("Cookie", option.cookie)
            }.build()

        val probe = request(0L until PROBE_BYTES)
        client.newCall(probe).execute().use { response ->
            if (!response.isSuccessful) throw IOException("Server returned ${response.code} fetching ${option.label}")
            val body = response.body ?: throw IOException("Empty response fetching ${option.label}")

            if (response.code == 206) {
                val totalBytes = response.header("Content-Range")?.substringAfterLast('/')?.toLongOrNull()
                    ?: throw IOException("Server didn't report a size for ${option.label}")
                onTotalKnown(totalBytes)
                RandomAccessFile(target, "rw").use { raf ->
                    val probed = body.bytes()
                    raf.write(probed)
                    var offset = probed.size.toLong()
                    onProgress(offset)
                    while (offset < totalBytes) {
                        val end = minOf(offset + CHUNK_SIZE_BYTES - 1, totalBytes - 1)
                        client.newCall(request(offset..end)).execute().use { chunkResponse ->
                            if (!chunkResponse.isSuccessful) throw IOException("Server returned ${chunkResponse.code} fetching ${option.label}")
                            val chunkBody = chunkResponse.body ?: throw IOException("Empty response fetching ${option.label}")
                            raf.seek(offset)
                            raf.write(chunkBody.bytes())
                        }
                        offset = end + 1
                        onProgress(offset)
                    }
                }
            } else {
                // Server ignored the Range header (200, whole body from byte 0) - nothing to chunk against, just stream it.
                target.outputStream().use { out -> body.byteStream().use { input -> input.copyTo(out) } }
                onProgress(target.length())
            }
        }
        if (target.length() <= 0L) throw IOException("Downloaded ${option.label} stream was empty")
    }

    private fun sanitizeFileName(name: String): String {
        val cleaned = name.replace(Regex("[\\\\/:*?\"<>|]"), "_").trim()
        return cleaned.ifBlank { "video" }.take(60)
    }

    private fun uniqueFile(dir: File, baseName: String, extension: String): File {
        var candidate = File(dir, "$baseName.$extension")
        var counter = 1
        while (candidate.exists()) {
            candidate = File(dir, "$baseName ($counter).$extension")
            counter++
        }
        return candidate
    }
}
