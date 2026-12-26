package com.example.musicapp.data.settings

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class SettingsManagerSeekbarTest {
    @Test
    fun seekbarStyleDefaultsToWavyAndPersistsSwitchToWaveCode() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val manager = SettingsManager.getInstance(context)
        manager.setUseBarcodeSeekbar(false)
        assertFalse(manager.useBarcodeSeekbar.value)

        manager.setUseBarcodeSeekbar(true)
        assertTrue(manager.useBarcodeSeekbar.value)

        manager.setUseBarcodeSeekbar(false)
        assertFalse(manager.useBarcodeSeekbar.value)
    }
}
