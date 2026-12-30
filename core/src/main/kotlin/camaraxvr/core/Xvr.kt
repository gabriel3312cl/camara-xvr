package camaraxvr.core

import org.json.JSONArray
import org.json.JSONObject
import java.math.BigInteger
import java.net.HttpURLConnection
import java.net.InetSocketAddress
import java.net.Socket
import java.net.URL
import java.security.KeyFactory
import java.security.cert.X509Certificate
import java.security.spec.RSAPublicKeySpec
import java.util.Base64
import java.util.concurrent.Callable
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import javax.crypto.Cipher
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec
import javax.net.ssl.HttpsURLConnection
import javax.net.ssl.SSLContext
import javax.net.ssl.X509TrustManager

class XvrException(message: String, val code: Long = 0, val attemptsLeft: Int? = null) : Exception(message)

data class XvrFound(val ip: String, val secure: Boolean)
data class XvrStatus(val model: String, val firmware: String, val analogChannels: Int, val extraIpEnabled: Boolean, val cameras: List<XvrCamera>) {
    /** Canal ya usado por este teléfono, si existe. */
    fun existing(ip: String, lastChannel: Int, lastIp: String?): XvrCamera? =
        cameras.firstOrNull { it.remote && it.enabled && (it.address == ip || (it.index == lastChannel && it.address == lastIp)) }

    /** Primer canal IP que el XVR ofrece y nadie usa. */
    fun freeIpChannel(): Int? = cameras.firstOrNull { it.remote && !it.enabled }?.index
}
data class XvrCamera(val index: Int, val remote: Boolean, val enabled: Boolean, val address: String, val raw: JSONObject)

object XvrScanner {
    /** Busca grabadores Dahua en la /24 de [localIp]: puerto 37777 abierto y saludo de acceso Dahua. */
    fun scan(localIp: String): List<XvrFound> {
        val prefix = localIp.substringBeforeLast('.')
        val pool = Executors.newFixedThreadPool(64)
        try {
            return pool.invokeAll((1..254).map { n -> Callable { probe("$prefix.$n", localIp) } }, 25, TimeUnit.SECONDS)
                .mapNotNull { runCatching { it.get() }.getOrNull() }
        } finally { pool.shutdownNow() }
    }

    private fun probe(ip: String, self: String): XvrFound? {
        if (ip == self || !open(ip, 37777)) return null
        return listOf(true, false).firstOrNull { secure ->
            runCatching { XvrClient(ip, secure).challenge("admin").optString("realm").startsWith("Login to") }.getOrDefault(false)
        }?.let { XvrFound(ip, it) }
    }

    private fun open(ip: String, port: Int): Boolean {
        repeat(2) { // el primer intento puede perderse resolviendo ARP
            if (runCatching { Socket().use { s -> s.connect(InetSocketAddress(ip, port), 700) } }.isSuccess) return true
        }
        return false
    }
}

/**
 * Cliente de la API web de los grabadores Dahua (RPC2), la misma que usa su página.
 * [pin] es la huella SHA-256 del certificado: el grabador usa uno autofirmado, así que se confía en el primero y luego se exige el mismo.
 */
class XvrClient(private val ip: String, private val secure: Boolean, private val pin: String? = null) : AutoCloseable {
    private var session: String? = null
    private var seq = 0
    var fingerprint: String? = pin; private set

    private val ssl by lazy {
        SSLContext.getInstance("TLS").apply {
            init(null, arrayOf(object : X509TrustManager {
                override fun checkClientTrusted(c: Array<X509Certificate>, a: String) = Unit
                override fun checkServerTrusted(c: Array<X509Certificate>, a: String) {
                    val f = hash("SHA-256", c[0].encoded).hex()
                    if (fingerprint != null && fingerprint != f) throw java.security.cert.CertificateException("El certificado del XVR cambió")
                    fingerprint = f
                }
                override fun getAcceptedIssuers() = emptyArray<X509Certificate>()
            }), null)
        }
    }

