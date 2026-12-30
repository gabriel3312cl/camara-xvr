package camaraxvr.app

import android.content.Context
import android.util.Log
import camaraxvr.core.Credentials
import camaraxvr.core.XvrClient
import camaraxvr.core.XvrException
import camaraxvr.core.XvrFound
import camaraxvr.core.XvrScanner
import camaraxvr.core.XvrStatus
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

data class LinkState(
    val scanning: Boolean = false, val found: List<XvrFound>? = null, val busy: String? = null, val error: String? = null,
    val model: String? = null, val channel: Int = -1, val connected: Boolean? = null, val needsReboot: Boolean = false, val notice: String? = null,
)

/** Busca el XVR, valida la cuenta y registra este teléfono como cámara IP. */
object XvrLink {
    val state = MutableStateFlow(LinkState())
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var job: Job? = null

    fun scan(c: Context) {
        if (state.value.scanning) return
        scope.launch {
            val ip = localIp(c) ?: return@launch state.update { it.copy(found = emptyList(), error = "Conecta el teléfono al Wi-Fi de la casa") }
            state.update { it.copy(scanning = true, error = null) }
            val r = XvrScanner.scan(ip)
            state.update { it.copy(scanning = false, found = r) }
        }
    }

    fun load(c: Context) {
        val s = Settings(c)
        state.update { it.copy(channel = s.channel) }
        if (s.channel >= 0) check(c)
    }

    fun connect(c: Context, xvr: XvrFound, cred: Credentials) = work("Entrando al XVR…") {
        val s = Settings(c)
        val pin = s.xvr?.takeIf { it.ip == xvr.ip }?.pin
        XvrClient(xvr.ip, xvr.secure, pin).use { x ->
            x.login(cred)
            val st = x.status()
            s.xvr = XvrLogin(xvr.ip, xvr.secure, cred, x.fingerprint)
            state.update { it.copy(model = st.model) }
            if (!st.extraIpEnabled && st.cameras.none { it.remote }) state.update { it.copy(needsReboot = true) }
            else register(c, x, st)
        }
    }

    fun cancelReboot() = state.update { it.copy(needsReboot = false) }

    fun rebootAndRegister(c: Context) {
        state.update { it.copy(needsReboot = false) }
        work("Activando canales IP en el XVR…") {
            open(c).use { x -> x.enableExtraIpChannelsAndReboot(x.status().analogChannels) }
            state.update { it.copy(busy = "El XVR se está reiniciando. Puede tardar unos minutos…") }
            delay(40_000)
            var last: Exception? = null
            repeat(40) {
                try {
                    open(c).use { x ->
                        val st = x.status()
                        if (!st.extraIpEnabled) throw XvrException("El XVR reinició, pero no activó los canales IP")
                        register(c, x, st)
                    }
                    return@work
                } catch (e: Exception) { last = e; if (e is XvrException && e.code != 0L) throw e; delay(8_000) }
            }
            throw last!!
        }
    }

    private fun open(c: Context): XvrClient {
        val l = Settings(c).xvr ?: throw XvrException("Falta conectar el XVR")
        return XvrClient(l.ip, l.secure, l.pin).also { it.login(l.cred) }
    }

    private suspend fun register(c: Context, x: XvrClient, st: XvrStatus) {
        val s = Settings(c)
        val ip = localIp(c) ?: throw XvrException("El teléfono no tiene Wi-Fi")
        state.update { it.copy(busy = "Registrando la cámara…") }
        val mine = st.existing(ip, s.channel, s.registeredAs)
        val channel = mine?.index ?: st.freeIpChannel() ?: throw XvrException("El XVR no tiene canales IP libres")
        val cam = s.camera
        // El XVR reparte su ancho de banda de entrada entre todas las cámaras IP.
        if (mine == null && st.cameras.any { it.remote && it.enabled } && s.video.bitrateMbps > SHARED_MBPS) {
            s.video = s.video.copy(bitrateMbps = SHARED_MBPS)
            CameraService.reload(c)
            Log.i(TAG, "XVR: ya hay otra cámara IP; bajo a $SHARED_MBPS Mbps")
            state.update { it.copy(notice = "Ya hay otra cámara IP en el XVR: bajé esta a $SHARED_MBPS Mbps para no superar su límite de 40 Mbps.") }
        }
        Log.i(TAG, "XVR: registrando en canal ${channel + 1} (${if (mine == null) "nuevo" else "actualiza"})")
        x.registerCamera(channel, cameraName(c), ip, RTSP_PORT, ONVIF_PORT, "rtsp://$ip:$RTSP_PORT/main", "rtsp://$ip:$RTSP_PORT/sub", cam) { Log.i(TAG, "XVR: $it") }
        s.channel = channel; s.registeredAs = ip
        state.update { it.copy(channel = channel, connected = null, busy = "Esperando que el XVR abra el video…") }
        repeat(12) {
            delay(2500)
            if (runCatching { x.connectionState(channel) }.getOrNull() == "Connected") return state.update { it.copy(connected = true) }
        }
        state.update { it.copy(connected = false, error = "La cámara quedó registrada, pero el XVR todavía no se conecta") }
    }

    /** Nombre del teléfono sin tildes ni símbolos, que el XVR no siempre acepta. */
    private fun cameraName(c: Context): String {
        val n = android.provider.Settings.Global.getString(c.contentResolver, android.provider.Settings.Global.DEVICE_NAME) ?: android.os.Build.MODEL
        return "Camara " + java.text.Normalizer.normalize(n, java.text.Normalizer.Form.NFD).replace(Regex("[^A-Za-z0-9 _-]"), "").trim().take(20)
    }

    fun check(c: Context) = scope.launch {
        val ch = Settings(c).channel
        val ok = runCatching { open(c).use { it.connectionState(ch) == "Connected" } }.onFailure { Log.w(TAG, "estado XVR: ${it.message}") }.getOrNull()
        state.update { it.copy(connected = ok) }
    }

    /** Si el router cambia la IP del teléfono, se corrige en el XVR sin intervención. */
    fun onAddressChanged(c: Context, ip: String) {
        val s = Settings(c)
        if (s.channel < 0 || s.registeredAs == ip) return
        work("La IP cambió. Actualizando el XVR…") { open(c).use { x -> register(c, x, x.status()) } }
    }

    private fun work(text: String, block: suspend () -> Unit) {
        if (job?.isActive == true) return
        state.update { it.copy(busy = text, error = null) }
        job = scope.launch {
            try { block() } catch (e: Exception) {
                Log.w(TAG, "XVR: ${e.message}")
                val left = (e as? XvrException)?.attemptsLeft?.let { ". Quedan $it intentos antes del bloqueo" }.orEmpty()
                state.update { it.copy(error = (if (e is XvrException) e.message else "No se pudo hablar con el XVR: ${e.message}") + left) }
            } finally { state.update { it.copy(busy = null) } }
        }
    }
}
