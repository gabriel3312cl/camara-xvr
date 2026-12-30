package camaraxvr.core

import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64

data class Credentials(val user: String, val password: String) {
    override fun toString() = "Credentials($user, ***)"
}

fun hash(alg: String, data: ByteArray): ByteArray = MessageDigest.getInstance(alg).digest(data)
fun ByteArray.hex() = joinToString("") { "%02x".format(it) }
fun md5(s: String) = hash("MD5", s.toByteArray()).hex()

private fun same(a: String, b: String) = MessageDigest.isEqual(a.toByteArray(), b.toByteArray())

fun randomToken(length: Int, alphabet: String = "abcdefghijkmnpqrstuvwxyzABCDEFGHJKLMNPQRSTUVWXYZ23456789"): String {
    val r = SecureRandom()
    return String(CharArray(length) { alphabet[r.nextInt(alphabet.length)] })
}

/** Autenticación HTTP/RTSP Digest del lado del servidor. */
class DigestAuth(private val cred: Credentials, private val realm: String = "CamaraXVR") {
    val nonce = randomToken(32)
    val challenge get() = "Digest realm=\"$realm\", nonce=\"$nonce\", algorithm=MD5"

    fun check(method: String, header: String?): Boolean {
        if (header == null || !header.startsWith("Digest ", true)) return false
        val p = parse(header.substring(7))
        if (p["nonce"] != nonce || !same(p["username"].orEmpty(), cred.user)) return false
        val ha1 = md5("${cred.user}:$realm:${cred.password}")
        val ha2 = md5("$method:${p["uri"]}")
        val expected = if (p["qop"] == null) md5("$ha1:$nonce:$ha2")
        else md5("$ha1:$nonce:${p["nc"]}:${p["cnonce"]}:${p["qop"]}:$ha2")
        return same(expected, p["response"].orEmpty().lowercase())
    }

    companion object {
        private val FIELD = Regex("(\\w+)\\s*=\\s*(?:\"([^\"]*)\"|([^,\\s]+))")
        fun parse(s: String) = FIELD.findAll(s).associate { it.groupValues[1].lowercase() to (it.groupValues[2].ifEmpty { it.groupValues[3] }) }
    }
}

/** WS-Security UsernameToken con PasswordDigest, el que usan los grabadores ONVIF. */
object WsSecurity {
    fun check(xml: String, cred: Credentials): Boolean {
        val user = tag(xml, "Username") ?: return false
        val pass = tag(xml, "Password") ?: return false
        val nonce = tag(xml, "Nonce") ?: return false
        val created = tag(xml, "Created") ?: return false
        val raw = runCatching { Base64.getDecoder().decode(nonce) }.getOrNull() ?: return false
        val expected = Base64.getEncoder().encodeToString(hash("SHA-1", raw + created.toByteArray() + cred.password.toByteArray()))
        return same(user, cred.user) && same(pass, expected)
    }

    fun tag(xml: String, name: String): String? =
        Regex("<(?:[\\w-]+:)?$name(?:\\s[^>]*)?>([^<]*)<").find(xml)?.groupValues?.get(1)?.trim()
}
