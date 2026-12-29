package com.example.musicapp.desktop.data

import com.example.musicapp.data.network.OkHttpDownloader
import com.example.musicapp.design.DesktopUpdateInfo
import com.example.musicapp.design.DesktopUpdateParser
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.Request
import java.awt.Desktop
import java.net.URI

/** Checks GitHub-hosted `static/update.json` for optional desktop updates and opens the download link. */
object DesktopUpdater {
    private const val UPDATE_MANIFEST_URL =
        "https://raw.githubusercontent.com/shubhthakkar06/Lumn/main/static/update.json"

    suspend fun checkForUpdate(): DesktopUpdateInfo? = withContext(Dispatchers.IO) {
        runCatching {
            val req = Request.Builder().url(UPDATE_MANIFEST_URL).build()
            OkHttpDownloader.SHARED_CLIENT.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) return@runCatching null
                val body = resp.body?.string().orEmpty()
                DesktopUpdateParser.parseDesktopUpdate(
                    jsonText = body,
                    isWindows = DesktopPreferences.isWindows,
                    currentVersionCode = DesktopPreferences.APP_VERSION_CODE
                )
            }
        }.getOrNull()
    }

    fun openDownloadPage(url: String) {
        runCatching {
            if (Desktop.isDesktopSupported()) {
                Desktop.getDesktop().browse(URI(url))
            }
        }
    }
}
