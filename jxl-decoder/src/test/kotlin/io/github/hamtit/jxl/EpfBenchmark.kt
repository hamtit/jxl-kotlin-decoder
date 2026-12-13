package io.github.hamtit.jxl

import java.util.Random

/** ./gradlew :jxl-decoder:benchEpf。ストリーミング復号と同じ行単位の EPF を測る。 */
internal object EpfBenchmark {
    @JvmStatic
    fun main(args: Array<String>) {
        val w = 272
        val h = 256
        val random = Random(123)
        val planes = Array(3) { c ->
            val scale = if (c == 0) 0.005f else 0.04f
            FloatArray(w * h) { random.nextFloat() * scale }
        }
        val src = Filters.RowSource { c, y, dst, off ->
            System.arraycopy(planes[c], Filters.mirror(y, h) * w, dst, off, w)
        }
        val rows = Filters.EpfRows()
        for (mixed in listOf(false, true)) {
            val sigma = FloatArray(w / 8 * (h / 8)) {
                if (mixed && random.nextInt(4) == 0) 0f else 0.5f + random.nextFloat() * 3f
            }
            for (passes in 1..3) {
                val params = EpfParams(passes, floatArrayOf(), floatArrayOf(40f, 5f, 3.5f), 0.46f, 0.9f, 6.5f, 2f / 3f, 1f)
                val steps = Filters.epfSteps(params)
                fun run() {
                    rows.begin(src, w, h, steps, params, sigma, w / 8, 0)
                    for (y in 0 until h) rows.row(y)
                }
                // 初回は JIT のコンパイル時間が測定に入りやすい。
                repeat(if (passes == 1) 250 else 60) { run() }
                val times = LongArray(51) {
                    val start = System.nanoTime()
                    run()
                    System.nanoTime() - start
                }
                times.sort()
                val ns = times[times.size / 2].toDouble() / (w * h)
                // 計測外で全行を集計し、最適化前後の出力も比較できるようにする。
                rows.begin(src, w, h, steps, params, sigma, w / 8, 0)
                var hash = 1
                for (y in 0 until h) {
                    val start = rows.row(y) + 3
                    for (c in 0..2) {
                        val out = rows.out(c)
                        for (x in start until start + w) hash = 31 * hash + out[x].toBits()
                    }
                }
                println("passes=$passes mixed=$mixed median=%.2f ns/pixel hash=%08x".format(ns, hash))
            }
        }
    }
}
