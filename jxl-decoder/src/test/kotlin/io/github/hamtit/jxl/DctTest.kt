package io.github.hamtit.jxl

import kotlin.test.Test
import kotlin.test.assertContentEquals

class DctTest {
    @Test
    fun inverse8x8MatchesSeparateRowAndColumnTransforms() {
        val base = 3
        val stride = 13
        val scratch = FloatArray(16)
        for (rows in 1..8) {
            // ブロック外にも値を置き、隣のブロックへの書き込みも検出する。
            val actual = FloatArray(stride * 8) { -123f }
            for (y in 0 until 8) for (x in 0 until 8) {
                actual[base + y * stride + x] = if (y < rows) ((y * 17 + x * 7) % 29 - 14) / 13f else 0f
            }
            val expected = actual.copyOf()
            for (y in 0 until 8) Dct.dct1d(expected, base + y * stride, 1, 8, scratch, false)
            for (x in 0 until 8) Dct.dct1d(expected, base + x, stride, 8, scratch, false)
            Dct.idct8x8(actual, base, stride, rows)
            assertContentEquals(expected, actual, "rows=$rows")
        }
    }
}
