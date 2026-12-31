package com.mobicareapp.ui.quickplay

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
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.media3.common.MediaItem
import androidx.media3.datasource.DefaultHttpDataSource
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.ui.PlayerView
import com.mobicareapp.data.MediaType
import com.mobicareapp.download.DownloadService
import com.mobicareapp.extract.BROWSER_USER_AGENT
import com.mobicareapp.extract.DirectLinkFetcher
import com.mobicareapp.extract.FetchedStream
import com.mobicareapp.extract.GenericVideoFetcher
import com.mobicareapp.extract.MediaOption
import com.mobicareapp.extract.YoutubeStreamFetcher

private sealed class QuickPlayState {
    data object Loading : QuickPlayState()
    data class Ready(val stream: FetchedStream, val playOption: MediaOption) : QuickPlayState()
    data class Error(val message: String) : QuickPlayState()
}

/**
 * Opened straight from a share ("Share" from YouTube or a browser, picking this app) instead of
 * the normal paste-a-link-then-pick-a-quality-then-wait-for-a-download flow: the video starts
 * playing from its own googlevideo/CDN URL immediately, with no download to wait on at all.
 * Saving to the device is a separate opt-in (default off) that runs through the same
 * [DownloadService] queue every other save in the app uses, started only if the checkbox is
 * ticked, while watching continues unaffected either way.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun QuickPlayScreen(rawUrl: String, onClose: () -> Unit) {
    val appContext = LocalContext.current.applicationContext
    var state by remember(rawUrl) { mutableStateOf<QuickPlayState>(QuickPlayState.Loading) }
    var saveTicked by remember { mutableStateOf(false) }

    LaunchedEffect(rawUrl) {
        val result = if (DirectLinkFetcher.looksLikeYoutubeUrl(rawUrl)) {
            YoutubeStreamFetcher.fetch(rawUrl)
        } else {
            DirectLinkFetcher.fetch(rawUrl).recoverCatching { GenericVideoFetcher.fetch(rawUrl).getOrThrow() }
        }
        state = result.fold(
            onSuccess = { stream ->
                // A progressive stream (video+audio already combined) plays immediately with
                // sound; a video-only DASH stream needs ffmpeg-muxing with a separate audio
                // download first, which defeats the whole point of watching right away — so
                // instant play only ever uses a progressive option, never one that needs muxing.
                val playable = stream.videoOptions.firstOrNull { !it.needsAudioMux }
                if (playable != null) QuickPlayState.Ready(stream, playable)
                else QuickPlayState.Error("No instantly-playable quality for this link (only higher qualities that need extra processing) — use Save from the Save tab instead.")
            },
            onFailure = { e -> QuickPlayState.Error(e.message ?: "Couldn't read that link.") }
        )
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
                    StreamingPlayer(option = s.playOption)

                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Checkbox(
                            checked = saveTicked,
                            onCheckedChange = { checked ->
                                saveTicked = checked
                                if (checked) {
                                    DownloadService.start(
                                        context = appContext,
                                        caption = s.stream.title,
                                        sourceUrl = s.stream.sourceUrl,
                                        streamUrl = s.playOption.streamUrl,
                                        type = MediaType.VIDEO,
                                        fileExtension = s.playOption.fileExtension,
                                        mimeType = s.playOption.mimeType,
                                        thumbnailUrl = s.stream.thumbnailUrl,
                                        durationSeconds = s.stream.durationSeconds,
                                        cookie = s.playOption.cookie,
                                        referer = s.playOption.referer
                                    )
                                } else {
                                    // Unticking mid-save stops it the same way the Save tab's own Cancel does.
                                    DownloadService.cancelCurrent()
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
                                if (saveTicked) DownloadService.cancelCurrent()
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

@Composable
private fun StreamingPlayer(option: MediaOption) {
    val context = LocalContext.current
    val player = remember(option.streamUrl) {
        val headers = buildMap {
            option.referer?.let { put("Referer", it) }
            option.cookie?.let { put("Cookie", it) }
        }
        val httpDataSourceFactory = DefaultHttpDataSource.Factory()
            .setUserAgent(BROWSER_USER_AGENT)
            .setDefaultRequestProperties(headers)
        ExoPlayer.Builder(context)
            .setMediaSourceFactory(DefaultMediaSourceFactory(context).setDataSourceFactory(httpDataSourceFactory))
            .build()
            .apply {
                setMediaItem(MediaItem.fromUri(option.streamUrl))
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
