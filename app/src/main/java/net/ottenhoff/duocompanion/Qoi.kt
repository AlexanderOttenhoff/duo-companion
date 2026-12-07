package net.ottenhoff.duocompanion

/** QOI decoder (qoiformat.org): one image to RGBA bytes, the channels as the console sent them. */
object Qoi {
    private const val HEADER = 14
    private const val END = 8

    /** Decodes the QOI image at [data] [off], [len] bytes, which must be [w]×[h]. Throws on a malformed image. */
    fun decode(data: ByteArray, off: Int, len: Int, w: Int, h: Int): ByteArray {
        require(len >= HEADER + END) { "QOI image too short" }
        require(data[off] == 'q'.code.toByte() && data[off + 1] == 'o'.code.toByte() &&
            data[off + 2] == 'i'.code.toByte() && data[off + 3] == 'f'.code.toByte()) { "not QOI" }
        val qw = be32(data, off + 4)
        val qh = be32(data, off + 8)
        require(qw == w && qh == h) { "QOI is ${qw}x$qh, the frame says ${w}x$h" }
        val out = ByteArray(w * h * 4)
        val index = IntArray(64)   // packed 0xRRGGBBAA
        var r = 0
        var g = 0
        var b = 0
        var a = 255
        var p = off + HEADER
        val end = off + len - END
        var o = 0
        var run = 0
        for (i in 0 until w * h) {
            if (run > 0) {
                run--
            } else if (p < end) {
                val b1 = data[p++].toInt() and 0xff
                when {
                    b1 == 0xfe -> { r = u8(data, p); g = u8(data, p + 1); b = u8(data, p + 2); p += 3 }
                    b1 == 0xff -> { r = u8(data, p); g = u8(data, p + 1); b = u8(data, p + 2); a = u8(data, p + 3); p += 4 }
                    b1 shr 6 == 0 -> {
                        val c = index[b1]
                        r = c ushr 24; g = (c shr 16) and 0xff; b = (c shr 8) and 0xff; a = c and 0xff
                    }
                    b1 shr 6 == 1 -> {
                        r = (r + ((b1 shr 4) and 3) - 2) and 0xff
                        g = (g + ((b1 shr 2) and 3) - 2) and 0xff
                        b = (b + (b1 and 3) - 2) and 0xff
                    }
                    b1 shr 6 == 2 -> {
                        val b2 = u8(data, p++)
                        val vg = (b1 and 63) - 32
                        r = (r + vg - 8 + (b2 shr 4)) and 0xff
                        g = (g + vg) and 0xff
                        b = (b + vg - 8 + (b2 and 15)) and 0xff
                    }
                    else -> run = b1 and 63
                }
                index[(r * 3 + g * 5 + b * 7 + a * 11) % 64] = (r shl 24) or (g shl 16) or (b shl 8) or a
            }
            out[o] = r.toByte(); out[o + 1] = g.toByte(); out[o + 2] = b.toByte(); out[o + 3] = a.toByte()
            o += 4
        }
        return out
    }

    private fun u8(d: ByteArray, i: Int) = d[i].toInt() and 0xff
    private fun be32(d: ByteArray, i: Int) = (u8(d, i) shl 24) or (u8(d, i + 1) shl 16) or (u8(d, i + 2) shl 8) or u8(d, i + 3)
}
