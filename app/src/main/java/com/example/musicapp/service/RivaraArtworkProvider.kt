package com.example.musicapp.service

import android.content.ContentProvider
import android.content.ContentValues
import android.content.Context
import android.database.Cursor
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.graphics.Shader
import android.net.Uri
import android.os.ParcelFileDescriptor
import com.example.musicapp.data.cache.ArtworkCache
import java.io.File
import java.io.FileNotFoundException
import java.io.FileOutputStream

/**
 * Exposes cached track artwork and branded Rivara category artwork over `content://` URIs.
 *
 * Android Auto's head-unit process does not reliably fetch external `https://` icon URIs for
 * browse items, queue entries, or offline tracks; serving them from a local ContentProvider
 * ensures every thumbnail resolves cleanly both online and offline.
 */
class RivaraArtworkProvider : ContentProvider() {

    override fun onCreate(): Boolean = true

    override fun getType(uri: Uri): String = "image/png"

    override fun openFile(uri: Uri, mode: String): ParcelFileDescriptor {
        val ctx = context ?: throw FileNotFoundException("No context")
        if (mode.contains("w", ignoreCase = true)) {
            throw SecurityException("Read-only artwork provider")
        }

        val kind = if (uri.pathSegments.firstOrNull() == "kind") {
            uri.pathSegments.getOrNull(1)
        } else {
            null
        }
        if (!kind.isNullOrBlank()) {
            val iconFile = ensureKindFile(ctx, kind)
            return ParcelFileDescriptor.open(iconFile, ParcelFileDescriptor.MODE_READ_ONLY)
        }

        val videoId = uri.getQueryParameter("id").orEmpty()
        val url = uri.getQueryParameter("u").orEmpty()
        val cached = ArtworkCache.getOrFetchFile(ctx, videoId, url)
            ?: ensureKindFile(ctx, KIND_DEFAULT)
        return ParcelFileDescriptor.open(cached, ParcelFileDescriptor.MODE_READ_ONLY)
    }

    override fun query(
        uri: Uri,
        projection: Array<out String>?,
        selection: String?,
        selectionArgs: Array<out String>?,
        sortOrder: String?
    ): Cursor? = null

    override fun insert(uri: Uri, values: ContentValues?): Uri? = null

