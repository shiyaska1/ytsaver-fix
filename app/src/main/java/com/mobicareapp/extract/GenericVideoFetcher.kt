package com.mobicareapp.extract

import android.webkit.CookieManager
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.IOException
import java.net.URL
import java.util.concurrent.TimeUnit

/**
 * Fallback for a pasted link that's a normal webpage rather than a raw file or a YouTube watch
 * page — DirectLinkFetcher rejects those (wrong content-type), so this fetches the page's HTML
 * instead and looks for the video the page embeds, the same way a link-preview crawler would:
 * Open Graph/Twitter-card video meta tags first, then a plain <video>/<source> tag, then a raw
 * .m3u8/.mpd URL or JSON-LD "contentUrl" anywhere in the markup. Works for sites that expose one
 * of those (many blogs/news sites do); doesn't help for JS-rendered players that only fetch their
 * video after the page loads — the in-app Browse screen covers those instead.
 */
object GenericVideoFetcher {

    private const val USER_AGENT =
        "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/124.0.0.0 Safari/537.36"

    private val client = OkHttpClient.Builder()
        // Bounds the whole request (connect+write+read together) — a server that never responds
        // at all (common behind a login wall or bot-check) would otherwise hang for the full
        // connect+read timeout on every retry instead of failing fast.
        .callTimeout(12, TimeUnit.SECONDS)
        .connectTimeout(12, TimeUnit.SECONDS)
        .build()

    suspend fun fetch(rawUrl: String): Result<FetchedStream> = withContext(Dispatchers.IO) {
        runCatching {
            val url = rawUrl.trim()
            // If the user already signed in to this site once (via the Browse screen or the
            // sign-in dialog), WebView's CookieManager still has that session — reusing it here
            // means a page behind a login wall works without asking again.
            val pageCookie = runCatching { CookieManager.getInstance().getCookie(url) }.getOrNull()
            // A real browser never sends just User-Agent — Facebook in particular answers a
            // request missing the rest of a normal browser's header set (Accept, Accept-Language,
            // an Upgrade-Insecure-Requests/Sec-Fetch set) with a flat 400 before it ever renders
            // the page, which is exactly what made a share link that opens fine in any browser
            // fail here with "server returned 400". These don't change what the page itself sends
            // back, just whether it's willing to respond to this request at all.
            val request = Request.Builder().url(url)
                .header("User-Agent", USER_AGENT)
                .header("Accept", "text/html,application/xhtml+xml,application/xml;q=0.9,image/webp,*/*;q=0.8")
                .header("Accept-Language", "en-US,en;q=0.9")
                .header("Upgrade-Insecure-Requests", "1")
                .header("Sec-Fetch-Mode", "navigate")
                .header("Sec-Fetch-Dest", "document")
                .header("Sec-Fetch-Site", "none")
                .apply {
                    if (!pageCookie.isNullOrBlank()) header("Cookie", pageCookie)
                    // Instagram's own web client always sends this fixed, publicly-known app id on
                    // every page request — without it a plain request gets a stripped-down page
                    // with none of the post's own embedded JSON (including its video URL), not an
                    // error, which is why it looked like "can't find a video" rather than a
                    // fetch failure.
                    if (url.contains("instagram.com", ignoreCase = true)) {
                        header("X-IG-App-ID", "936619743392459")
                    }
                }.build()
            val html = client.newCall(request).execute().use { response ->
                if (!response.isSuccessful) throw IOException("Couldn't reach that page (server returned ${response.code})")
                response.body?.string() ?: ""
            }

            // A page can carry more than one URL that merely LOOKS like a video link (a thumbnail
            // sitting next to the real file, an ad creative, a stray JSON field that happens to
            // match one of these patterns) — trusting the very first match blind is what made
            // "can't download or play" show up as a deep ExoPlayer parsing error instead of a
            // clear "that wasn't really a video" one. Each candidate is checked against the real
            // server response before being trusted; a manifest (.m3u8/.mpd is a text playlist,
            // not something a Content-Type probe can usefully confirm either way) is trusted by
            // its extension alone, same as before.
            val candidates = findVideoUrlCandidates(html)
                .map { resolveUrl(url, it) }
                .distinct()
            if (candidates.isEmpty()) throw IOException("Couldn't find a downloadable video on that page.")
            val resolvedStreamUrl = candidates.firstOrNull { candidate ->
                val ext = extensionFor(candidate)
                ext == "m3u8" || ext == "mpd" || probeIsMedia(candidate, pageCookie, url)
            } ?: throw IOException("Found a link on that page, but it isn't a playable video.")

            val title = unescapeHtml(metaContent(html, "og:title") ?: titleTag(html) ?: "Downloaded video")
            val thumbnail = metaContent(html, "og:image")?.let { unescapeHtml(resolveUrl(url, it)) }

            val extension = extensionFor(resolvedStreamUrl)
            val mimeType = when (extension) {
                "m3u8" -> "application/vnd.apple.mpegurl"
                "mpd" -> "application/dash+xml"
                "webm" -> "video/webm"
                else -> "video/mp4"
            }
            // Many sites only serve the video to a request whose Referer matches the page that
            // linked it, and/or the same signed-in session as the page itself — both carried
            // through to DownloadService via MediaOption.
            val option = MediaOption(
                streamUrl = resolvedStreamUrl,
                fileExtension = extension,
                mimeType = mimeType,
                label = "Video",
                referer = url,
                cookie = pageCookie ?: runCatching { CookieManager.getInstance().getCookie(resolvedStreamUrl) }.getOrNull(),
                // An .m3u8 URL is a text playlist, not any kind of container ExoPlayer's ordinary
                // extractors (Mp4/Flv/Flac/Wav/...) can sniff - fed through the same path as a
                // plain video file, it failed every one of them with
                // ERROR_CODE_PARSING_CONTAINER_UNSUPPORTED instead of playing. Needs Media3's own
                // HlsMediaSource, the same as YoutubeStreamFetcher's live-stream option.
                isHls = extension == "m3u8"
            )

            FetchedStream(
                title = title,
                thumbnailUrl = thumbnail,
                durationSeconds = 0,
                sourceUrl = url,
                videoOptions = listOf(option),
                audioOption = null
            )
        }
    }

