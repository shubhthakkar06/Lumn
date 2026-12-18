package com.example.musicapp.data.update

import android.app.Activity
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageInstaller
import android.net.Uri
import android.os.Build
import android.provider.Settings
import androidx.core.app.NotificationCompat
import com.example.musicapp.MainActivity
import com.example.musicapp.R
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.File
import java.io.FileOutputStream
import java.util.concurrent.TimeUnit

sealed interface UpdateProgressState {
    object Idle : UpdateProgressState
    data class Downloading(
        val versionName: String,
        val progress: Float,
        val downloadedMb: Float,
        val totalMb: Float
    ) : UpdateProgressState
    data class Verifying(val versionName: String) : UpdateProgressState
    data class NeedsInstallPermission(val versionName: String, val apkPath: String) : UpdateProgressState
    data class Installing(val versionName: String) : UpdateProgressState
    data class Failed(
        val message: String,
        val versionName: String? = null,
        val versionCode: Long = 0L,
        val apkUrl: String? = null
    ) : UpdateProgressState
}

/**
 * Downloads Rivara APK releases inside the app in the background while playback continues,
 * installs them via Android's [PackageInstaller] without opening a browser, and automatically
 * reopens [MainActivity] when the package replacement completes.
 */
class AppUpdater private constructor(private val context: Context) {
    private val appContext = context.applicationContext
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val client = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(45, TimeUnit.SECONDS)
        .callTimeout(240, TimeUnit.SECONDS)
        .followRedirects(true)
        .followSslRedirects(true)
        .retryOnConnectionFailure(true)
        .build()

    private val _state = MutableStateFlow<UpdateProgressState>(UpdateProgressState.Idle)
    val state: StateFlow<UpdateProgressState> = _state.asStateFlow()

    private var downloadJob: Job? = null
    private var pendingApkFile: File? = null
    private var pendingVersionName: String = ""

    private fun updatesDir(): File = File(appContext.filesDir, "updates").apply { if (!exists()) mkdirs() }

    fun dismiss() {
        if (_state.value !is UpdateProgressState.Downloading && _state.value !is UpdateProgressState.Installing) {
            _state.value = UpdateProgressState.Idle
        }
    }

    fun cleanupOldUpdates() {
        scope.launch {
            runCatching {
                updatesDir().listFiles()?.forEach { it.delete() }
            }
        }
    }

    fun clearCompletedNotification() {
        runCatching {
            val nm = appContext.getSystemService(NotificationManager::class.java)
            nm?.cancel(UPDATE_DONE_NOTIFICATION_ID)
        }
    }

    fun startInAppUpdate(versionName: String, versionCode: Long, apkUrl: String) {
        val current = _state.value
        if (current is UpdateProgressState.Downloading || current is UpdateProgressState.Installing) return

        downloadJob?.cancel()
        downloadJob = scope.launch {
            val targetApk = File(updatesDir(), "Rivara-$versionCode.apk")
            val tempFile = File(updatesDir(), "Rivara-$versionCode.apk.tmp")
            try {
                // Clear stale partial files first.
                updatesDir().listFiles()?.filter { it != targetApk }?.forEach { it.delete() }

                _state.value = UpdateProgressState.Downloading(versionName, 0.02f, 0f, 0f)

                val request = Request.Builder()
                    .url(apkUrl)
                    .header("Accept", "application/vnd.android.package-archive, application/octet-stream, */*")
                    .header("User-Agent", "RivaraUpdater/1.0 (Android)")
                    .build()

                client.newCall(request).execute().use { response ->
                    if (!response.isSuccessful) {
                        _state.value = UpdateProgressState.Failed("Download failed (HTTP ${response.code})", versionName, versionCode, apkUrl)
                        return@launch
                    }
                    val body = response.body ?: run {
                        _state.value = UpdateProgressState.Failed("Empty APK response", versionName, versionCode, apkUrl)
                        return@launch
                    }
                    val totalBytes = body.contentLength()
                    var downloaded = 0L
                    var lastEmitMs = 0L

                    body.byteStream().use { input ->
                        FileOutputStream(tempFile).buffered(64 * 1024).use { output ->
                            val buf = ByteArray(64 * 1024)
                            while (true) {
                                val read = input.read(buf)
                                if (read == -1) break
                                output.write(buf, 0, read)
                                downloaded += read
                                val now = System.currentTimeMillis()
                                if (now - lastEmitMs >= 150L || (totalBytes > 0 && downloaded >= totalBytes)) {
                                    lastEmitMs = now
                                    val fraction = if (totalBytes > 0) (downloaded.toFloat() / totalBytes).coerceIn(0.02f, 1f) else 0.35f
                                    _state.value = UpdateProgressState.Downloading(
                                        versionName = versionName,
                                        progress = fraction,
                                        downloadedMb = downloaded / (1024f * 1024f),
                                        totalMb = if (totalBytes > 0) totalBytes / (1024f * 1024f) else 0f
                                    )
                                }
                            }
                        }
                    }
                }

                _state.value = UpdateProgressState.Verifying(versionName)
                if (!isValidApkFile(tempFile)) {
                    tempFile.delete()
                    _state.value = UpdateProgressState.Failed("Downloaded update package was incomplete or invalid", versionName, versionCode, apkUrl)
                    return@launch
                }

                if (targetApk.exists()) targetApk.delete()
                if (!tempFile.renameTo(targetApk)) {
                    tempFile.delete()
                    _state.value = UpdateProgressState.Failed("Could not stage update file", versionName, versionCode, apkUrl)
                    return@launch
                }

                installDownloadedApk(targetApk, versionName)
            } catch (e: Exception) {
                tempFile.delete()
                _state.value = UpdateProgressState.Failed(e.message ?: "Update download failed", versionName, versionCode, apkUrl)
            }
        }
    }

