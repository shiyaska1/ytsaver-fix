package com.mobicareapp.extract

import android.webkit.CookieManager
import okhttp3.OkHttpClient
import okhttp3.Request as OkRequest
import okhttp3.RequestBody.Companion.toRequestBody
import org.schabi.newpipe.extractor.downloader.Downloader
import org.schabi.newpipe.extractor.downloader.Request
import org.schabi.newpipe.extractor.downloader.Response
import java.io.IOException
import java.security.MessageDigest
import java.util.concurrent.TimeUnit

/**
 * NewPipeExtractor needs a concrete HTTP client wired in before it can talk to
 * YouTube; this adapts our OkHttp client to its Downloader contract. Modeled
 * on the reference implementation NewPipe itself ships.
 */
class OkHttpNewPipeDownloader private constructor() : Downloader() {

    private val client = OkHttpClient.Builder()
        .connectTimeout(30, TimeUnit.SECONDS)
        .readTimeout(30, TimeUnit.SECONDS)
        .build()

    @Throws(IOException::class)
    override fun execute(request: Request): Response {
        val dataToSend = request.dataToSend()
        val requestBody = dataToSend?.toRequestBody(null)

        val builder = OkRequest.Builder()
            .method(request.httpMethod(), requestBody)
            .url(request.url())
            .header("User-Agent", USER_AGENT)

        for ((headerName, headerValues) in request.headers()) {
            if (headerValues.isEmpty()) continue
            builder.removeHeader(headerName)
            for (value in headerValues) {
                builder.addHeader(headerName, value)
            }
        }

        // YouTube occasionally answers an anonymous (signed-out) request with
        // LOGIN_REQUIRED/"confirm you're not a bot" from certain IPs — carrying the same
        // session cookie a real browser would, once the user has signed in to youtube.com in
        // the in-app WebView (SignInWebViewDialog), is the one thing that actually resolves
        // that rather than retrying the identical anonymous request. Only added when the
        // request doesn't already specify its own Cookie header, and only for youtube.com/
        // googlevideo.com requests — not every NewPipeExtractor call needs it.
        val hasOwnCookieHeader = request.headers().keys.any { it.equals("Cookie", ignoreCase = true) }
        if (!hasOwnCookieHeader && isYoutubeHost(request.url())) {
            val cookie = runCatching { CookieManager.getInstance().getCookie("https://www.youtube.com") }.getOrNull()
            if (!cookie.isNullOrBlank()) {
                builder.header("Cookie", cookie)
                // The Cookie header alone isn't enough to make YouTube's own internal API
                // (youtubei/v1/player — what StreamInfo.getInfo() actually calls, not a plain
                // page fetch) treat the request as authenticated; a real browser also sends an
                // Authorization: SAPISIDHASH header derived from the SAPISID cookie on every
                // such call, and Google's server checks for exactly that, not just the cookie
                // being present. Without it, a signed-in cookie silently gets read as if the
                // request were still anonymous — which is why signing in changed nothing.
                sapisidHashAuthorization(cookie)?.let { (auth, origin) ->
                    builder.header("Authorization", auth)
                    builder.header("X-Origin", origin)
                }
            }
        }

        client.newCall(builder.build()).execute().use { response ->
            if (response.code == 429) {
                throw IOException("Rate limited (429) while fetching ${request.url()}")
            }
            return Response(
                response.code,
                response.message,
                response.headers.toMultimap(),
                response.body?.string(),
                response.request.url.toString()
            )
        }
    }

    // Standard Google API "SAPISIDHASH" scheme (the same thing youtube.com's own JS does for
    // every authenticated request from a signed-in tab): SHA1("<unix-seconds> <SAPISID> <origin>"),
    // sent as "Authorization: SAPISIDHASH <unix-seconds>_<hexHash>" alongside an X-Origin header
    // naming that same origin. Returns null when the cookie string has no SAPISID to hash (the
    // sign-in didn't actually produce one, or this isn't a youtube.com cookie at all).
    private fun sapisidHashAuthorization(cookie: String): Pair<String, String>? {
        val sapisid = Regex("""(?:^|;\s*)(?:__Secure-3PAPISID|SAPISID)=([^;]+)""").find(cookie)
            ?.groupValues?.get(1) ?: return null
        val origin = "https://www.youtube.com"
        val timestamp = System.currentTimeMillis() / 1000
        val digest = MessageDigest.getInstance("SHA-1")
            .digest("$timestamp $sapisid $origin".toByteArray(Charsets.UTF_8))
        val hex = digest.joinToString("") { "%02x".format(it) }
        return "SAPISIDHASH ${timestamp}_$hex" to origin
    }

    private fun isYoutubeHost(url: String): Boolean {
        val host = runCatching { java.net.URI(url).host }.getOrNull()?.lowercase() ?: return false
        // The actual player/metadata call StreamInfo.getInfo() makes (the one LOGIN_REQUIRED
        // comes from) can land on youtubei.googleapis.com rather than www.youtube.com - signing
        // in kept failing the same way even after the Cookie+SAPISIDHASH fix above because that
        // host was never matched here, so neither header was ever attached to the one request
        // that actually needed them.
        return host.endsWith("youtube.com") || host.endsWith("googlevideo.com") || host == "youtu.be" ||
            host == "youtubei.googleapis.com"
    }

    companion object {
        private const val USER_AGENT = BROWSER_USER_AGENT

        val instance: OkHttpNewPipeDownloader by lazy { OkHttpNewPipeDownloader() }
    }
}
