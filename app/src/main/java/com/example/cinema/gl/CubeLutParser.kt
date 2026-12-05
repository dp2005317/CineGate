package com.example.cinema.gl

import java.io.BufferedReader
import java.io.InputStream
import java.io.InputStreamReader
import kotlin.math.pow

data class CubeLut3D(
    val title: String,
    val size: Int,
    val domainMin: FloatArray = floatArrayOf(0f, 0f, 0f),
    val domainMax: FloatArray = floatArrayOf(1f, 1f, 1f),
    /** Interleaved RGB float values (size * size * size * 3), R-fastest order for GL_TEXTURE_3D */
    val rgbData: FloatArray
)

object CubeLutParser {

    /**
     * Parses a standard Adobe .cube 3D LUT file into a FloatArray ready for GL_TEXTURE_3D upload.
     */
    fun parse(inputStream: InputStream, fallbackTitle: String = "Custom LUT"): CubeLut3D {
        var title = fallbackTitle
        var size = 0
        var domainMin = floatArrayOf(0f, 0f, 0f)
        var domainMax = floatArrayOf(1f, 1f, 1f)
        val values = ArrayList<Float>(33 * 33 * 33 * 3)

        BufferedReader(InputStreamReader(inputStream)).use { reader ->
            var line: String? = reader.readLine()
            while (line != null) {
                val trimmed = line.trim()
                if (trimmed.isNotEmpty() && !trimmed.startsWith("#")) {
                    when {
                        trimmed.startsWith("TITLE", ignoreCase = true) -> {
                            title = trimmed.substringAfter(" ").trim().trim('"')
                        }
                        trimmed.startsWith("LUT_3D_SIZE", ignoreCase = true) -> {
                            size = trimmed.split(Regex("\\s+")).getOrNull(1)?.toIntOrNull() ?: 0
                        }
                        trimmed.startsWith("DOMAIN_MIN", ignoreCase = true) -> {
                            val parts = trimmed.split(Regex("\\s+"))
                            if (parts.size >= 4) {
                                domainMin = floatArrayOf(
                                    parts[1].toFloatOrNull() ?: 0f,
                                    parts[2].toFloatOrNull() ?: 0f,
                                    parts[3].toFloatOrNull() ?: 0f
                                )
                            }
                        }
                        trimmed.startsWith("DOMAIN_MAX", ignoreCase = true) -> {
                            val parts = trimmed.split(Regex("\\s+"))
                            if (parts.size >= 4) {
                                domainMax = floatArrayOf(
                                    parts[1].toFloatOrNull() ?: 1f,
                                    parts[2].toFloatOrNull() ?: 1f,
                                    parts[3].toFloatOrNull() ?: 1f
                                )
                            }
                        }
                        trimmed.startsWith("LUT_1D_SIZE", ignoreCase = true) -> {
                            // Ignore 1D header; only 3D LUTs are loaded into GL_TEXTURE_3D
                        }
                        else -> {
                            val parts = trimmed.split(Regex("\\s+"))
                            if (parts.size >= 3) {
                                val r = parts[0].toFloatOrNull()
                                val g = parts[1].toFloatOrNull()
                                val b = parts[2].toFloatOrNull()
                                if (r != null && g != null && b != null) {
                                    values.add(r.coerceIn(0f, 1f))
                                    values.add(g.coerceIn(0f, 1f))
                                    values.add(b.coerceIn(0f, 1f))
                                }
                            }
                        }
                    }
                }
                line = reader.readLine()
            }
        }

        require(size in 2..65) { "Unsupported or missing LUT_3D_SIZE: $size" }
        val expectedFloats = size * size * size * 3
        require(values.size >= expectedFloats) {
            "Incomplete .cube LUT data: expected $expectedFloats floats, got ${values.size}"
        }

        val rgbArray = FloatArray(expectedFloats) { values[it] }
        return CubeLut3D(
            title = title.ifBlank { fallbackTitle },
            size = size,
            domainMin = domainMin,
            domainMax = domainMax,
            rgbData = rgbArray
        )
    }

