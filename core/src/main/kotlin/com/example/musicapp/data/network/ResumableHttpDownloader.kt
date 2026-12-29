package com.example.musicapp.data.network

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.io.RandomAccessFile
import java.util.concurrent.atomic.AtomicLong

/**
 * Shared resumable HTTP audio downloader for Android and Desktop.
 * Supports HTTP 206 resume on `.partial` files, 3-worker parallel chunk range downloads
 * for servers with `Accept-Ranges: bytes` (>= 1 MB), 512 KB chunked reads for GoogleVideo
 * CDN streams, and short retry/backoff.
 */
object ResumableHttpDownloader {
    const val MIN_AUDIO_BYTES = 64 * 1024L
    private const val RANGE_CHUNK_BYTES = 2 * 1024 * 1024L
    private const val PARALLEL_STEP_BYTES = 768 * 1024L
    private const val MOBILE_UA =
        "Mozilla/5.0 (Linux; Android 14; SM-S928B) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/120.0.0.0 Mobile Safari/537.36"
    private const val DESKTOP_UA =
        "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/124.0.0.0 Safari/537.36"

    private val sharedClient: OkHttpClient
        get() = OkHttpDownloader.SHARED_CLIENT

    suspend fun downloadWithRetries(
        urlCandidates: suspend () -> List<String>,
        partialFile: File,
        onProgress: (Float) -> Unit = {}
    ): Pair<String, Long>? = withContext(Dispatchers.IO) {
        val backoffsMs = longArrayOf(0L, 250L, 650L)
        for (attempt in backoffsMs.indices) {
            if (backoffsMs[attempt] > 0) delay(backoffsMs[attempt])
            val urls = runCatching { urlCandidates() }.getOrDefault(emptyList())
            val tried = HashSet<String>()
            for (url in urls) {
                if (url.isBlank() || url.startsWith("file://") || !tried.add(url)) continue
                tryUrl(url, partialFile, onProgress)?.let { return@withContext it }
            }
        }
        null
    }

    suspend fun tryUrl(
        url: String,
        partialFile: File,
        onProgress: (Float) -> Unit = {}
    ): Pair<String, Long>? = withContext(Dispatchers.IO) {
        if (url.isBlank() || url.startsWith("file://")) return@withContext null
        partialFile.parentFile?.mkdirs()

        if (partialFile.exists() && partialFile.length() > 0L) {
            downloadResume(url, partialFile, onProgress)?.let { return@withContext it }
            partialFile.delete()
        }

        downloadParallelRanges(url, partialFile, onProgress)
            ?: (if (url.contains("googlevideo.com", ignoreCase = true)) {
                partialFile.delete()
                downloadRangeChunked(url, partialFile, onProgress)
            } else null)
            ?: run {
                partialFile.delete()
                downloadSingle(url, partialFile, onProgress)
            }
    }

    fun userAgentFor(url: String): String =
        if (url.contains("googlevideo.com", ignoreCase = true)) DESKTOP_UA else MOBILE_UA

    private fun downloadResume(url: String, partialFile: File, onProgress: (Float) -> Unit): Pair<String, Long>? {
        val existing = partialFile.length()
        if (existing <= 0L) return null
        val request = Request.Builder()
            .url(url)
            .header("User-Agent", userAgentFor(url))
            .header("Accept", "*/*")
            .header("Range", "bytes=$existing-")
            .build()
        return runCatching {
            sharedClient.newCall(request).execute().use { response ->
                if (response.code == 416 && existing >= MIN_AUDIO_BYTES) {
                    return@runCatching sniffExtension(partialFile) to existing
                }
                if (response.code != 206) return@runCatching null
                val body = response.body ?: return@runCatching null
                val contentType = body.contentType()?.let { "${it.type}/${it.subtype}" }.orEmpty().lowercase()
                if (isTextOrErrorType(contentType)) return@runCatching null
                val totalLength = response.header("Content-Range")?.substringAfter('/', "")?.toLongOrNull() ?: -1L
                var written = existing
                FileOutputStream(partialFile, true).buffered(64 * 1024).use { out ->
                    body.byteStream().use { inp ->
                        val buf = ByteArray(64 * 1024)
                        while (true) {
                            val r = inp.read(buf)
                            if (r == -1) break
                            out.write(buf, 0, r)
                            written += r
                            if (totalLength > 0) {
                                onProgress((written.toFloat() / totalLength).coerceIn(0f, 1f))
                            }
                        }
                    }
                }
                if (totalLength > 0 && written < totalLength) return@runCatching null
                if (written < MIN_AUDIO_BYTES) return@runCatching null
                extensionFor(contentType).ifBlank { sniffExtension(partialFile) } to written
            }
        }.getOrNull()
    }

