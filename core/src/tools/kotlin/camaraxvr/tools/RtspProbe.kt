package camaraxvr.tools

import camaraxvr.core.Credentials
import camaraxvr.core.DigestAuth
import camaraxvr.core.md5
import camaraxvr.core.readHeaders
import camaraxvr.core.readLine
import java.io.File
import java.net.Socket

/** Lee un flujo RTSP real por TCP, mide fps/bitrate/pérdidas y guarda Annex-B. args: ip ruta segundos salida. Clave en CAM_PASS. */
fun main(a: Array<String>) {
    val (ip, path, secs, out) = a
    val cred = Credentials("xvr", System.getenv("CAM_PASS"))
    val u = "rtsp://$ip:8554/$path"
    val s = Socket(ip, 8554).apply { soTimeout = 8000; receiveBufferSize = 1 shl 21 }
    val i = s.getInputStream().buffered(1 shl 18)
    var ch: Map<String, String>? = null; var seq = 0
    fun send(m: String, uri: String, h: String = ""): Pair<String, String> {
        val auth = ch?.let { "Authorization: Digest username=\"${cred.user}\", realm=\"${it["realm"]}\", nonce=\"${it["nonce"]}\", uri=\"$uri\", response=\"${md5("${md5("${cred.user}:${it["realm"]}:${cred.password}")}:${it["nonce"]}:${md5("$m:$uri")}")}\"\r\n" }.orEmpty()
        s.getOutputStream().write("$m $uri RTSP/1.0\r\nCSeq: ${++seq}\r\n$auth$h\r\n".toByteArray())
        val st = i.readLine()!!; val hd = i.readHeaders(); hd["www-authenticate"]?.let { ch = DigestAuth.parse(it.substring(7)) }
        return st to String(i.readNBytes(hd["content-length"]?.toInt() ?: 0))
    }
    send("DESCRIBE", u); val (st, sdp) = send("DESCRIBE", u); println(st)
    println(sdp.lines().filter { it.startsWith("m=") || it.startsWith("a=rtpmap") || it.startsWith("a=x-") || it.startsWith("a=framerate") }.joinToString(" | "))
    val h265 = "H265/" in sdp; val hasAudio = "m=audio" in sdp
    println("SETUP video: " + send("SETUP", "$u/trackID=0", "Transport: RTP/AVP/TCP;unicast;interleaved=0-1\r\n").first)
    if (hasAudio) println("SETUP audio: " + send("SETUP", "$u/trackID=1", "Transport: RTP/AVP/TCP;unicast;interleaved=2-3\r\n").first)
    println("PLAY: " + send("PLAY", u).first)
    val f = File(out).outputStream().buffered(); val sc = byteArrayOf(0, 0, 0, 1)
    var bytes = 0L; var frames = 0; var keys = 0; var lost = 0; var last = -1; var audio = 0; var abytes = 0L; val ts = ArrayList<Long>(); var maxGap = 0L; var prev = 0L
    val t0 = System.nanoTime(); val end = t0 + secs.toLong() * 1_000_000_000
    while (System.nanoTime() < end) {
        check(i.read() == '$'.code); val c = i.read(); val n = (i.read() shl 8) or i.read(); val p = i.readNBytes(n)
        if (c == 2) { audio++; abytes += n - 16; continue }
        if (c != 0) continue
        bytes += n
        val q = ((p[2].toInt() and 255) shl 8) or (p[3].toInt() and 255); if (last >= 0 && q != (last + 1) and 0xffff) lost++; last = q
        if (h265) {
            val t = (p[12].toInt() shr 1) and 63
            if (t == 49) { val fu = p[14].toInt(); if (fu and 0x80 != 0) { f.write(sc); f.write(((p[12].toInt() and 0x81) or ((fu and 63) shl 1))); f.write(p[13].toInt()); if ((fu and 63) in 16..21) keys++ }; f.write(p, 15, n - 15) } else { f.write(sc); f.write(p, 12, n - 12) }
        } else {
            val t = p[12].toInt() and 31
            if (t == 28) { val fu = p[13].toInt(); if (fu and 0x80 != 0) { f.write(sc); f.write((p[12].toInt() and 0xe0) or (fu and 31)); if (fu and 31 == 5) keys++ }; f.write(p, 14, n - 14) } else { f.write(sc); f.write(p, 12, n - 12) }
        }
        if (p[1].toInt() and 0x80 != 0) { frames++; val now = System.nanoTime(); if (prev > 0) maxGap = maxOf(maxGap, now - prev); prev = now
            ts += ((p[4].toLong() and 255) shl 24) or ((p[5].toLong() and 255) shl 16) or ((p[6].toLong() and 255) shl 8) or (p[7].toLong() and 255) }
    }
    f.close(); val d = (System.nanoTime() - t0) / 1e9
    println("video: %.1f fps, %.2f Mbps, %d claves, %d saltos RTP, pausa máx %d ms, fps por timestamp %.1f".format(frames / d, bytes * 8 / d / 1e6, keys, lost, maxGap / 1_000_000, (ts.size - 1) * 90000.0 / (ts.last() - ts.first())))
    println("audio: %.1f tramas/s, %.0f kbps".format(audio / d, abytes * 8 / d / 1000))
    s.close()
}
