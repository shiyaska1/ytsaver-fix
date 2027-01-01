package com.mobicareapp.extract

import android.webkit.CookieManager
import okhttp3.OkHttpClient
import okhttp3.Request as OkRequest
import okhttp3.RequestBody.Companion.toRequestBody
import org.schabi.newpipe.extractor.downloader.Downloader
import org.schabi.newpipe.extractor.downloader.Request
import org.schabi.newpipe.extractor.downloader.Response
import java.io.IOException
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
            if (!cookie.isNullOrBlank()) builder.header("Cookie", cookie)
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

    private fun isYoutubeHost(url: String): Boolean {
        val host = runCatching { java.net.URI(url).host }.getOrNull()?.lowercase() ?: return false
        return host.endsWith("youtube.com") || host.endsWith("googlevideo.com") || host == "youtu.be"
    }

    companion object {
        private const val USER_AGENT = BROWSER_USER_AGENT

        val instance: OkHttpNewPipeDownloader by lazy { OkHttpNewPipeDownloader() }
    }
}