    private suspend fun downloadParallelRanges(
        url: String,
        tempFile: File,
        onProgress: (Float) -> Unit
    ): Pair<String, Long>? {
        val ua = userAgentFor(url)
        val probe = runCatching {
            val req = Request.Builder()
                .url(url)
                .header("User-Agent", ua)
                .header("Accept", "*/*")
                .header("Range", "bytes=0-524287")
                .build()
            sharedClient.newCall(req).execute().use { resp ->
                if (resp.code != 206) return@runCatching null
                val body = resp.body ?: return@runCatching null
                val ct = body.contentType()?.let { "${it.type}/${it.subtype}" }.orEmpty().lowercase()
                if (isTextOrErrorType(ct)) return@runCatching null
                val total = resp.header("Content-Range")?.substringAfter('/', "")?.toLongOrNull() ?: return@runCatching null
                val firstChunk = body.bytes()
                Triple(total, ct, firstChunk)
            }
        }.getOrNull() ?: return null

        val (totalLength, contentType, firstChunk) = probe
        if (totalLength < 1024 * 1024L || firstChunk.isEmpty()) return null

        return runCatching {
            RandomAccessFile(tempFile, "rw").use { raf ->
                raf.setLength(totalLength)
                raf.seek(0L)
                raf.write(firstChunk)
            }
            val downloadedBytes = AtomicLong(firstChunk.size.toLong())
            onProgress((firstChunk.size.toFloat() / totalLength).coerceIn(0f, 1f))
            val ranges = mutableListOf<LongRange>()
            var pos = firstChunk.size.toLong()
            while (pos < totalLength) {
                val end = minOf(pos + PARALLEL_STEP_BYTES - 1, totalLength - 1)
                ranges += pos..end
                pos = end + 1
            }

            val workerSem = Semaphore(3)
            coroutineScope {
                ranges.map { range ->
                    async(Dispatchers.IO) {
                        workerSem.acquire()
                        try {
                            val req = Request.Builder()
                                .url(url)
                                .header("User-Agent", ua)
                                .header("Accept", "*/*")
                                .header("Range", "bytes=${range.first}-${range.last}")
                                .build()
                            val bytes = sharedClient.newCall(req).execute().use { resp ->
                                if (resp.code != 206 && !resp.isSuccessful) throw IOException("HTTP ${resp.code}")
                                resp.body?.bytes() ?: throw IOException("Empty range body")
                            }
                            synchronized(tempFile) {
                                RandomAccessFile(tempFile, "rw").use { raf ->
                                    raf.seek(range.first)
                                    raf.write(bytes)
                                }
                            }
                            val doneNow = downloadedBytes.addAndGet(bytes.size.toLong())
                            onProgress((doneNow.toFloat() / totalLength).coerceIn(0f, 1f))
                        } finally {
                            workerSem.release()
                        }
                    }
                }.forEach { it.await() }
            }
            if (downloadedBytes.get() < totalLength || totalLength < MIN_AUDIO_BYTES) return@runCatching null
            extensionFor(contentType) to totalLength
        }.getOrNull()
    }

    private fun downloadRangeChunked(url: String, tempFile: File, onProgress: (Float) -> Unit): Pair<String, Long>? {
        var offset = 0L
        var totalLength = -1L
        var contentType = ""
        var lastProgress = 0f
        var lastUpdateMs = 0L

        return runCatching {
            FileOutputStream(tempFile).buffered(64 * 1024).use { output ->
                val buffer = ByteArray(64 * 1024)
                while (totalLength < 0 || offset < totalLength) {
                    val end = if (totalLength > 0) minOf(offset + RANGE_CHUNK_BYTES - 1, totalLength - 1) else offset + RANGE_CHUNK_BYTES - 1
                    val request = Request.Builder()
                        .url(url)
                        .header("User-Agent", DESKTOP_UA)
                        .header("Accept", "*/*")
                        .header("Range", "bytes=$offset-$end")
                        .build()
                    val chunkResult = sharedClient.newCall(request).execute().use { response ->
                        if (response.code == 416 && offset >= MIN_AUDIO_BYTES) return@use true
                        if (!response.isSuccessful) return@runCatching null
                        val body = response.body ?: return@runCatching null
                        val ct = body.contentType()?.let { "${it.type}/${it.subtype}" }.orEmpty().lowercase()
                        if (isTextOrErrorType(ct)) return@runCatching null
                        if (contentType.isBlank()) contentType = ct

                        if (response.code == 200 && offset == 0L) {
                            val fullLen = body.contentLength()
                            body.byteStream().use { input ->
                                while (true) {
                                    val read = input.read(buffer)
                                    if (read == -1) break
                                    output.write(buffer, 0, read)
                                    offset += read
                                    if (fullLen > 0) {
                                        val progress = (offset.toFloat() / fullLen).coerceIn(0f, 1f)
                                        val now = System.currentTimeMillis()
                                        if (progress - lastProgress >= 0.03f || now - lastUpdateMs > 250) {
                                            lastProgress = progress
                                            lastUpdateMs = now
                                            onProgress(progress)
                                        }
                                    }
                                }
                            }
                            if (fullLen > 0 && offset < fullLen) return@runCatching null
                            return@use true
                        }

                        if (totalLength < 0) {
                            val cr = response.header("Content-Range")
                            val parsedTotal = cr?.substringAfter('/', "")?.toLongOrNull()
                            if (parsedTotal != null && parsedTotal > 0) {
                                totalLength = parsedTotal
                            } else {
                                val len = body.contentLength()
                                if (len in 1 until RANGE_CHUNK_BYTES) totalLength = offset + len
                            }
                        }

                        var chunkRead = 0L
                        body.byteStream().use { input ->
                            while (true) {
                                val read = input.read(buffer)
                                if (read == -1) break
                                output.write(buffer, 0, read)
                                offset += read
                                chunkRead += read
                                if (totalLength > 0) {
                                    val progress = (offset.toFloat() / totalLength).coerceIn(0f, 1f)
                                    val now = System.currentTimeMillis()
                                    if (progress - lastProgress >= 0.03f || now - lastUpdateMs > 250) {
                                        lastProgress = progress
                                        lastUpdateMs = now
                                        onProgress(progress)
                                    }
                                }
                            }
                        }
                        if (chunkRead == 0L) return@runCatching null
                        if (totalLength < 0 && chunkRead < RANGE_CHUNK_BYTES) totalLength = offset
                        false
                    }
                    if (chunkResult) break
                }
            }
            if (totalLength > 0 && offset < totalLength) return@runCatching null
            if (offset < MIN_AUDIO_BYTES) return@runCatching null
            extensionFor(contentType) to offset
        }.getOrNull()
    }