    fun requestInstallPermission(activity: Activity) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val intent = Intent(
                Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                Uri.parse("package:${appContext.packageName}")
            )
            runCatching { activity.startActivity(intent) }
        }
    }

    fun resumePendingInstallIfPermitted() {
        val file = pendingApkFile ?: return
        if (!file.exists()) {
            pendingApkFile = null
            return
        }
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O || appContext.packageManager.canRequestPackageInstalls()) {
            val version = pendingVersionName
            pendingApkFile = null
            scope.launch {
                installDownloadedApk(file, version)
            }
        }
    }

    private fun installDownloadedApk(apkFile: File, versionName: String) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && !appContext.packageManager.canRequestPackageInstalls()) {
            pendingApkFile = apkFile
            pendingVersionName = versionName
            _state.value = UpdateProgressState.NeedsInstallPermission(versionName, apkFile.absolutePath)
            return
        }

        _state.value = UpdateProgressState.Installing(versionName)
        var session: PackageInstaller.Session? = null
        try {
            val installer = appContext.packageManager.packageInstaller
            val params = PackageInstaller.SessionParams(PackageInstaller.SessionParams.MODE_FULL_INSTALL).apply {
                setAppPackageName(appContext.packageName)
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                    setRequireUserAction(PackageInstaller.SessionParams.USER_ACTION_NOT_REQUIRED)
                }
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    setPackageSource(PackageInstaller.PACKAGE_SOURCE_DOWNLOADED_FILE)
                }
            }
            val sessionId = installer.createSession(params)
            session = installer.openSession(sessionId)

            apkFile.inputStream().buffered(64 * 1024).use { input ->
                session.openWrite("rivara_update.apk", 0, apkFile.length()).use { out ->
                    input.copyTo(out, 64 * 1024)
                    session.fsync(out)
                }
            }

            val callbackIntent = Intent(appContext, UpdateInstallResultReceiver::class.java).apply {
                putExtra(EXTRA_VERSION_NAME, versionName)
            }
            val pendingFlags = PendingIntent.FLAG_UPDATE_CURRENT or
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) PendingIntent.FLAG_MUTABLE else 0
            val statusReceiver = PendingIntent.getBroadcast(appContext, sessionId, callbackIntent, pendingFlags)
            session.commit(statusReceiver.intentSender)
        } catch (e: Exception) {
            runCatching { session?.abandon() }
            _state.value = UpdateProgressState.Failed(e.message ?: "Could not start update install", versionName)
        }
    }

    internal fun onInstallCallback(status: Int, message: String?, confirmIntent: Intent?, versionName: String) {
        when (status) {
            PackageInstaller.STATUS_PENDING_USER_ACTION -> {
                if (confirmIntent != null) {
                    confirmIntent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    runCatching { appContext.startActivity(confirmIntent) }
                        .onFailure {
                            _state.value = UpdateProgressState.Failed("Open installer prompt failed", versionName)
                        }
                } else {
                    _state.value = UpdateProgressState.Failed("Installer confirmation unavailable", versionName)
                }
            }
            PackageInstaller.STATUS_SUCCESS -> {
                _state.value = UpdateProgressState.Idle
            }
            PackageInstaller.STATUS_FAILURE_ABORTED -> {
                _state.value = UpdateProgressState.Idle
            }
            else -> {
                _state.value = UpdateProgressState.Failed(
                    message?.takeIf { it.isNotBlank() } ?: "Update could not be installed (code $status)",
                    versionName
                )
            }
        }
    }

    companion object {
        private const val MIN_APK_BYTES = 1_000_000L
        internal const val EXTRA_VERSION_NAME = "rivara_update_version"
        internal const val UPDATE_CHANNEL_ID = "app_updates"
        internal const val UPDATE_DONE_NOTIFICATION_ID = 4701

        internal fun isValidApkFile(file: File): Boolean {
            if (!file.exists() || file.length() < MIN_APK_BYTES) return false
            val magic = ByteArray(2)
            val read = file.inputStream().use { it.read(magic) }
            return read == 2 && magic[0] == 'P'.code.toByte() && magic[1] == 'K'.code.toByte()
        }

        @Volatile
        private var instance: AppUpdater? = null

        fun getInstance(context: Context): AppUpdater = instance ?: synchronized(this) {
            instance ?: AppUpdater(context.applicationContext).also { instance = it }
        }
    }
}

