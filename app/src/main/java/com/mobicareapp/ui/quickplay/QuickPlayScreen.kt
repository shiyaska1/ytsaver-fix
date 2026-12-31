package com.mobicareapp.ui.quickplay

import android.content.Context
import android.view.ViewGroup
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import androidx.compose.material3.Button
import androidx.compose.material3.Checkbox
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.media3.common.MediaItem
import androidx.media3.datasource.DefaultHttpDataSource
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.source.MediaSource
import androidx.media3.exoplayer.source.MergingMediaSource
import androidx.media3.exoplayer.source.ProgressiveMediaSource
import androidx.media3.ui.PlayerView
import com.mobicareapp.data.MediaType
import com.mobicareapp.download.DownloadService
import com.mobicareapp.download.HighQualityMuxDownloader
import com.mobicareapp.extract.BROWSER_USER_AGENT
import com.mobicareapp.extract.DirectLinkFetcher
import com.mobicareapp.extract.FetchedStream
import com.mobicareapp.extract.GenericVideoFetcher
import com.mobicareapp.extract.MediaOption
import com.mobicareapp.extract.YoutubeStreamFetcher
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

private sealed class QuickPlayState {
    data object Loading : QuickPlayState()
    /** [audioOption] is set only when [videoOption] is a video-only DASH stream that needs a separately-fetched audio track to have sound. */
    data class Ready(val stream: FetchedStream, val videoOption: MediaOption, val audioOption: MediaOption?) : QuickPlayState()
    data class Error(val message: String) : QuickPlayState()
}

