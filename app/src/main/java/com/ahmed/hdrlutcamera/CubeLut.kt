package com.ahmed.hdrlutcamera

import java.io.BufferedReader

/**
 * A .cube 3D LUT with 33 samples per channel.
 *
 * Data order is red fastest, then green, then blue. This is the .cube file order
 * and also the OpenGL 3D texture layout, so the data is uploaded without reordering.
 */
class CubeLut private constructor(
    val size: Int,
    val data: FloatArray,
    val title: String?
) {
    companion object {
        const val EXPECTED_SIZE = 33
        private const val EXPECTED_VALUES = EXPECTED_SIZE * EXPECTED_SIZE * EXPECTED_SIZE * 3
        private val WHITESPACE = Regex("\\s+")

        fun load(reader: BufferedReader): CubeLut {
            var size = -1
            var title: String? = null
            val values = FloatArray(EXPECTED_VALUES)
            var count = 0
            var lineNumber = 0

            while (true) {
                val raw = reader.readLine() ?: break
                lineNumber++
                val line = raw.trim()
                if (line.isEmpty() || line.startsWith("#")) continue

                val tokens = line.split(WHITESPACE)
                when (tokens[0]) {
                    "TITLE" -> title = line.substring(5).trim().trim('"')
                    "LUT_3D_SIZE" -> {
                        size = tokens.getOrNull(1)?.toIntOrNull()
                            ?: throw IllegalArgumentException("Invalid LUT_3D_SIZE on line $lineNumber")
                    }
                    "LUT_1D_SIZE" -> throw IllegalArgumentException("1D LUT files are not supported")
                    "DOMAIN_MIN" -> checkTriple(tokens, 0f, "DOMAIN_MIN", lineNumber)
                    "DOMAIN_MAX" -> checkTriple(tokens, 1f, "DOMAIN_MAX", lineNumber)
                    "LUT_3D_INPUT_RANGE" -> {
                        val low = tokens.getOrNull(1)?.toFloatOrNull()
                        val high = tokens.getOrNull(2)?.toFloatOrNull()
                        if (low != 0f || high != 1f) {
                            throw IllegalArgumentException(
                                "Only LUT input range 0..1 is supported (line $lineNumber)"
                            )
                        }
                    }
                    else -> {
                        if (tokens.size < 3) {
                            throw IllegalArgumentException("Invalid LUT row on line $lineNumber")
                        }
                        val r = tokens[0].toFloatOrNull()
                            ?: throw IllegalArgumentException("Invalid red value on line $lineNumber")
                        val g = tokens[1].toFloatOrNull()
                            ?: throw IllegalArgumentException("Invalid green value on line $lineNumber")
                        val b = tokens[2].toFloatOrNull()
                            ?: throw IllegalArgumentException("Invalid blue value on line $lineNumber")
                        if (count + 3 > values.size) {
                            throw IllegalArgumentException("LUT has too many rows (line $lineNumber)")
                        }
                        values[count++] = r
                        values[count++] = g
                        values[count++] = b
                    }
                }
            }

            if (size != EXPECTED_SIZE) {
                throw IllegalArgumentException("LUT_3D_SIZE must be $EXPECTED_SIZE, found $size")
            }
            if (count != EXPECTED_VALUES) {
                throw IllegalArgumentException(
                    "LUT has ${count / 3} rows, expected ${EXPECTED_VALUES / 3}"
                )
            }
            return CubeLut(size, values, title)
        }

        /** Builds a LUT from raw values (red fastest, 3 floats per entry). */
        fun of(size: Int, data: FloatArray, title: String?): CubeLut {
            require(size > 1 && data.size == size * size * size * 3) {
                "LUT data must hold $size^3 * 3 values"
            }
            return CubeLut(size, data, title)
        }

        /**
         * Identity 33x33x33 LUT: returns every colour unchanged. The native RAW pipeline
         * needs a LUT to run, so the natural photo mode loads this one and keeps the
         * neutral filmic roll-off only (no warm colour shift, no LUT look).
         */
        fun identity(): CubeLut {
            val size = EXPECTED_SIZE
            val values = FloatArray(EXPECTED_VALUES)
            var index = 0
            val step = 1f / (size - 1)
            for (b in 0 until size) {
                for (g in 0 until size) {
                    for (r in 0 until size) {
                        values[index++] = r * step
                        values[index++] = g * step
                        values[index++] = b * step
                    }
                }
            }
            return CubeLut(size, values, "Identity")
        }

        private fun checkTriple(tokens: List<String>, expected: Float, name: String, lineNumber: Int) {
            val ok = tokens.size >= 4 && (1..3).all { tokens[it].toFloatOrNull() == expected }
            if (!ok) {
                throw IllegalArgumentException(
                    "$name must be $expected $expected $expected (line $lineNumber)"
                )
            }
        }
    }
}