/** Receives [PackageInstaller] session commit results and forwards user confirmation or failure to [AppUpdater]. */
class UpdateInstallResultReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val status = intent.getIntExtra(PackageInstaller.EXTRA_STATUS, PackageInstaller.STATUS_FAILURE)
        val message = intent.getStringExtra(PackageInstaller.EXTRA_STATUS_MESSAGE)
        val versionName = intent.getStringExtra(AppUpdater.EXTRA_VERSION_NAME).orEmpty()
        val confirmIntent = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            intent.getParcelableExtra(Intent.EXTRA_INTENT, Intent::class.java)
        } else {
            @Suppress("DEPRECATION")
            intent.getParcelableExtra(Intent.EXTRA_INTENT)
        }
        AppUpdater.getInstance(context).onInstallCallback(status, message, confirmIntent, versionName)
    }
}

/**
 * Triggered by Android right after Rivara finishes updating itself. Cleans staged APKs and
 * reopens [MainActivity] automatically (with a high-priority tap-to-open fallback if the OS
 * blocks background activity starts).
 */
class UpdatePackageReplacedReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != Intent.ACTION_MY_PACKAGE_REPLACED) return
        val appContext = context.applicationContext
        AppUpdater.getInstance(appContext).cleanupOldUpdates()

        val launch = Intent(appContext, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP
        }
        runCatching { appContext.startActivity(launch) }

        runCatching {
            val nm = appContext.getSystemService(NotificationManager::class.java) ?: return@runCatching
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                nm.createNotificationChannel(
                    NotificationChannel(
                        AppUpdater.UPDATE_CHANNEL_ID,
                        "App Updates",
                        NotificationManager.IMPORTANCE_HIGH
                    ).apply { description = "Notifies when Rivara finishes updating" }
                )
            }
            val pi = PendingIntent.getActivity(
                appContext,
                AppUpdater.UPDATE_DONE_NOTIFICATION_ID,
                launch,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
            val notification = NotificationCompat.Builder(appContext, AppUpdater.UPDATE_CHANNEL_ID)
                .setSmallIcon(R.drawable.ic_rivara_notification)
                .setContentTitle("Rivara updated")
                .setContentText("Tap to open the new version")
                .setAutoCancel(true)
                .setPriority(NotificationCompat.PRIORITY_HIGH)
                .setContentIntent(pi)
                .setFullScreenIntent(pi, true)
                .build()
            nm.notify(AppUpdater.UPDATE_DONE_NOTIFICATION_ID, notification)
        }
    }
}