    override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?): Int = 0

    override fun update(
        uri: Uri,
        values: ContentValues?,
        selection: String?,
        selectionArgs: Array<out String>?
    ): Int = 0

    companion object {
        const val AUTHORITY = "com.example.musicapp.artwork"
        const val KIND_DEFAULT = "default"
        const val KIND_LIKED = "liked"
        const val KIND_DOWNLOADS = "downloads"
        const val KIND_PLAYLISTS = "playlists"
        const val KIND_HOME = "home"
        const val KIND_SHOWS = "shows"
        const val KIND_SHUFFLE = "shuffle"
        const val KIND_RADIO = "radio"

        fun uriFor(videoId: String, url: String, fallbackKind: String = KIND_DEFAULT): Uri {
            if (videoId.isBlank() && url.isBlank()) return kindUri(fallbackKind)
            return Uri.Builder()
                .scheme("content")
                .authority(AUTHORITY)
                .appendPath("art")
                .appendQueryParameter("id", videoId)
                .appendQueryParameter("u", url)
                .build()
        }

        fun kindUri(kind: String): Uri = Uri.Builder()
            .scheme("content")
            .authority(AUTHORITY)
            .appendPath("kind")
            .appendPath(kind)
            .build()

        fun ensureKindFile(context: Context, kind: String): File {
            val dir = File(context.applicationContext.cacheDir, "aa_icons").apply { if (!exists()) mkdirs() }
            val cleanKind = kind.replace(Regex("[^a-z0-9_-]"), "_").ifBlank { KIND_DEFAULT }
            val file = File(dir, "v2_$cleanKind.png")
            if (file.exists() && file.length() > 128) return file
            val bitmap = renderKindBitmap(cleanKind)
            val tmp = File(dir, "${file.name}.tmp")
            FileOutputStream(tmp).use { out -> bitmap.compress(Bitmap.CompressFormat.PNG, 100, out) }
            bitmap.recycle()
            tmp.renameTo(file)
            return file
        }

        fun renderKindBitmap(kind: String, sizePx: Int = 512): Bitmap {
            val bmp = Bitmap.createBitmap(sizePx, sizePx, Bitmap.Config.ARGB_8888)
            val canvas = Canvas(bmp)
            val s = sizePx.toFloat()

            val (c1, c2) = when (kind) {
                KIND_LIKED -> 0xFF7344E8.toInt() to 0xFF14285B.toInt()
                KIND_DOWNLOADS -> 0xFF00A99B.toInt() to 0xFF0A2540.toInt()
                KIND_SHUFFLE -> 0xFF00D2FF.toInt() to 0xFF1A1446.toInt()
                KIND_RADIO -> 0xFFE34DAC.toInt() to 0xFF171038.toInt()
                KIND_SHOWS -> 0xFFFF806C.toInt() to 0xFF2B1040.toInt()
                else -> 0xFF111B5B.toInt() to 0xFF00A99B.toInt()
            }

            val bgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                shader = LinearGradient(0f, 0f, s, s, c1, c2, Shader.TileMode.CLAMP)
            }
            canvas.drawRect(0f, 0f, s, s, bgPaint)

            // Subtle ambient highlight
            val glowPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                color = 0x22FFFFFF
            }
            canvas.drawCircle(s * 0.22f, s * 0.22f, s * 0.34f, glowPaint)

            val fgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                color = 0xFFFFFFFF.toInt()
                style = Paint.Style.FILL
            }
            val strokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                color = 0xFFFFFFFF.toInt()
                style = Paint.Style.STROKE
                strokeWidth = s * 0.065f
                strokeCap = Paint.Cap.ROUND
                strokeJoin = Paint.Join.ROUND
            }

            when (kind) {
                KIND_LIKED -> {
                    val path = Path().apply {
                        moveTo(s * 0.50f, s * 0.76f)
                        cubicTo(s * 0.18f, s * 0.56f, s * 0.18f, s * 0.28f, s * 0.36f, s * 0.26f)
                        cubicTo(s * 0.45f, s * 0.25f, s * 0.50f, s * 0.33f, s * 0.50f, s * 0.36f)
                        cubicTo(s * 0.50f, s * 0.33f, s * 0.55f, s * 0.25f, s * 0.64f, s * 0.26f)
                        cubicTo(s * 0.82f, s * 0.28f, s * 0.82f, s * 0.56f, s * 0.50f, s * 0.76f)
                        close()
                    }
                    canvas.drawPath(path, fgPaint)
                }
                KIND_DOWNLOADS -> {
                    canvas.drawLine(s * 0.50f, s * 0.22f, s * 0.50f, s * 0.60f, strokePaint)
                    canvas.drawLine(s * 0.34f, s * 0.45f, s * 0.50f, s * 0.62f, strokePaint)
                    canvas.drawLine(s * 0.66f, s * 0.45f, s * 0.50f, s * 0.62f, strokePaint)
                    canvas.drawLine(s * 0.28f, s * 0.74f, s * 0.72f, s * 0.74f, strokePaint)
                }
                KIND_SHUFFLE -> {
                    val p1 = Path().apply {
                        moveTo(s * 0.24f, s * 0.35f)
                        lineTo(s * 0.42f, s * 0.35f)
                        lineTo(s * 0.58f, s * 0.65f)
                        lineTo(s * 0.76f, s * 0.65f)
                    }
                    val p2 = Path().apply {
                        moveTo(s * 0.24f, s * 0.65f)
                        lineTo(s * 0.42f, s * 0.65f)
                        lineTo(s * 0.58f, s * 0.35f)
                        lineTo(s * 0.76f, s * 0.35f)
                    }
                    canvas.drawPath(p1, strokePaint)
                    canvas.drawPath(p2, strokePaint)
                    canvas.drawLine(s * 0.68f, s * 0.27f, s * 0.77f, s * 0.35f, strokePaint)
                    canvas.drawLine(s * 0.68f, s * 0.43f, s * 0.77f, s * 0.35f, strokePaint)
                    canvas.drawLine(s * 0.68f, s * 0.57f, s * 0.77f, s * 0.65f, strokePaint)
                    canvas.drawLine(s * 0.68f, s * 0.73f, s * 0.77f, s * 0.65f, strokePaint)
                }
                KIND_RADIO -> {
                    canvas.drawCircle(s * 0.50f, s * 0.54f, s * 0.08f, fgPaint)
                    canvas.drawArc(RectF(s * 0.34f, s * 0.38f, s * 0.66f, s * 0.70f), -210f, 60f, false, strokePaint)
                    canvas.drawArc(RectF(s * 0.34f, s * 0.38f, s * 0.66f, s * 0.70f), -30f, 60f, false, strokePaint)
                    canvas.drawArc(RectF(s * 0.20f, s * 0.24f, s * 0.80f, s * 0.84f), -215f, 70f, false, strokePaint)
                    canvas.drawArc(RectF(s * 0.20f, s * 0.24f, s * 0.80f, s * 0.84f), -35f, 70f, false, strokePaint)
                }
                else -> {
                    // Rivara stylized music note
                    canvas.drawCircle(s * 0.41f, s * 0.66f, s * 0.115f, fgPaint)
                    canvas.drawLine(s * 0.50f, s * 0.66f, s * 0.50f, s * 0.25f, strokePaint)
                    val flag = Path().apply {
                        moveTo(s * 0.48f, s * 0.24f)
                        cubicTo(s * 0.68f, s * 0.30f, s * 0.74f, s * 0.46f, s * 0.62f, s * 0.57f)
                        cubicTo(s * 0.66f, s * 0.44f, s * 0.58f, s * 0.36f, s * 0.48f, s * 0.34f)
                        close()
                    }
                    canvas.drawPath(flag, fgPaint)
                }
            }
            return bmp
        }
    }
}