    private fun findVideoUrlCandidates(html: String): List<String> {
        val candidates = mutableListOf<String>()
        // Facebook's own og:video tag is frequently missing or a blank placeholder on a video
        // post/share page (unlike most sites this fetcher targets) — the real file is a signed
        // fbcdn.net URL embedded as a JSON string inside the page's own initial-state script,
        // under one of these keys depending on the video's age/type. HD first, escaped JSON forward
        // slashes (\/) and unicode-escaped ampersands (\u0026) both need undoing before the URL is
        // usable, which plain unescapeHtml doesn't cover.
        // Same idea for Instagram reels/posts — "video_url" is the key its own embedded JSON uses.
        for (key in listOf("playable_url_quality_hd", "playable_url", "browser_native_hd_url", "browser_native_sd_url", "hd_src", "sd_src", "video_url")) {
            Regex(""""$key"\s*:\s*"([^"]+)"""").find(html)?.groupValues?.get(1)?.let { candidates += unescapeJsonString(it) }
        }
        metaContent(html, "og:video:secure_url")?.let { candidates += it }
        metaContent(html, "og:video:url")?.let { candidates += it }
        metaContent(html, "og:video")?.let { candidates += it }
        metaContent(html, "twitter:player:stream")?.let { candidates += it }
        Regex("""<(?:video|source)\b[^>]*\bsrc=["']([^"']+\.(?:mp4|webm|m3u8|mpd)[^"']*)["']""", RegexOption.IGNORE_CASE)
            .find(html)?.groupValues?.get(1)?.let { candidates += it }
        Regex("""["'](https?:[^"']+\.m3u8[^"']*)["']""").find(html)?.groupValues?.get(1)?.let { candidates += it }
        Regex("""["'](https?:[^"']+\.mpd[^"']*)["']""").find(html)?.groupValues?.get(1)?.let { candidates += it }
        Regex(""""contentUrl"\s*:\s*"([^"]+)"""").find(html)?.groupValues?.get(1)?.let { candidates += it }
        return candidates
    }

    private fun extensionFor(videoUrl: String): String = when {
        videoUrl.contains(".m3u8") -> "m3u8"
        videoUrl.contains(".mpd") -> "mpd"
        videoUrl.contains(".webm") -> "webm"
        else -> "mp4"
    }

    // A candidate pulled out of the page's markup/JSON by pattern alone might not actually be a
    // video at all - a thumbnail, an ad creative, or a stray JSON field that happened to match
    // one of findVideoUrlCandidates' patterns. Confirming the server's own Content-Type before
    // committing to it turns that into a clear "wasn't really a video" instead of the cryptic
    // ERROR_CODE_PARSING_CONTAINER_UNSUPPORTED ExoPlayer gives when it's handed the wrong thing.
    // A ranged GET, not a plain HEAD: plenty of CDN-fronted media hosts don't answer HEAD at all.
    private fun probeIsMedia(url: String, cookie: String?, referer: String): Boolean = runCatching {
        val request = Request.Builder().url(url)
            .header("User-Agent", USER_AGENT)
            .header("Referer", referer)
            .header("Range", "bytes=0-0")
            .apply { if (!cookie.isNullOrBlank()) header("Cookie", cookie) }
            .build()
        client.newCall(request).execute().use { response ->
            if (!response.isSuccessful && response.code != 206) return@runCatching false
            val contentType = response.header("Content-Type")?.substringBefore(';')?.trim()?.lowercase()
                // No Content-Type at all is unusual but not itself disqualifying - some CDNs omit
                // it on a raw file while still serving it correctly.
                ?: return@runCatching true
            contentType.startsWith("video/") || contentType.startsWith("audio/") || contentType == "application/octet-stream"
        }
    }.getOrDefault(false)

    private fun metaContent(html: String, property: String): String? {
        Regex("""<meta[^>]*property=["']$property["'][^>]*content=["']([^"']+)["']""")
            .find(html)?.groupValues?.get(1)?.let { return it }
        Regex("""<meta[^>]*content=["']([^"']+)["'][^>]*property=["']$property["']""")
            .find(html)?.groupValues?.get(1)?.let { return it }
        Regex("""<meta[^>]*name=["']$property["'][^>]*content=["']([^"']+)["']""")
            .find(html)?.groupValues?.get(1)?.let { return it }
        return null
    }

    private fun titleTag(html: String): String? =
        Regex("""<title[^>]*>([^<]+)</title>""", RegexOption.IGNORE_CASE).find(html)?.groupValues?.get(1)?.trim()

    private fun resolveUrl(pageUrl: String, maybeRelative: String): String {
        val unescaped = unescapeHtml(maybeRelative)
        return runCatching { URL(URL(pageUrl), unescaped).toString() }.getOrDefault(unescaped)
    }

    private fun unescapeJsonString(s: String): String = s
        .replace("\\/", "/")
        .replace("\\u0026", "&")
        .let { unescapeHtml(it) }

    private fun unescapeHtml(s: String): String = s
        .replace("&amp;", "&")
        .replace("&quot;", "\"")
        .replace("&#039;", "'")
        .replace("&lt;", "<")
        .replace("&gt;", ">")
}
