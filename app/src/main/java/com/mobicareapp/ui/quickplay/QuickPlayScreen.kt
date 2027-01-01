package com.mobicareapp.ui.quickplay

import android.app.Activity
import androidx.activity.compose.BackHandler
import android.content.Context
import android.content.ContextWrapper
import android.content.res.Configuration
import android.view.ViewGroup
import android.view.WindowManager
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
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
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.VideoSize
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DefaultHttpDataSource
import androidx.media3.exoplayer.DefaultLoadControl
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.hls.HlsMediaSource
import androidx.media3.exoplayer.source.MediaSource
import androidx.media3.exoplayer.source.MergingMediaSource
import androidx.media3.exoplayer.source.ProgressiveMediaSource
import androidx.media3.ui.AspectRatioFrameLayout
import androidx.media3.ui.PlayerView
import coil.compose.AsyncImage
import com.mobicareapp.applock.AppLockManager
import com.mobicareapp.data.MediaType
import com.mobicareapp.download.DownloadService
import com.mobicareapp.download.HighQualityMuxDownloader
import com.mobicareapp.extract.BROWSER_USER_AGENT
import com.mobicareapp.extract.DirectLinkFetcher
import com.mobicareapp.extract.FetchedStream
import com.mobicareapp.extract.GenericVideoFetcher
import com.mobicareapp.extract.MediaOption
import com.mobicareapp.extract.RelatedVideo
import com.mobicareapp.extract.YoutubeStreamFetcher
import com.mobicareapp.quickplay.WatchLaterStore
import com.mobicareapp.ui.browser.SignInWebViewDialog
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

private sealed class QuickPlayState {
    data object Loading : QuickPlayState()
    /** [audioOption] is set only when [videoOption] is a video-only DASH stream that needs a separately-fetched audio track to have sound. */
    data class Ready(val stream: FetchedStream, val videoOption: MediaOption, val audioOption: MediaOption?) : QuickPlayState()
    data class Error(val message: String) : QuickPlayState()
}

