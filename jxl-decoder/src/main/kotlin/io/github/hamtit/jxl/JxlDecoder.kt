package io.github.hamtit.jxl

import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.ThreadFactory
import java.util.concurrent.atomic.AtomicInteger

/** デコードの設定 */
public class JxlDecodeOptions(
    /** 並列処理に使う ExecutorService。null なら [threads] 本の共有スレッドプールを使う */
    public val executor: ExecutorService? = null,
    /** 1 なら呼び出したスレッドだけで処理する */
    public val threads: Int = Runtime.getRuntime().availableProcessors(),
    /** EXIF 相当の向き (orientation) を出力に反映するか */
    public val applyOrientation: Boolean = true,
    /** これより画素数の多い画像は復号しない (壊れたデータで巨大な領域を確保しないため) */
    public val maxPixels: Long = 1L shl 28,
)

/** 画像の基本情報 */
public class JxlInfo internal constructor(
    /** 向きを反映した後の幅 */
    public val width: Int,
    /** 向きを反映した後の高さ */
    public val height: Int,
    public val hasAlpha: Boolean,
    public val isAnimated: Boolean,
    /** アニメーションのループ回数 (0 は無限) */
    public val loopCount: Int,
    public val bitsPerSample: Int,
    public val orientation: Int,
)

/** 全画面を転置して出力する場合の、元画像の座標から ARGB 配列への変換 (orientation 5..8)。 */
internal class ArgbTranspose(w: Int, h: Int, orientation: Int) {
    val xStep = if (orientation >= 7) -h else h
    val yStep = if (orientation == 6 || orientation == 7) -1 else 1
    private val start = (if (xStep < 0) (w - 1) * h else 0) + (if (yStep < 0) h - 1 else 0)

    fun index(x: Int, y: Int): Int = start + x * xStep + y * yStep
}

/** 表示する 1 フレーム。pixels は ARGB (アルファは非乗算) */
public class JxlFrame internal constructor(
    public val width: Int,
    public val height: Int,
    public val pixels: IntArray,
    /** 表示時間 (ミリ秒)。静止画では 0 */
    public val durationMillis: Int,
)

/**
 * JPEG XL のデコーダー。フレームを先頭から順に [nextFrame] で取り出す。
 * スレッドセーフではない。
 */
public class JxlDecoder(data: ByteArray, private val options: JxlDecodeOptions = JxlDecodeOptions()) {
    private val slice: CodestreamSlice = Container.extractCodestream(data)
    private val codestream: ByteArray = slice.data
    private val csStart: Int = slice.start
    private val csEnd: Int = slice.end
    private lateinit var header: ImageHeader
    private var firstFramePos: Int = 0
    private var pos: Int = 0
    private var refs = arrayOfNulls<ReferenceFrame>(4)
    /**
     * ARGB で持つ参照 (キャンバス全体の大きさ、向きは反映前)。後のフレームが置き換え (REPLACE) で
     * 重ねるだけの参照は、浮動小数点の平面 ([refs]) の代わりにこちらで持つ。同じ番号は片方にしか入らない
     */
    private var argbRefs = arrayOfNulls<IntArray>(4)
    private var lfFrames = arrayOfNulls<FrameImage>(4)
    private var finished = false
    private var visibleFrames = 0
    private var invisibleSinceVisible = 0
    /** 次に読むフレームの番号 (表示しないフレームも数える) */
    private var frameIndex = 0
    private val executor: ExecutorService? = options.executor ?: if (options.threads <= 1) null else sharedPool(options.threads)

    public lateinit var info: JxlInfo
        private set

    init {
        try {
            init0()
        } catch (e: JxlException) {
            throw e
        } catch (e: RuntimeException) {
            throw JxlException("invalid JPEG XL data (${e.javaClass.simpleName})")
        }
    }

    private fun init0() {
        val br = BitReader(codestream, csStart, csEnd)
        if (br.readBits(16) != 0x0aff) fail("not a JPEG XL codestream")
        header = ImageHeader.parse(br)
        if (header.width.toLong() * header.height > options.maxPixels) fail("image too large")
        if (header.colourEncoding.wantIcc) Icc.skip(br)
        br.zeroPadToByte()
        if (header.previewWidth > 0) {
            // プレビューのフレームは読み飛ばす
            val ph = header.withSize(header.previewWidth, header.previewHeight)
            val fh = FrameHeader.parse(br, ph)
            val toc = Toc.parse(br, fh)
            val end = toc.end
            if (end > csEnd) fail("truncated preview")
            firstFramePos = end.toInt()
        } else {
            firstFramePos = br.bytePosition()
        }
        pos = firstFramePos
        val swap = header.orientation in 5..8 && options.applyOrientation
        info = JxlInfo(
            if (swap) header.height else header.width,
            if (swap) header.width else header.height,
            header.alphaChannel >= 0,
            header.animation != null,
            header.animation?.numLoops ?: 0,
            header.bitDepth.bitsPerSample,
            header.orientation,
        )
    }

