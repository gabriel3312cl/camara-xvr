package camaraxvr.app

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import camaraxvr.core.Credentials
import camaraxvr.core.VideoCodec
import camaraxvr.core.randomToken
import java.security.KeyStore
import java.util.UUID
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/** El XVR1B08-I recibe 40 Mbps en total; se deja margen para el flujo secundario, el audio y los picos. */
const val MAX_MBPS = 32

/** Lo que queda para otro teléfono cuando uno ya transmite a [MAX_MBPS]. */
const val SHARED_MBPS = 6

/** [xvrOk]: el XVR recibe como máximo 6 MP por canal IP. */
enum class Quality(val label: String, val width: Int, val height: Int, val xvrOk: Boolean) {
    UHD("4K", 3840, 2160, false), MP6("6 MP", 3264, 1836, true), QHD("1440p", 2560, 1440, true), FHD("1080p", 1920, 1080, true)
}

data class VideoConfig(val quality: Quality, val bitrateMbps: Int, val codec: VideoCodec, val audio: Boolean, val flip: Boolean, val fixedFps: Boolean)

data class XvrLogin(val ip: String, val secure: Boolean, val cred: Credentials, val pin: String?)

class Settings(context: Context) {
    private val p = context.getSharedPreferences("ajustes", Context.MODE_PRIVATE)

    var video: VideoConfig
        get() = VideoConfig(
            runCatching { Quality.valueOf(p.getString("quality", null)!!) }.getOrDefault(Quality.MP6),
            p.getInt("mbps", MAX_MBPS).coerceIn(2, MAX_MBPS),
            runCatching { VideoCodec.valueOf(p.getString("codec", null)!!) }.getOrDefault(VideoCodec.H265),
            p.getBoolean("audio", true), p.getBoolean("flip", false), p.getBoolean("fixedFps", false))
        set(v) = p.edit().putString("quality", v.quality.name).putInt("mbps", v.bitrateMbps).putString("codec", v.codec.name)
            .putBoolean("audio", v.audio).putBoolean("flip", v.flip).putBoolean("fixedFps", v.fixedFps).apply()

    /** Clave propia de la cámara: se genera sola y se entrega al XVR al registrarla. */
    val camera: Credentials get() = Credentials("xvr", secret("camPass") ?: randomToken(14).also { putSecret("camPass", it) })
    val uuid: UUID get() = UUID.fromString(p.getString("uuid", null) ?: UUID.randomUUID().toString().also { p.edit().putString("uuid", it).apply() })

    var xvr: XvrLogin?
        get() {
            val ip = p.getString("xvrIp", null) ?: return null
            return XvrLogin(ip, p.getBoolean("xvrTls", true), Credentials(p.getString("xvrUser", "")!!, secret("xvrPass") ?: return null), p.getString("xvrPin", null))
        }
        set(v) {
            p.edit().putString("xvrIp", v?.ip).putBoolean("xvrTls", v?.secure ?: true).putString("xvrUser", v?.cred?.user).putString("xvrPin", v?.pin).apply()
            putSecret("xvrPass", v?.cred?.password)
        }

    var channel: Int get() = p.getInt("channel", -1); set(v) = p.edit().putInt("channel", v).apply()
    var registeredAs: String? get() = p.getString("registeredAs", null); set(v) = p.edit().putString("registeredAs", v).apply()
    var running: Boolean get() = p.getBoolean("running", false); set(v) = p.edit().putBoolean("running", v).apply()

    private fun key(): SecretKey {
        val ks = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        (ks.getKey(ALIAS, null) as? SecretKey)?.let { return it }
        return KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore").apply {
            init(KeyGenParameterSpec.Builder(ALIAS, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM).setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE).build())
        }.generateKey()
    }

    private fun putSecret(name: String, value: String?) {
        if (value == null) return p.edit().remove(name).apply()
        val c = Cipher.getInstance("AES/GCM/NoPadding").apply { init(Cipher.ENCRYPT_MODE, key()) }
        p.edit().putString(name, Base64.encodeToString(c.iv + c.doFinal(value.toByteArray()), Base64.NO_WRAP)).apply()
    }

    private fun secret(name: String): String? = p.getString(name, null)?.let {
        runCatching {
            val b = Base64.decode(it, Base64.NO_WRAP)
            val c = Cipher.getInstance("AES/GCM/NoPadding").apply { init(Cipher.DECRYPT_MODE, key(), GCMParameterSpec(128, b, 0, 12)) }
            String(c.doFinal(b, 12, b.size - 12))
        }.getOrNull()
    }

    private companion object { const val ALIAS = "camaraxvr" }
}