/**
 * Opened straight from a share ("Share" from YouTube or a browser, picking this app), or from the
 * Library's Watch Later row, instead of the normal paste-a-link-then-pick-a-quality-then-wait flow:
 * the video starts playing from its own CDN URL(s) immediately, with no download to wait on.
 *
 * Many YouTube videos have no "progressive" (video+audio combined) stream at all anymore — only
 * separate video-only and audio-only DASH tracks. ExoPlayer streams both side by side with
 * [MergingMediaSource], kept in sync live — no download, no ffmpeg muxing, no extra wait.
 *
 * "Save to my device" (default off) is the only way anything is written to storage: a progressive
 * pick saves through [DownloadService]; a video-only pick saves through [HighQualityMuxDownloader]
 * (the only path that knows how to combine two separate streams into one saved file). Watching
 * itself never touches disk — ExoPlayer only buffers in memory, released the moment this screen
 * closes.
 *
 * "Watch later" doesn't save the video either — it records just the link, title, thumbnail and
 * the exact position played to in [WatchLaterStore], shown in the Library. Resuming it re-opens
 * this same screen, re-resolves the link (a googlevideo.com URL is signed and expires, so the old
 * one can't just be replayed) and seeks straight to that position once ready.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun QuickPlayScreen(rawUrl: String, resumePositionMs: Long = 0, onClose: () -> Unit) {
    val appContext = LocalContext.current.applicationContext
    val scope = rememberCoroutineScope()
    // Tapping a related video below the player (see the "Up next" row) swaps this instead of
    // closing and re-opening the screen — same window, same pattern as YouTube's own "next video
    // plays here" behavior, stopping whatever was playing before.
    var currentUrl by remember(rawUrl) { mutableStateOf(rawUrl) }
    // Every video tapped from the "Up next" row pushes the one being left here, so there's a way
    // back to it (and from there, further back) instead of being stuck on whatever's playing now.
    val backStack = remember(rawUrl) { mutableStateListOf<String>() }
    // "Complete the playlist, one by one" meant one FIXED list, not a new one every time: reading
    // whatever related list the newly-playing video came with (YoutubeStreamFetcher fetches a
    // fresh one per video) made the very first auto-advance already jump onto a different
    // playlist, since the next video's own related videos are rarely the same set as the first
    // video's. Captured once, from the first video actually shared in, and consumed one at a time;
    // only once the whole thing is used up does a fresh chain start from whatever's playing then.
    val playlistQueue = remember(rawUrl) { mutableStateListOf<RelatedVideo>() }
    var playlistIndex by remember(rawUrl) { mutableStateOf(0) }
    var state by remember(currentUrl) { mutableStateOf<QuickPlayState>(QuickPlayState.Loading) }
    var saveTicked by remember(currentUrl) { mutableStateOf(false) }
    var muxJob by remember { mutableStateOf<Job?>(null) }
    var player by remember { mutableStateOf<ExoPlayer?>(null) }
    // Bumped to re-run the fetch below without changing currentUrl — used after the user signs in
    // (see needsYoutubeSignIn/SignInWebViewDialog) since YouTube's "confirm you're not a bot" gate
    // only ever clears once a request actually carries a signed-in session cookie.
    var retryTrigger by remember(currentUrl) { mutableStateOf(0) }
    var showYoutubeSignIn by remember { mutableStateOf(false) }
    // "I waited a long time but nothing played, why?" — resolving the link itself (looking up the
    // video's real stream URLs) can take a while on a slow connection with nothing on screen
    // saying so beyond a bare spinner. This counts the wait out loud.
    var loadingSeconds by remember(currentUrl) { mutableStateOf(0) }
    LaunchedEffect(currentUrl, state) {
        if (state is QuickPlayState.Loading) {
            loadingSeconds = 0
            while (true) {
                delay(1000)
                loadingSeconds++
            }
        }
    }

    // Without this, backgrounding the app (switching to YouTube to tap Share, taking a call,
    // just the screen timing out) re-locks the whole app the moment it comes back — which swaps
    // this screen out for the lock screen, disposing the player underneath it and killing both
    // audio and video. That's exactly what made "share a link and it just starts playing" feel
    // broken, and it's the same reason playback couldn't keep going in the background. Holding
    // the lock open for as long as Watch is on screen (same pattern the canvas editor already
    // uses for its own unsaved state) fixes both: the lock screen never covers this one, and
    // playback survives being backgrounded and brought back.
    DisposableEffect(Unit) {
        AppLockManager.acquireLockHold()
        onDispose { AppLockManager.releaseLockHold() }
    }

    // Without this, Android's own screen-timeout turns the display off mid-video exactly like it
    // would on any other idle screen — same FLAG_KEEP_SCREEN_ON the saved-media PlayerScreen
    // already sets for the same reason, cleared again once Watch closes so it doesn't keep the
    // whole app awake afterward.
    val activity = LocalContext.current.findActivity()
    DisposableEffect(activity) {
        activity?.window?.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        onDispose { activity?.window?.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON) }
    }

    LaunchedEffect(currentUrl, retryTrigger) {
        val result = if (DirectLinkFetcher.looksLikeYoutubeUrl(currentUrl)) {
            YoutubeStreamFetcher.fetch(currentUrl)
        } else {
            DirectLinkFetcher.fetch(currentUrl).recoverCatching { GenericVideoFetcher.fetch(currentUrl).getOrThrow() }
        }
        state = result.fold(
            onSuccess = { stream ->
                val progressive = stream.videoOptions.firstOrNull { !it.needsAudioMux }
                when {
                    progressive != null -> QuickPlayState.Ready(stream, progressive, null)
                    stream.videoOptions.isNotEmpty() && stream.audioOption != null ->
                        // Not just the highest resolution on offer — see DecoderCapability's own
                        // comment for the real device crash (a 4K VP9 stream this phone's
                        // hardware decoder outright refused to initialize) that this guards.
                        QuickPlayState.Ready(stream, DecoderCapability.pickSupported(stream.videoOptions), stream.audioOption)
                    else -> QuickPlayState.Error("Couldn't find a playable video for that link.")
                }
            },
            onFailure = { e -> QuickPlayState.Error(e.message ?: "Couldn't read that link.") }
        )
        val ready = state as? QuickPlayState.Ready
        if (ready != null && currentUrl == rawUrl && playlistQueue.isEmpty()) {
            playlistQueue.addAll(ready.stream.relatedVideos)
        }
    }

    fun stopAnySave() {
        if (muxJob != null) {
            muxJob?.cancel()
            DownloadService.clearProgress()
        } else {
            DownloadService.cancelCurrent()
        }
    }

    fun saveForLater(s: QuickPlayState.Ready) {
        WatchLaterStore.save(
            context = appContext,
            url = currentUrl,
            title = s.stream.title,
            thumbnailUrl = s.stream.thumbnailUrl,
            positionMs = player?.currentPosition ?: resumePositionMs,
            durationSeconds = s.stream.durationSeconds
        )
    }

    fun playRelated(url: String) {
        stopAnySave()
        muxJob = null
        saveTicked = false
        backStack.add(currentUrl)
        currentUrl = url
    }

    // "Play one by one, automatically" - once a video finishes, move to the next not-yet-played
    // item of the FIXED playlist captured from the first shared video (see playlistQueue above),
    // not a freshly-fetched related list for whatever just finished. Only once that whole list is
    // used up does a new chain start, from the last video's own related videos.
    fun playNextInQueue() {
        if (playlistIndex < playlistQueue.size) {
            val next = playlistQueue[playlistIndex]
            playlistIndex++
            playRelated(next.url)
            return
        }
        val ready = state as? QuickPlayState.Ready ?: return
        val fresh = ready.stream.relatedVideos
        if (fresh.isEmpty()) return
        playlistQueue.clear()
        playlistQueue.addAll(fresh)
        playlistIndex = 1
        playRelated(fresh.first().url)
    }

    fun goBack() {
        val previous = backStack.removeLastOrNull() ?: return
        stopAnySave()
        muxJob = null
        saveTicked = false
        currentUrl = previous
    }

    // Lets the phone's own back gesture/button step back through the related-video chain first,
    // the same thing the visible "Back to previous video" row (below the player) does — only
    // closing Watch outright once there's nothing left to step back to.
    BackHandler(enabled = backStack.isNotEmpty()) { goBack() }

    // googlevideo.com's signed stream URLs can stop working partway through playback - most
    // often the phone's mobile-network IP changing mid-session (routine on LTE/5G NAT pools),
    // which invalidates a URL that was only ever valid for the IP that first requested it: a
    // real video starts playing fine, then ERROR_CODE_IO_BAD_HTTP_STATUS (403) a few seconds to
    // a minute in, and every later tap of Play just retries that same now-dead URL and fails
    // again immediately. Retrying the same URL can never work once this has happened - the only
    // fix is asking YouTube for a fresh one and resuming where it left off. Capped at 2 automatic
    // attempts per video so a genuinely persistent failure still reaches the user instead of
    // silently retrying forever.
    var httpErrorRetryCount by remember(currentUrl) { mutableStateOf(0) }
    var midStreamResumePositionMs by remember(currentUrl) { mutableStateOf(0L) }
    fun handleStreamUrlExpired(positionMs: Long): Boolean {
        if (httpErrorRetryCount >= 2) return false
        httpErrorRetryCount++
        midStreamResumePositionMs = positionMs
        retryTrigger++
        return true
    }

    // The saved resume point only makes sense for the link Watch was actually opened on — once
    // "Up next" swaps to a different video, it starts from the beginning like any other tap would.
    val effectiveResumePositionMs = when {
        midStreamResumePositionMs > 0 -> midStreamResumePositionMs
        currentUrl == rawUrl -> resumePositionMs
        else -> 0L
    }

    // The same device this was built for can hardware-decode this exact video at a lower
    // resolution just fine — DecoderCapability's own pick was only ever a best guess from a
    // resolution label and a container-type assumption, not a guarantee. Rather than leave the
    // user on a dead "Playback stopped" screen when that guess was wrong, drop one quality level
    // and try again automatically; only show the error once there is truly nothing lower left.
    fun downgradeVideoQuality() {
        val ready = state as? QuickPlayState.Ready ?: return
        val currentIndex = ready.stream.videoOptions.indexOf(ready.videoOption)
        val lower = if (currentIndex in ready.stream.videoOptions.indices) {
            ready.stream.videoOptions.drop(currentIndex + 1).firstOrNull()
        } else {
            null
        }
        state = if (lower != null) {
            QuickPlayState.Ready(ready.stream, lower, if (lower.needsAudioMux) ready.stream.audioOption else null)
        } else {
            QuickPlayState.Error("This video's decoder failed to initialize at every available quality.")
        }
    }

    // YouTube occasionally decides an IP looks like a bot and demands a signed-in session before
    // it will serve anything at all (NewPipeExtractor's own LOGIN_REQUIRED message, unrelated to
    // this app's own sign-in for other sites) — the one case an anonymous fetch genuinely cannot
    // work around, so offer the one thing that can: signing in to youtube.com in a real WebView,
    // whose cookie OkHttpNewPipeDownloader then carries on every later extractor request.
    fun needsYoutubeSignIn(message: String) =
        message.contains("LOGIN_REQUIRED", ignoreCase = true) || message.contains("not a bot", ignoreCase = true)

    if (showYoutubeSignIn) {
        SignInWebViewDialog(url = "https://www.youtube.com", onDismiss = {
            showYoutubeSignIn = false
            retryTrigger++
        })
    }

    val isLandscape = LocalConfiguration.current.orientation == Configuration.ORIENTATION_LANDSCAPE

    if (isLandscape) {
        // Rotating to landscape is the "maximize"/fullscreen gesture here — the top bar and the
        // save/watch-later/cancel row below it only ate into the video's own space with nothing
        // to show for it once there's no portrait layout to return to with a tap. Close still
        // works, just as a small floating button over the video instead of in a bar that isn't
        // there anymore.
        Box(modifier = Modifier.fillMaxSize().background(Color.Black)) {
            when (val s = state) {
                is QuickPlayState.Ready -> {
                    Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                        StreamingPlayer(
                            videoOption = s.videoOption,
                            audioOption = s.audioOption,
                            resumePositionMs = effectiveResumePositionMs,
                            fillAvailableSpace = true,
                            onPlayerReady = { player = it },
                            onDecoderInitFailed = { downgradeVideoQuality() },
                            onStreamUrlExpired = { pos -> handleStreamUrlExpired(pos) },
                            onEnded = { playNextInQueue() }
                        )
                    }
                }
                is QuickPlayState.Loading -> {
                    Column(modifier = Modifier.align(Alignment.Center), horizontalAlignment = Alignment.CenterHorizontally) {
                        CircularProgressIndicator(color = Color.White)
                        Spacer(modifier = Modifier.height(8.dp))
                        Text("Finding this video… ${loadingSeconds}s", color = Color.White)
                    }
                }
                is QuickPlayState.Error -> {
                    Column(modifier = Modifier.align(Alignment.Center).padding(16.dp), horizontalAlignment = Alignment.CenterHorizontally) {
                        Text(s.message, color = MaterialTheme.colorScheme.error)
                        if (needsYoutubeSignIn(s.message)) {
                            Spacer(modifier = Modifier.height(8.dp))
                            Button(onClick = { showYoutubeSignIn = true }) { Text("Sign in to YouTube") }
                        }
                    }
                }
            }
            IconButton(
                onClick = onClose,
                modifier = Modifier
                    .align(Alignment.TopEnd)
                    .padding(12.dp)
                    .background(Color.Black.copy(alpha = 0.5f), shape = CircleShape)
            ) {
                Icon(Icons.Default.Close, contentDescription = "Close", tint = Color.White)
            }
        }
        return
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
                .padding(16.dp)
                .verticalScroll(rememberScrollState()),
            verticalArrangement = Arrangement.spacedBy(16.dp)
        ) {
            when (val s = state) {
                is QuickPlayState.Loading -> {
                    Box(modifier = Modifier.fillMaxWidth().aspectRatio(16f / 9f), contentAlignment = Alignment.Center) {
                        Column(horizontalAlignment = Alignment.CenterHorizontally) {
                            CircularProgressIndicator()
                            Spacer(modifier = Modifier.height(8.dp))
                            Text("Finding this video… ${loadingSeconds}s")
                        }
                    }
                }
                is QuickPlayState.Error -> {
                    Text(s.message, color = MaterialTheme.colorScheme.error)
                    if (needsYoutubeSignIn(s.message)) {
                        Button(onClick = { showYoutubeSignIn = true }) { Text("Sign in to YouTube") }
                    }
                    Button(onClick = onClose) { Text("Close") }
                }
                is QuickPlayState.Ready -> {
                    StreamingPlayer(
                        videoOption = s.videoOption,
                        audioOption = s.audioOption,
                        resumePositionMs = effectiveResumePositionMs,
                        onPlayerReady = { player = it },
                        onDecoderInitFailed = { downgradeVideoQuality() },
                        onStreamUrlExpired = { pos -> handleStreamUrlExpired(pos) },
                        onEnded = { playNextInQueue() }
                    )

                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Checkbox(
                            checked = saveTicked,
                            onCheckedChange = { checked ->
                                saveTicked = checked
                                if (checked) {
                                    if (s.audioOption != null) {
                                        // Reported right away (0/0, indeterminate) rather than waiting for the
                                        // first real byte count — otherwise ticking this looked like nothing
                                        // happened until the whole mux finished, with no sign it had even started.
                                        DownloadService.reportExternalProgress(s.stream.title, 0, 0)
                                        muxJob = scope.launch {
                                            DownloadService.setExternalCancelHandler { muxJob?.cancel() }
                                            try {
                                                val result = HighQualityMuxDownloader.downloadAndMux(
                                                    context = appContext,
                                                    videoOption = s.videoOption,
                                                    audioOption = s.audioOption,
                                                    caption = s.stream.title,
                                                    sourceUrl = s.stream.sourceUrl,
                                                    thumbnailUrl = s.stream.thumbnailUrl,
                                                    durationSeconds = s.stream.durationSeconds,
                                                    onProgress = { done, total -> DownloadService.reportExternalProgress(s.stream.title, done, total) }
                                                )
                                                result.fold(
                                                    onSuccess = { saved -> DownloadService.reportExternalProgress(s.stream.title, 1, 1, done = true, savedMedia = saved) },
                                                    onFailure = { e -> DownloadService.reportExternalProgress(s.stream.title, 0, 0, done = true, error = e.message) }
                                                )
                                            } finally {
                                                DownloadService.setExternalCancelHandler(null)
                                            }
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
                        // Doesn't save the video — just the link and the exact position, shown in
                        // the Library, so there's nothing to wait for here either. A save already
                        // in progress keeps going in the background queue either way.
                        OutlinedButton(
                            onClick = {
                                saveForLater(s)
                                onClose()
                            },
                            modifier = Modifier.weight(1f)
                        ) { Text("Watch later") }
                        // Stops playback AND any save this screen started, so nothing is left behind.
                        Button(
                            onClick = {
                                if (saveTicked) stopAnySave()
                                onClose()
                            },
                            modifier = Modifier.weight(1f)
                        ) { Text("Cancel") }
                    }

                    // Only shown once "Up next" has actually been used to switch videos — the
                    // phone's own back button/gesture does the same thing (see BackHandler
                    // above), this is just a visible way to do it too.
                    if (backStack.isNotEmpty()) {
                        TextButton(onClick = { goBack() }) {
                            Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = null, modifier = Modifier.size(18.dp))
                            Spacer(modifier = Modifier.width(6.dp))
                            Text("Back to previous video")
                        }
                    }

                    // Shows what's left of the FIXED playlist (captured once from the first shared
                    // video), not this particular video's own related list - so it reads as one
                    // playlist actually being worked through, not a new strip every time.
                    val upNext = playlistQueue.drop(playlistIndex)
                    if (upNext.isNotEmpty()) {
                        UpNextRow(
                            related = upNext,
                            onSelect = { tapped ->
                                val tappedIndex = playlistQueue.indexOf(tapped)
                                if (tappedIndex >= 0) playlistIndex = tappedIndex + 1
                                playRelated(tapped.url)
                            }
                        )
                    } else if (s.stream.relatedVideos.isNotEmpty()) {
                        // The captured playlist is used up - same row, now drawing from this video's
                        // own related list, the same "start a new chain" fallback playNextInQueue uses.
                        UpNextRow(related = s.stream.relatedVideos, onSelect = { playRelated(it.url) })
                    }
                }
            }
        }
    }
}

/**
 * "Up next" — tapping one here stops whatever's playing and starts this one in the same window,
 * the same way YouTube's own related-videos strip works, instead of closing back out to Library.
 */