    private fun post(path: String, body: JSONObject): JSONObject {
        val c = URL("${if (secure) "https" else "http"}://$ip$path").openConnection() as HttpURLConnection
        if (c is HttpsURLConnection) { c.sslSocketFactory = ssl.socketFactory; c.setHostnameVerifier { _, _ -> true } }
        c.connectTimeout = 4000; c.readTimeout = 12_000; c.doOutput = true; c.instanceFollowRedirects = false
        c.setRequestProperty("Content-Type", "application/json")
        session?.let { c.setRequestProperty("Cookie", "DWebClientSessionID=$it") }
        try {
            c.outputStream.use { it.write(body.toString().toByteArray()) }
            if (c.responseCode != 200) throw XvrException("El XVR respondió HTTP ${c.responseCode}")
            return JSONObject(c.inputStream.use { String(it.readBytes()) })
        } finally { c.disconnect() }
    }

    private fun request(method: String, params: Any?) = JSONObject().put("method", method).put("params", params ?: JSONObject.NULL)
        .put("id", ++seq).apply { session?.let { put("session", it) } }

    internal fun challenge(user: String): JSONObject {
        session = null
        val r = post("/RPC2_Login", request("global.login", JSONObject().put("userName", user).put("password", "").put("clientType", "Web3.0").put("loginType", "Direct")))
        session = r.optString("session").ifEmpty { null }
        return r.optJSONObject("params") ?: throw XvrException("El XVR no entregó el desafío de acceso")
    }

    fun login(cred: Credentials) {
        val p = challenge(cred.user)
        fun up(s: String) = md5(s).uppercase()
        val ha1 = up("${cred.user}:${p.getString("realm")}:${cred.password}")
        val r = post("/RPC2_Login", request("global.login", JSONObject()
            .put("userName", cred.user).put("password", up("${cred.user}:${p.getString("random")}:$ha1"))
            .put("clientType", "Web3.0").put("loginType", "Direct")
            .put("authorityType", "Default").put("passwordType", "Default")))
        if (r.optBoolean("result")) { session = r.optString("session").ifEmpty { session }; return }
        session = null
        val code = r.optJSONObject("error")?.optLong("code") ?: 0
        val left = r.optJSONObject("params")?.let { if (it.has("remainLoginTimes")) it.optInt("remainLoginTimes") else null }
        throw XvrException(when (code) {
            268632081L -> "La cuenta está bloqueada en el XVR por intentos fallidos"
            else -> "El XVR rechazó el usuario o la contraseña"
        }, code, left)
    }

    /** [obj] identifica una instancia creada con "….factory.instance". */
    fun call(method: String, params: Any? = null, obj: Any? = null): JSONObject =
        check(method, post("/RPC2", request(method, params).apply { obj?.let { put("object", it) } }))

    private fun check(method: String, r: JSONObject): JSONObject {
        if (r.optBoolean("result") || r.optLong("result") > 0) return r // "instance" devuelve un número
        val e = r.optJSONObject("error")
        throw XvrException("$method: ${e?.optString("message") ?: "sin resultado"} (${e?.optLong("code")})", e?.optLong("code") ?: 0)
    }

    /** Llamada cifrada (system.multiSec): el XVR la exige para lo que lleva contraseñas. */
    fun secureCall(method: String, params: JSONObject): JSONObject {
        val info = post("/RPC2", request("Security.getEncryptInfo", null)).getJSONObject("params")
        val rpac = info.getJSONArray("cipher").let { a -> (0 until a.length()).any { a.getString(it).startsWith("RPAC") } }
        val key = (1..9).random().toString() + randomToken(if (rpac) 31 else 15, "0123456789")
        val content = crypt(Cipher.ENCRYPT_MODE, rpac, key, zeroPad(JSONArray().put(request(method, params)).toString().toByteArray()))
        val r = call("system.multiSec", JSONObject()
            .put("salt", rsa(info.getString("pub"), key))
            .put("cipher", if (rpac) "RPAC-256" else "AES-128")
            .put("content", Base64.getEncoder().encodeToString(content)))
        val encrypted = r.getJSONObject("params").getString("content").filterNot(Char::isWhitespace)
        val plain = String(crypt(Cipher.DECRYPT_MODE, rpac, key, Base64.getDecoder().decode(encrypted))).trimEnd('\u0000')
        return check(method, JSONArray(plain).getJSONObject(0))
    }

