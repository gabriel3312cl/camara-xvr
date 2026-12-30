package camaraxvr.core

import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.HttpURLConnection
import java.net.Socket
import java.net.URL
import java.util.Base64
import java.util.UUID
import kotlin.test.*

class CoreTest {
    private val cred = Credentials("xvr", "secreta1")
    private val sc = byteArrayOf(0, 0, 0, 1)
    private fun nal265(type: Int, size: Int) = ByteArray(size) { ((it % 250) + 2).toByte() }.also { it[0] = (type shl 1).toByte(); it[1] = 1 }

    private fun stream(codec: VideoCodec = VideoCodec.H265) = MediaStream("main").apply {
        video = VideoInfo(codec, 3264, 1836, 30, 16000)
        parameterSets = listOf(nal265(32, 20), nal265(33, 30), nal265(34, 10))
        audio = AudioInfo(48000, 1, byteArrayOf(0x11, 0x88.toByte()))
    }

    @Test fun `separa NAL con start codes de 3 y 4 bytes`() {
        val a = nal265(32, 9); val b = nal265(1, 50)
        val r = Nal.split(sc + a + byteArrayOf(0, 0, 1) + b)
        assertEquals(2, r.size); assertContentEquals(a, r[0]); assertContentEquals(b, r[1])
    }

    private fun reassemble265(packets: List<ByteArray>): List<ByteArray> {
        val out = ArrayList<ByteArray>(); var acc = ByteArray(0)
        for (p in packets) {
            val pl = p.copyOfRange(12, p.size)
            if ((pl[0].toInt() shr 1) and 0x3f != 49) { out += pl; continue }
            val fu = pl[2].toInt()
            if (fu and 0x80 != 0) acc = byteArrayOf(((pl[0].toInt() and 0x81) or ((fu and 0x3f) shl 1)).toByte(), pl[1])
            acc += pl.copyOfRange(3, pl.size)
            if (fu and 0x40 != 0) out += acc
        }
        return out
    }

    @Test fun `fragmenta y rearma H265`() {
        val nals = listOf(nal265(32, 20), nal265(19, 100_000))
        val pk = ArrayList<ByteArray>()
        RtpTrack(96, 90000).video(nals, VideoCodec.H265, 1_000_000) { pk += it }
        assertTrue(pk.all { it.size <= 1412 })
        assertEquals(1, pk.count { it[1].toInt() and 0x80 != 0 }); assertTrue(pk.last()[1].toInt() and 0x80 != 0)
        val r = reassemble265(pk)
        nals.zip(r).forEach { (x, y) -> assertContentEquals(x, y) }
    }

    private class Rtsp(port: Int, val cred: Credentials) {
        val s = Socket("127.0.0.1", port).apply { soTimeout = 4000 }
        val i = s.getInputStream().buffered(); var cseq = 0; var ch: Map<String, String>? = null
        fun send(m: String, uri: String, vararg h: String): Triple<String, Map<String, String>, String> {
            val a = ch?.let { val r = md5("${md5("${cred.user}:${it["realm"]}:${cred.password}")}:${it["nonce"]}:${md5("$m:$uri")}")
                "Authorization: Digest username=\"${cred.user}\", realm=\"${it["realm"]}\", nonce=\"${it["nonce"]}\", uri=\"$uri\", response=\"$r\"\r\n" } ?: ""
            s.getOutputStream().write("$m $uri RTSP/1.0\r\nCSeq: ${++cseq}\r\n$a${h.joinToString("") { "$it\r\n" }}\r\n".toByteArray())
            val st = i.readLine()!!; val hd = i.readHeaders(); val n = hd["content-length"]?.toInt() ?: 0
            hd["www-authenticate"]?.let { ch = DigestAuth.parse(it.substring(7)) }
            return Triple(st, hd, String(ByteArray(n).also { b -> var o = 0; while (o < n) o += i.read(b, o, n - o) }))
        }
        fun packet(): Pair<Int, ByteArray> { assertEquals('$'.code, i.read()); val c = i.read(); val n = (i.read() shl 8) or i.read(); val b = ByteArray(n); var o = 0; while (o < n) o += i.read(b, o, n - o); return c to b }
    }