    /** 最初のフレームから読み直す */
    public fun rewind() {
        pos = firstFramePos
        frameIndex = 0
        refs = arrayOfNulls(4)
        argbRefs = arrayOfNulls(4)
        lfFrames = arrayOfNulls(4)
        finished = false
        visibleFrames = 0
        invisibleSinceVisible = 0
    }

    /** 次に表示するフレーム。終わりなら null */
    public fun nextFrame(): JxlFrame? {
        try {
            while (!finished) {
                val frame = decodeOneFrame()
                if (frame != null) return frame
            }
            return null
        } catch (e: JxlException) {
            finished = true
            throw e
        } catch (e: RuntimeException) {
            // 壊れたデータで配列の範囲外などになった場合
            finished = true
            throw JxlException("invalid JPEG XL data (${e.javaClass.simpleName})")
        }
    }

    private fun decodeOneFrame(): JxlFrame? {
        if (pos >= csEnd) fail("unexpected end of codestream")
        val br = BitReader(codestream, pos, csEnd)
        val fh = FrameHeader.parse(br, header)
        // 切り出したフレームは画像と別に大きさを持つので、それも上限を確かめる
        if (fh.width.toLong() * fh.height > minOf(options.maxPixels, Int.MAX_VALUE.toLong())) fail("frame too large")
        val toc = Toc.parse(br, fh)
        val end = toc.end
        if (end > csEnd) fail("truncated frame")
        // libjxl と同じく、表示フレームの番号は 1 から、非表示フレームの番号は直前の表示フレームから数える
        val seed = if (fh.isKeyframe) (visibleFrames + 1).toLong() shl 32
        else (visibleFrames.toLong() shl 32) + invisibleSinceVisible + 1
        val index = frameIndex
        // 保存しても後のフレームが使わない参照は持たない
        val keepRef = fh.canReference && referenceUsedLater(index, fh.saveAsReference)
        // 使われない参照は、このフレームの復号 (パッチ・ブレンド) が終わったら手放す
        val dropRef = fh.canReference && !keepRef
        if (canUseArgbCanvas(fh, index, keepRef)) {
            return decodeOntoArgbCanvas(fh, toc, seed, keepRef, end)
        }
        val decoded = FrameDecoder(header, fh, codestream, toc, refs, lfFrames, executor, seed).decode(null)
        pos = end.toInt()
        frameIndex++
        if (fh.isLast) finished = true
        val img = decoded!!

        if (fh.frameType == FrameType.LF) {
            lfFrames[fh.lfLevel - 1] = img
            invisibleSinceVisible++
            return null
        }

        if (fh.saveBeforeCt && fh.canReference) {
            if (keepRef) setFloatRef(fh.saveAsReference, ReferenceFrame(img))
            if (!fh.isKeyframe) {
                invisibleSinceVisible++
                return null
            }
        }
        if (fh.frameType == FrameType.REFERENCE_ONLY) {
            invisibleSinceVisible++
            return null
        }

        // 色変換 (ブレンドは出力の色空間で行う)
        var t0 = System.nanoTime()
        val converted = if (fh.saveBeforeCt && keepRef) copyImage(img) else img
        convertColor(converted)
        if (FrameDecoder.TIMING) System.err.println("  %-14s %7.2f ms".format("color", (System.nanoTime() - t0) / 1e6))
        t0 = System.nanoTime()
        val canvas = blend(fh, converted)
        if (keepRef && !fh.saveBeforeCt) setFloatRef(fh.saveAsReference, ReferenceFrame(canvas))
        if (dropRef) setFloatRef(fh.saveAsReference, null)

        if (!fh.isKeyframe) {
            invisibleSinceVisible++
            return null
        }
        visibleFrames++
        invisibleSinceVisible = 0
        val out = toOutput(canvas, frameDuration(fh))
        if (FrameDecoder.TIMING) System.err.println("  %-14s %7.2f ms".format("blend+output", (System.nanoTime() - t0) / 1e6))
        return out
    }

    private fun setFloatRef(slot: Int, ref: ReferenceFrame?) {
        refs[slot] = ref
        argbRefs[slot] = null
    }

    // ---------------- 置き換えだけで重ねるフレーム (ARGB のキャンバス) ----------------

    /** 色・追加チャンネルとも置き換え (REPLACE) で重ねるフレームか */
    private fun replacesOnly(f: FrameHeader): Boolean =
        f.blending.mode == BlendMode.REPLACE && f.ecBlending.all { it.mode == BlendMode.REPLACE }