@Composable
private fun UpNextRow(related: List<RelatedVideo>, onSelect: (RelatedVideo) -> Unit) {
    Column {
        Text("Up next", style = MaterialTheme.typography.titleSmall)
        Spacer(modifier = Modifier.height(8.dp))
        LazyRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            items(related, key = { it.url }) { video ->
                Column(
                    modifier = Modifier
                        .width(160.dp)
                        .clickable { onSelect(video) }
                ) {
                    if (video.thumbnailUrl != null) {
                        AsyncImage(
                            model = video.thumbnailUrl,
                            contentDescription = null,
                            modifier = Modifier.fillMaxWidth().height(90.dp).clip(RoundedCornerShape(8.dp)),
                            contentScale = ContentScale.Crop
                        )
                    } else {
                        Box(
                            modifier = Modifier
                                .fillMaxWidth()
                                .height(90.dp)
                                .clip(RoundedCornerShape(8.dp))
                                .background(MaterialTheme.colorScheme.surfaceVariant)
                        )
                    }
                    Text(
                        video.title,
                        maxLines = 2,
                        style = MaterialTheme.typography.bodySmall,
                        modifier = Modifier.padding(top = 4.dp)
                    )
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
    val upstreamFactory = DefaultHttpDataSource.Factory()
        .setUserAgent(BROWSER_USER_AGENT)
        .setDefaultRequestProperties(headers)
    // A live broadcast's "video" is an ever-growing HLS manifest, not a fixed-size file —
    // ChunkedHttpDataSource's whole premise (probe a real total length, re-chunk toward it) has
    // no meaning here and is what made a live news channel sit on "Buffering…" forever: it was
    // being handed to ProgressiveMediaSource like an on-demand file. HlsMediaSource is Media3's
    // own purpose-built live-manifest player — no custom DataSource involved.
    if (option.isHls) {
        return HlsMediaSource.Factory(upstreamFactory)
            .createMediaSource(MediaItem.fromUri(option.streamUrl))
    }
    val dataSourceFactory = DataSource.Factory { ChunkedHttpDataSource(upstreamFactory) }
    return ProgressiveMediaSource.Factory(dataSourceFactory)
        .createMediaSource(MediaItem.fromUri(option.streamUrl))
}

@Composable
private fun StreamingPlayer(
    videoOption: MediaOption,
    audioOption: MediaOption?,
    resumePositionMs: Long,
    fillAvailableSpace: Boolean = false,
    onPlayerReady: (ExoPlayer) -> Unit,
    onDecoderInitFailed: () -> Unit = {},
    // Called on an HTTP-status playback failure (a googlevideo.com signed URL gone bad mid-
    // stream, most often a mobile-network IP change) with the position to resume from; returns
    // true when the caller has scheduled a fresh-URL refetch+resume (no visible error needed
    // here), false once its own retry budget is used up (then this falls back to showing the
    // error message like any other playback failure).
    onStreamUrlExpired: (Long) -> Boolean = { false },
    // STATE_ENDED only - never re-fires on a rebuffer/seek like STATE_READY does, so this can't
    // double-advance.
    onEnded: () -> Unit = {}
) {
    val context = LocalContext.current
    // 16:9 until the real video's own dimensions are known (onVideoSizeChanged, below) — a fixed
    // 16:9 box is what made every non-16:9 video (vertical shorts/reels especially) render tiny
    // and letterboxed instead of filling the space it actually has.
    var aspectRatio by remember { mutableFloatStateOf(16f / 9f) }
    val screenHeightDp = LocalConfiguration.current.screenHeightDp
    // PlayerView's own buffering spinner defaults to OFF, so a slow stream (first start, a seek,
    // a rebuffer on a weak connection) looked frozen — nothing on screen said whether the app was
    // doing anything at all. SHOW_BUFFERING_ALWAYS below handles the spinner; this is the "how
    // long have I been waiting" counter asked for on top of it.
    var isBuffering by remember { mutableStateOf(false) }
    var bufferedSeconds by remember { mutableStateOf(0) }
    // Every report of "2-3s buffering, then blank, nothing else happens" looks exactly like what
    // an unreported PlaybackException would look like: ExoPlayer moves to STATE_IDLE and just
    // stops, with no onPlaybackStateChanged(STATE_BUFFERING/READY/ENDED) transition to react to
    // and nothing printed anywhere the user can see — there was no onPlayerError listener at all
    // before this, so a real failure (expired signed URL, a reconnect coming back 403/404, a
    // plain network drop) and "still genuinely loading" were indistinguishable on screen. Surface
    // it instead of guessing further blind.
    var playerErrorMessage by remember { mutableStateOf<String?>(null) }

    LaunchedEffect(isBuffering) {
        if (isBuffering) {
            bufferedSeconds = 0
            while (true) {
                delay(1000)
                bufferedSeconds++
            }
        }
    }

    val player = remember(videoOption.streamUrl, audioOption?.streamUrl) {
        val videoSource = buildMediaSource(context, videoOption)
        // A video-only DASH stream has no audio track at all — merge in the separate audio-only
        // stream so playback has sound, the same picture ExoPlayer would build from a DASH
        // manifest, just assembled by hand here since NewPipeExtractor hands the two URLs over
        // separately.
        // adjustPeriodTimeOffsets=true: the video-only and audio-only tracks are two independent
        // streams NewPipeExtractor hands over separately, not pieces of one DASH manifest that
        // already share a timeline — without this they can start at slightly different internal
        // offsets, which is what showed up as video running ahead of its own audio.
        val mediaSource = if (audioOption != null) {
            MergingMediaSource(true, videoSource, buildMediaSource(context, audioOption))
        } else {
            videoSource
        }

        var hasSeekedToResume = false

        // googlevideo.com throttles a single long-lived connection down toward real-time
        // playback speed after an initial fast burst (the same CDN behavior HighQualityMuxDownloader
        // and DownloadService already work around for downloads, by re-requesting in ranged
        // chunks — not an option here since ExoPlayer owns the HTTP reads). A plain
        // DefaultLoadControl only tries to hold ~15-50s buffered, so once the throttle settles in
        // near the video's own bitrate, small dips below it show up immediately as a stall. Letting
        // ExoPlayer grab a much bigger buffer (up to 3 minutes) during that initial fast burst gives
        // it room to draw down through later dips instead of rebuffering on every one.
        val loadControl = DefaultLoadControl.Builder()
            .setBufferDurationsMs(
                30_000, // minBufferMs: keep buffering (don't start playing) until this much is in
                180_000, // maxBufferMs: how much the fast initial burst is allowed to stockpile
                1_500, // bufferForPlaybackMs: start playback this soon the first time
                5_000 // bufferForPlaybackAfterRebufferMs
            )
            .build()

        val exoPlayer = ExoPlayer.Builder(context).setLoadControl(loadControl).build()
        exoPlayer.apply {
            // Without this, this screen's playback and the app's own background audio player
            // (Library's queue, which already does request audio focus) run at the same time with
            // neither aware of the other — two or three overlapping, out-of-sync tracks is exactly
            // what that sounds like. Opting into audio focus here makes Android's normal
            // focus-arbitration pause the other one automatically the moment this one starts.
            setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(C.USAGE_MEDIA)
                    .setContentType(C.AUDIO_CONTENT_TYPE_MOVIE)
                    .build(),
                true
            )
            addListener(object : Player.Listener {
                override fun onVideoSizeChanged(videoSize: VideoSize) {
                    if (videoSize.width > 0 && videoSize.height > 0) {
                        aspectRatio = (videoSize.width * videoSize.pixelWidthHeightRatio) / videoSize.height
                    }
                }

                override fun onPlaybackStateChanged(playbackState: Int) {
                    isBuffering = playbackState == Player.STATE_BUFFERING
                    // Only once: STATE_READY recurs on every later rebuffer too, and seeking back
                    // to the resume point each time would undo the user's own later seeks.
                    if (playbackState == Player.STATE_READY && resumePositionMs > 0 && !hasSeekedToResume) {
                        hasSeekedToResume = true
                        seekTo(resumePositionMs)
                    }
                    if (playbackState != Player.STATE_IDLE) playerErrorMessage = null
                    if (playbackState == Player.STATE_ENDED) onEnded()
                }

                override fun onPlayerError(error: PlaybackException) {
                    when {
                        error.errorCode == PlaybackException.ERROR_CODE_DECODER_INIT_FAILED ->
                            onDecoderInitFailed()
                        error.errorCode == PlaybackException.ERROR_CODE_IO_BAD_HTTP_STATUS &&
                            onStreamUrlExpired(exoPlayer.currentPosition) -> Unit
                        else ->
                            playerErrorMessage = error.errorCodeName + ": " + (error.cause?.message ?: error.message ?: "unknown")
                    }
                }
            })
            setMediaSource(mediaSource)
            playWhenReady = true
            prepare()
        }
    }

    LaunchedEffect(player) { onPlayerReady(player) }

    DisposableEffect(player) {
        onDispose { player.release() }
    }

    val playerModifier = if (fillAvailableSpace) {
        // Landscape/fullscreen: there's no surrounding chrome to fit around, so just fill the
        // screen and let RESIZE_MODE_FIT do the letterboxing internally.
        Modifier.fillMaxSize()
    } else {
        Modifier
            .fillMaxWidth()
            .aspectRatio(aspectRatio)
            // A vertical video (shorts/reels) at full width can compute taller than the screen —
            // "maximum full screen" without actually overflowing off the top/bottom.
            .heightIn(max = (screenHeightDp * 0.8f).dp)
    }

    Box(modifier = playerModifier, contentAlignment = Alignment.Center) {
        AndroidView(
            modifier = Modifier.fillMaxSize(),
            factory = {
                PlayerView(context).apply {
                    layoutParams = ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
                    resizeMode = AspectRatioFrameLayout.RESIZE_MODE_FIT
                    setShowBuffering(PlayerView.SHOW_BUFFERING_ALWAYS)
                    useController = true
                    this.player = player
                }
            }
        )
        if (isBuffering) {
            Column(horizontalAlignment = Alignment.CenterHorizontally) {
                CircularProgressIndicator(color = Color.White)
                Spacer(modifier = Modifier.height(8.dp))
                Text("Buffering… ${bufferedSeconds}s", color = Color.White)
            }
        } else if (playerErrorMessage != null) {
            Column(horizontalAlignment = Alignment.CenterHorizontally) {
                Text("Playback stopped:", color = Color.White)
                Text(playerErrorMessage ?: "", color = Color(0xFFFF6E6E))
            }
        }
    }
}

private fun Context.findActivity(): Activity? {
    var ctx = this
    while (ctx is ContextWrapper) {
        if (ctx is Activity) return ctx
        ctx = ctx.baseContext
    }
    return null
}
