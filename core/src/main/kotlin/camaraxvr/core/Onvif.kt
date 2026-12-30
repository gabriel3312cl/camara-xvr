package camaraxvr.core

import java.net.DatagramPacket
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.MulticastSocket
import java.net.NetworkInterface
import java.net.ServerSocket
import java.net.Socket
import java.time.ZoneOffset
import java.time.ZonedDateTime
import java.util.TimeZone
import java.util.UUID
import java.util.concurrent.Executors
import kotlin.concurrent.thread

data class DeviceIdentity(val manufacturer: String, val model: String, val firmware: String, val serial: String, val uuid: UUID)

/** Servicios ONVIF Device, Media (Profile S) y Media2 mínimos para que un grabador descubra y lea los flujos. */
class OnvifServer(
    private val port: Int, private val rtspPort: Int, private val cred: Credentials,
    private val id: DeviceIdentity, private val streams: List<MediaStream>, private val log: (String) -> Unit = {},
) {
    private var server: ServerSocket? = null
    private val pool = Executors.newFixedThreadPool(8) { Thread(it, "onvif").apply { isDaemon = true } }
    private val auth = DigestAuth(cred)
    val boundPort get() = server?.localPort ?: port

    fun start() {
        val s = ServerSocket(port).also { server = it }
        thread(name = "onvif-accept", isDaemon = true) {
            while (!s.isClosed) {
                val c = try { s.accept() } catch (_: Exception) { break }
                pool.execute { runCatching { c.use(::serve) }.onFailure { log("ONVIF: ${it.message}") } }
            }
        }
    }

    fun stop() { server?.close(); pool.shutdownNow() }

    private fun serve(s: Socket) {
        s.soTimeout = 10_000
        val input = s.getInputStream().buffered()
        val request = input.readLine()?.split(' ') ?: return
        val headers = input.readHeaders()
        if (headers["expect"].equals("100-continue", true)) s.getOutputStream().write("HTTP/1.1 100 Continue\r\n\r\n".toByteArray())
        val n = headers["content-length"]?.toIntOrNull()?.coerceIn(0, 1 shl 18) ?: 0
        val buf = ByteArray(n)
        var got = 0
        while (got < n) { val r = input.read(buf, got, n - got); if (r < 0) break; got += r }
        val body = String(buf, 0, got)
        val action = Regex("<(?:[\\w-]+:)?Body[^>]*>\\s*<(?:[\\w-]+:)?(\\w+)").find(body)?.groupValues?.get(1)
        val host = s.localAddress.hostAddress ?: "127.0.0.1"
        val reply: String
        var status = "200 OK"
        var extra = ""
        if (request.first() != "POST" || action == null) { status = "404 Not Found"; reply = "" }
        else if (action !in PUBLIC && !WsSecurity.check(body, cred) && !auth.check("POST", headers["authorization"])) {
            status = "401 Unauthorized"
            extra = "WWW-Authenticate: ${auth.challenge}\r\n"
            reply = fault("ter:NotAuthorized", "Not authorized")
        } else {
            val media2 = request.getOrNull(1).orEmpty().contains("media2") || body.contains("ver20/media/wsdl")
            val r = respond(action, body, host, media2)
            log("ONVIF ${s.inetAddress.hostAddress}: $action${if (r == null) " (no soportado)" else ""}")
            if (r == null) { status = "400 Bad Request"; reply = fault("ter:ActionNotSupported", "Action not supported") } else reply = envelope(r)
        }
        val out = reply.toByteArray()
        s.getOutputStream().apply {
            write("HTTP/1.1 $status\r\n${extra}Content-Type: application/soap+xml; charset=utf-8\r\nContent-Length: ${out.size}\r\nConnection: close\r\n\r\n".toByteArray())
            write(out); flush()
        }
    }

    private fun respond(action: String, body: String, host: String, media2: Boolean): String? {
        val base = "http://$host:$boundPort/onvif"
        val token = WsSecurity.tag(body, "ProfileToken") ?: WsSecurity.tag(body, "Token") ?: WsSecurity.tag(body, "ConfigurationToken")
        val stream = streams.firstOrNull { it.path == token?.substringAfter('_') } ?: streams.first()
        val ns = if (media2) "tr2" else "trt"
        fun dev(x: String) = "<tds:${action}Response>$x</tds:${action}Response>"
        fun med(x: String) = "<$ns:${action}Response>$x</$ns:${action}Response>"
        return when (action) {
            "GetSystemDateAndTime" -> {
                val u = ZonedDateTime.now(ZoneOffset.UTC)
                val l = ZonedDateTime.now()
                fun t(z: ZonedDateTime) = "<tt:Time><tt:Hour>${z.hour}</tt:Hour><tt:Minute>${z.minute}</tt:Minute><tt:Second>${z.second}</tt:Second></tt:Time><tt:Date><tt:Year>${z.year}</tt:Year><tt:Month>${z.monthValue}</tt:Month><tt:Day>${z.dayOfMonth}</tt:Day></tt:Date>"
                val offset = -TimeZone.getDefault().rawOffset / 60_000
                val tz = "UTC" + (if (offset < 0) "-" else "+") + "%02d:%02d".format(Math.abs(offset) / 60, Math.abs(offset) % 60)
                dev("<tds:SystemDateAndTime><tt:DateTimeType>NTP</tt:DateTimeType><tt:DaylightSavings>false</tt:DaylightSavings><tt:TimeZone><tt:TZ>$tz</tt:TZ></tt:TimeZone><tt:UTCDateTime>${t(u)}</tt:UTCDateTime><tt:LocalDateTime>${t(l)}</tt:LocalDateTime></tds:SystemDateAndTime>")
            }
            "GetDeviceInformation" -> dev("<tds:Manufacturer>${id.manufacturer}</tds:Manufacturer><tds:Model>${id.model}</tds:Model><tds:FirmwareVersion>${id.firmware}</tds:FirmwareVersion><tds:SerialNumber>${id.serial}</tds:SerialNumber><tds:HardwareId>${id.model}</tds:HardwareId>")
            "GetCapabilities" -> dev("<tds:Capabilities><tt:Device><tt:XAddr>$base/device_service</tt:XAddr></tt:Device><tt:Media><tt:XAddr>$base/media_service</tt:XAddr><tt:StreamingCapabilities><tt:RTPMulticast>false</tt:RTPMulticast><tt:RTP_TCP>true</tt:RTP_TCP><tt:RTP_RTSP_TCP>true</tt:RTP_RTSP_TCP></tt:StreamingCapabilities></tt:Media></tds:Capabilities>")
            "GetServices" -> dev(listOf("ver10/device/wsdl" to "device_service", "ver10/media/wsdl" to "media_service", "ver20/media/wsdl" to "media2_service").joinToString("") { (n, p) ->
                "<tds:Service><tds:Namespace>http://www.onvif.org/$n</tds:Namespace><tds:XAddr>$base/$p</tds:XAddr><tds:Version><tt:Major>${if (n.startsWith("ver20")) 20 else 2}</tt:Major><tt:Minor>0</tt:Minor></tds:Version></tds:Service>" })
            "GetServiceCapabilities" -> if (body.contains("/device/wsdl")) dev("<tds:Capabilities><tds:Network/><tds:Security UsernameToken=\"true\" HttpDigest=\"true\"/><tds:System DiscoveryResolve=\"true\"/></tds:Capabilities>")
                else med("<$ns:Capabilities><$ns:ProfileCapabilities MaximumNumberOfProfiles=\"${streams.size}\"/><$ns:StreamingCapabilities RTP_RTSP_TCP=\"true\"/></$ns:Capabilities>")
            "GetScopes" -> dev(scopes(id).joinToString("") { "<tds:Scopes><tt:ScopeDef>Fixed</tt:ScopeDef><tt:ScopeItem>$it</tt:ScopeItem></tds:Scopes>" })
            "GetHostname" -> dev("<tds:HostnameInformation><tt:FromDHCP>true</tt:FromDHCP><tt:Name>${id.model}</tt:Name></tds:HostnameInformation>")
            "GetNetworkInterfaces" -> dev("<tds:NetworkInterfaces token=\"wlan0\"><tt:Enabled>true</tt:Enabled><tt:Info><tt:Name>wlan0</tt:Name><tt:HwAddress>${id.uuid.toString().takeLast(12).chunked(2).joinToString(":")}</tt:HwAddress></tt:Info><tt:IPv4><tt:Enabled>true</tt:Enabled><tt:Config><tt:FromDHCP><tt:Address>$host</tt:Address><tt:PrefixLength>24</tt:PrefixLength></tt:FromDHCP><tt:DHCP>true</tt:DHCP></tt:Config></tt:IPv4></tds:NetworkInterfaces>")
            "GetNetworkProtocols" -> dev(listOf("HTTP" to boundPort, "RTSP" to rtspPort).joinToString("") { (n, p) -> "<tds:NetworkProtocols><tt:Name>$n</tt:Name><tt:Enabled>true</tt:Enabled><tt:Port>$p</tt:Port></tds:NetworkProtocols>" })
            "GetUsers" -> dev("<tds:User><tt:Username>${cred.user}</tt:Username><tt:UserLevel>Administrator</tt:UserLevel></tds:User>")
            "GetProfiles" -> med(streams.joinToString("") { profile(it, "$ns:Profiles", media2) })
            "GetProfile" -> med(profile(stream, "trt:Profile", false))
            "GetVideoSources" -> med("<trt:VideoSources token=\"vs\"><tt:Framerate>${streams.first().video?.fps ?: 30}</tt:Framerate><tt:Resolution>${size(streams.first())}</tt:Resolution></trt:VideoSources>")
            "GetAudioSources" -> med(if (stream.audio == null) "" else "<trt:AudioSources token=\"as\"><tt:Channels>${stream.audio!!.channels}</tt:Channels></trt:AudioSources>")
            "GetVideoSourceConfigurations", "GetCompatibleVideoSourceConfigurations" -> med(videoSource("$ns:Configurations"))
            "GetVideoSourceConfiguration" -> med(videoSource("trt:Configuration"))
            "GetVideoEncoderConfigurations", "GetCompatibleVideoEncoderConfigurations" -> med(streams.joinToString("") { encoder(it, "$ns:Configurations", media2) })
            "GetVideoEncoderConfiguration" -> med(encoder(stream, "trt:Configuration", false))
            "GetVideoEncoderConfigurationOptions" -> {
                val v = stream.video
                val ranges = "<tt:ResolutionsAvailable>${size(stream)}</tt:ResolutionsAvailable>"
                if (media2) med("<tr2:Options GovLengthRange=\"1 240\" FrameRatesSupported=\"${v?.fps ?: 30}\"><tt:Encoding>${v?.codec?.sdpName ?: "H264"}</tt:Encoding><tt:QualityRange><tt:Min>1</tt:Min><tt:Max>6</tt:Max></tt:QualityRange>$ranges<tt:BitrateRange><tt:Min>${v?.bitrateKbps ?: 1000}</tt:Min><tt:Max>${v?.bitrateKbps ?: 1000}</tt:Max></tt:BitrateRange></tr2:Options>")
                else med("<trt:Options><tt:QualityRange><tt:Min>1</tt:Min><tt:Max>6</tt:Max></tt:QualityRange><tt:H264>$ranges<tt:GovLengthRange><tt:Min>1</tt:Min><tt:Max>240</tt:Max></tt:GovLengthRange><tt:FrameRateRange><tt:Min>1</tt:Min><tt:Max>${v?.fps ?: 30}</tt:Max></tt:FrameRateRange><tt:EncodingIntervalRange><tt:Min>1</tt:Min><tt:Max>1</tt:Max></tt:EncodingIntervalRange><tt:H264ProfilesSupported>High</tt:H264ProfilesSupported></tt:H264></trt:Options>")
            }
            "GetStreamUri" -> {
                val uri = "rtsp://$host:$rtspPort/${stream.path}"
                med(if (media2) "<tr2:Uri>$uri</tr2:Uri>" else "<trt:MediaUri><tt:Uri>$uri</tt:Uri><tt:InvalidAfterConnect>false</tt:InvalidAfterConnect><tt:InvalidAfterReboot>false</tt:InvalidAfterReboot><tt:Timeout>PT0S</tt:Timeout></trt:MediaUri>")
            }
            "SetSynchronizationPoint" -> { stream.requestKeyFrame(); med("") }
            else -> null
        }
    }

    private fun size(s: MediaStream) = "<tt:Width>${s.video?.width ?: 1920}</tt:Width><tt:Height>${s.video?.height ?: 1080}</tt:Height>"

    private fun videoSource(tag: String): String {
        val v = streams.first().video
        return "<$tag token=\"vsc\"><tt:Name>Camara</tt:Name><tt:UseCount>${streams.size}</tt:UseCount><tt:SourceToken>vs</tt:SourceToken><tt:Bounds x=\"0\" y=\"0\" width=\"${v?.width ?: 1920}\" height=\"${v?.height ?: 1080}\"/></$tag>"
    }

    private fun encoder(s: MediaStream, tag: String, media2: Boolean): String {
        val v = s.video ?: VideoInfo(VideoCodec.H264, 1920, 1080, 30, 4000)
        val res = "<tt:Resolution>${size(s)}</tt:Resolution><tt:Quality>5</tt:Quality>"
        val multicast = "<tt:Multicast><tt:Address><tt:Type>IPv4</tt:Type><tt:IPv4Address>0.0.0.0</tt:IPv4Address></tt:Address><tt:Port>0</tt:Port><tt:TTL>1</tt:TTL><tt:AutoStart>false</tt:AutoStart></tt:Multicast>"
        val head = "<tt:Name>${s.path}</tt:Name><tt:UseCount>1</tt:UseCount>"
        val gov = v.fps * 2
        // Media1 no define H.265 en su esquema: el códec real viaja en el SDP de RTSP y en Media2.
        return if (media2) "<$tag token=\"enc_${s.path}\" GovLength=\"$gov\" Profile=\"Main\">$head<tt:Encoding>${v.codec.sdpName}</tt:Encoding>$res<tt:RateControl><tt:FrameRateLimit>${v.fps}</tt:FrameRateLimit><tt:BitrateLimit>${v.bitrateKbps}</tt:BitrateLimit></tt:RateControl></$tag>"
        else "<$tag token=\"enc_${s.path}\">$head<tt:Encoding>H264</tt:Encoding>$res<tt:RateControl><tt:FrameRateLimit>${v.fps}</tt:FrameRateLimit><tt:EncodingInterval>1</tt:EncodingInterval><tt:BitrateLimit>${v.bitrateKbps}</tt:BitrateLimit></tt:RateControl><tt:H264><tt:GovLength>$gov</tt:GovLength><tt:H264Profile>High</tt:H264Profile></tt:H264>$multicast<tt:SessionTimeout>PT60S</tt:SessionTimeout></$tag>"
    }

    private fun profile(s: MediaStream, tag: String, media2: Boolean): String {
        val audio = s.audio
        return if (media2) "<$tag token=\"p_${s.path}\" fixed=\"true\"><tr2:Name>${s.path}</tr2:Name><tr2:Configurations>${videoSource("tr2:VideoSource")}${encoder(s, "tr2:VideoEncoder", true)}</tr2:Configurations></$tag>"
        else "<$tag token=\"p_${s.path}\" fixed=\"true\"><tt:Name>${s.path}</tt:Name>${videoSource("tt:VideoSourceConfiguration")}" +
            (if (audio != null) "<tt:AudioSourceConfiguration token=\"asc\"><tt:Name>Micro</tt:Name><tt:UseCount>${streams.size}</tt:UseCount><tt:SourceToken>as</tt:SourceToken></tt:AudioSourceConfiguration>" else "") +
            encoder(s, "tt:VideoEncoderConfiguration", false) +
            (if (audio != null) "<tt:AudioEncoderConfiguration token=\"aec\"><tt:Name>AAC</tt:Name><tt:UseCount>${streams.size}</tt:UseCount><tt:Encoding>AAC</tt:Encoding><tt:Bitrate>128</tt:Bitrate><tt:SampleRate>${audio.sampleRate / 1000}</tt:SampleRate><tt:SessionTimeout>PT60S</tt:SessionTimeout></tt:AudioEncoderConfiguration>" else "") + "</$tag>"
    }

    private fun fault(code: String, text: String) = envelope("<s:Fault><s:Code><s:Value>s:Sender</s:Value><s:Subcode><s:Value>$code</s:Value></s:Subcode></s:Code><s:Reason><s:Text xml:lang=\"en\">$text</s:Text></s:Reason></s:Fault>")

    private fun envelope(body: String) = "<?xml version=\"1.0\" encoding=\"UTF-8\"?><s:Envelope xmlns:s=\"http://www.w3.org/2003/05/soap-envelope\" xmlns:tt=\"http://www.onvif.org/ver10/schema\" xmlns:tds=\"http://www.onvif.org/ver10/device/wsdl\" xmlns:trt=\"http://www.onvif.org/ver10/media/wsdl\" xmlns:tr2=\"http://www.onvif.org/ver20/media/wsdl\" xmlns:ter=\"http://www.onvif.org/ver10/error\"><s:Body>$body</s:Body></s:Envelope>"

    companion object {
        /** Lo único que ONVIF permite consultar sin autenticarse. */
        private val PUBLIC = setOf("GetSystemDateAndTime", "GetCapabilities", "GetServices", "GetServiceCapabilities", "GetHostname")
        fun scopes(id: DeviceIdentity) = listOf("type/video_encoder", "type/Network_Video_Transmitter", "Profile/Streaming", "hardware/${id.model}", "name/${id.model}", "location/").map { "onvif://www.onvif.org/$it" }
    }
}

