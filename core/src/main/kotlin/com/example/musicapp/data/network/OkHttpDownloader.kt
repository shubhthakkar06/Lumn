package com.example.musicapp.data.network

import org.schabi.newpipe.extractor.downloader.Downloader
import org.schabi.newpipe.extractor.downloader.Request
import org.schabi.newpipe.extractor.downloader.Response
import okhttp3.OkHttpClient
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Headers
import java.util.concurrent.TimeUnit

class OkHttpDownloader : Downloader() {
    private val client = SHARED_CLIENT

    companion object {
        const val DESKTOP_USER_AGENT =
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/124.0.0.0 Safari/537.36"

        /**
         * Shared OkHttpClient across NewPipeExtractor, ExoPlayer OkHttpDataSource, and MusicDownloadManager
         * so IP-bound googlevideo.com stream URLs always hit the same DNS/IPv4/IPv6 socket pool.
         */
        val SHARED_CLIENT: OkHttpClient by lazy {
            OkHttpClient.Builder()
                .connectTimeout(10, TimeUnit.SECONDS)
                .readTimeout(20, TimeUnit.SECONDS)
                .callTimeout(60, TimeUnit.SECONDS)
                .retryOnConnectionFailure(true)
                .followRedirects(true)
                .followSslRedirects(true)
                .build()
        }
    }

    override fun execute(request: Request): Response {
        val builder = okhttp3.Request.Builder()
            .url(request.url())
            .header("User-Agent", DESKTOP_USER_AGENT)
            .header("Accept-Language", "en-US,en;q=0.9")
        
        request.headers().forEach { (key, list) ->
            for (value in list) {
                builder.header(key, value)
            }
        }
        
        if (request.httpMethod() == "POST") {
            builder.post((request.dataToSend() ?: ByteArray(0)).toRequestBody(null))
        } else if (request.httpMethod() == "GET") {
            builder.get()
        }
        
        client.newCall(builder.build()).execute().use { okHttpResponse ->
            val responseHeaders = mutableMapOf<String, List<String>>()
            okHttpResponse.headers.names().forEach { name ->
                responseHeaders[name] = okHttpResponse.headers.values(name)
            }
            val bodyStr = okHttpResponse.body?.string() ?: ""
            return Response(
                okHttpResponse.code,
                okHttpResponse.message,
                responseHeaders,
                bodyStr,
                request.url()
            )
        }
    }
}
