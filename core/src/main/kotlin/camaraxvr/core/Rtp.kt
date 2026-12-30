package camaraxvr.core

import java.nio.ByteBuffer
import java.security.SecureRandom

/** Empaqueta una pista en RTP. H.264: RFC 6184. H.265: RFC 7798. AAC: RFC 3640. */
class RtpTrack(private val payloadType: Int, private val clockRate: Int, private val mtu: Int = 1400) {
    private val rnd = SecureRandom()
    val ssrc = rnd.nextInt()
    var seq = rnd.nextInt(0x10000); private set
    private var packets = 0
    private var octets = 0

    fun timestamp(ptsUs: Long): Int = (ptsUs * clockRate / 1_000_000).toInt()

    fun video(nals: List<ByteArray>, codec: VideoCodec, ptsUs: Long, emit: (ByteArray) -> Unit) {
        val ts = timestamp(ptsUs)
        nals.forEachIndexed { i, nal ->
            val lastNal = i == nals.lastIndex
            if (nal.size <= mtu) emit(packet(ts, lastNal, EMPTY, nal, 0, nal.size))
            else fragment(nal, codec, ts, lastNal, emit)
        }
    }

    private fun fragment(nal: ByteArray, codec: VideoCodec, ts: Int, lastNal: Boolean, emit: (ByteArray) -> Unit) {
        val h265 = codec == VideoCodec.H265
        val nalHeader = if (h265) 2 else 1
        val type = Nal.type(nal, codec)
        var pos = nalHeader
        while (pos < nal.size) {
            val n = minOf(mtu - 3, nal.size - pos)
            val first = pos == nalHeader
            val last = pos + n == nal.size
            val flags = (if (first) 0x80 else 0) or (if (last) 0x40 else 0) or type
            val head = if (h265)
                byteArrayOf(((nal[0].toInt() and 0x81) or (49 shl 1)).toByte(), nal[1], flags.toByte())
            else
                byteArrayOf(((nal[0].toInt() and 0xe0) or 28).toByte(), flags.toByte())
            emit(packet(ts, last && lastNal, head, nal, pos, n))
            pos += n
        }
    }

    fun aac(frame: ByteArray, ptsUs: Long): ByteArray {
        val bits = frame.size shl 3
        return packet(timestamp(ptsUs), true, byteArrayOf(0, 16, (bits shr 8).toByte(), bits.toByte()), frame, 0, frame.size)
    }

    private fun packet(ts: Int, marker: Boolean, head: ByteArray, src: ByteArray, off: Int, len: Int): ByteArray {
        val b = ByteBuffer.allocate(12 + head.size + len)
        b.put(0x80.toByte()).put((payloadType or if (marker) 0x80 else 0).toByte())
        b.putShort(seq.toShort()).putInt(ts).putInt(ssrc).put(head).put(src, off, len)
        seq = (seq + 1) and 0xffff
        packets++
        octets += head.size + len
        return b.array()
    }

    /** RTCP Sender Report + SDES: permite sincronizar audio y video. */
    fun senderReport(ptsUs: Long, wallMs: Long): ByteArray {
        val cname = "camaraxvr".toByteArray()
        val sdes = (4 + 4 + 2 + cname.size + 1 + 3) / 4 * 4
        val b = ByteBuffer.allocate(28 + sdes)
        b.put(0x80.toByte()).put(200.toByte()).putShort(6).putInt(ssrc)
        b.putInt((wallMs / 1000 + 2_208_988_800L).toInt()).putInt(((wallMs % 1000) * 0x100000000L / 1000).toInt())
        b.putInt(timestamp(ptsUs)).putInt(packets).putInt(octets)
        b.put(0x81.toByte()).put(202.toByte()).putShort((sdes / 4 - 1).toShort()).putInt(ssrc)
        b.put(1).put(cname.size.toByte()).put(cname)
        return b.array()
    }

    private companion object { val EMPTY = ByteArray(0) }
}