/** WS-Discovery: responde a los grabadores que buscan cámaras en la red. */
class OnvifDiscovery(private val port: Int, private val id: DeviceIdentity, private val localIp: () -> String?, private val log: (String) -> Unit = {}) {
    private var socket: MulticastSocket? = null
    private val group = InetSocketAddress(InetAddress.getByName("239.255.255.250"), 3702)

    fun start() {
        val ip = localIp() ?: return
        val nic = NetworkInterface.getByInetAddress(InetAddress.getByName(ip)) ?: return
        val s = MulticastSocket(3702).apply { reuseAddress = true; networkInterface = nic; joinGroup(group, nic) }
        socket = s
        thread(name = "ws-discovery", isDaemon = true) {
            val buf = ByteArray(65_535)
            runCatching { send(s, message("Hello", "http://schemas.xmlsoap.org/ws/2005/04/discovery/Hello", null, ip), group) }
            while (!s.isClosed) {
                val p = DatagramPacket(buf, buf.size)
                try { s.receive(p) } catch (_: Exception) { break }
                val xml = String(p.data, p.offset, p.length)
                val types = WsSecurity.tag(xml, "Types").orEmpty()
                if (!xml.contains("Probe") || xml.contains("ProbeMatches")) continue
                if (types.isNotEmpty() && !types.contains("NetworkVideoTransmitter") && !types.contains("Device")) continue
                val relates = WsSecurity.tag(xml, "MessageID") ?: continue
                log("Descubrimiento ONVIF desde ${p.address.hostAddress}")
                runCatching { send(s, message("ProbeMatch", "http://schemas.xmlsoap.org/ws/2005/04/discovery/ProbeMatches", relates, localIp() ?: ip), InetSocketAddress(p.address, p.port)) }
            }
        }
    }

