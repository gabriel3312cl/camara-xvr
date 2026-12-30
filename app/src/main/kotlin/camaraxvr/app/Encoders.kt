package camaraxvr.app

import android.annotation.SuppressLint
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.media.MediaRecorder
import android.os.Bundle
import android.os.Handler
import android.os.HandlerThread
import android.util.Log
import android.view.Surface
import camaraxvr.core.AudioInfo
import camaraxvr.core.MediaStream
import camaraxvr.core.Nal
import camaraxvr.core.VideoCodec
import camaraxvr.core.VideoInfo
import java.util.concurrent.atomic.AtomicLong
import kotlin.concurrent.thread

const val TAG = "CamaraXVR"

/** Codificador de hardware con entrada por Surface que publica en un [MediaStream]. */
class VideoEncoder(private val info: VideoInfo, private val stream: MediaStream, private val onError: (String) -> Unit) {
    private val worker = HandlerThread("enc-${stream.path}").apply { start() }
    private val mime = if (info.codec == VideoCodec.H265) MediaFormat.MIMETYPE_VIDEO_HEVC else MediaFormat.MIMETYPE_VIDEO_AVC
    private val codec = MediaCodec.createEncoderByType(mime)
    val surface: Surface
    val bytes = AtomicLong()
    val frames = AtomicLong()
    @Volatile private var released = false

    init {
        val f = MediaFormat.createVideoFormat(mime, info.width, info.height).apply {
            setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface)
            setInteger(MediaFormat.KEY_BIT_RATE, info.bitrateKbps * 1000)
            setInteger(MediaFormat.KEY_BITRATE_MODE, MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_VBR)
            setInteger(MediaFormat.KEY_FRAME_RATE, info.fps)
            setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 2)
            setInteger(MediaFormat.KEY_PRIORITY, 0)
            setInteger(MediaFormat.KEY_MAX_B_FRAMES, 0)
            setInteger(MediaFormat.KEY_COLOR_STANDARD, MediaFormat.COLOR_STANDARD_BT709)
            setInteger(MediaFormat.KEY_COLOR_RANGE, MediaFormat.COLOR_RANGE_LIMITED)
            setInteger(MediaFormat.KEY_COLOR_TRANSFER, MediaFormat.COLOR_TRANSFER_SDR_VIDEO)
            if (info.codec == VideoCodec.H264) setInteger(MediaFormat.KEY_PROFILE, MediaCodecInfo.CodecProfileLevel.AVCProfileHigh)
        }
        codec.setCallback(object : MediaCodec.Callback() {
            override fun onInputBufferAvailable(c: MediaCodec, i: Int) = Unit
            override fun onOutputFormatChanged(c: MediaCodec, f: MediaFormat) {
                val csd = listOf("csd-0", "csd-1").mapNotNull { f.getByteBuffer(it) }.flatMap { b -> Nal.split(ByteArray(b.remaining()).also(b::get)) }
                if (csd.isNotEmpty()) setParameters(csd)
            }
            override fun onOutputBufferAvailable(c: MediaCodec, i: Int, b: MediaCodec.BufferInfo) {
                if (released) return
                try {
                    val data = ByteArray(b.size)
                    c.getOutputBuffer(i)!!.apply { position(b.offset); get(data) }
                    c.releaseOutputBuffer(i, false)
                    if (b.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG != 0) return setParameters(Nal.split(data))
                    bytes.addAndGet(data.size.toLong()); frames.incrementAndGet()
                    stream.publishVideo(data, b.presentationTimeUs, b.flags and MediaCodec.BUFFER_FLAG_KEY_FRAME != 0)
                } catch (e: IllegalStateException) { if (!released) onError("Codificador: ${e.message}") }
            }
            override fun onError(c: MediaCodec, e: MediaCodec.CodecException) { if (!released) onError("Codificador: ${e.diagnosticInfo}") }
        }, Handler(worker.looper))
        try {
            codec.configure(f, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
            surface = codec.createInputSurface()
            codec.start()
        } catch (e: Exception) { codec.release(); worker.quitSafely(); throw e }
        stream.requestKeyFrame = { runCatching { codec.setParameters(Bundle().apply { putInt(MediaCodec.PARAMETER_KEY_REQUEST_SYNC_FRAME, 0) }) } }
        Log.i(TAG, "${stream.path}: ${codec.name} ${info.width}x${info.height}@${info.fps} ${info.bitrateKbps}kbps")
    }

    private fun setParameters(nals: List<ByteArray>) {
        stream.parameterSets = nals.filter { Nal.isParameterSet(it, info.codec) }
        stream.video = info
    }

    fun release() {
        released = true
        stream.requestKeyFrame = {}
        runCatching { codec.stop() }
        codec.release()
        surface.release()
        worker.quitSafely()
    }
}

/** Micrófono a AAC-LC 48 kHz. */
class AudioEncoder(private val streams: List<MediaStream>, private val onError: (String) -> Unit) {
    @Volatile private var running = true
    private val worker = thread(name = "audio") { runCatching { loop() }.onFailure { if (running) onError("Audio: ${it.message}") } }

    @SuppressLint("MissingPermission")
    private fun loop() {
        val rate = 48_000
        val min = AudioRecord.getMinBufferSize(rate, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT)
        val rec = AudioRecord(MediaRecorder.AudioSource.CAMCORDER, rate, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT, maxOf(min * 4, 16_384))
        val codec = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_AUDIO_AAC)
        try {
            codec.configure(MediaFormat.createAudioFormat(MediaFormat.MIMETYPE_AUDIO_AAC, rate, 1).apply {
                setInteger(MediaFormat.KEY_AAC_PROFILE, MediaCodecInfo.CodecProfileLevel.AACObjectLC)
                setInteger(MediaFormat.KEY_BIT_RATE, 128_000)
            }, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
            codec.start(); rec.startRecording()
            val pcm = ByteArray(2048)
            val info = MediaCodec.BufferInfo()
            while (running) {
                val n = rec.read(pcm, 0, pcm.size)
                if (n < 0) error("micrófono no disponible ($n)")
                val pts = System.nanoTime() / 1000 - n / 2 * 1_000_000L / rate
                val i = codec.dequeueInputBuffer(20_000)
                if (i >= 0) { codec.getInputBuffer(i)!!.apply { clear(); put(pcm, 0, n) }; codec.queueInputBuffer(i, 0, n, pts, 0) }
                while (true) {
                    val o = codec.dequeueOutputBuffer(info, 0)
                    if (o == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                        val csd = codec.outputFormat.getByteBuffer("csd-0")!!
                        val a = AudioInfo(rate, 1, ByteArray(csd.remaining()).also(csd::get))
                        streams.forEach { it.audio = a }
                    }
                    if (o < 0) { if (o == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) continue else break }
                    if (info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG == 0) {
                        val d = ByteArray(info.size)
                        codec.getOutputBuffer(o)!!.apply { position(info.offset); get(d) }
                        streams.forEach { it.publishAudio(d, info.presentationTimeUs) }
                    }
                    codec.releaseOutputBuffer(o, false)
                }
            }
        } finally { runCatching { rec.stop() }; rec.release(); runCatching { codec.stop() }; codec.release() }
    }

    fun release() { running = false; worker.join(1500); streams.forEach { it.audio = null } }
}
