package app.omnitv.pairing

import android.graphics.Bitmap
import android.graphics.Color

/**
 * Lightweight pure-Kotlin QR Code generator (Byte mode, ECC Level L, Versions 1-6).
 * Zero external dependencies to keep APK size minimal.
 */
object QrCodeGenerator {

    data class QrMatrix(val size: Int, val modules: BooleanArray) {
        fun get(x: Int, y: Int): Boolean = modules[y * size + x]
    }

    // Version 1..6: (totalCodewords, dataCodewordsL, ecCodewordsPerBlockL)
    private val VERSION_SPECS = arrayOf(
        intArrayOf(0, 0, 0),       // unused 0
        intArrayOf(26, 19, 7),     // V1: 21x21
        intArrayOf(44, 34, 10),    // V2: 25x25
        intArrayOf(70, 55, 15),    // V3: 29x29
        intArrayOf(100, 80, 20),   // V4: 33x33
        intArrayOf(134, 108, 26),  // V5: 37x37
        intArrayOf(172, 136, 36)   // V6: 41x41 (single block for ECC L? V6 L is 2 blocks of 68+18)
    )

    private val GF_EXP = IntArray(512)
    private val GF_LOG = IntArray(256)

    init {
        var x = 1
        for (i in 0 until 255) {
            GF_EXP[i] = x
            GF_LOG[x] = i
            x = x shl 1
            if (x and 0x100 != 0) x = x xor 0x11d
        }
        for (i in 255 until 512) {
            GF_EXP[i] = GF_EXP[i - 255]
        }
    }

    private fun gfMul(a: Int, b: Int): Int =
        if (a == 0 || b == 0) 0 else GF_EXP[GF_LOG[a] + GF_LOG[b]]

    private fun rsGeneratorPoly(degree: Int): IntArray {
        var poly = intArrayOf(1)
        for (i in 0 until degree) {
            val next = IntArray(poly.size + 1)
            val factor = GF_EXP[i]
            for (j in poly.indices) {
                next[j] = next[j] xor poly[j]
                next[j + 1] = next[j + 1] xor gfMul(poly[j], factor)
            }
            poly = next
        }
        return poly
    }

    private fun rsRemainder(data: IntArray, ecCount: Int): IntArray {
        val gen = rsGeneratorPoly(ecCount)
        val res = IntArray(ecCount)
        for (b in data) {
            val factor = b xor res[0]
            System.arraycopy(res, 1, res, 0, ecCount - 1)
            res[ecCount - 1] = 0
            for (j in 0 until ecCount) {
                res[j] = res[j] xor gfMul(gen[j + 1], factor)
            }
        }
        return res
    }