    private fun zeroPad(b: ByteArray) = b.copyOf((b.size + 15) / 16 * 16)

    private fun crypt(mode: Int, cbc: Boolean, key: String, data: ByteArray): ByteArray {
        val c = Cipher.getInstance(if (cbc) "AES/CBC/NoPadding" else "AES/ECB/NoPadding")
        val k = SecretKeySpec(key.toByteArray(), "AES")
        if (cbc) c.init(mode, k, IvParameterSpec("0000000000000000".toByteArray())) else c.init(mode, k)
        return c.doFinal(data)
    }

    private fun rsa(pub: String, key: String): String {
        val f = pub.split(',').associate { it.substringBefore(':') to BigInteger(it.substringAfter(':'), 16) }
        val c = Cipher.getInstance("RSA/ECB/PKCS1Padding")
        c.init(Cipher.ENCRYPT_MODE, KeyFactory.getInstance("RSA").generatePublic(RSAPublicKeySpec(f.getValue("N"), f.getValue("E"))))
        return c.doFinal(key.toByteArray()).hex()
    }

    private fun config(name: String): Any = call("configManager.getConfig", JSONObject().put("name", name)).getJSONObject("params").get("table")

    fun status(): XvrStatus {
        val model = call("magicBox.getDeviceType").getJSONObject("params").optString("type")
        val fw = runCatching { call("magicBox.getSoftwareVersion").getJSONObject("params").getJSONObject("version").optString("Version") }.getOrDefault("")
        val extra = runCatching { (config("ExtendChannels") as JSONObject).optBoolean("Enable") }.getOrDefault(false)
        // VideoIn también cuenta los canales IP adicionales: los analógicos son las entradas locales activas.
        val cams = cameras()
        return XvrStatus(model, fw, cams.count { !it.remote && it.enabled }, extra, cams)
    }

    fun cameras(): List<XvrCamera> {
        val r = runCatching { call("LogicDeviceManager.getCameraAll") }.getOrElse { secureCall("LogicDeviceManager.getCameraAll", JSONObject()) }
        val a = r.getJSONObject("params").getJSONArray("camera")
        return (0 until a.length()).mapNotNull { a.optJSONObject(it) }.map {
            XvrCamera(it.optInt("UniqueChannel"), it.optString("Type") == "Remote", it.optBoolean("Enable"), it.optJSONObject("DeviceInfo")?.optString("Address").orEmpty(), it)
        }
    }

    fun connectionState(channel: Int): String {
        val r = call("LogicDeviceManager.getCameraState", JSONObject().put("uniqueChannels", JSONArray().put(channel)))
        return r.getJSONObject("params").getJSONArray("states").getJSONObject(0).optString("connectionState")
    }

    /** Activa los 2 canales IP adicionales sin quitar analógicos. El XVR se REINICIA. */
    fun enableExtraIpChannelsAndReboot(analogChannels: Int) {
        call("encode.saveMode", JSONObject().put("mode", JSONObject().put("Analog", analogChannels).put("Digital", 2)))
        call("magicBox.reboot")
    }

