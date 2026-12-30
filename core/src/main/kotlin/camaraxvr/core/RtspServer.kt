package camaraxvr.core

import java.io.BufferedInputStream
import java.io.InputStream
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.Base64
import java.util.concurrent.CopyOnWriteArraySet
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong
import kotlin.concurrent.thread

/** Servidor RTSP 1.0 con Digest, por TCP entrelazado o UDP. */
class RtspServer(private val port: Int, private val cred: Credentials, streams: List<MediaStream>, private val log: (String) -> Unit = {}) {
    private val streams = streams.associateBy { it.path }
    private val clients = CopyOnWriteArraySet<Client>()
    private var server: ServerSocket? = null
    val boundPort get() = server?.localPort ?: port
    val playing: List<String> get() = clients.filter { it.playing }.map { it.peer }.distinct()

    fun start() {
        val s = ServerSocket(port).also { server = it }
        thread(name = "rtsp-accept", isDaemon = true) {
            while (!s.isClosed) {
                val c = try { s.accept() } catch (_: Exception) { break }
                if (clients.size >= MAX_CLIENTS) c.close() else Client(c).also { clients += it }.start()
            }
        }
    }

    fun stop() {
        server?.close()
        clients.forEach { it.close() }
    }

    private class Transport(val interleaved: Int?, val udp: DatagramSocket?, val rtcp: DatagramSocket?, val rtpPort: Int, val rtcpPort: Int)

