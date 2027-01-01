package com.mobicareapp.extract

import android.webkit.CookieManager
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.schabi.newpipe.extractor.stream.AudioTrackType
import org.schabi.newpipe.extractor.stream.StreamInfo
import org.schabi.newpipe.extractor.stream.StreamInfoItem
import org.schabi.newpipe.extractor.stream.StreamType

data class MediaOption(
    val streamUrl: String,
    val fileExtension: String,
    val mimeType: String,
    val label: String,
    // Set for links scraped off a page (GenericVideoFetcher) whose host checks that a download
    // request's Referer matches the page that linked it — null wherever that doesn't apply.
    val referer: String? = null,
    // Carries a signed-in session cookie (from the shared, app-wide WebView CookieManager) for
    // sites that only serve their video to the same session that's logged in — null if none.
    val cookie: String? = null,
    // True for a YouTube DASH video-only stream (no audio track of its own) — the resolutions
    // beyond what "progressive" (video+audio already combined) offers only exist this way.
    // Downloading one of these needs muxing with a separate audio stream via ffmpeg afterward.
    val needsAudioMux: Boolean = false,
    // A live stream's only playable source is its HLS manifest (an ever-growing playlist of
    // short segments, not a fixed-size file) — ChunkedHttpDataSource's ranged re-chunking assumes
    // a known, final length and has no business touching this; the player needs Media3's own
    // HlsMediaSource instead. See buildMediaSource/YoutubeStreamFetcher's own comments.
    val isHls: Boolean = false
)

data class RelatedVideo(
    val url: String,
    val title: String,
    val thumbnailUrl: String?,
    val durationSeconds: Long
)

data class FetchedStream(
    val title: String,
    val thumbnailUrl: String?,
    val durationSeconds: Long,
    val sourceUrl: String,
    /** Highest resolution first. More than one entry only for YouTube — other sources have exactly one (or zero). */
    val videoOptions: List<MediaOption>,
    val audioOption: MediaOption?,
    /** "Up next" — tapping one in Watch swaps playback to it in the same window. Empty for non-YouTube links. */
    val relatedVideos: List<RelatedVideo> = emptyList()
) {
    /** The single best video option — what non-YouTube sources always have, and what YouTube's own "best" was before quality selection existed. */
    val videoOption: MediaOption? get() = videoOptions.firstOrNull()
}

/**
 * Looks up a pasted YouTube link and collects every downloadable video quality, plus the best
 * audio-only stream. YouTube's "progressive" streams (video+audio already muxed, no ffmpeg
 * needed) are capped at a fairly low resolution — genuinely higher quality (1080p and up) only
 * exists as video-only DASH streams, which [MediaOption.needsAudioMux] flags so the caller knows
 * to mux one of those with [FetchedStream.audioOption] via ffmpeg after downloading both.
 */
object YoutubeStreamFetcher {