    fun stop() { socket?.close() }

    private fun send(s: MulticastSocket, m: String, to: InetSocketAddress) { val b = m.toByteArray(); s.send(DatagramPacket(b, b.size, to)) }

    private fun message(kind: String, action: String, relates: String?, ip: String): String {
        val data = "<a:EndpointReference><a:Address>urn:uuid:${id.uuid}</a:Address></a:EndpointReference><d:Types>dn:NetworkVideoTransmitter tds:Device</d:Types><d:Scopes>${OnvifServer.scopes(id).joinToString(" ")}</d:Scopes><d:XAddrs>http://$ip:$port/onvif/device_service</d:XAddrs><d:MetadataVersion>1</d:MetadataVersion>"
        val body = if (kind == "Hello") "<d:Hello>$data</d:Hello>" else "<d:ProbeMatches><d:ProbeMatch>$data</d:ProbeMatch></d:ProbeMatches>"
        val to = if (relates == null) "urn:schemas-xmlsoap-org:ws:2005:04:discovery" else "http://schemas.xmlsoap.org/ws/2004/08/addressing/role/anonymous"
        return "<?xml version=\"1.0\" encoding=\"UTF-8\"?><s:Envelope xmlns:s=\"http://www.w3.org/2003/05/soap-envelope\" xmlns:a=\"http://schemas.xmlsoap.org/ws/2004/08/addressing\" xmlns:d=\"http://schemas.xmlsoap.org/ws/2005/04/discovery\" xmlns:dn=\"http://www.onvif.org/ver10/network/wsdl\" xmlns:tds=\"http://www.onvif.org/ver10/device/wsdl\"><s:Header><a:MessageID>urn:uuid:${UUID.randomUUID()}</a:MessageID>${relates?.let { "<a:RelatesTo>$it</a:RelatesTo>" }.orEmpty()}<a:To>$to</a:To><a:Action>$action</a:Action></s:Header><s:Body>$body</s:Body></s:Envelope>"
    }
}
