package camaraxvr.app

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Notification
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.wifi.WifiManager
import android.os.BatteryManager
import android.os.Binder
import android.os.Build
import android.os.PowerManager
import android.util.Log
import camaraxvr.core.DeviceIdentity
import camaraxvr.core.MediaStream
import camaraxvr.core.OnvifDiscovery
import camaraxvr.core.OnvifServer
import camaraxvr.core.RtspServer
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.net.Inet4Address

const val RTSP_PORT = 8554
const val ONVIF_PORT = 8080

data class Live(
    val running: Boolean = false, val ip: String? = null, val fps: Int = 0, val mbps: Float = 0f,
    val viewers: List<String> = emptyList(), val battery: Int = 0, val charging: Boolean = false, val tempC: Float = 0f,
    val throttled: Boolean = false, val problem: String? = null,
)

fun localIp(c: Context): String? {
    val cm = c.getSystemService(ConnectivityManager::class.java)
    @Suppress("DEPRECATION")
    val lan = cm.allNetworks.firstOrNull { n -> cm.getNetworkCapabilities(n)?.let { !it.hasTransport(NetworkCapabilities.TRANSPORT_VPN) && (it.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) || it.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET)) } == true }
    return cm.getLinkProperties(lan)?.linkAddresses?.map { it.address }?.filterIsInstance<Inet4Address>()?.firstOrNull()?.hostAddress
}

class CameraService : Service() {
    companion object {
        val live = MutableStateFlow(Live())
        private const val CHANNEL = "camara"
        const val STOP = "detener"
        const val RELOAD = "recargar"

        fun start(c: Context) = c.startForegroundService(Intent(c, CameraService::class.java))
        fun reload(c: Context) { if (live.value.running) c.startService(Intent(c, CameraService::class.java).setAction(RELOAD)) }
        fun stop(c: Context) = c.startService(Intent(c, CameraService::class.java).setAction(STOP))

        fun notification(c: Context, title: String, text: String): Notification {
            c.getSystemService(NotificationManager::class.java).createNotificationChannel(NotificationChannel(CHANNEL, "Cámara", NotificationManager.IMPORTANCE_LOW))
            val open = PendingIntent.getActivity(c, 0, Intent(c, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE)
            return Notification.Builder(c, CHANNEL).setSmallIcon(R.drawable.ic_stat).setContentTitle(title).setContentText(text).setContentIntent(open).setOngoing(true).build()
        }
    }

    inner class LocalBinder : Binder() { val service get() = this@CameraService }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private lateinit var settings: Settings
    private val main = MediaStream("main")
    private val sub = MediaStream("sub")
    private var pipeline: VideoPipeline? = null
    private var audio: AudioEncoder? = null
    private var rtsp: RtspServer? = null
    private var onvif: OnvifServer? = null
    private var discovery: OnvifDiscovery? = null
    private var wake: PowerManager.WakeLock? = null
    private var wifi: WifiManager.WifiLock? = null
    private var multicast: WifiManager.MulticastLock? = null
    private var started = false
    private var previewArgs: Triple<android.view.Surface, Int, Int>? = null

    override fun onBind(i: Intent?) = LocalBinder()
    override fun onCreate() { super.onCreate(); settings = Settings(this) }

    override fun onStartCommand(i: Intent?, flags: Int, id: Int): Int {
        when (i?.action) {
            STOP -> { settings.running = false; stopForeground(STOP_FOREGROUND_REMOVE); stopSelf(); shutdown(); return START_NOT_STICKY }
            RELOAD -> { if (started) { stopMedia(); startMedia() }; return START_STICKY }
        }
        if (started) return START_STICKY
        try {
            val type = ServiceInfo.FOREGROUND_SERVICE_TYPE_CAMERA or if (settings.video.audio) ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE else 0
            startForeground(1, notification(this, "Cámara XVR transmitiendo", "Toca para ver el estado"), type)
        } catch (e: Exception) { // Android no deja abrir la cámara desde segundo plano
            Log.w(TAG, "inicio en segundo plano", e)
            stopSelf(); return START_NOT_STICKY
        }
        started = true
        settings.running = true
        acquireLocks()
        startMedia()
        startServers()
        scope.launch { monitor() }
        return START_STICKY
    }

    private fun problem(m: String) { Log.w(TAG, m); live.update { it.copy(problem = m) } }

    private fun startMedia() {
        val cfg = settings.video
        live.update { it.copy(problem = null) }
        pipeline = VideoPipeline(this, cfg, main, sub, ::problem).also { p -> p.start(); previewArgs?.let { (s, w, h) -> p.setPreview(s, w, h) } }
        audio = if (cfg.audio) AudioEncoder(listOf(main, sub), ::problem) else null
    }

    private fun stopMedia() {
        rtsp?.let { it.stop(); rtsp = null } // los clientes deben volver a pedir la descripción
        audio?.release(); audio = null
        pipeline?.release(); pipeline = null
        listOf(main, sub).forEach { it.video = null; it.parameterSets = emptyList() }
        if (onvif != null) startRtsp()
    }

    private fun startRtsp() {
        rtsp = RtspServer(RTSP_PORT, settings.camera, listOf(main, sub)) { Log.i(TAG, it) }
        runCatching { rtsp!!.start() }.onFailure { problem("No se pudo abrir el puerto $RTSP_PORT: ${it.message}") }
    }

    private fun startServers() {
        startRtsp()
        val id = DeviceIdentity(Build.MANUFACTURER, Build.MODEL, "1.0", settings.uuid.toString().take(8), settings.uuid)
        onvif = OnvifServer(ONVIF_PORT, RTSP_PORT, settings.camera, id, listOf(main, sub)) { Log.i(TAG, it) }
        runCatching { onvif!!.start() }.onFailure { problem("No se pudo abrir el puerto $ONVIF_PORT: ${it.message}") }
    }

    private fun startDiscovery() {
        discovery?.stop()
        val id = DeviceIdentity(Build.MANUFACTURER, Build.MODEL, "1.0", settings.uuid.toString().take(8), settings.uuid)
        discovery = OnvifDiscovery(ONVIF_PORT, id, { localIp(this) }) { Log.i(TAG, it) }
        runCatching { discovery!!.start() }.onFailure { Log.w(TAG, "descubrimiento", it) }
    }

    private fun acquireLocks() {
        wake = getSystemService(PowerManager::class.java).newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "camaraxvr:cam").apply { acquire() }
        val w = applicationContext.getSystemService(WifiManager::class.java)
        @Suppress("DEPRECATION")
        wifi = w.createWifiLock(WifiManager.WIFI_MODE_FULL_HIGH_PERF, "camaraxvr").apply { acquire() }
        multicast = w.createMulticastLock("camaraxvr").apply { acquire() }
    }

