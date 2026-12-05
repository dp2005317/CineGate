package com.example.cinema.camera

import android.hardware.camera2.params.ColorSpaceTransform
import android.hardware.camera2.params.RggbChannelVector
import android.util.Rational
import kotlin.math.ln
import kotlin.math.pow
import kotlin.math.roundToInt

object ColorMath {

    /**
     * Standard cinema shutter fractions (1/24 to 1/8000).
     */
    val SHUTTER_DENOMINATORS = listOf(
        24, 25, 30, 48, 50, 60, 96, 100, 120, 180, 200, 250, 320, 400, 500, 640, 800, 1000,
        1250, 1600, 2000, 2500, 3200, 4000, 6000, 8000
    )

    /**
     * Computes sensor exposure duration in nanoseconds from shutter angle and fps.
     * 180-degree shutter rule: exposure = (angle / 360) * (1 / fps)
     */
    fun exposureNsFromAngle(shutterAngleDeg: Float, fps: Int): Long {
        val safeFps = fps.coerceAtLeast(1)
        val safeAngle = shutterAngleDeg.coerceIn(11.25f, 360f)
        val seconds = (safeAngle / 360.0) * (1.0 / safeFps.toDouble())
        return (seconds * 1_000_000_000.0).toLong().coerceAtLeast(100_000L)
    }

    fun exposureNsFromDenominator(denominator: Int): Long {
        val safeDen = denominator.coerceIn(1, 16000)
        return (1_000_000_000.0 / safeDen.toDouble()).toLong()
    }

    fun formatShutterSpeed(exposureNs: Long): String {
        if (exposureNs <= 0L) return "1/48"
        val denom = (1_000_000_000.0 / exposureNs.toDouble()).roundToInt().coerceAtLeast(1)
        return "1/$denom"
    }

    fun formatShutterAngle(exposureNs: Long, fps: Int): String {
        if (exposureNs <= 0L || fps <= 0) return "180°"
        val angle = (exposureNs.toDouble() / 1_000_000_000.0) * fps.toDouble() * 360.0
        return "${angle.roundToInt().coerceIn(1, 360)}°"
    }

    /**
     * Converts Kelvin color temperature (2000K..10000K) and green/magenta tint (-50..+50)
     * into Camera2 RggbChannelVector gains using Tanner Helland's blackbody approximation
     * normalized for sensor white-balance compensation.
     */
    fun kelvinTintToRggbGains(kelvin: Int, tint: Int): RggbChannelVector {
        val temp = kelvin.coerceIn(2000, 10000) / 100.0

        val rLight: Double
        val gLight: Double
        val bLight: Double

        if (temp <= 66.0) {
            rLight = 255.0
            gLight = (99.4708025861 * ln(temp) - 161.1195681661).coerceIn(1.0, 255.0)
            bLight = if (temp <= 19.0) {
                1.0
            } else {
                (138.5177312231 * ln(temp - 10.0) - 305.0447927307).coerceIn(1.0, 255.0)
            }
        } else {
            rLight = (329.698727446 * (temp - 60.0).pow(-0.1332047592)).coerceIn(1.0, 255.0)
            gLight = (288.1221695283 * (temp - 60.0).pow(-0.0755148492)).coerceIn(1.0, 255.0)
            bLight = 255.0
        }

        // Convert ambient temperature RGB into compensating sensor gains:
        // Warm scene (~3200K) needs lower red gain / higher blue gain;
        // Cool scene (~7500K) needs higher red gain / lower blue gain.
        // We compute relative to 5600K daylight reference so user setting higher Kelvin warms the image
        // (matching cinema camera WB convention: setting 6500K under 5600K light warms the output).
        val rRef = 255.0
        val gRef = 238.0
        val bRef = 224.0

        var rGain = (rRef / rLight * 1.95).toFloat()
        var gGain = (gRef / gLight * 1.00).toFloat()
        var bGain = (bRef / bLight * 1.85).toFloat()

        // Invert direction so increasing Kelvin warms the shot (standard cinema WB behavior)
        val warmRatio = (kelvin.coerceIn(2000, 10000) / 5600f)
        rGain = (1.85f * warmRatio.pow(0.65f)).coerceIn(0.65f, 4.0f)
        bGain = (1.75f / warmRatio.pow(0.75f)).coerceIn(0.65f, 4.0f)

        // Apply green/magenta tint (-50 = green, +50 = magenta)
        val tintScale = (1.0f - (tint.coerceIn(-50, 50) / 160f)).coerceIn(0.7f, 1.35f)
        gGain = (1.0f * tintScale).coerceIn(0.65f, 2.0f)

        return RggbChannelVector(rGain, gGain, gGain, bGain)
    }

    /**
     * Standard Rec.709 / sRGB identity-balanced ColorSpaceTransform matrix for manual WB.
     */
    fun rec709ColorSpaceTransform(): ColorSpaceTransform {
        val elements = arrayOf(
            Rational(1000, 1000), Rational(0, 1000), Rational(0, 1000),
            Rational(0, 1000), Rational(1000, 1000), Rational(0, 1000),
            Rational(0, 1000), Rational(0, 1000), Rational(1000, 1000)
        )
        return ColorSpaceTransform(elements)
    }

    /**
     * Formats duration in ms and target FPS into SMPTE non-drop timecode HH:MM:SS:FF.
     */
    fun formatSmpteTimecode(durationMs: Long, fps: Int): String {
        val safeFps = fps.coerceAtLeast(1)
        val totalSeconds = durationMs / 1000L
        val hours = (totalSeconds / 3600L) % 24L
        val minutes = (totalSeconds / 60L) % 60L
        val seconds = totalSeconds % 60L
        val frames = (((durationMs % 1000L) * safeFps) / 1000L).coerceIn(0L, (safeFps - 1).toLong())
        return String.format("%02d:%02d:%02d:%02d", hours, minutes, seconds, frames)
    }

    /**
     * Converts elapsed milliseconds to an 8-byte SMPTE 12M BCD timecode for CinemaDNG tag 51043.
     */
    fun encodeSmpteBcdTimecode(durationMs: Long, fps: Int): ByteArray {
        val safeFps = fps.coerceAtLeast(1)
        val totalSeconds = durationMs / 1000L
        val hours = ((totalSeconds / 3600L) % 24L).toInt()
        val minutes = ((totalSeconds / 60L) % 60L).toInt()
        val seconds = (totalSeconds % 60L).toInt()
        val frames = (((durationMs % 1000L) * safeFps) / 1000L).toInt().coerceIn(0, safeFps - 1)

        fun toBcd(v: Int): Byte = (((v / 10) shl 4) or (v % 10)).toByte()
        return byteArrayOf(
            toBcd(frames),
            toBcd(seconds),
            toBcd(minutes),
            toBcd(hours),
            0, 0, 0, 0
        )
    }
}
