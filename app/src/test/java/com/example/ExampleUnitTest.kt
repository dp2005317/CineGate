package com.example

import com.example.cinema.camera.ColorMath
import com.example.cinema.gl.CubeLutParser
import com.example.cinema.media.PtsNormalizer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream

class ExampleUnitTest {

    @Test
    fun shutterAngle180RuleAndTimecodeAreAccurate() {
        val exp24 = ColorMath.exposureNsFromAngle(180f, 24)
        assertEquals("1/48", ColorMath.formatShutterSpeed(exp24))
        assertEquals("180°", ColorMath.formatShutterAngle(exp24, 24))

        val exp60 = ColorMath.exposureNsFromAngle(180f, 60)
        assertEquals("1/120", ColorMath.formatShutterSpeed(exp60))

        assertEquals("00:01:05:12", ColorMath.formatSmpteTimecode(65_500L, 24))

        val bcd = ColorMath.encodeSmpteBcdTimecode(65_500L, 24)
        assertEquals(8, bcd.size)
        assertEquals(0x12.toByte(), bcd[0]) // 12 frames
        assertEquals(0x05.toByte(), bcd[1]) // 05 seconds
        assertEquals(0x01.toByte(), bcd[2]) // 01 minute
    }

    @Test
    fun cubeLutParserParses3DTableAndBuiltInPresets() {
        val cubeText = buildString {
            appendLine("# Adobe .cube test")
            appendLine("TITLE \"CineGate Test LUT\"")
            appendLine("LUT_3D_SIZE 2")
            appendLine("DOMAIN_MIN 0.0 0.0 0.0")
            appendLine("DOMAIN_MAX 1.0 1.0 1.0")
            repeat(8) { appendLine("0.15 0.50 0.85") }
        }
        val parsed = CubeLutParser.parse(ByteArrayInputStream(cubeText.toByteArray()))
        assertEquals("CineGate Test LUT", parsed.title)
        assertEquals(2, parsed.size)
        assertEquals(24, parsed.rgbData.size)
        assertTrue(parsed.rgbData[1] in 0.49f..0.51f)

        val kodak = CubeLutParser.generateBuiltInLut("kodak_2383")
        assertEquals(17, kodak.size)
        assertEquals(17 * 17 * 17 * 3, kodak.rgbData.size)
    }

    @Test
    fun ptsNormalizerRebasesToZeroAndStaysMonotonic() {
        val normalizer = PtsNormalizer()
        val uptimeBaseUs = 432_189_000_000L // ~5 days uptime in microseconds
        assertEquals(0L, normalizer.normalize(uptimeBaseUs))
        assertEquals(41_667L, normalizer.normalize(uptimeBaseUs + 41_667L))
        // Duplicate or out-of-order PTS must advance monotonically
        assertEquals(42_667L, normalizer.normalize(uptimeBaseUs + 41_667L))
        assertEquals(43_667L, normalizer.normalize(uptimeBaseUs + 10_000L))
        assertEquals(83_333L, normalizer.normalize(uptimeBaseUs + 83_333L))
        assertEquals(83_333L, normalizer.lastNormalizedPtsUs)
    }
}