    @Test fun `RTSP por TCP exige clave y entrega video y audio`() {
        val m = stream(); val srv = RtspServer(0, cred, listOf(m)).apply { start() }
        try {
            val u = "rtsp://127.0.0.1:${srv.boundPort}/main"; val c = Rtsp(srv.boundPort, cred)
            assertContains(c.send("DESCRIBE", u).first, "401")
            val d = c.send("DESCRIBE", u); assertContains(d.first, "200"); assertContains(d.third, "H265/90000"); assertContains(d.third, "sprop-vps="); assertContains(d.third, "config=1188")
            assertContains(c.send("SETUP", "$u/trackID=0", "Transport: RTP/AVP/TCP;unicast;interleaved=0-1").first, "200")
            assertContains(c.send("SETUP", "$u/trackID=1", "Transport: RTP/AVP/TCP;unicast;interleaved=2-3").first, "200")
            assertContains(c.send("PLAY", u).first, "200")
            while (m.clientCount == 0) Thread.sleep(5)
            m.publishVideo(sc + nal265(1, 500), 0, false)          // sin clave previa: se descarta
            val idr = nal265(19, 5000); m.publishVideo(sc + idr, 33_333, true); m.publishAudio(ByteArray(200) { 7 }, 40_000)
            val v = ArrayList<ByteArray>(); var audio: ByteArray? = null; var sr = false
            while (audio == null) { val (ch, p) = c.packet(); when (ch) { 0 -> v += p; 1 -> sr = true; 2 -> audio = p } }
            val nals = reassemble265(v)
            assertEquals(4, nals.size); assertContentEquals(idr, nals[3]); assertTrue(sr); assertEquals(12 + 4 + 200, audio.size)
        } finally { srv.stop() }
        }

    @Test fun `RTSP rechaza clave incorrecta`() {
        val srv = RtspServer(0, cred, listOf(stream())).apply { start() }
        try { val c = Rtsp(srv.boundPort, Credentials("xvr", "mala")); val u = "rtsp://127.0.0.1:${srv.boundPort}/main"
            c.send("DESCRIBE", u); assertContains(c.send("DESCRIBE", u).first, "401") } finally { srv.stop() }
    }

    @Test fun `RTSP por UDP`() {
        val m = stream(); val srv = RtspServer(0, cred, listOf(m)).apply { start() }
        DatagramSocket().use { d -> d.soTimeout = 4000
            try {
                val u = "rtsp://127.0.0.1:${srv.boundPort}/main"; val c = Rtsp(srv.boundPort, cred); c.send("DESCRIBE", u)
                assertContains(c.send("SETUP", "$u/trackID=0", "Transport: RTP/AVP;unicast;client_port=${d.localPort}-${d.localPort + 1}").second["transport"]!!, "server_port=")
                c.send("PLAY", u); while (m.clientCount == 0) Thread.sleep(5)
                m.publishVideo(sc + nal265(19, 300), 0, true)
                val p = DatagramPacket(ByteArray(2000), 2000); d.receive(p); assertEquals(12 + 20, p.length)
            } finally { srv.stop() } }
    }