    /** フレームがキャンバス全体を覆うか (重ねる元を見ない) */
    private fun coversCanvas(f: FrameHeader): Boolean =
        f.x0 <= 0 && f.y0 <= 0 && f.x0.toLong() + f.width >= header.width && f.y0.toLong() + f.height >= header.height

    /**
     * フレームを、浮動小数点のキャンバスを作らずに ARGB のキャンバスへ描けるか。
     * 置き換えで重ねるなら、キャンバスの各画素はどれか 1 つのフレームの値そのものなので、8 ビットで持っても出力は変わらない。
     * 保存する参照を後のフレームが置き換え以外で使う (またはパッチで使う) なら、浮動小数点で持つ必要があるので使わない
     */
    private fun canUseArgbCanvas(fh: FrameHeader, index: Int, keepRef: Boolean): Boolean {
        if (!fh.isNormalFrame || !replacesOnly(fh)) return false
        if (keepRef && (fh.saveBeforeCt || !argbRefSuffices(index, fh.saveAsReference))) return false
        if (!coversCanvas(fh)) {
            // 重ねる元が浮動小数点の参照なら、今までどおり浮動小数点で重ねる
            if (refs[fh.blending.source] != null) return false
            // 追加チャンネルを色と別の参照に重ねるなら、1 枚の ARGB では表せない
            if (fh.ecBlending.any { it.source != fh.blending.source }) return false
        }
        return true
    }

    /**
     * index 番目のフレームが参照 [slot] に保存する内容を、後のフレームが置き換えで重ねる元としてだけ使うか
     * (同じ場所に次の参照が保存されるまで)。ヘッダーを読めなかったフレームがあれば false。
     * 一部を置き換えたフレームが結果を参照として保存すると、置き換えなかった部分の画素はその参照に受け継がれるので、
     * その参照も ARGB で足りるか (保存先が同じ番号なら続けて、別の番号なら [depth] を増やして) 確かめる
     */
    private fun argbRefSuffices(index: Int, slot: Int, depth: Int = 0): Boolean {
        // 別の番号へ受け継がれる連鎖が長ければ、浮動小数点で持つ (正しさは変わらない)
        if (depth > 8) {
            argbDepthCuts++
            return false
        }
        argbRefMemo[memoKey(index, slot)]?.let { return it }
        // 同じ番号に受け継いだフレーム。結果はここから先を調べた結果と同じなので、まとめて覚える
        val passed = ArrayList<Int>()
        val cutsBefore = argbDepthCuts
        val result = scanArgbRef(index, slot, depth, passed)
        // 段数の上限で打ち切った結果は呼び出した深さによるので覚えない (true は最後まで確かめた結果なので深さによらない)
        if (argbDepthCuts == cutsBefore) {
            argbRefMemo[memoKey(index, slot)] = result
            for (k in passed) argbRefMemo[memoKey(k, slot)] = result
        }
        return result
    }

    // argbRefSuffices の結果 (フレームの番号と参照の番号ごと)。同じ参照を受け継ぎ続ける長いアニメーションで、
    // フレームごとに最後まで調べ直さないようにする
    private val argbRefMemo = HashMap<Long, Boolean>()
    private var argbDepthCuts = 0

    private fun memoKey(index: Int, slot: Int) = (index.toLong() shl 2) or slot.toLong()

    private fun scanArgbRef(index: Int, slot: Int, depth: Int, passed: ArrayList<Int>): Boolean {
        var j = index + 1
        while (true) {
            val fi = j
            val f = headerAt(j) ?: return false
            if ((scannedPatchSlots[j++] shr slot) and 1 != 0) return false
            var inherits = false
            // キャンバス全体を置き換えるフレームは重ねる元を見ない
            if (f.isNormalFrame && !(coversCanvas(f) && replacesOnly(f)) &&
                (f.blending.source == slot || f.ecBlending.any { it.source == slot })
            ) {
                if (!replacesOnly(f) || f.blending.source != slot || f.ecBlending.any { it.source != slot }) return false
                // 色変換前に保存する参照はこのフレーム自身だけで、元の画素を受け継がない
                if (f.canReference && !f.saveBeforeCt) {
                    if (f.saveAsReference == slot) {
                        // ここから先は調べてあれば、その結果を使う
                        argbRefMemo[memoKey(fi, slot)]?.let { return it }
                        passed.add(fi)
                        inherits = true
                    } else if (!argbRefSuffices(fi, f.saveAsReference, depth + 1)) {
                        return false
                    }
                }
            }
            if (f.canReference && f.saveAsReference == slot && !inherits) return true
            if (f.isLast) return true
        }
    }

