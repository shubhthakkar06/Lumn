package com.example.musicapp.data.network

import org.schabi.newpipe.extractor.downloader.Downloader
import org.schabi.newpipe.extractor.downloader.Request
import org.schabi.newpipe.extractor.downloader.Response
import okhttp3.Call
import okhttp3.Callback
import okhttp3.ConnectionPool
import okhttp3.Dispatcher
import okhttp3.OkHttpClient
import okhttp3.RequestBody.Companion.toRequestBody
import kotlinx.coroutines.suspendCancellableCoroutine
import java.io.IOException
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/** Cancels the underlying HTTP call immediately if the waiting coroutine is cancelled or timed out. */
suspend fun OkHttpClient.awaitExecute(request: okhttp3.Request): okhttp3.Response =
    suspendCancellableCoroutine { cont ->
        val call: Call = newCall(request)
        cont.invokeOnCancellation { call.cancel() }
        call.enqueue(object : Callback {
            override fun onFailure(call: Call, e: IOException) {
                if (!cont.isCancelled) cont.resumeWithException(e)
            }

            override fun onResponse(call: Call, response: okhttp3.Response) {
                if (cont.isCancelled) {
                    response.close()
                } else {
                    cont.resume(response)
                }
            }
        })
    }

class OkHttpDownloader : Downloader() {
    private val client = SHARED_CLIENT

    companion object {
        const val DESKTOP_USER_AGENT =
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/124.0.0.0 Safari/537.36"

        private val SHARED_POOL = ConnectionPool(16, 5, TimeUnit.MINUTES)
        private val SHARED_DISPATCHER = Dispatcher().apply {
            maxRequests = 64
            maxRequestsPerHost = 16
        }

        /**
         * Shared OkHttpClient across NewPipeExtractor, ExoPlayer OkHttpDataSource, and MusicDownloadManager.
         * Uses system DNS order so IPv6-only/IPv6-preferred networks (e.g. UAE mobile) connect directly
         * without stalling on unreachable IPv4 addresses.
         */
        val SHARED_CLIENT: OkHttpClient by lazy {
            OkHttpClient.Builder()
                .connectionPool(SHARED_POOL)
                .dispatcher(SHARED_DISPATCHER)
                .protocols(listOf(okhttp3.Protocol.HTTP_2, okhttp3.Protocol.HTTP_1_1))
                .connectTimeout(3200, TimeUnit.MILLISECONDS)
                .readTimeout(10, TimeUnit.SECONDS)
                .callTimeout(20, TimeUnit.SECONDS)
                .retryOnConnectionFailure(true)
                .followRedirects(true)
                .followSslRedirects(true)
                .build()
        }

        private val SEARCH_DISPATCHER = Dispatcher().apply {
            maxRequests = 32
            maxRequestsPerHost = 12
        }

        /** Dedicated fast API/search client with connection pooling and enough headroom for global YouTube Music queries. */
        val FAST_SEARCH_CLIENT: OkHttpClient by lazy {
            SHARED_CLIENT.newBuilder()
                .dispatcher(SEARCH_DISPATCHER)
                .connectTimeout(3200, TimeUnit.MILLISECONDS)
                .readTimeout(4200, TimeUnit.MILLISECONDS)
                .callTimeout(5200, TimeUnit.MILLISECONDS)
                .retryOnConnectionFailure(true)
                .build()
        }

        @Volatile
        private var lastWarmupMs: Long = 0L

        /** Pre-warms DNS/TLS/HTTP2 sockets for YouTube Music and JioSaavn so first search avoids cold handshake delay. */
        fun warmSearchConnections() {
            val now = System.currentTimeMillis()
            if (now - lastWarmupMs < 180_000L) return
            lastWarmupMs = now
            for (url in listOf("https://music.youtube.com/generate_204", "https://www.jiosaavn.com/")) {
                val req = okhttp3.Request.Builder()
                    .url(url)
                    .head()
                    .header("User-Agent", DESKTOP_USER_AGENT)
                    .build()
                FAST_SEARCH_CLIENT.newCall(req).enqueue(object : okhttp3.Callback {
                    override fun onFailure(call: okhttp3.Call, e: java.io.IOException) = Unit
                    override fun onResponse(call: okhttp3.Call, response: okhttp3.Response) {
                        response.close()
                    }
                })
            }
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
        
        val t0 = System.currentTimeMillis()
        client.newCall(builder.build()).execute().use { okHttpResponse ->
            val responseHeaders = mutableMapOf<String, List<String>>()
            okHttpResponse.headers.names().forEach { name ->
                responseHeaders[name] = okHttpResponse.headers.values(name)
            }
            val bodyStr = okHttpResponse.body?.string() ?: ""
            if (!okHttpResponse.isSuccessful) {
                LatencyTelemetry.recordProvider(
                    LatencyTelemetry.ProviderEvent(
                        provider = "NewPipeHTTP",
                        operation = request.httpMethod(),
                        target = request.url().take(90),
                        elapsedMs = System.currentTimeMillis() - t0,
                        httpStatus = okHttpResponse.code,
                        success = false,
                        errorReason = "http_${okHttpResponse.code}"
                    )
                )
            }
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