    private fun soap(port: Int, action: String, pass: String?): Pair<Int, String> {
        val sec = pass?.let { val n = "abc123".toByteArray(); val t = "2026-12-28T12:00:00Z"
            val dg = Base64.getEncoder().encodeToString(hash("SHA-1", n + t.toByteArray() + it.toByteArray()))
            "<s:Header><wsse:Security><wsse:UsernameToken><wsse:Username>xvr</wsse:Username><wsse:Password Type=\"x#PasswordDigest\">$dg</wsse:Password><wsse:Nonce>${Base64.getEncoder().encodeToString(n)}</wsse:Nonce><wsu:Created>$t</wsu:Created></wsse:UsernameToken></wsse:Security></s:Header>" }.orEmpty()
        val c = URL("http://127.0.0.1:$port/onvif/media_service").openConnection() as HttpURLConnection
        c.doOutput = true; c.outputStream.write("<s:Envelope xmlns:s=\"x\">$sec<s:Body><trt:$action><trt:ProfileToken>p_main</trt:ProfileToken></trt:$action></s:Body></s:Envelope>".toByteArray())
        val code = c.responseCode
        return code to String((if (code < 400) c.inputStream else c.errorStream).readBytes())
    }

    @Test fun `ONVIF autentica y entrega perfiles y URI con XML valido`() {
        val o = OnvifServer(0, 8554, cred, DeviceIdentity("Samsung", "A35", "1", "1", UUID.randomUUID()), listOf(stream())).apply { start() }
        try {
            assertEquals(200, soap(o.boundPort, "GetSystemDateAndTime", null).first)
            assertEquals(401, soap(o.boundPort, "GetProfiles", null).first)
            assertEquals(401, soap(o.boundPort, "GetProfiles", "mala").first)
            val parser = javax.xml.parsers.DocumentBuilderFactory.newInstance().apply { isNamespaceAware = true }
            for (a in listOf("GetProfiles", "GetCapabilities", "GetServices", "GetVideoSources", "GetAudioSources", "GetVideoEncoderConfigurations", "GetVideoEncoderConfigurationOptions", "GetStreamUri", "GetDeviceInformation", "GetNetworkInterfaces", "GetScopes")) {
                val (code, xml) = soap(o.boundPort, a, cred.password); assertEquals(200, code, a)
                parser.newDocumentBuilder().parse(xml.byteInputStream())
            }
            assertContains(soap(o.boundPort, "GetStreamUri", cred.password).second, "rtsp://127.0.0.1:8554/main")
            assertEquals(400, soap(o.boundPort, "SetVideoEncoderConfiguration", cred.password).first)
        } finally { o.stop() }
    }

    @Test fun `elige el canal IP 9 de un XVR1B08-I con extension activa`() {
        fun cam(i: Int, remote: Boolean, on: Boolean, ip: String = "192.168.0.0") = XvrCamera(i, remote, on, ip, org.json.JSONObject())
        val local = (0..7).map { cam(it, false, true) } + cam(43, false, false)
        fun st(a: XvrCamera, b: XvrCamera) = XvrStatus("x", "", 8, true, local + a + b)
        assertEquals(8, st(cam(8, true, false), cam(9, true, false)).freeIpChannel())
        val used = st(cam(8, true, true, "192.168.1.81"), cam(9, true, false))
        assertEquals(9, used.freeIpChannel())
        assertEquals(8, used.existing("192.168.1.81", -1, null)?.index)
        assertEquals(8, used.existing("192.168.1.90", 8, "192.168.1.81")?.index)
        assertNull(used.existing("192.168.1.90", -1, null))
        assertNull(st(cam(8, true, true, "a"), cam(9, true, true, "b")).freeIpChannel())
    }

    @Test fun `el alta usa el formato de la pagina del XVR`() {
        val g = XvrClient.addRequest(8, XvrClient.deviceInfo("General", "Camara", "192.168.1.81", 37777, 8554, 8080, "rtsp://a/main", "rtsp://a/sub", cred)).getJSONArray("group").getJSONObject(0)
        assertEquals("uuid:System_CONFIG_NETCAMERA_INFO_8", g.getString("DeviceID"))
        assertEquals(8, g.getJSONArray("cameras").getJSONObject(0).getInt("uniqueChannel"))
        assertEquals("rtsp://a/main", g.getJSONObject("DeviceInfo").getJSONArray("VideoInputs").getJSONObject(0).getString("MainStreamUrl"))
    }
}