    private fun decodeOntoArgbCanvas(fh: FrameHeader, toc: Toc, seed: Long, keepRef: Boolean, end: Long): JxlFrame? {
        val w = header.width
        val h = header.height
        val src = fh.blending.source
        val save = fh.saveAsReference
        val base = argbRefs[src]
        // キャンバスと同じ位置・大きさなら、直接描画の結果をそのまま使い、別の配列を確保しない
        val fullFrame = fh.x0 == 0 && fh.y0 == 0 && fh.width == w && fh.height == h
        val target: IntArray? = when {
            fullFrame -> null
            coversCanvas(fh) -> IntArray(Plane.checkedSize(w, h))
            base == null -> IntArray(Plane.checkedSize(w, h)).also {
                // 何もないところは透明な黒 (アルファがなければ不透明な黒)
                if (header.alphaChannel < 0) it.fill(0xff shl 24)
            }
            // 元の参照をこのフレームが置き換える (または捨てる) なら、その配列にそのまま描く
            fh.canReference && save == src -> base
            else -> base.copyOf()
        }
        if (target != null && target === base) argbRefs[src] = null
        // 部分更新と後続フレーム用の参照は、向きを反映する前の座標を維持する。
        val transpose = if (fullFrame && !keepRef && fh.isKeyframe) outputTranspose(w, h) else null
        val stream = FrameDecoder.StreamOutput(target, w, h, fh.x0, fh.y0, transpose)
        val decoded = FrameDecoder(header, fh, codestream, toc, refs, lfFrames, executor, seed).decode(stream)
        pos = end.toInt()
        frameIndex++
        if (fh.isLast) finished = true
        val canvas = stream.pixels ?: run {
            // 逐次描画できないフレームは、浮動小数点で復号して色を変換してから描く
            val img = decoded!!
            convertColor(img)
            val out = target ?: IntArray(Plane.checkedSize(w, h))
            writeArgb(img, out, w, h, fh.x0, fh.y0, transpose)
            out
        }
        if (fh.canReference) {
            refs[save] = null
            argbRefs[save] = if (keepRef) canvas else null
        }
        if (!fh.isKeyframe) {
            invisibleSinceVisible++
            return null
        }
        visibleFrames++
        invisibleSinceVisible = 0
        if (stream.transpose != null) return JxlFrame(h, w, canvas, frameDuration(fh))
        // 参照と出力は配列を共有しない。orient が新しい配列を作るのは転置 (5..8) のときだけ
        val allocatesNew = options.applyOrientation && header.orientation >= 5
        val pixels = if (keepRef && !allocatesNew) canvas.copyOf() else canvas
        return orient(pixels, w, h, frameDuration(fh))
    }

    // 参照を使うか決めるために先読みしたフレームのヘッダー (先頭から順に)。必要になった分だけ読む
    private val scannedHeaders = ArrayList<FrameHeader>()
    // 先読みしたフレームのパッチが参照する番号 (ビット i が参照 i)。パッチがなければ 0
    private val scannedPatchSlots = ArrayList<Int>()
    private var scanPos = -1
    private var scanDone = false

    /** j 番目のフレームのヘッダー。読めない (壊れている・終わりを越える) なら null */
    private fun headerAt(j: Int): FrameHeader? {
        if (scanPos < 0) scanPos = firstFramePos
        while (scannedHeaders.size <= j && !scanDone) {
            try {
                if (scanPos >= csEnd) {
                    scanDone = true
                    break
                }
                val br = BitReader(codestream, scanPos, csEnd)
                val fh = FrameHeader.parse(br, header)
                val toc = Toc.parse(br, fh)
                val end = toc.end
                if (end > csEnd) {
                    scanDone = true
                    break
                }
                scannedHeaders.add(fh)
                scannedPatchSlots.add(if (fh.hasPatches) patchSlots(fh, toc) else 0)
                if (fh.isLast) scanDone = true
                scanPos = end.toInt()
            } catch (e: JxlException) {
                // 壊れたところは、そのフレームを復号するときにエラーにする
                scanDone = true
            } catch (e: RuntimeException) {
                scanDone = true
            }
        }
        return scannedHeaders.getOrNull(j)
    }

    /**
     * パッチが参照する番号の集合 (ビット i が参照 i)。パッチの辞書 (LfGlobal の先頭) だけを読む。
     * 読めなければ全ての番号を使うものとする (壊れたところは、そのフレームを復号するときにエラーにする)
     */
    private fun patchSlots(fh: FrameHeader, toc: Toc): Int = try {
        val br = BitReader(codestream, toc.offsets[0], toc.offsets[0] + toc.sizes[0])
        var mask = 0
        for (p in Patches.parse(br, header, fh).refs) mask = mask or (1 shl p.refIdx)
        mask
    } catch (e: JxlException) {
        0xf
    } catch (e: RuntimeException) {
        0xf
    }