    suspend fun fetch(rawUrl: String): Result<FetchedStream> = withContext(Dispatchers.IO) {
        runCatching {
            val url = rawUrl.trim()
            val info = StreamInfo.getInfo(url)
            // Once OkHttpNewPipeDownloader signs in to fetch this video's metadata, the
            // googlevideo.com URLs that response hands back are themselves tied to that signed-in
            // session — ExoPlayer fetching them with no cookie at all (the previous behavior; a
            // YouTube MediaOption never carried one) is exactly what surfaced as a 403 partway
            // into playback once sign-in started actually working. null when never signed in, in
            // which case this is a no-op exactly like before.
            val youtubeCookie = runCatching { CookieManager.getInstance().getCookie("https://www.youtube.com") }
                .getOrNull()?.takeIf { it.isNotBlank() }

            // A live broadcast (news channels, sports, 24x7 streams) has no fixed-size video
            // file at all — only a continuously-updated HLS manifest. info.videoStreams/
            // videoOnlyStreams are meaningless here (empty, or stale VOD-style entries that
            // can't actually be played start-to-finish), which is exactly why one of these used
            // to sit on "Buffering…" forever: it was being fed through the same ranged-chunk
            // on-demand path real video-on-demand uses, against a source that isn't one.
            val liveTypes = setOf(StreamType.LIVE_STREAM, StreamType.AUDIO_LIVE_STREAM)
            if (info.streamType in liveTypes && !info.hlsUrl.isNullOrBlank()) {
                val liveOption = MediaOption(
                    streamUrl = info.hlsUrl,
                    fileExtension = "m3u8",
                    mimeType = "application/vnd.apple.mpegurl",
                    label = "Live",
                    isHls = true,
                    cookie = youtubeCookie
                )
                return@runCatching FetchedStream(
                    title = info.name.ifBlank { "Untitled" },
                    thumbnailUrl = info.thumbnails.maxByOrNull { it.height }?.url,
                    durationSeconds = info.duration,
                    sourceUrl = url,
                    videoOptions = listOf(liveOption),
                    audioOption = null,
                    relatedVideos = info.relatedItems.orEmpty()
                        .filterIsInstance<StreamInfoItem>()
                        .filter { !it.url.isNullOrBlank() }
                        .map {
                            RelatedVideo(
                                url = it.url,
                                title = it.name.ifBlank { "Untitled" },
                                thumbnailUrl = it.thumbnails.maxByOrNull { thumb -> thumb.height }?.url,
                                durationSeconds = it.duration
                            )
                        }
                )
            }

            val progressive = info.videoStreams
                .filter { !it.url.isNullOrBlank() }
                .map { toVideoOption(it.url!!, it.format?.suffix, it.format?.mimeType, it.resolution, needsAudioMux = false, cookie = youtubeCookie) }
            val videoOnly = info.videoOnlyStreams
                .filter { !it.url.isNullOrBlank() }
                .map { toVideoOption(it.url!!, it.format?.suffix, it.format?.mimeType, it.resolution, needsAudioMux = true, cookie = youtubeCookie) }

            // One entry per distinct resolution, highest first — preferring the progressive
            // stream at that resolution when both exist, since it needs no muxing afterward.
            val videoOptions = (progressive + videoOnly)
                .groupBy { resolutionRank(it.label) }
                .toSortedMap(compareByDescending { it })
                .values
                .map { atThisResolution -> atThisResolution.firstOrNull { !it.needsAudioMux } ?: atThisResolution.first() }

            // YouTube's own multi-language dubs show up here as extra audio-only tracks tagged
            // DUBBED/DESCRIPTIVE/SECONDARY — picking by bitrate alone could land on one of those
            // instead of the video's own original-language track whenever a dub happened to be
            // encoded at a higher bitrate. A video with no alternate tracks tags everything (or
            // nothing) ORIGINAL, so this filter is a no-op there.
            val audioStreams = info.audioStreams.filter { !it.url.isNullOrBlank() }
            val original = audioStreams.filter { it.audioTrackType == null || it.audioTrackType == AudioTrackType.ORIGINAL }
            val bestAudio = (original.ifEmpty { audioStreams })
                .maxByOrNull { it.averageBitrate }
                ?.let {
                    MediaOption(
                        streamUrl = it.url!!,
                        fileExtension = it.format?.suffix ?: "m4a",
                        mimeType = it.format?.mimeType ?: "audio/mp4",
                        label = if (it.averageBitrate > 0) "${it.averageBitrate} kbps" else "Audio",
                        cookie = youtubeCookie
                    )
                }

            val relatedVideos = info.relatedItems
                .orEmpty()
                .filterIsInstance<StreamInfoItem>()
                .filter { !it.url.isNullOrBlank() }
                .map {
                    RelatedVideo(
                        url = it.url,
                        title = it.name.ifBlank { "Untitled" },
                        thumbnailUrl = it.thumbnails.maxByOrNull { thumb -> thumb.height }?.url,
                        durationSeconds = it.duration
                    )
                }

            FetchedStream(
                title = info.name.ifBlank { "Untitled" },
                thumbnailUrl = info.thumbnails.maxByOrNull { it.height }?.url,
                durationSeconds = info.duration,
                sourceUrl = url,
                videoOptions = videoOptions,
                audioOption = bestAudio,
                relatedVideos = relatedVideos
            )
        }
    }

    private fun toVideoOption(streamUrl: String, suffix: String?, mimeType: String?, resolution: String?, needsAudioMux: Boolean, cookie: String?) = MediaOption(
        streamUrl = streamUrl,
        fileExtension = suffix ?: "mp4",
        mimeType = mimeType ?: "video/mp4",
        label = resolution ?: "Video",
        needsAudioMux = needsAudioMux,
        cookie = cookie
    )

    private fun resolutionRank(resolution: String?): Int =
        resolution?.takeWhile { it.isDigit() }?.toIntOrNull() ?: 0
}
