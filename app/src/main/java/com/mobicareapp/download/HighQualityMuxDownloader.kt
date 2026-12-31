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

    suspend fun downloadAndMux(
        context: Context,
        videoOption: MediaOption,
        audioOption: MediaOption,
        caption: String,
        sourceUrl: String,
        thumbnailUrl: String?,
        durationSeconds: Long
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
                fetchToFile(videoOption, videoTemp)
                fetchToFile(audioOption, audioTemp)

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

    /** A plain sequential GET — these DASH streams are fetched once each, not resumed/chunked like [DownloadService]'s own parallel-range path, so there's no need for that complexity here. */
    private fun fetchToFile(option: MediaOption, target: File) {
        val requestBuilder = Request.Builder().url(option.streamUrl).header("User-Agent", BROWSER_USER_AGENT)
        if (!option.referer.isNullOrBlank()) requestBuilder.header("Referer", option.referer)
        if (!option.cookie.isNullOrBlank()) requestBuilder.header("Cookie", option.cookie)

        client.newCall(requestBuilder.build()).execute().use { response ->
            if (!response.isSuccessful) throw IOException("Server returned ${response.code} fetching ${option.label}")
            val body = response.body ?: throw IOException("Empty response fetching ${option.label}")
            target.outputStream().use { out ->
                body.byteStream().use { input -> input.copyTo(out) }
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
