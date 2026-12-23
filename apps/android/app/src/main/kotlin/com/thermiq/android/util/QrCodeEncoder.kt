package com.thermiq.android.util

import kotlin.math.abs

/**
 * Pure ISO/IEC 18004 Byte-Mode QR Code encoder (ECC Level L, Versions 1–6).
 * Supports UTF-8 URLs up to 134 bytes with zero external dependencies.
 */
object QrCodeEncoder {
    data class Matrix(
        val version: Int,
        val size: Int,
        val modules: Array<BooleanArray>,
    )

    private data class VersionSpec(
        val version: Int,
        val size: Int,
        val dataCodewordsPerBlock: Int,
        val ecCodewordsPerBlock: Int,
        val blockCount: Int,
        val alignmentCenters: IntArray,
    )

    private val versionSpecs = listOf(
        VersionSpec(1, 21, 19, 7, 1, intArrayOf()),
        VersionSpec(2, 25, 34, 10, 1, intArrayOf(6, 18)),
        VersionSpec(3, 29, 55, 15, 1, intArrayOf(6, 22)),
        VersionSpec(4, 33, 80, 20, 1, intArrayOf(6, 26)),
        VersionSpec(5, 37, 108, 26, 1, intArrayOf(6, 30)),
        VersionSpec(6, 41, 68, 18, 2, intArrayOf(6, 34)),
    )

    private val gfExp = IntArray(512)
    private val gfLog = IntArray(256)

    init {
        var x = 1
        for (i in 0 until 255) {
            gfExp[i] = x
            gfLog[x] = i
            x = x shl 1
            if ((x and 0x100) != 0) x = x xor 0x11d
        }
        for (i in 255 until 512) gfExp[i] = gfExp[i - 255]
    }

    private fun gfMul(a: Int, b: Int): Int =
        if (a == 0 || b == 0) 0 else gfExp[gfLog[a] + gfLog[b]]

    private fun rsGeneratorPoly(degree: Int): IntArray {
        var poly = intArrayOf(1)
        for (i in 0 until degree) {
            val next = IntArray(poly.size + 1)
            val root = gfExp[i]
            for (j in poly.indices) {
                next[j] = next[j] xor poly[j]
                next[j + 1] = next[j + 1] xor gfMul(poly[j], root)
            }
            poly = next
        }
        return poly
    }

    private fun rsComputeEcc(data: IntArray, ecLen: Int): IntArray {
        val gen = rsGeneratorPoly(ecLen)
        val rem = IntArray(ecLen)
        for (byte in data) {
            val factor = byte xor rem[0]
            for (i in 0 until ecLen - 1) rem[i] = rem[i + 1]
            rem[ecLen - 1] = 0
            for (i in 0 until ecLen) {
                rem[i] = rem[i] xor gfMul(gen[i + 1], factor)
            }
        }
        return rem
    }

    private fun pickVersion(byteLen: Int): VersionSpec =
        versionSpecs.firstOrNull { byteLen + 2 <= it.dataCodewordsPerBlock * it.blockCount }
            ?: throw IllegalArgumentException("QR payload too long ($byteLen bytes; max 134)")

    private fun encodeDataCodewords(bytes: ByteArray, spec: VersionSpec): IntArray {
        val bits = ArrayList<Int>(spec.dataCodewordsPerBlock * spec.blockCount * 8)
        fun pushBits(value: Int, len: Int) {
            for (i in len - 1 downTo 0) bits.add((value ushr i) and 1)
        }
        pushBits(0b0100, 4)
        pushBits(bytes.size, 8)
        for (b in bytes) pushBits(b.toInt() and 0xff, 8)

        val totalDataBits = spec.dataCodewordsPerBlock * spec.blockCount * 8
        pushBits(0, minOf(4, totalDataBits - bits.size))
        while (bits.size % 8 != 0) bits.add(0)

        val targetLen = spec.dataCodewordsPerBlock * spec.blockCount
        val out = IntArray(targetLen)
        var outIdx = 0
        var i = 0
        while (i < bits.size && outIdx < targetLen) {
            var byte = 0
            for (j in 0 until 8) byte = (byte shl 1) or bits[i + j]
            out[outIdx++] = byte
            i += 8
        }
        val pads = intArrayOf(0xec, 0x11)
        var padIdx = 0
        while (outIdx < targetLen) {
            out[outIdx++] = pads[padIdx++ % 2]
        }
        return out
    }

    private fun interleaveWithEcc(data: IntArray, spec: VersionSpec): IntArray {
        val dataBlocks = Array(spec.blockCount) { b ->
            data.copyOfRange(b * spec.dataCodewordsPerBlock, (b + 1) * spec.dataCodewordsPerBlock)
        }
        val eccBlocks = Array(spec.blockCount) { b ->
            rsComputeEcc(dataBlocks[b], spec.ecCodewordsPerBlock)
        }
        val total = spec.blockCount * (spec.dataCodewordsPerBlock + spec.ecCodewordsPerBlock)
        val out = IntArray(total)
        var idx = 0
        for (i in 0 until spec.dataCodewordsPerBlock) {
            for (b in 0 until spec.blockCount) out[idx++] = dataBlocks[b][i]
        }
        for (i in 0 until spec.ecCodewordsPerBlock) {
            for (b in 0 until spec.blockCount) out[idx++] = eccBlocks[b][i]
        }
        return out
    }

    private fun formatInfoBits(mask: Int): Int {
        val data = (0b01 shl 3) or mask
        var rem = data shl 10
        for (i in 14 downTo 10) {
            if (((rem ushr i) and 1) != 0) rem = rem xor (0x537 shl (i - 10))
        }
        return ((data shl 10) or rem) xor 0x5412
    }

