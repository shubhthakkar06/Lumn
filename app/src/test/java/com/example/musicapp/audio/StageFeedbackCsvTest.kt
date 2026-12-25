package com.example.musicapp.audio

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.example.musicapp.audio.director.SpatialMode
import com.example.musicapp.audio.director.StageKeyframe
import com.example.musicapp.audio.director.TransitionSpec
import com.example.musicapp.audio.director.TransitionType
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class StageFeedbackCsvTest {
    private lateinit var context: Context

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        StageFeedbackLogger.clear(context)
    }

    @Test
    fun experimentalBetaDefaultsOffAndCsvExportIncludesHrirConditioningColumns() {
        val defaults = SoundSettings()
        assertFalse("Experimental 3D Stage (beta) must default off", defaults.experimentalStageBetaEnabled)
        assertEquals(SpatialMode.OFF, defaults.spatialMode)
        assertTrue(defaults.itdClampEnabled)
        assertTrue(defaults.highFreqPhaseAlignEnabled)

        val kf = StageKeyframe(1000L, -54f, 12f, 0.3f, 0f, 0.14f, TransitionSpec(TransitionType.HOLD, 0))
        StageFeedbackLogger.append(
            context = context,
            songId = "m2_viva_la_vida",
            songTitle = "Viva La Vida",
            trackPositionMs = 45_200L,
            sectionLabel = "CHORUS 2",
            rating = "hurt",
            bypass = false,
            spatialMode = SpatialMode.FULL,
            hrtfPackId = "mit_kemar_256",
            intensity = 1.0f,
            comfortCap = true,
            itdClampEnabled = false,
            highFreqPhaseAlignEnabled = false,
            activeKeyframes = mapOf("piano" to kf)
        )

        val csvFile = StageFeedbackLogger.exportCsv(context)
        assertTrue(csvFile.exists())
        val lines = csvFile.readLines()
        assertEquals(2, lines.size)
        assertTrue(lines[0].contains("section,rating,bypass,spatial_mode,hrtf_pack_id,intensity,comfort_cap,itd_clamp_enabled,hf_phase_align_enabled,active_keyframes_json"))
        assertTrue(lines[1].contains("CHORUS 2"))
        assertTrue(lines[1].contains("hurt"))
        assertTrue(lines[1].contains("false,false"))
    }
}