    private fun downloadSingle(url: String, tempFile: File, onProgress: (Float) -> Unit): Pair<String, Long>? {
        val request = Request.Builder()
            .url(url)
            .header("User-Agent", userAgentFor(url))
            .header("Accept", "*/*")
            .build()
        return runCatching {
            sharedClient.newCall(request).execute().use { response -> writeAudio(response, tempFile, onProgress) }
        }.getOrNull()
    }

    private fun writeAudio(response: Response, tempFile: File, onProgress: (Float) -> Unit): Pair<String, Long>? {
        if (!response.isSuccessful) return null
        val body = response.body ?: return null
        val contentType = body.contentType()?.let { "${it.type}/${it.subtype}" }.orEmpty().lowercase()
        if (isTextOrErrorType(contentType)) return null

        val contentLength = body.contentLength()
        var total = 0L
        var lastProgress = 0f
        var lastUpdateMs = 0L
        body.byteStream().use { input ->
            FileOutputStream(tempFile).buffered(64 * 1024).use { output ->
                val buffer = ByteArray(64 * 1024)
                while (true) {
                    val read = input.read(buffer)
                    if (read == -1) break
                    output.write(buffer, 0, read)
                    total += read
                    if (contentLength > 0) {
                        val progress = (total.toFloat() / contentLength).coerceIn(0f, 1f)
                        val now = System.currentTimeMillis()
                        if (progress - lastProgress >= 0.03f || now - lastUpdateMs > 250) {
                            lastProgress = progress
                            lastUpdateMs = now
                            onProgress(progress)
                        }
                    }
                }
            }
        }
        if (contentLength > 0 && total < contentLength) return null
        if (total < MIN_AUDIO_BYTES) return null
        return extensionFor(contentType) to total
    }

    private fun isTextOrErrorType(contentType: String): Boolean =
        contentType.startsWith("text/") || contentType.contains("json") || contentType.contains("xml")

    fun sniffExtension(file: File): String = runCatching {
        val head = ByteArray(12)
        file.inputStream().use { it.read(head) }
        when {
            head[0] == 0x1A.toByte() && head[1] == 0x45.toByte() && head[2] == 0xDF.toByte() && head[3] == 0xA3.toByte() -> "webm"
            head[0] == 'O'.code.toByte() && head[1] == 'g'.code.toByte() && head[2] == 'g'.code.toByte() && head[3] == 'S'.code.toByte() -> "ogg"
            (head[0] == 'I'.code.toByte() && head[1] == 'D'.code.toByte() && head[2] == '3'.code.toByte()) ||
                (head[0] == 0xFF.toByte() && (head[1].toInt() and 0xE0) == 0xE0) -> "mp3"
            else -> "m4a"
        }
    }.getOrDefault("m4a")

    fun extensionFor(contentType: String): String {
        val ct = contentType.lowercase()
        return when {
            ct.contains("mpeg") || ct.contains("mp3") -> "mp3"
            ct.contains("webm") -> "webm"
            ct.contains("ogg") || ct.contains("opus") -> "ogg"
            ct.contains("aac") -> "aac"
            else -> "m4a"
        }
    }
}