    private fun maskBit(mask: Int, r: Int, c: Int): Boolean = when (mask) {
        0 -> (r + c) % 2 == 0
        1 -> r % 2 == 0
        2 -> c % 3 == 0
        3 -> (r + c) % 3 == 0
        4 -> (r / 2 + c / 3) % 2 == 0
        5 -> ((r * c) % 2) + ((r * c) % 3) == 0
        6 -> (((r * c) % 2) + ((r * c) % 3)) % 2 == 0
        else -> (((r + c) % 2) + ((r * c) % 3)) % 2 == 0
    }

    private fun penalty(grid: Array<BooleanArray>, size: Int): Int {
        var score = 0
        for (r in 0 until size) {
            var run = 1
            for (c in 1 until size) {
                if (grid[r][c] == grid[r][c - 1]) {
                    run++
                    if (run == 5) score += 3 else if (run > 5) score += 1
                } else run = 1
            }
        }
        for (c in 0 until size) {
            var run = 1
            for (r in 1 until size) {
                if (grid[r][c] == grid[r - 1][c]) {
                    run++
                    if (run == 5) score += 3 else if (run > 5) score += 1
                } else run = 1
            }
        }
        for (r in 0 until size - 1) {
            for (c in 0 until size - 1) {
                val v = grid[r][c]
                if (grid[r][c + 1] == v && grid[r + 1][c] == v && grid[r + 1][c + 1] == v) score += 3
            }
        }
        var dark = 0
        for (r in 0 until size) for (c in 0 until size) if (grid[r][c]) dark++
        val pct = (dark * 100.0) / (size * size)
        score += (abs(pct - 50.0) / 5.0).toInt() * 10
        return score
    }

    private fun buildMask(spec: VersionSpec, codewords: IntArray, mask: Int): Pair<Array<BooleanArray>, Int> {
        val size = spec.size
        val grid = Array(size) { BooleanArray(size) }
        val isFunc = Array(size) { BooleanArray(size) }

        fun setFunc(r: Int, c: Int, dark: Boolean) {
            if (r !in 0 until size || c !in 0 until size) return
            grid[r][c] = dark
            isFunc[r][c] = true
        }

        fun placeFinder(top: Int, left: Int) {
            for (dr in -1..7) {
                for (dc in -1..7) {
                    val r = top + dr
                    val c = left + dc
                    if (r !in 0 until size || c !in 0 until size) continue
                    val inOuter = dr in 0..6 && dc in 0..6
                    val onBorder = dr == 0 || dr == 6 || dc == 0 || dc == 6
                    val inInner = dr in 2..4 && dc in 2..4
                    setFunc(r, c, inOuter && (onBorder || inInner))
                }
            }
        }
        placeFinder(0, 0)
        placeFinder(0, size - 7)
        placeFinder(size - 7, 0)

        for (i in 8 until size - 8) {
            setFunc(6, i, i % 2 == 0)
            setFunc(i, 6, i % 2 == 0)
        }

        for (cr in spec.alignmentCenters) {
            for (cc in spec.alignmentCenters) {
                if ((cr == 6 && cc == 6) || (cr == 6 && cc == size - 7) || (cr == size - 7 && cc == 6)) continue
                for (dr in -2..2) {
                    for (dc in -2..2) {
                        setFunc(cr + dr, cc + dc, maxOf(abs(dr), abs(dc)) != 1)
                    }
                }
            }
        }

        setFunc(size - 8, 8, true)

        for (i in 0..8) {
            if (!isFunc[8][i]) setFunc(8, i, false)
            if (!isFunc[i][8]) setFunc(i, 8, false)
        }
        for (i in 0 until 8) {
            setFunc(8, size - 1 - i, false)
            if (i < 7) setFunc(size - 1 - i, 8, false)
        }

        var bitIdx = 0
        val totalBits = codewords.size * 8
        var upward = true
        var col = size - 1
        while (col >= 1) {
            if (col == 6) col--
            for (step in 0 until size) {
                val r = if (upward) size - 1 - step else step
                for (dx in 0..1) {
                    val c = col - dx
                    if (isFunc[r][c]) continue
                    var dark = if (bitIdx < totalBits) {
                        ((codewords[bitIdx ushr 3] ushr (7 - (bitIdx and 7))) and 1) == 1
                    } else {
                        false
                    }
                    if (maskBit(mask, r, c)) dark = !dark
                    grid[r][c] = dark
                    bitIdx++
                }
            }
            upward = !upward
            col -= 2
        }

        val fmt = formatInfoBits(mask)
        for (i in 0..5) setFunc(8, i, ((fmt ushr (14 - i)) and 1) == 1)
        setFunc(8, 7, ((fmt ushr 8) and 1) == 1)
        setFunc(8, 8, ((fmt ushr 7) and 1) == 1)
        setFunc(7, 8, ((fmt ushr 6) and 1) == 1)
        for (i in 9 until 15) setFunc(14 - i, 8, ((fmt ushr (14 - i)) and 1) == 1)

        for (i in 0 until 8) setFunc(8, size - 1 - i, ((fmt ushr i) and 1) == 1)
        for (i in 0 until 7) setFunc(size - 1 - i, 8, ((fmt ushr (14 - i)) and 1) == 1)

        return grid to penalty(grid, size)
    }

    fun encode(text: String): Matrix {
        val bytes = text.toByteArray(Charsets.UTF_8)
        val spec = pickVersion(bytes.size)
        val data = encodeDataCodewords(bytes, spec)
        val codewords = interleaveWithEcc(data, spec)
        var best = buildMask(spec, codewords, 0)
        for (mask in 1..7) {
            val candidate = buildMask(spec, codewords, mask)
            if (candidate.second < best.second) best = candidate
        }
        return Matrix(spec.version, spec.size, best.first)
    }
}
