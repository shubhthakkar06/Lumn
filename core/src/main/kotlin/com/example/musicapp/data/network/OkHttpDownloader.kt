package com.example.musicapp.data.network

import org.schabi.newpipe.extractor.downloader.Downloader
import org.schabi.newpipe.extractor.downloader.Request
import org.schabi.newpipe.extractor.downloader.Response
import okhttp3.ConnectionPool
import okhttp3.Dispatcher
import okhttp3.Dns
import okhttp3.OkHttpClient
import okhttp3.RequestBody.Companion.toRequestBody
import java.net.Inet4Address
import java.net.InetAddress
import java.util.concurrent.TimeUnit

class OkHttpDownloader : Downloader() {
    private val client = SHARED_CLIENT

    companion object {
        const val DESKTOP_USER_AGENT =
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/124.0.0.0 Safari/537.36"

        /**
         * Sorts IPv4 ahead of IPv6 when both A and AAAA records exist so dual-stack hosts with
         * slow/blocked IPv6 routes don't stall for the full connectTimeout before failing over,
         * while still keeping IPv6 addresses available on IPv6-only networks.
         */
        private val FAST_DNS = object : Dns {
            override fun lookup(hostname: String): List<InetAddress> {
                val all = Dns.SYSTEM.lookup(hostname)
                val v4 = ArrayList<InetAddress>(all.size)
                val v6 = ArrayList<InetAddress>(all.size)
                for (addr in all) {
                    if (addr is Inet4Address) v4.add(addr) else v6.add(addr)
                }
                return v4 + v6
            }
        }

        private val SHARED_POOL = ConnectionPool(16, 5, TimeUnit.MINUTES)
        private val SHARED_DISPATCHER = Dispatcher().apply {
            maxRequests = 64
            maxRequestsPerHost = 16
        }

        /**
         * Shared OkHttpClient across NewPipeExtractor, ExoPlayer OkHttpDataSource, and MusicDownloadManager
         * so IP-bound googlevideo.com stream URLs always hit the same DNS/IPv4/IPv6 socket pool.
         */
        val SHARED_CLIENT: OkHttpClient by lazy {
            OkHttpClient.Builder()
                .dns(FAST_DNS)
                .connectionPool(SHARED_POOL)
                .dispatcher(SHARED_DISPATCHER)
                .connectTimeout(4, TimeUnit.SECONDS)
                .readTimeout(12, TimeUnit.SECONDS)
                .callTimeout(25, TimeUnit.SECONDS)
                .retryOnConnectionFailure(true)
                .followRedirects(true)
                .followSslRedirects(true)
                .build()
        }

        /** Fast API/search client sharing the same connection pool so searches complete well under 2s. */
        val FAST_SEARCH_CLIENT: OkHttpClient by lazy {
            SHARED_CLIENT.newBuilder()
                .connectTimeout(1600, TimeUnit.MILLISECONDS)
                .readTimeout(2000, TimeUnit.MILLISECONDS)
                .callTimeout(2200, TimeUnit.MILLISECONDS)
                .retryOnConnectionFailure(false)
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
