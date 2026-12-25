package com.example.musicapp.wear.audio

import android.content.Context
import android.content.Intent
import android.media.AudioDeviceCallback
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Bluetooth
import androidx.compose.material.icons.filled.Speaker
import androidx.compose.material.icons.filled.Watch
import androidx.compose.ui.graphics.vector.ImageVector
import com.example.musicapp.wear.playback.WatchPlaybackService
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

enum class WatchAudioType {
    WATCH_SPEAKER,
    BLUETOOTH,
    OTHER
}

data class WatchAudioDevice(
    val id: String,
    val name: String,
    val type: WatchAudioType,
    val isSelected: Boolean,
    val deviceInfo: AudioDeviceInfo?
) {
    val icon: ImageVector
        get() = when (type) {
            WatchAudioType.WATCH_SPEAKER -> Icons.Default.Watch
            WatchAudioType.BLUETOOTH -> Icons.Default.Bluetooth
            WatchAudioType.OTHER -> Icons.Default.Speaker
        }
}

class WatchAudioDeviceManager private constructor(private val context: Context) {
    private val audioManager = context.getSystemService(Context.AUDIO_SERVICE) as AudioManager
    private val _devices = MutableStateFlow<List<WatchAudioDevice>>(emptyList())
    val devices: StateFlow<List<WatchAudioDevice>> = _devices.asStateFlow()

    private val _selectedId = MutableStateFlow<String>("speaker")
    val selectedId: StateFlow<String> = _selectedId.asStateFlow()

    init {
        refresh()
        audioManager.registerAudioDeviceCallback(object : AudioDeviceCallback() {
            override fun onAudioDevicesAdded(added: Array<out AudioDeviceInfo>?) = refresh()
            override fun onAudioDevicesRemoved(removed: Array<out AudioDeviceInfo>?) = refresh()
        }, Handler(Looper.getMainLooper()))
    }

    fun refresh() {
        val raw = audioManager.getDevices(AudioManager.GET_DEVICES_OUTPUTS)
        val list = mutableListOf<WatchAudioDevice>()

        // Watch speaker
        val speakerInfo = raw.firstOrNull { it.type == AudioDeviceInfo.TYPE_BUILTIN_SPEAKER }
        val isSpeaker = _selectedId.value == "speaker"
        list.add(
            WatchAudioDevice(
                id = "speaker",
                name = "Watch Speaker",
                type = WatchAudioType.WATCH_SPEAKER,
                isSelected = isSpeaker,
                deviceInfo = speakerInfo
            )
        )

        // Connected Bluetooth devices
        val btTypes = setOf(
            AudioDeviceInfo.TYPE_BLUETOOTH_A2DP,
            AudioDeviceInfo.TYPE_BLE_HEADSET,
            AudioDeviceInfo.TYPE_BLE_SPEAKER,
            AudioDeviceInfo.TYPE_BLUETOOTH_SCO,
            AudioDeviceInfo.TYPE_HEARING_AID
        )
        val seen = mutableSetOf<String>()
        raw.filter { it.type in btTypes && it.isSink }.forEach { dev ->
            val devName = dev.productName?.toString()?.trim().orEmpty().ifBlank { "Bluetooth Audio" }
            val id = "bt_${dev.id}_$devName"
            if (seen.add(id)) {
                list.add(
                    WatchAudioDevice(
                        id = id,
                        name = devName,
                        type = WatchAudioType.BLUETOOTH,
                        isSelected = _selectedId.value == id,
                        deviceInfo = dev
                    )
                )
            }
        }

        _devices.value = list

        // If previously selected device disconnected, revert to watch speaker
        if (_selectedId.value != "speaker" && list.none { it.id == _selectedId.value }) {
            selectDevice("speaker")
        }
    }

    fun selectDevice(id: String) {
        _selectedId.value = id
        refresh()
        WatchPlaybackService.setPreferredAudioDevice(activeDeviceInfo())
    }

    fun activeDeviceInfo(): AudioDeviceInfo? =
        _devices.value.firstOrNull { it.isSelected }?.deviceInfo

    fun getActiveDevice(): WatchAudioDevice =
        _devices.value.firstOrNull { it.isSelected }
            ?: _devices.value.firstOrNull()
            ?: WatchAudioDevice("speaker", "Watch Speaker", WatchAudioType.WATCH_SPEAKER, true, null)

    fun openBluetoothSettings() {
        runCatching {
            val intent = Intent(Settings.ACTION_BLUETOOTH_SETTINGS).apply {
                flags = Intent.FLAG_ACTIVITY_NEW_TASK
            }
            context.startActivity(intent)
        }
    }

    companion object {
        @Volatile
        private var instance: WatchAudioDeviceManager? = null
        fun get(context: Context): WatchAudioDeviceManager = instance ?: synchronized(this) {
            instance ?: WatchAudioDeviceManager(context.applicationContext).also { instance = it }
        }
    }
}