    fun encode(text: String): QrMatrix {
        val bytes = text.toByteArray(Charsets.UTF_8)
        // Select smallest version 1..5 (single RS block for ECC L, up to 106 bytes)
        val version = (1..5).firstOrNull { bytes.size + 2 <= VERSION_SPECS[it][1] }
            ?: throw IllegalArgumentException("URL too long for QR (${bytes.size} bytes)")

        val (_, dataCap, ecCount) = VERSION_SPECS[version]
        val size = 17 + version * 4

        // Build bit stream: 0100 (Byte mode) + 8-bit length + data + terminator + padding
        val bits = ArrayList<Int>(dataCap * 8)
        fun pushBits(value: Int, count: Int) {
            for (i in count - 1 downTo 0) bits.add((value ushr i) and 1)
        }
        pushBits(0b0100, 4)
        pushBits(bytes.size, 8)
        for (b in bytes) pushBits(b.toInt() and 0xFF, 8)
        val maxBits = dataCap * 8
        val term = minOf(4, maxBits - bits.size)
        pushBits(0, term)
        while (bits.size % 8 != 0) bits.add(0)
        var padByte = 0xEC
        while (bits.size < maxBits) {
            pushBits(padByte, 8)
            padByte = if (padByte == 0xEC) 0x11 else 0xEC
        }

        val dataCodewords = IntArray(dataCap) { i ->
            var v = 0
            for (b in 0 until 8) v = (v shl 1) or bits[i * 8 + b]
            v
        }
        val ecCodewords = rsRemainder(dataCodewords, ecCount)
        val allCodewords = dataCodewords + ecCodewords

        val modules = BooleanArray(size * size)
        val isFunction = BooleanArray(size * size)

        fun setFunc(x: Int, y: Int, black: Boolean) {
            modules[y * size + x] = black
            isFunction[y * size + x] = true
        }

        fun drawFinder(cx: Int, cy: Int) {
            for (dy in -4..4) {
                for (dx in -4..4) {
                    val x = cx + dx
                    val y = cy + dy
                    if (x in 0 until size && y in 0 until size) {
                        val dist = maxOf(kotlin.math.abs(dx), kotlin.math.abs(dy))
                        setFunc(x, y, dist != 2 && dist != 4)
                    }
                }
            }
        }

        drawFinder(3, 3)
        drawFinder(size - 4, 3)
        drawFinder(3, size - 4)

        // Timing patterns
        for (i in 8 until size - 8) {
            setFunc(i, 6, i % 2 == 0)
            setFunc(6, i, i % 2 == 0)
        }

        // Alignment pattern for V2..V5
        if (version >= 2) {
            val pos = size - 7
            for (dy in -2..2) {
                for (dx in -2..2) {
                    val dist = maxOf(kotlin.math.abs(dx), kotlin.math.abs(dy))
                    setFunc(pos + dx, pos + dy, dist != 1)
                }
            }
        }

        // Dark module & reserve format info
        setFunc(8, size - 8, true)
        for (i in 0..8) {
            if (!isFunction[8 * size + i]) isFunction[8 * size + i] = true
            if (!isFunction[i * size + 8]) isFunction[i * size + 8] = true
        }
        for (i in 0..7) {
            isFunction[8 * size + (size - 1 - i)] = true
            isFunction[(size - 1 - i) * size + 8] = true
        }

        // Place data + EC bits in zigzag
        var bitIdx = 0
        val totalBits = allCodewords.size * 8
        var x = size - 1
        var upward = true
        while (x >= 1) {
            if (x == 6) x--
            for (step in 0 until size) {
                val y = if (upward) size - 1 - step else step
                for (dx in 0..1) {
                    val cx = x - dx
                    if (!isFunction[y * size + cx]) {
                        val bit = if (bitIdx < totalBits) {
                            ((allCodewords[bitIdx ushr 3] ushr (7 - (bitIdx and 7))) and 1) == 1
                        } else false
                        bitIdx++
                        // Mask 0: (cx + y) % 2 == 0
                        modules[y * size + cx] = bit xor ((cx + y) % 2 == 0)
                    }
                }
            }
            upward = !upward
            x -= 2
        }

        // Format info for ECC L (01) + Mask 0 (000) -> 15-bit BCH: 0x77C4
        val formatBits = 0x77C4
        for (i in 0..5) setFunc(8, i, ((formatBits ushr i) and 1) == 1)
        setFunc(8, 7, ((formatBits ushr 6) and 1) == 1)
        setFunc(8, 8, ((formatBits ushr 7) and 1) == 1)
        setFunc(7, 8, ((formatBits ushr 8) and 1) == 1)
        for (i in 9..14) setFunc(14 - i, 8, ((formatBits ushr i) and 1) == 1)
        for (i in 0..7) setFunc(size - 1 - i, 8, ((formatBits ushr i) and 1) == 1)
        for (i in 8..14) setFunc(8, size - 15 + i, ((formatBits ushr i) and 1) == 1)

        return QrMatrix(size, modules)
    }

    fun toBitmap(text: String, pixelSize: Int = 512): Bitmap {
        val matrix = encode(text)
        val quiet = 4
        val total = matrix.size + quiet * 2
        val scale = maxOf(1, pixelSize / total)
        val imgSize = total * scale
        val pixels = IntArray(imgSize * imgSize) { Color.WHITE }
        for (y in 0 until matrix.size) {
            for (x in 0 until matrix.size) {
                if (matrix.get(x, y)) {
                    val px = (x + quiet) * scale
                    val py = (y + quiet) * scale
                    for (dy in 0 until scale) {
                        val rowOffset = (py + dy) * imgSize + px
                        for (dx in 0 until scale) {
                            pixels[rowOffset + dx] = Color.BLACK
                        }
                    }
                }
            }
        }
        return Bitmap.createBitmap(pixels, imgSize, imgSize, Bitmap.Config.ARGB_8888)
    }
}
