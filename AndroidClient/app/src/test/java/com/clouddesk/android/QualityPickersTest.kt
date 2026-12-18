package com.clouddesk.android

import com.clouddesk.android.core.BitrateChoice
import com.clouddesk.android.core.ControlOut
import com.clouddesk.android.core.FpsChoice
import com.clouddesk.android.core.QualityPickers
import com.clouddesk.android.core.QualityPreset
import com.clouddesk.android.core.QualityPresets
import com.clouddesk.android.core.ResolutionChoice
import com.clouddesk.android.core.Wire
import com.clouddesk.android.core.long
import com.clouddesk.android.core.str
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class QualityPickersTest {

    @Test
    fun pickersAreIndependentAndSentAsCustom() {
        val choice = QualityPickers.choice(
            ResolutionChoice.P720, FpsChoice.FPS120, BitrateChoice.MBPS32,
        )
        assertEquals(QualityPreset.CUSTOM, choice.preset)
        assertEquals(1280, choice.width)
        assertEquals(720, choice.height)
        assertEquals(120, choice.fps)
        assertEquals(32_000, choice.kbps)

        val wire = Wire.parseObject(ControlOut.quality(choice))!!
        assertEquals("quality", wire.str("t"))
        assertEquals("custom", wire.str("preset"))
        assertEquals(1280L, wire.long("w"))
        assertEquals(720L, wire.long("h"))
        assertEquals(120L, wire.long("fps"))
        assertEquals(32_000L, wire.long("kbps"))
    }

    @Test
    fun autoBitrateScalesWithResolutionAndFps() {
        val low = QualityPickers.autoKbps(1280, 720, 15)
        val high = QualityPickers.autoKbps(3840, 2160, 60)
        assertTrue(low in QualityPresets.MIN_KBPS..QualityPresets.MAX_KBPS)
        assertTrue(high in QualityPresets.MIN_KBPS..QualityPresets.MAX_KBPS)
        assertTrue("higher res/fps should estimate more bitrate", high > low)

        val auto = QualityPickers.choice(
            ResolutionChoice.P1080, FpsChoice.FPS30, BitrateChoice.AUTO,
        )
        assertEquals(QualityPickers.autoKbps(1920, 1080, 30), auto.kbps)
    }

    @Test
    fun nativeResolutionOmitsWidthHeight() {
        val choice = QualityPickers.choice(
            ResolutionChoice.NATIVE, FpsChoice.FPS60, BitrateChoice.AUTO,
        )
        val wire = Wire.parseObject(ControlOut.quality(choice))!!
        assertEquals("custom", wire.str("preset"))
        assertEquals(null, wire.long("w"))
        assertEquals(null, wire.long("h"))
        assertEquals(60L, wire.long("fps"))
    }

    @Test
    fun fpsChoicesCover15To120() {
        assertEquals(listOf(15, 30, 60, 120), FpsChoice.entries.map { it.fps })
    }
}