    /**
     * index 番目のフレームが参照 [slot] に保存する内容を、後のフレームが使うか。
     * 同じ場所に次の参照が保存されるフレームまでを見る。ヘッダーを読めなかったフレームや、その参照をパッチで使うフレームがあれば、使うものとする
     */
    private fun referenceUsedLater(index: Int, slot: Int): Boolean {
        var j = index + 1
        while (true) {
            val f = headerAt(j) ?: return true
            if ((scannedPatchSlots[j++] shr slot) and 1 != 0) return true
            if (f.isNormalFrame) {
                val fullReplace = f.x0 == 0 && f.y0 == 0 && f.width == header.width && f.height == header.height &&
                    f.blending.mode == BlendMode.REPLACE && f.ecBlending.all { it.mode == BlendMode.REPLACE }
                if (!fullReplace && (f.blending.source == slot || f.ecBlending.any { it.source == slot })) return true
            }
            if (f.canReference && f.saveAsReference == slot) return false
            if (f.isLast) return false
        }
    }

    private fun frameDuration(fh: FrameHeader): Int {
        val anim = header.animation ?: return 0
        if (anim.tpsNumerator <= 0) return 0
        return (fh.duration.toLong() * 1000L * anim.tpsDenominator / anim.tpsNumerator).toInt()
    }

    private fun copyImage(img: FrameImage) = FrameImage(
        img.header, img.width, img.height,
        Array(img.color.size) { img.color[it].copyOf() },
        Array(img.extra.size) { img.extra[it].copyOf() },
        img.colorTransformPending,
    )

    private fun convertColor(img: FrameImage) {
        if (header.xybEncoded) {
            if (img.colorTransformPending) {
                ColorConvert.xybToSrgb(img, header, executor)
                if (header.isGrey) img.color = arrayOf(img.color[1])
            }
        } else {
            if (img.header.doYCbCr) ColorConvert.ycbcrToRgb(img, executor)
            ColorConvert.toSrgb(img, header.colourEncoding, executor)
        }
        img.colorTransformPending = false
    }

    /** 参照フレームの上にフレームを重ねて、画像全体の大きさのキャンバスを作る */
    private fun blend(fh: FrameHeader, img: FrameImage): FrameImage {
        val w = header.width
        val h = header.height
        val colorCount = img.color.size
        val numExtra = img.extra.size
        if (fh.x0 == 0 && fh.y0 == 0 && img.width == w && img.height == h &&
            fh.blending.mode == BlendMode.REPLACE && fh.ecBlending.all { it.mode == BlendMode.REPLACE }
        ) {
            return img
        }
        val outColor = arrayOfNulls<FloatArray>(colorCount)
        val outExtra = arrayOfNulls<FloatArray>(numExtra)
        // 元のアルファ (ブレンド中に書き換わる前の値)
        val baseAlphaCache = HashMap<Int, FloatArray?>()
        // baseChannel が新しく作った配列 (写さずにそのまま書き換えてよい)
        val fresh = java.util.IdentityHashMap<FloatArray, Unit>()
        fun baseChannel(source: Int, ch: Int): FloatArray? {
            val r = refs[source]?.image
                ?: return argbRefs[source]?.let { argbChannel(it, ch, colorCount).also { a -> fresh[a] = Unit } }
            val arr = if (ch < colorCount) r.color.getOrNull(ch) else r.extra.getOrNull(ch - colorCount)
            if (arr == null || r.width != w || r.height != h) {
                if (arr == null) return null
                // 大きさが違う参照 (切り出し) はキャンバスに置き直す
                val out = FloatArray(w * h)
                for (y in 0 until minOf(h, r.height)) System.arraycopy(arr, y * r.width, out, y * w, minOf(w, r.width))
                fresh[out] = Unit
                return out
            }
            return arr
        }
        val fx0 = maxOf(0, fh.x0)
        val fy0 = maxOf(0, fh.y0)
        val fx1 = minOf(w, fh.x0 + img.width)
        val fy1 = minOf(h, fh.y0 + img.height)
        val bw = fx1 - fx0
        val bh = fy1 - fy0
        for (ch in 0 until colorCount + numExtra) {
            val bi = if (ch < colorCount) fh.blending else fh.ecBlending[ch - colorCount]
            val src = baseChannel(bi.source, ch)
            val base = if (src == null) FloatArray(w * h) else if (fresh.containsKey(src)) src else src.copyOf()
            if (bw > 0 && bh > 0) {
                val newData = if (ch < colorCount) img.color[ch] else img.extra[ch - colorCount]
                var mode = when (bi.mode) {
                    BlendMode.REPLACE -> Features.BLEND_REPLACE
                    BlendMode.ADD -> Features.BLEND_ADD
                    BlendMode.BLEND -> Features.BLEND_ALPHA
                    BlendMode.MUL_ADD -> Features.BLEND_MULADD
                    else -> Features.BLEND_MUL
                }
                var baseAlpha: FloatArray? = null
                var newAlpha: FloatArray? = null
                var premul = false
                val useAlpha = (bi.mode == BlendMode.BLEND || bi.mode == BlendMode.MUL_ADD) && numExtra > 0
                if (useAlpha) {
                    val a = bi.alphaChannel
                    if (ch == colorCount + a) {
                        mode = if (bi.mode == BlendMode.BLEND) Features.BLEND_MIX_ALPHA else Features.BLEND_SKIP
                    } else {
                        baseAlpha = baseAlphaCache.getOrPut(bi.source * 1000 + a) { baseChannel(bi.source, colorCount + a) }
                        newAlpha = img.extra[a]
                        premul = header.extraChannels[a].alphaAssociated
                    }
                }
                val nx = fx0 - fh.x0
                val ny = fy0 - fh.y0
                if (newAlpha != null && (baseAlpha == null)) baseAlpha = null
                Features.blend(
                    mode, bi.clamp, false, premul,
                    base, w, fx0, fy0, baseAlpha,
                    newData, img.width, nx, ny, newAlpha,
                    bw, bh,
                )
            }
            if (ch < colorCount) outColor[ch] = base else outExtra[ch - colorCount] = base
        }
        return FrameImage(fh, w, h, Array(colorCount) { outColor[it]!! }, Array(numExtra) { outExtra[it]!! }, false)
    }

