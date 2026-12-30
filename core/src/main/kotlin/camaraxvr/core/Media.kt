package camaraxvr.core

import java.util.concurrent.CopyOnWriteArraySet

enum class VideoCodec(val sdpName: String) { H264("H264"), H265("H265") }

data class VideoInfo(val codec: VideoCodec, val width: Int, val height: Int, val fps: Int, val bitrateKbps: Int)

/** AAC-LC. [config] es el AudioSpecificConfig que entrega el codificador. */
data class AudioInfo(val sampleRate: Int, val channels: Int, val config: ByteArray)

interface MediaSink {
    fun onVideo(nals: List<ByteArray>, ptsUs: Long, key: Boolean)
    fun onAudio(frame: ByteArray, ptsUs: Long)
}

/** Un flujo publicable (principal o secundario). Los codificadores escriben y los clientes RTSP escuchan. */
class MediaStream(val path: String) {
    @Volatile var video: VideoInfo? = null
    @Volatile var audio: AudioInfo? = null
    /** VPS/SPS/PPS (H.265) o SPS/PPS (H.264), sin start code. */
    @Volatile var parameterSets: List<ByteArray> = emptyList()
    @Volatile var requestKeyFrame: () -> Unit = {}

    private val sinks = CopyOnWriteArraySet<MediaSink>()
    val clientCount get() = sinks.size
    val ready get() = video != null && parameterSets.isNotEmpty()

    fun add(sink: MediaSink) { sinks += sink; requestKeyFrame() }
    fun remove(sink: MediaSink) { sinks -= sink }

    fun publishVideo(accessUnit: ByteArray, ptsUs: Long, key: Boolean) {
        if (sinks.isEmpty()) return
        var nals = Nal.split(accessUnit)
        if (key) {
            // Cada cuadro clave lleva los parámetros: el grabador puede engancharse en cualquier punto.
            val codec = video?.codec ?: return
            nals = parameterSets + nals.filterNot { Nal.isParameterSet(it, codec) }
        }
        sinks.forEach { it.onVideo(nals, ptsUs, key) }
    }

    fun publishAudio(frame: ByteArray, ptsUs: Long) = sinks.forEach { it.onAudio(frame, ptsUs) }
}

object Nal {
    /** Separa un buffer Annex-B en NAL sin start code. */
    fun split(b: ByteArray): List<ByteArray> {
        val out = ArrayList<ByteArray>()
        var start = -1
        var i = 0
        while (i + 2 < b.size) {
            if (b[i + 2] > 1) { i += 3; continue }
            if (b[i].toInt() == 0 && b[i + 1].toInt() == 0 && b[i + 2].toInt() == 1) {
                if (start >= 0) addTrimmed(b, start, i, out)
                start = i + 3
                i += 3
            } else i++
        }
        if (start >= 0) addTrimmed(b, start, b.size, out) else if (b.isNotEmpty()) out += b
        return out
    }

    private fun addTrimmed(b: ByteArray, from: Int, to: Int, out: MutableList<ByteArray>) {
        var end = to
        while (end > from && b[end - 1].toInt() == 0) end--
        if (end > from) out += b.copyOfRange(from, end)
    }

    fun type(nal: ByteArray, codec: VideoCodec) =
        if (codec == VideoCodec.H265) (nal[0].toInt() shr 1) and 0x3f else nal[0].toInt() and 0x1f

    fun isParameterSet(nal: ByteArray, codec: VideoCodec) =
        type(nal, codec) in if (codec == VideoCodec.H265) 32..34 else 7..8
}