    /**
     * Generates built-in 17x17x17 cinema 3D LUTs so Log monitoring works immediately out-of-the-box.
     */
    fun generateBuiltInLut(id: String): CubeLut3D {
        val size = 17
        val data = FloatArray(size * size * size * 3)
        var idx = 0
        for (b in 0 until size) {
            val bf = b.toFloat() / (size - 1)
            for (g in 0 until size) {
                val gf = g.toFloat() / (size - 1)
                for (r in 0 until size) {
                    val rf = r.toFloat() / (size - 1)
                    val (ro, go, bo) = when (id) {
                        "kodak_2383" -> transformKodak2383(rf, gf, bf)
                        "teal_amber" -> transformTealAmber(rf, gf, bf)
                        else -> transformLogToRec709(rf, gf, bf)
                    }
                    data[idx++] = ro.coerceIn(0f, 1f)
                    data[idx++] = go.coerceIn(0f, 1f)
                    data[idx++] = bo.coerceIn(0f, 1f)
                }
            }
        }

        val title = when (id) {
            "kodak_2383" -> "Kodak 2383 Print"
            "teal_amber" -> "Anamorphic Teal/Amber"
            else -> "CineLog → Rec.709"
        }
        return CubeLut3D(title = title, size = size, rgbData = data)
    }

    private fun sCurve(x: Float, contrast: Float, pivot: Float = 0.44f): Float {
        val shifted = (x - pivot) * contrast + pivot
        val clamped = shifted.coerceIn(0f, 1f)
        // Smoothstep-weighted contrast curve
        val smooth = clamped * clamped * (3f - 2f * clamped)
        return (clamped * 0.45f + smooth * 0.55f).coerceIn(0f, 1f)
    }

    private fun transformLogToRec709(r: Float, g: Float, b: Float): Triple<Float, Float, Float> {
        val rc = sCurve(r, 1.38f, 0.43f)
        val gc = sCurve(g, 1.38f, 0.43f)
        val bc = sCurve(b, 1.38f, 0.43f)
        val luma = 0.2126f * rc + 0.7152f * gc + 0.0722f * bc
        val sat = 1.24f
        return Triple(
            luma + (rc - luma) * sat,
            luma + (gc - luma) * sat,
            luma + (bc - luma) * sat
        )
    }

    private fun transformKodak2383(r: Float, g: Float, b: Float): Triple<Float, Float, Float> {
        val rc = sCurve(r, 1.52f, 0.42f)
        val gc = sCurve(g, 1.48f, 0.43f)
        val bc = sCurve(b, 1.45f, 0.45f)
        // Warm highlights, subtle cyan-emerald shadows characteristic of 2383 print film
        val luma = 0.2126f * rc + 0.7152f * gc + 0.0722f * bc
        val shadowWeight = (1f - luma).pow(2f)
        val highlightWeight = luma.pow(1.6f)
        val ro = rc + highlightWeight * 0.055f - shadowWeight * 0.025f
        val go = gc + highlightWeight * 0.015f + shadowWeight * 0.012f
        val bo = bc - highlightWeight * 0.050f + shadowWeight * 0.032f
        return Triple(ro, go, bo)
    }

    private fun transformTealAmber(r: Float, g: Float, b: Float): Triple<Float, Float, Float> {
        val rc = sCurve(r, 1.44f, 0.43f)
        val gc = sCurve(g, 1.42f, 0.44f)
        val bc = sCurve(b, 1.40f, 0.44f)
        val luma = 0.2126f * rc + 0.7152f * gc + 0.0722f * bc
        val shadows = (1f - luma).pow(1.8f)
        val highlights = luma.pow(1.4f)
        return Triple(
            rc + highlights * 0.075f - shadows * 0.055f,
            gc + highlights * 0.020f + shadows * 0.025f,
            bc - highlights * 0.065f + shadows * 0.070f
        )
    }
}