    private suspend fun monitor() {
        val bm = getSystemService(BatteryManager::class.java)
        val pm = getSystemService(PowerManager::class.java)
        var last = 0L to 0L
        var ip: String? = null
        var lastNs = System.nanoTime()
        while (scope.isActive) {
            delay(2000)
            val s = pipeline?.stats ?: (0L to 0L)
            val now = System.nanoTime()
            val secs = (now - lastNs) / 1e9f
            val hot = pm.currentThermalStatus >= PowerManager.THERMAL_STATUS_SEVERE
            pipeline?.throttle = if (hot) 2 else 1
            val current = localIp(this)
            if (current != ip) {
                ip = current
                if (current != null) { startDiscovery(); XvrLink.onAddressChanged(this, current) }
            }
            val sticky = registerReceiver(null, android.content.IntentFilter(Intent.ACTION_BATTERY_CHANGED))
            live.update {
                it.copy(running = true, ip = current,
                    fps = if (s.second >= last.second) Math.round((s.second - last.second) / secs) else 0,
                    mbps = if (s.first >= last.first) (s.first - last.first) * 8 / secs / 1e6f else 0f,
                    viewers = rtsp?.playing.orEmpty(), battery = bm.getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY), charging = (sticky?.getIntExtra(BatteryManager.EXTRA_PLUGGED, 0) ?: 0) != 0,
                    tempC = (sticky?.getIntExtra(BatteryManager.EXTRA_TEMPERATURE, 0) ?: 0) / 10f, throttled = hot,
                    problem = if (s.second > last.second) null else it.problem)
            }
            last = s; lastNs = now
        }
    }

    fun setPreview(s: android.view.Surface?, w: Int = 0, h: Int = 0) {
        previewArgs = s?.let { Triple(it, w, h) }
        pipeline?.setPreview(s, w, h)
    }

    private fun shutdown() {
        if (!started) return
        started = false
        discovery?.stop(); onvif?.stop(); onvif = null
        stopMedia()
        wake?.release(); wifi?.release(); multicast?.release()
        live.value = Live()
    }

    override fun onDestroy() { scope.cancel(); shutdown(); live.value = Live(); super.onDestroy() }
}

/** Android 14+ prohíbe abrir la cámara al encender: se deja un aviso para reanudar con un toque. */
class BootReceiver : BroadcastReceiver() {
    override fun onReceive(c: Context, i: Intent) {
        if (i.action != Intent.ACTION_BOOT_COMPLETED || !Settings(c).running) return
        c.getSystemService(NotificationManager::class.java).notify(2, CameraService.notification(c, "La cámara está detenida", "El teléfono se reinició. Toca para volver a transmitir."))
    }
}