/**
 * Opened straight from a share ("Share" from YouTube or a browser, picking this app) instead of
 * the normal paste-a-link-then-pick-a-quality-then-wait-for-a-download flow: the video starts
 * playing from its own googlevideo/CDN URL(s) immediately, with no download to wait on at all.
 *
 * Many YouTube videos have no "progressive" (video+audio already combined) stream at all anymore
 * — only separate video-only and audio-only DASH tracks exist, which the Save tab's own download
 * path has to mux together with ffmpeg afterward. Refusing to play those here at all (as this
 * screen first did) meant most videos just showed an error instead of playing. Instead, when
 * there's no progressive option, ExoPlayer streams the video-only and audio-only URLs
 * side by side with [MergingMediaSource], which keeps them in sync live — no download, no
 * muxing, no waiting, same as it would for a progressive stream.
 *
 * Saving to the device is a separate opt-in (default off): a progressive pick saves through the
 * same [DownloadService] queue every other save in the app uses, while a video-only pick saves
 * through [HighQualityMuxDownloader] (the Save tab's own "Merging…" path) instead, since that's
 * the one that actually knows how to produce a single saved MP4 from two separate streams.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun QuickPlayScreen(rawUrl: String, onClose: () -> Unit) {
    val appContext = LocalContext.current.applicationContext
    val scope = rememberCoroutineScope()
    var state by remember(rawUrl) { mutableStateOf<QuickPlayState>(QuickPlayState.Loading) }
    var saveTicked by remember { mutableStateOf(false) }
    var muxJob by remember { mutableStateOf<Job?>(null) }

    LaunchedEffect(rawUrl) {
        val result = if (DirectLinkFetcher.looksLikeYoutubeUrl(rawUrl)) {
            YoutubeStreamFetcher.fetch(rawUrl)
        } else {
            DirectLinkFetcher.fetch(rawUrl).recoverCatching { GenericVideoFetcher.fetch(rawUrl).getOrThrow() }
        }
        state = result.fold(
            onSuccess = { stream ->
                val progressive = stream.videoOptions.firstOrNull { !it.needsAudioMux }
                when {
                    progressive != null -> QuickPlayState.Ready(stream, progressive, null)
                    stream.videoOptions.isNotEmpty() && stream.audioOption != null ->
                        QuickPlayState.Ready(stream, stream.videoOptions.first(), stream.audioOption)
                    else -> QuickPlayState.Error("Couldn't find a playable video for that link.")
                }
            },
            onFailure = { e -> QuickPlayState.Error(e.message ?: "Couldn't read that link.") }
        )
    }

    fun stopAnySave() {
        if (muxJob != null) muxJob?.cancel() else DownloadService.cancelCurrent()
    }

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text((state as? QuickPlayState.Ready)?.stream?.title ?: "Watch") },
                navigationIcon = {
                    IconButton(onClick = onClose) { Icon(Icons.Default.Close, contentDescription = "Close") }
                }
            )
        }
    ) { padding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(padding)
                .padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp)
        ) {
            when (val s = state) {
                is QuickPlayState.Loading -> {
                    Box(modifier = Modifier.fillMaxWidth().aspectRatio(16f / 9f), contentAlignment = Alignment.Center) {
                        CircularProgressIndicator()
                    }
                }
                is QuickPlayState.Error -> {
                    Text(s.message, color = MaterialTheme.colorScheme.error)
                    Button(onClick = onClose) { Text("Close") }
                }
                is QuickPlayState.Ready -> {
                    StreamingPlayer(videoOption = s.videoOption, audioOption = s.audioOption)

                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Checkbox(
                            checked = saveTicked,
                            onCheckedChange = { checked ->
                                saveTicked = checked
                                if (checked) {
                                    if (s.audioOption != null) {
                                        muxJob = scope.launch {
                                            HighQualityMuxDownloader.downloadAndMux(
                                                context = appContext,
                                                videoOption = s.videoOption,
                                                audioOption = s.audioOption,
                                                caption = s.stream.title,
                                                sourceUrl = s.stream.sourceUrl,
                                                thumbnailUrl = s.stream.thumbnailUrl,
                                                durationSeconds = s.stream.durationSeconds
                                            )
                                        }
                                    } else {
                                        DownloadService.start(
                                            context = appContext,
                                            caption = s.stream.title,
                                            sourceUrl = s.stream.sourceUrl,
                                            streamUrl = s.videoOption.streamUrl,
                                            type = MediaType.VIDEO,
                                            fileExtension = s.videoOption.fileExtension,
                                            mimeType = s.videoOption.mimeType,
                                            thumbnailUrl = s.stream.thumbnailUrl,
                                            durationSeconds = s.stream.durationSeconds,
                                            cookie = s.videoOption.cookie,
                                            referer = s.videoOption.referer
                                        )
                                    }
                                } else {
                                    // Unticking mid-save stops it the same way the Save tab's own Cancel does.
                                    stopAnySave()
                                    muxJob = null
                                }
                            }
                        )
                        Text("Save to my device")
                    }

                    Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                        // Leaves whatever is playing/saving running (a save in progress keeps going in the
                        // background queue) and just closes this screen — for "I'll finish this later".
                        OutlinedButton(onClick = onClose, modifier = Modifier.weight(1f)) { Text("Watch later") }
                        // Stops playback AND any save this screen started, so nothing is left behind.
                        Button(
                            onClick = {
                                if (saveTicked) stopAnySave()
                                onClose()
                            },
                            modifier = Modifier.weight(1f)
                        ) { Text("Cancel") }
                    }
                }
            }
        }
    }
}

private fun buildMediaSource(context: Context, option: MediaOption): MediaSource {
    val headers = buildMap {
        option.referer?.let { put("Referer", it) }
        option.cookie?.let { put("Cookie", it) }
    }
    val dataSourceFactory = DefaultHttpDataSource.Factory()
        .setUserAgent(BROWSER_USER_AGENT)
        .setDefaultRequestProperties(headers)
    return ProgressiveMediaSource.Factory(dataSourceFactory)
        .createMediaSource(MediaItem.fromUri(option.streamUrl))
}

@Composable
private fun StreamingPlayer(videoOption: MediaOption, audioOption: MediaOption?) {
    val context = LocalContext.current
    val player = remember(videoOption.streamUrl, audioOption?.streamUrl) {
        val videoSource = buildMediaSource(context, videoOption)
        // A video-only DASH stream has no audio track at all — merge in the separate audio-only
        // stream so playback has sound, same picture ExoPlayer would build from a DASH manifest,
        // just assembled by hand here since these two URLs come from NewPipeExtractor separately.
        val mediaSource = if (audioOption != null) MergingMediaSource(videoSource, buildMediaSource(context, audioOption)) else videoSource

        ExoPlayer.Builder(context).build().apply {
            setMediaSource(mediaSource)
            playWhenReady = true
            prepare()
        }
    }

    DisposableEffect(player) {
        onDispose { player.release() }
    }

    AndroidView(
        modifier = Modifier.fillMaxWidth().aspectRatio(16f / 9f),
        factory = {
            PlayerView(context).apply {
                layoutParams = ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
                useController = true
                this.player = player
            }
        }
    )
}
