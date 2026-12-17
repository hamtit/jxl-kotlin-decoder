package io.github.hamtit.jxl

import kotlin.test.Test
import kotlin.test.assertEquals

class OrientationTest {
    // jxl-mini-encoder で作った非正方形のグラデーション。271×45 はグループ境界をまたぎ、
    // 31×19 は単一グループ。VarDCT はアルファ付き、Modular は可逆 RGB。
    @Test
    fun transposedPixelsMatchUnorientedDecode() {
        for (name in listOf("alpha-o5", "mod-o6", "small-o7", "modsmall-o8")) {
            val data = javaClass.getResourceAsStream("/orientation/$name.jxl")!!.use { it.readBytes() }
            val src = JxlDecoder.decode(data, JxlDecodeOptions(threads = 1, applyOrientation = false))
            val w = src.width
            val h = src.height
            for (threads in listOf(1, 4)) {
                val dst = JxlDecoder.decode(data, JxlDecodeOptions(threads = threads))
                assertEquals(h, dst.width, name)
                assertEquals(w, dst.height, name)
                for (y in 0 until h) for (x in 0 until w) {
                    val index = when (name.last()) {
                        '5' -> x * h + y
                        '6' -> x * h + (h - 1 - y)
                        '7' -> (w - 1 - x) * h + (h - 1 - y)
                        else -> (w - 1 - x) * h + y
                    }
                    assertEquals(src.pixels[y * w + x], dst.pixels[index], name)
                }
            }
        }
    }
}