    private fun outputTranspose(w: Int, h: Int): ArgbTranspose? =
        if (options.applyOrientation && header.orientation in 5..8) ArgbTranspose(w, h, header.orientation) else null

    private fun toOutput(img: FrameImage, duration: Int): JxlFrame {
        val pixels = IntArray(img.width * img.height)
        val transpose = outputTranspose(img.width, img.height)
        writeArgb(img, pixels, img.width, img.height, 0, 0, transpose)
        if (transpose != null) return JxlFrame(img.height, img.width, pixels, duration)
        return orient(pixels, img.width, img.height, duration)
    }

    /** 色変換済みのフレームを ARGB にして、幅 outW・高さ outH の out の (ox, oy) に書く (はみ出す部分は捨てる) */
    private fun writeArgb(
        img: FrameImage, out: IntArray, outW: Int, outH: Int, ox: Int, oy: Int, transpose: ArgbTranspose?,
    ) {
        val xStep = transpose?.xStep ?: 1
        val w = img.width
        val r = img.color[0]
        val g = if (img.color.size >= 3) img.color[1] else r
        val b = if (img.color.size >= 3) img.color[2] else r
        val alphaIdx = header.alphaChannel
        val alpha = if (alphaIdx >= 0) img.extra[alphaIdx] else null
        val premul = alphaIdx >= 0 && header.extraChannels[alphaIdx].alphaAssociated
        val xa = maxOf(0, -ox)
        val xb = minOf(w, outW - ox)
        val ya = maxOf(0, -oy)
        val yb = minOf(img.height, outH - oy)
        if (xb <= xa || yb <= ya) return
        parallelRows(executor, yb - ya) { r0, r1 ->
            for (y in ya + r0 until ya + r1) {
                val o = transpose?.index(0, y) ?: ((y + oy) * outW + ox)
                for (x in xa until xb) {
                    val i = y * w + x
                    var a = 1f
                    if (alpha != null) a = alpha[i].coerceIn(0f, 1f)
                    var rv = r[i]
                    var gv = g[i]
                    var bv = b[i]
                    if (premul && a > 0f) {
                        rv /= a; gv /= a; bv /= a
                    }
                    out[o + x * xStep] = (to8(a) shl 24) or (to8(rv) shl 16) or (to8(gv) shl 8) or to8(bv)
                }
            }
        }
    }

    /**
     * ARGB で持つ参照の 1 チャンネルを、浮動小数点のキャンバスと同じ形 (色は sRGB の 0..1、アルファが
     * 乗算済みなら色にアルファを掛けた値) にする。ch は色チャンネル、続いて追加チャンネルの番号
     */
    private fun argbChannel(argb: IntArray, ch: Int, colorCount: Int): FloatArray {
        val out = FloatArray(argb.size)
        val alphaIdx = header.alphaChannel
        val premul = alphaIdx >= 0 && header.extraChannels[alphaIdx].alphaAssociated
        if (ch >= colorCount) {
            // アルファ以外の追加チャンネルは ARGB に無い (置き換えで上書きされるので値は使われない)
            if (ch - colorCount == alphaIdx) for (i in argb.indices) out[i] = (argb[i] ushr 24) / 255f
            return out
        }
        val shift = if (colorCount == 1) 16 else 16 - 8 * ch
        for (i in argb.indices) {
            val v = ((argb[i] ushr shift) and 0xff) / 255f
            out[i] = if (premul) v * ((argb[i] ushr 24) / 255f) else v
        }
        return out
    }

