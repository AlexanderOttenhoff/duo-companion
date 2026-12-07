package net.ottenhoff.duocompanion

import java.nio.ByteBuffer
import java.nio.ByteOrder

/** One binary `frame` (docs/PROTOCOL.md, "Frames"): a box of the page, decoded to RGBA bytes in Android ARGB_8888 memory order. */
class Box(
    val seq: Long, val pw: Int, val ph: Int,
    val x: Int, val y: Int, val bw: Int, val bh: Int,
    val rgba: ByteArray, val wireBytes: Int,
) {
    val whole: Boolean get() = x == 0 && y == 0 && bw == pw && bh == ph

    companion object {
        const val HEADER = 20
        private const val TYPE_FRAME = 1
        private const val ENC_RAW = 0
        private const val ENC_QOI = 1

        /** Null for a binary message of another type (later protocol additions); throws on a malformed frame. */
        fun parse(msg: ByteArray): Box? {
            require(msg.size >= HEADER) { "binary message shorter than a frame header" }
            val h = ByteBuffer.wrap(msg, 0, HEADER).order(ByteOrder.LITTLE_ENDIAN)
            val type = h.get().toInt() and 0xff
            if (type != TYPE_FRAME) return null
            val enc = h.get().toInt() and 0xff
            h.short   // reserved
            val seq = h.int.toLong() and 0xffffffffL
            val pw = h.short.toInt() and 0xffff
            val ph = h.short.toInt() and 0xffff
            val x = h.short.toInt() and 0xffff
            val y = h.short.toInt() and 0xffff
            val bw = h.short.toInt() and 0xffff
            val bh = h.short.toInt() and 0xffff
            require(bw > 0 && bh > 0 && x + bw <= pw && y + bh <= ph) { "box $x,$y ${bw}x$bh outside the page ${pw}x$ph" }
            val n = msg.size - HEADER
            val rgba = when (enc) {
                ENC_QOI -> Qoi.decode(msg, HEADER, n, bw, bh)
                ENC_RAW -> {
                    require(n == bw * bh * 4) { "raw box has $n bytes, wants ${bw * bh * 4}" }
                    msg.copyOfRange(HEADER, msg.size)
                }
                else -> throw IllegalArgumentException("unknown encoding $enc")
            }
            return Box(seq, pw, ph, x, y, bw, bh, rgba, msg.size)
        }
    }
}