    private inner class Client(private val socket: Socket) : MediaSink {
        val peer: String = socket.inetAddress.hostAddress ?: "?"
        @Volatile var playing = false
        private val auth = DigestAuth(cred)
        private val session = randomToken(12, "0123456789ABCDEF")
        private val input = BufferedInputStream(socket.getInputStream(), 1 shl 14)
        private val output = socket.getOutputStream()
        private var stream: MediaStream? = null
        private var video: Transport? = null
        private var audio: Transport? = null
        private var videoRtp = RtpTrack(PT_VIDEO, 90_000)
        private var audioRtp: RtpTrack? = null
        private val queue = LinkedBlockingQueue<() -> Unit>()
        private val queued = AtomicLong()
        private var waitKey = true
        private var lastReport = 0L
        @Volatile private var closed = false

        fun start() {
            socket.tcpNoDelay = true
            socket.sendBufferSize = 1 shl 20
            socket.soTimeout = 90_000
            thread(name = "rtsp-write-$peer", isDaemon = true) {
                try {
                    while (!closed) queue.poll(1, TimeUnit.SECONDS)?.invoke()
                } catch (e: Exception) { log("RTSP $peer: ${e.message}") }
                close()
            }
            thread(name = "rtsp-read-$peer", isDaemon = true) {
                try { while (!closed && readMessage()) Unit } catch (e: Exception) { if (!closed) log("RTSP $peer: ${e.message}") }
                close()
            }
        }

        fun close() {
            if (closed) return
            closed = true
            playing = false
            stream?.remove(this)
            clients -= this
            listOfNotNull(video, audio).forEach { it.udp?.close(); it.rtcp?.close() }
            runCatching { socket.close() }
        }

        private fun readMessage(): Boolean {
            var c = input.read()
            while (c == '\r'.code || c == '\n'.code) c = input.read()
            if (c < 0) return false
            if (c == '$'.code) { // RTCP del cliente por el mismo socket
                input.read()
                val n = (input.read() shl 8) or input.read()
                input.skipFully(n)
                return true
            }
            val first = c.toChar() + (input.readLine() ?: return false)
            val headers = input.readHeaders()
            headers["content-length"]?.toIntOrNull()?.let { input.skipFully(it.coerceIn(0, 65536)) }
            val parts = first.split(' ')
            if (parts.size < 3) return false
            handle(parts[0].uppercase(), parts[1], headers)
            return true
        }

        private fun handle(method: String, uri: String, h: Map<String, String>) {
            val cseq = h["cseq"] ?: "0"
            if (method == "OPTIONS") return reply(cseq, "200 OK", "Public: OPTIONS, DESCRIBE, SETUP, PLAY, PAUSE, TEARDOWN, GET_PARAMETER, SET_PARAMETER")
            if (!auth.check(method, h["authorization"])) return reply(cseq, "401 Unauthorized", "WWW-Authenticate: ${auth.challenge}")
            when (method) {
                "DESCRIBE" -> {
                    val s = find(uri) ?: return reply(cseq, "404 Not Found")
                    if (!s.ready) return reply(cseq, "503 Service Unavailable")
                    val base = uri.substringBefore('?').trimEnd('/') + "/"
                    reply(cseq, "200 OK", "Content-Base: $base", "Content-Type: application/sdp", body = sdp(s))
                }
                "SETUP" -> setup(cseq, uri, h["transport"].orEmpty())
                "PLAY" -> {
                    val s = stream ?: return reply(cseq, "455 Method Not Valid in This State")
                    reply(cseq, "200 OK", "Session: $session;timeout=60", "Range: npt=0.000-")
                    if (!playing) { playing = true; waitKey = true; s.add(this); log("RTSP $peer: reproduciendo /${s.path}") }
                }
                "PAUSE" -> { stream?.remove(this); playing = false; reply(cseq, "200 OK", "Session: $session") }
                "GET_PARAMETER", "SET_PARAMETER" -> reply(cseq, "200 OK", "Session: $session")
                "TEARDOWN" -> { reply(cseq, "200 OK", "Session: $session"); queue.put { close() } }
                else -> reply(cseq, "405 Method Not Allowed")
            }
        }

        private fun find(uri: String): MediaStream? {
            val path = uri.substringAfter("://").substringAfter('/', "").substringBefore('?')
            return streams[path.substringBefore('/')]
        }

        private fun setup(cseq: String, uri: String, transport: String) {
            val s = find(uri) ?: return reply(cseq, "404 Not Found")
            if (stream != null && stream !== s) return reply(cseq, "459 Aggregate Operation Not Allowed")
            val isAudio = uri.contains("trackID=1")
            val info = s.audio
            if (isAudio && info == null) return reply(cseq, "404 Not Found")
            val t: Transport
            val answer: String
            if (transport.contains("TCP", true)) {
                val ch = Regex("interleaved=(\\d+)").find(transport)?.groupValues?.get(1)?.toInt() ?: if (isAudio) 2 else 0
                t = Transport(ch, null, null, 0, 0)
                answer = "RTP/AVP/TCP;unicast;interleaved=$ch-${ch + 1}"
            } else {
                val m = Regex("client_port=(\\d+)(?:-(\\d+))?").find(transport) ?: return reply(cseq, "461 Unsupported Transport")
                val rtp = m.groupValues[1].toInt()
                val rtcp = m.groupValues[2].toIntOrNull() ?: (rtp + 1)
                val (a, b) = udpPair()
                t = Transport(null, a, b, rtp, rtcp)
                answer = "RTP/AVP;unicast;client_port=$rtp-$rtcp;server_port=${a.localPort}-${b.localPort}"
            }
            stream = s
            if (isAudio) { audio = t; audioRtp = RtpTrack(PT_AUDIO, info!!.sampleRate) } else video = t
            reply(cseq, "200 OK", "Transport: $answer", "Session: $session;timeout=60")
        }

        private fun udpPair(): Pair<DatagramSocket, DatagramSocket> {
            for (p in 50_000..50_400 step 2) {
                val a = runCatching { DatagramSocket(p) }.getOrNull() ?: continue
                val b = runCatching { DatagramSocket(p + 1) }.getOrNull()
                if (b != null) return a to b
                a.close()
            }
            error("sin puertos UDP libres")
        }

        private fun reply(cseq: String, status: String, vararg headers: String, body: String? = null) {
            val sb = StringBuilder("RTSP/1.0 $status\r\nCSeq: $cseq\r\nServer: CamaraXVR\r\n")
            headers.forEach { sb.append(it).append("\r\n") }
            body?.let { sb.append("Content-Length: ${it.toByteArray().size}\r\n") }
            sb.append("\r\n").append(body.orEmpty())
            val bytes = sb.toString().toByteArray()
            queue.put { output.write(bytes); output.flush() }
        }

        override fun onVideo(nals: List<ByteArray>, ptsUs: Long, key: Boolean) {
            val t = video ?: return
            val codec = stream?.video?.codec ?: return
            if (waitKey && !key) return
            if (queued.get() > MAX_QUEUED) { // red lenta: descarta hasta el próximo cuadro clave
                waitKey = true
                stream?.requestKeyFrame?.invoke()
                return
            }
            waitKey = false
            val size = nals.sumOf { it.size }.toLong()
            queued.addAndGet(size)
            queue.put {
                queued.addAndGet(-size)
                val out = ArrayList<ByteArray>()
                videoRtp.video(nals, codec, ptsUs) { out += it }
                send(t, out)
                val now = System.currentTimeMillis()
                if (now - lastReport > 5000) {
                    lastReport = now
                    report(t, videoRtp.senderReport(ptsUs, now))
                }
            }
        }

        private var lastAudioReport = 0L
        override fun onAudio(frame: ByteArray, ptsUs: Long) {
            val t = audio ?: return
            val rtp = audioRtp ?: return
            if (waitKey) return
            queue.put {
                send(t, listOf(rtp.aac(frame, ptsUs)))
                val now = System.currentTimeMillis()
                if (now - lastAudioReport > 5000) { lastAudioReport = now; report(t, rtp.senderReport(ptsUs, now)) }
            }
        }

        private fun send(t: Transport, packets: List<ByteArray>) {
            if (t.interleaved != null) {
                val buf = ByteArray(packets.sumOf { it.size + 4 })
                var o = 0
                packets.forEach { o = frame(buf, o, t.interleaved, it) }
                output.write(buf)
            } else packets.forEach { t.udp!!.send(DatagramPacket(it, it.size, socket.inetAddress, t.rtpPort)) }
        }

        private fun report(t: Transport, sr: ByteArray) {
            if (t.interleaved != null) output.write(ByteArray(sr.size + 4).also { frame(it, 0, t.interleaved + 1, sr) })
            else t.rtcp!!.send(DatagramPacket(sr, sr.size, socket.inetAddress, t.rtcpPort))
        }

        private fun frame(dst: ByteArray, off: Int, channel: Int, p: ByteArray): Int {
            dst[off] = '$'.code.toByte()
            dst[off + 1] = channel.toByte()
            dst[off + 2] = (p.size shr 8).toByte()
            dst[off + 3] = p.size.toByte()
            p.copyInto(dst, off + 4)
            return off + 4 + p.size
        }

        private fun sdp(s: MediaStream): String {
            val v = s.video!!
            val ip = socket.localAddress.hostAddress
            val b64 = Base64.getEncoder()
            val ps = s.parameterSets
            val fmtp = if (v.codec == VideoCodec.H265) {
                fun p(type: Int) = ps.first { Nal.type(it, v.codec) == type }.let(b64::encodeToString)
                "sprop-vps=${p(32)};sprop-sps=${p(33)};sprop-pps=${p(34)}"
            } else {
                val sps = ps.first { Nal.type(it, v.codec) == 7 }
                "packetization-mode=1;profile-level-id=${sps.copyOfRange(1, 4).hex()};sprop-parameter-sets=${ps.joinToString(",", transform = b64::encodeToString)}"
            }
            val a = s.audio?.let {
                "m=audio 0 RTP/AVP $PT_AUDIO\r\nb=AS:128\r\na=rtpmap:$PT_AUDIO mpeg4-generic/${it.sampleRate}/${it.channels}\r\n" +
                    "a=fmtp:$PT_AUDIO streamtype=5;profile-level-id=1;mode=AAC-hbr;sizelength=13;indexlength=3;indexdeltalength=3;config=${it.config.hex()}\r\na=control:trackID=1\r\n"
            }.orEmpty()
            return "v=0\r\no=- ${System.currentTimeMillis()} 1 IN IP4 $ip\r\ns=CamaraXVR\r\nc=IN IP4 0.0.0.0\r\nt=0 0\r\na=control:*\r\na=range:npt=0-\r\n" +
                "m=video 0 RTP/AVP $PT_VIDEO\r\nb=AS:${v.bitrateKbps}\r\na=rtpmap:$PT_VIDEO ${v.codec.sdpName}/90000\r\na=fmtp:$PT_VIDEO $fmtp\r\n" +
                "a=framerate:${v.fps}\r\na=x-dimensions:${v.width},${v.height}\r\na=control:trackID=0\r\n" + a
        }
    }

    private companion object {
        const val PT_VIDEO = 96
        const val PT_AUDIO = 97
        const val MAX_CLIENTS = 12
        const val MAX_QUEUED = 12L * 1024 * 1024
    }
}

internal fun InputStream.readLine(max: Int = 8192): String? {
    val sb = StringBuilder()
    while (true) {
        val c = read()
        if (c < 0) return if (sb.isEmpty()) null else sb.toString()
        if (c == '\n'.code) return sb.toString().trimEnd('\r')
        if (sb.length >= max) throw java.io.IOException("línea demasiado larga")
        sb.append(c.toChar())
    }
}

internal fun InputStream.readHeaders(): Map<String, String> {
    val m = HashMap<String, String>()
    while (m.size < 100) {
        val l = readLine() ?: break
        if (l.isEmpty()) break
        val i = l.indexOf(':')
        if (i > 0) m[l.substring(0, i).trim().lowercase()] = l.substring(i + 1).trim()
    }
    return m
}

internal fun InputStream.skipFully(n: Int) { var left = n; while (left > 0) { if (read() < 0) return; left-- } }