    /**
     * Agrega o actualiza el teléfono como cámara IP en [channel] (base 0) y devuelve el método que funcionó.
     * El XVR puede responder "ok" sin guardar nada, así que se comprueba leyendo el canal después de cada intento.
     */
    fun registerCamera(channel: Int, name: String, ip: String, rtspPort: Int, httpPort: Int, mainUrl: String, subUrl: String, cred: Credentials, log: (String) -> Unit = {}): String {
        val custom = deviceInfo("General", name, ip, 37777, rtspPort, httpPort, mainUrl, subUrl, cred)
        val onvif = deviceInfo("Onvif", name, ip, httpPort, 0, httpPort, "", "", cred)
        fun slot() = cameras().first { it.index == channel }
        val add = "ONVIF/agregar" to { secureCall("LogicDeviceManager.addCameraByGroup", addRequest(channel, onvif)) }
        val modify = "ONVIF/modificar" to { secureCall("LogicDeviceManager.setCamera", setRequest(slot().raw, onvif)) }
        // ONVIF es lo que acepta el XVR1B08-I; "personalizado" queda de respaldo para otros modelos.
        val attempts = (if (slot().enabled) listOf(modify, add) else listOf(add, modify)) + listOf(
            "personalizado/agregar" to { secureCall("LogicDeviceManager.addCameraByGroup", addRequest(channel, custom)) },
            "personalizado/modificar" to { secureCall("LogicDeviceManager.setCamera", setRequest(slot().raw, custom)) },
        )
        var last: Exception? = null
        for ((label, attempt) in attempts) {
            try {
                val r = attempt()
                Thread.sleep(1500)
                val s = slot()
                log("$label: respuesta ${r.opt("params")} → activo=${s.enabled} dirección=${s.address}")
                if (s.enabled && s.address == ip) return label
            } catch (e: XvrException) { last = e; log("$label: ${e.message}") }
        }
        throw last ?: XvrException("El XVR aceptó la solicitud, pero no guardó la cámara")
    }

    override fun close() { if (session != null) runCatching { call("global.logout") }; session = null }

    internal companion object {
        fun deviceId(channel: Int) = "uuid:System_CONFIG_NETCAMERA_INFO_$channel"

        /** El alta lleva el canal en "cameras"; la modificación, en cambio, usa UniqueChannel. */
        fun addRequest(channel: Int, device: JSONObject): JSONObject = JSONObject().put("group", JSONArray().put(JSONObject()
            .put("DeviceID", deviceId(channel)).put("DeviceInfo", device)
            .put("cameras", JSONArray().put(JSONObject().put("channel", 0).put("uniqueChannel", channel)))))

        /** Parte de lo que el canal ya tiene y cambia solo lo necesario. */
        fun setRequest(slot: JSONObject, device: JSONObject): JSONObject {
            val camera = JSONObject(slot.toString()).put("Enable", true).put("Type", "Remote")
            val info = camera.optJSONObject("DeviceInfo") ?: JSONObject()
            device.keys().forEach { info.put(it, device.get(it)) }
            return JSONObject().put("cameras", JSONArray().put(camera.put("DeviceInfo", info)))
        }

        fun deviceInfo(protocol: String, name: String, ip: String, port: Int, rtspPort: Int, httpPort: Int, mainUrl: String, subUrl: String, cred: Credentials): JSONObject = JSONObject()
            .put("ProtocolType", protocol).put("Address", ip).put("Port", port).put("RtspPort", rtspPort).put("HttpPort", httpPort)
            .put("UserName", cred.user).put("Password", cred.password).put("Name", name).put("DeviceClass", "").put("DeviceType", "")
            .put("AutoRegisteID", "").put("SerialNo", "").put("LoginType", 0).put("Enable", true).put("Encryption", 0).put("VideoInputChannels", 1)
            .put("VideoInputs", JSONArray().put(JSONObject().put("Name", name).put("Enable", true).put("MainStreamUrl", mainUrl).put("ExtraStreamUrl", subUrl).put("BufDelay", 200).put("ServiceType", "AUTO")))
    }
}