    /** 向き (orientation) を反映する */
    private fun orient(pixels: IntArray, w: Int, h: Int, duration: Int): JxlFrame {
        val n = w * h
        val o = if (options.applyOrientation) header.orientation else 1
        if (o == 1) return JxlFrame(w, h, pixels, duration)
        when (o) {
            2 -> {
                val halfW = w ushr 1
                parallelRows(executor, h) { y0, y1 ->
                    for (y in y0 until y1) {
                        val row = y * w
                        var l = row
                        var r = row + w - 1
                        val end = row + halfW
                        while (l < end) {
                            val t = pixels[l]
                            pixels[l] = pixels[r]
                            pixels[r] = t
                            l++
                            r--
                        }
                    }
                }
                return JxlFrame(w, h, pixels, duration)
            }
            3 -> {
                var l = 0
                var r = n - 1
                while (l < r) {
                    val t = pixels[l]
                    pixels[l] = pixels[r]
                    pixels[r] = t
                    l++
                    r--
                }
                return JxlFrame(w, h, pixels, duration)
            }
            4 -> {
                val halfH = h ushr 1
                parallelRows(executor, halfH) { y0, y1 ->
                    for (y in y0 until y1) {
                        val r1 = y * w
                        val r2 = (h - 1 - y) * w
                        for (x in 0 until w) {
                            val t = pixels[r1 + x]
                            pixels[r1 + x] = pixels[r2 + x]
                            pixels[r2 + x] = t
                        }
                    }
                }
                return JxlFrame(w, h, pixels, duration)
            }
            else -> {
                val out = IntArray(n)
                val tileRows = (h + 31) ushr 5
                when (o) {
                    5 -> parallelFor(executor, tileRows) { ty ->
                        val y0 = ty shl 5
                        val y1 = minOf(h, y0 + 32)
                        var x0 = 0
                        while (x0 < w) {
                            val x1 = minOf(w, x0 + 32)
                            for (y in y0 until y1) {
                                val sr = y * w
                                for (x in x0 until x1) out[x * h + y] = pixels[sr + x]
                            }
                            x0 = x1
                        }
                    }
                    6 -> parallelFor(executor, tileRows) { ty ->
                        val y0 = ty shl 5
                        val y1 = minOf(h, y0 + 32)
                        var x0 = 0
                        while (x0 < w) {
                            val x1 = minOf(w, x0 + 32)
                            for (y in y0 until y1) {
                                val sr = y * w
                                val dx = h - 1 - y
                                for (x in x0 until x1) out[x * h + dx] = pixels[sr + x]
                            }
                            x0 = x1
                        }
                    }
                    7 -> parallelFor(executor, tileRows) { ty ->
                        val y0 = ty shl 5
                        val y1 = minOf(h, y0 + 32)
                        var x0 = 0
                        while (x0 < w) {
                            val x1 = minOf(w, x0 + 32)
                            for (y in y0 until y1) {
                                val sr = y * w
                                val dx = h - 1 - y
                                for (x in x0 until x1) out[(w - 1 - x) * h + dx] = pixels[sr + x]
                            }
                            x0 = x1
                        }
                    }
                    else -> parallelFor(executor, tileRows) { ty ->
                        val y0 = ty shl 5
                        val y1 = minOf(h, y0 + 32)
                        var x0 = 0
                        while (x0 < w) {
                            val x1 = minOf(w, x0 + 32)
                            for (y in y0 until y1) {
                                val sr = y * w
                                for (x in x0 until x1) out[(w - 1 - x) * h + y] = pixels[sr + x]
                            }
                            x0 = x1
                        }
                    }
                }
                return JxlFrame(h, w, out, duration)
            }
        }
    }

    public companion object {
        private fun to8(v: Float): Int {
            val f = v * 255f + 0.5f
            return if (f <= 0f) 0 else if (f >= 255f) 255 else f.toInt()
        }

        @Volatile
        private var pool: ExecutorService? = null
        private var poolThreads = 0

        @Synchronized
        private fun sharedPool(threads: Int): ExecutorService {
            val p = pool
            if (p != null && poolThreads == threads) return p
            val counter = AtomicInteger()
            val factory = ThreadFactory { r ->
                Thread(r, "jxl-decoder-${counter.incrementAndGet()}").apply { isDaemon = true }
            }
            val np = Executors.newFixedThreadPool(threads, factory)
            pool = np
            poolThreads = threads
            return np
        }

        /** 先頭のバイト列が JPEG XL (コードストリームまたはコンテナ) か */
        @JvmStatic
        public fun isJxl(head: ByteArray): Boolean {
            if (head.size >= 2 && head[0] == 0xff.toByte() && head[1] == 0x0a.toByte()) return true
            return head.size >= 12 && Container.SIGNATURE.indices.all { head[it] == Container.SIGNATURE[it] }
        }

        /** 最初のフレームだけを復号する (静止画用) */
        @JvmStatic
        @JvmOverloads
        public fun decode(data: ByteArray, options: JxlDecodeOptions = JxlDecodeOptions()): JxlFrame =
            JxlDecoder(data, options).nextFrame() ?: throw JxlException("no frames")
    }
}

