package com.example

import android.content.Context
import android.hardware.camera2.CameraCharacteristics
import android.util.Size
import androidx.test.core.app.ApplicationProvider
import com.example.cinema.camera.ColorMath
import com.example.cinema.camera.DeviceCapabilityProfiler
import com.example.cinema.gl.CubeLutParser
import com.example.cinema.model.HardwareTier
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.ByteArrayInputStream

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class ExampleRobolectricTest {

    @Test
    fun appNameMatchesCineGate() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        assertEquals("CineGate", context.getString(R.string.app_name))
    }

    @Test
    fun capabilityProfilerClassifiesAllThreeTiers() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val profiler = DeviceCapabilityProfiler(context)

        assertEquals(
            HardwareTier.TIER_1_RAW,
            profiler.classifyTier(
                hardwareLevel = CameraCharacteristics.INFO_SUPPORTED_HARDWARE_LEVEL_3,
                supportsRawSensor = true,
                supports10BitHlg = true
            )
        )
        assertEquals(
            HardwareTier.TIER_2_10BIT,
            profiler.classifyTier(
                hardwareLevel = CameraCharacteristics.INFO_SUPPORTED_HARDWARE_LEVEL_FULL,
                supportsRawSensor = false,
                supports10BitHlg = true
            )
        )
        assertEquals(
            HardwareTier.TIER_3_LOG_SIM,
            profiler.classifyTier(
                hardwareLevel = CameraCharacteristics.INFO_SUPPORTED_HARDWARE_LEVEL_LIMITED,
                supportsRawSensor = false,
                supports10BitHlg = false
            )
        )
    }

    @Test
    fun openGateSelectorPicksHighest4By3ResolutionForTier3() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val profiler = DeviceCapabilityProfiler(context)
        val candidates = arrayOf(
            Size(3840, 2160), // 16:9
            Size(4000, 3000), // 4:3 above Tier 3 cap
            Size(2880, 2160), // 4:3 ideal Tier 3 Simulated Open Gate
            Size(1440, 1080)  // 4:3 smaller
        )
        val selected = profiler.selectBestOpenGateSize(candidates, HardwareTier.TIER_3_LOG_SIM)
        assertEquals(Size(2880, 2160), selected)
    }

    @Test
    fun colorMathComputes180DegreeShutterAndTimecode() {
        val exp24 = ColorMath.exposureNsFromAngle(180f, 24)
        assertEquals("1/48", ColorMath.formatShutterSpeed(exp24))
        assertEquals("180°", ColorMath.formatShutterAngle(exp24, 24))
        assertEquals("00:01:05:12", ColorMath.formatSmpteTimecode(65_500L, 24))
    }

    @Test
    fun cubeLutParserParsesValid3DLut() {
        val cubeText = buildString {
            appendLine("TITLE \"Test Cinema LUT\"")
            appendLine("LUT_3D_SIZE 2")
            appendLine("DOMAIN_MIN 0.0 0.0 0.0")
            appendLine("DOMAIN_MAX 1.0 1.0 1.0")
            repeat(8) { appendLine("0.1 0.5 0.9") }
        }
        val lut = CubeLutParser.parse(ByteArrayInputStream(cubeText.toByteArray()))
        assertEquals("Test Cinema LUT", lut.title)
        assertEquals(2, lut.size)
        assertEquals(2 * 2 * 2 * 3, lut.rgbData.size)
        assertTrue(lut.rgbData[1] in 0.49f..0.51f)
    }
}