internal fun ImageHeader.withSize(w: Int, h: Int) = ImageHeader(
    w, h, orientation, animation, bitDepth, modular16BitBuffers, extraChannels, xybEncoded, colourEncoding,
    toneMapping, opsinInverseMatrix, opsinBias, quantBias, quantBiasNumerator, up2Weights, up4Weights, up8Weights, 0, 0,
)

internal class CodestreamSlice(val data: ByteArray, val start: Int, val end: Int)

/** ISOBMFF 形式のコンテナ */
internal object Container {
    val SIGNATURE = byteArrayOf(0, 0, 0, 0x0c, 0x4a, 0x58, 0x4c, 0x20, 0x0d, 0x0a, 0x87.toByte(), 0x0a)

    fun extractCodestream(data: ByteArray): CodestreamSlice {
        if (data.size >= 2 && data[0] == 0xff.toByte() && data[1] == 0x0a.toByte()) return CodestreamSlice(data, 0, data.size)
        if (data.size < 12 || !SIGNATURE.indices.all { data[it] == SIGNATURE[it] }) fail("not a JPEG XL file")
        var p = 0
        val parts = ArrayList<Pair<Int, Int>>()
        var wholeStart = -1
        var wholeEnd = -1
        while (p + 8 <= data.size) {
            var size = readBe32(data, p).toLong() and 0xffffffffL
            val type = String(data, p + 4, 4, Charsets.ISO_8859_1)
            var header = 8
            if (size == 1L) {
                if (p + 16 > data.size) fail("truncated box")
                size = (readBe32(data, p + 8).toLong() shl 32) or (readBe32(data, p + 12).toLong() and 0xffffffffL)
                header = 16
            } else if (size == 0L) {
                size = (data.size - p).toLong()
            }
            if (size < header || p + size > data.size) fail("invalid box size")
            val start = p + header
            val end = (p + size).toInt()
            when (type) {
                "jxlc" -> { wholeStart = start; wholeEnd = end }
                "jxlp" -> if (end - start >= 4) parts.add(Pair(start + 4, end))
            }
            p = end
        }
        if (wholeStart >= 0) return CodestreamSlice(data, wholeStart, wholeEnd)
        if (parts.isEmpty()) fail("no codestream in container")
        val total = parts.sumOf { it.second - it.first }
        val out = ByteArray(total)
        var o = 0
        for ((s, e) in parts) {
            System.arraycopy(data, s, out, o, e - s)
            o += e - s
        }
        return CodestreamSlice(out, 0, out.size)
    }

    private fun readBe32(d: ByteArray, p: Int): Int =
        ((d[p].toInt() and 0xff) shl 24) or ((d[p + 1].toInt() and 0xff) shl 16) or
            ((d[p + 2].toInt() and 0xff) shl 8) or (d[p + 3].toInt() and 0xff)
}

/** ICC プロファイルのストリームを読み飛ばす (色変換には使わない) */
internal object Icc {
    private fun kind1(b: Int): Int = when {
        b in 'a'.code..'z'.code || b in 'A'.code..'Z'.code -> 0
        b in '0'.code..'9'.code || b == '.'.code || b == ','.code -> 1
        b == 0 -> 2
        b == 1 -> 3
        b < 16 -> 4
        b == 255 -> 6
        b > 240 -> 5
        else -> 7
    }

    private fun kind2(b: Int): Int = when {
        b in 'a'.code..'z'.code || b in 'A'.code..'Z'.code -> 0
        b in '0'.code..'9'.code || b == '.'.code || b == ','.code -> 1
        b < 16 -> 2
        b > 240 -> 3
        else -> 4
    }

    fun skip(br: BitReader) {
        val size = br.readU64()
        if (size > (1L shl 28)) fail("ICC profile too large")
        val code = EntropyCode.parse(br, 41)
        val r = code.newReader()
        r.begin(br)
        var b1 = 0
        var b2 = 0
        for (i in 0 until size) {
            val ctx = if (i <= 128) 0 else 1 + kind1(b1) + kind2(b2) * 8
            val v = r.read(br, ctx) and 0xff
            b2 = b1
            b1 = v
            if ((i and 0xffff) == 0L) br.checkOverrun()
        }
        r.finish()
    }
}
