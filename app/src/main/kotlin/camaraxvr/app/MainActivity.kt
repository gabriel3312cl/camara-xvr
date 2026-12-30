package camaraxvr.app

import android.Manifest
import android.annotation.SuppressLint
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Bundle
import android.os.IBinder
import android.os.PowerManager
import android.view.SurfaceHolder
import android.view.SurfaceView
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import camaraxvr.core.Credentials
import camaraxvr.core.VideoCodec
import camaraxvr.core.XvrFound
import kotlinx.coroutines.flow.MutableStateFlow
import java.util.Locale
import kotlin.math.roundToInt

class MainActivity : ComponentActivity() {
    private val service = MutableStateFlow<CameraService?>(null)
    private val connection = object : ServiceConnection {
        override fun onServiceConnected(n: ComponentName, b: IBinder) { service.value = (b as CameraService.LocalBinder).service }
        override fun onServiceDisconnected(n: ComponentName) { service.value = null }
    }
    private val permissions = registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { r -> if (r[Manifest.permission.CAMERA] == true) begin() }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val bar = SystemBarStyle.dark(android.graphics.Color.TRANSPARENT)
        enableEdgeToEdge(bar, bar)
        setContent {
            MaterialTheme(colorScheme = darkColorScheme(primary = Color(0xFF5FD3A2), onPrimary = Color(0xFF06281B), background = Color(0xFF101413), surface = Color(0xFF101413),
                surfaceContainer = Color(0xFF1A201E), secondaryContainer = Color(0xFF254A3C), onSecondaryContainer = Color(0xFFD5F5E6), error = Color(0xFFFFB4A2))) {
                Surface(Modifier.fillMaxSize()) { Screen(service.collectAsState().value, ::begin) }
            }
        }
        XvrLink.load(this)
        if (Settings(this).channel < 0) XvrLink.scan(this)
    }

    override fun onStart() { super.onStart(); bindService(Intent(this, CameraService::class.java), connection, Context.BIND_AUTO_CREATE); if (Settings(this).running) begin() }
    override fun onStop() { service.value?.setPreview(null); service.value = null; unbindService(connection); super.onStop() }

    private fun begin() {
        val need = arrayOf(Manifest.permission.CAMERA, Manifest.permission.RECORD_AUDIO, Manifest.permission.POST_NOTIFICATIONS)
        if (checkSelfPermission(Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED) return permissions.launch(need)
        val s = Settings(this)
        if (s.video.audio && checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) s.video = s.video.copy(audio = false)
        CameraService.start(this)
    }
}

@Composable
private fun Screen(service: CameraService?, begin: () -> Unit) {
    val c = androidx.compose.ui.platform.LocalContext.current
    val live by CameraService.live.collectAsState()
    val link by XvrLink.state.collectAsState()
    Box(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).safeDrawingPadding().padding(16.dp), Alignment.TopCenter) { Column(Modifier.widthIn(max = 480.dp), verticalArrangement = Arrangement.spacedBy(16.dp)) {
        Text("Cámara XVR", style = MaterialTheme.typography.headlineSmall, fontWeight = FontWeight.SemiBold)
        Preview(service, live)
        LiveCard(live, begin) { CameraService.stop(c) }
        XvrCard(link)
        QualityCard()
        ManualCard(live.ip)
    } }
    if (link.needsReboot) AlertDialog(
        onDismissRequest = XvrLink::cancelReboot,
        title = { Text("El XVR debe reiniciarse") },
        text = { Text("Para recibir cámaras IP hay que activar sus 2 canales adicionales. Tus cámaras actuales se mantienen, pero dejarán de grabar unos minutos mientras reinicia. La detección inteligente (SMD) dejará de estar disponible.") },
        confirmButton = { Button({ XvrLink.rebootAndRegister(c) }) { Text("Activar y reiniciar") } },
        dismissButton = { TextButton(XvrLink::cancelReboot) { Text("Ahora no") } })
}

@Composable
private fun Preview(service: CameraService?, live: Live) {
    Box(Modifier.fillMaxWidth().aspectRatio(16f / 9f).clip(RoundedCornerShape(12.dp)).background(Color.Black), Alignment.Center) {
        if (live.running && service != null) key(service) {
            AndroidView(factory = { ctx ->
                SurfaceView(ctx).apply {
                    holder.addCallback(object : SurfaceHolder.Callback {
                        override fun surfaceCreated(h: SurfaceHolder) = Unit
                        override fun surfaceChanged(h: SurfaceHolder, f: Int, w: Int, hh: Int) = service.setPreview(h.surface, w, hh)
                        override fun surfaceDestroyed(h: SurfaceHolder) = service.setPreview(null)
                    })
                }
            }, modifier = Modifier.fillMaxSize())
        } else Text("Cámara detenida", color = Color(0xFF9AA8A2))
    }
}

@Composable
private fun Section(title: String, content: @Composable ColumnScope.() -> Unit) =
    Surface(color = MaterialTheme.colorScheme.surfaceContainer, shape = RoundedCornerShape(12.dp)) {
        Column(Modifier.fillMaxWidth().padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Text(title, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold); content()
        }
    }

@Composable
private fun Dot(on: Boolean, text: String) = Row(verticalAlignment = Alignment.CenterVertically) {
    Box(Modifier.size(10.dp).clip(CircleShape).background(if (on) MaterialTheme.colorScheme.primary else Color(0xFF6B7772))); Spacer(Modifier.width(10.dp)); Text(text)
}

@SuppressLint("BatteryLife")
@Composable
private fun LiveCard(live: Live, begin: () -> Unit, stop: () -> Unit) = Section("Transmisión") {
    val c = androidx.compose.ui.platform.LocalContext.current
    if (live.running) {
        Dot(live.fps > 0, String.format(Locale("es", "CL"), "%d fps · %.1f Mbps", live.fps, live.mbps))
        Dot(live.viewers.isNotEmpty(), if (live.viewers.isEmpty()) "Nadie está viendo la cámara" else "Viendo: " + live.viewers.joinToString())
        Text("Batería ${live.battery} % · ${if (live.charging) "cargando" else "sin cargar"} · ${live.tempC.roundToInt()} °C", color = Color(0xFFB4C0BB))
        if (!live.charging && live.battery < 30) Text("Conecta el cargador: la cámara consume mucha batería.", color = MaterialTheme.colorScheme.error)
        if (live.throttled) Text("El teléfono está muy caliente. Se bajó a 15 fps para protegerlo.", color = MaterialTheme.colorScheme.error)
        if (!c.getSystemService(PowerManager::class.java).isIgnoringBatteryOptimizations(c.packageName))
            TextButton({ c.startActivity(Intent(android.provider.Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, Uri.parse("package:${c.packageName}"))) }) { Text("Evitar que Android la cierre") }
    }
    live.problem?.let { Text(it, color = MaterialTheme.colorScheme.error) }
    if (live.running) OutlinedButton(stop, Modifier.fillMaxWidth()) { Text("Detener cámara") } else Button(begin, Modifier.fillMaxWidth()) { Text("Iniciar cámara") }
}

@Composable
private fun XvrCard(link: LinkState) = Section("Grabador (XVR)") {
    val c = androidx.compose.ui.platform.LocalContext.current
    val saved = remember { Settings(c).xvr }
    var editing by remember { mutableStateOf(false) }
    var selected by remember { mutableStateOf<XvrFound?>(null) }
    var user by remember { mutableStateOf(saved?.cred?.user ?: "admin") }
    var pass by remember { mutableStateOf("") }
    var manualIp by remember { mutableStateOf("") }
    val target = selected ?: link.found?.singleOrNull()
    if (link.channel >= 0 && !editing) {
        Dot(link.connected == true, "Canal ${link.channel + 1} · " + when (link.connected) { true -> "conectado"; false -> "sin conexión"; null -> "comprobando" })
        Settings(c).xvr?.let { Text("Grabador en ${it.ip}", color = Color(0xFFB4C0BB)) }
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            TextButton({ XvrLink.check(c) }) { Text("Comprobar") }
            TextButton({ editing = true; XvrLink.scan(c) }) { Text("Volver a registrar") }
        }
    } else {
        when {
            link.scanning -> Row(verticalAlignment = Alignment.CenterVertically) { CircularProgressIndicator(Modifier.size(20.dp), strokeWidth = 2.dp); Spacer(Modifier.width(12.dp)); Text("Buscando el XVR en tu red…") }
            link.found.isNullOrEmpty() -> {
                Text("No se encontró ningún XVR Dahua en esta red.")
                OutlinedTextField(manualIp, { manualIp = it.trim() }, Modifier.fillMaxWidth(), label = { Text("Dirección IP del XVR") }, singleLine = true, keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal))
            }
            else -> link.found.forEach { x ->
                Row(verticalAlignment = Alignment.CenterVertically) { RadioButton(x == target, { selected = x }); Text("XVR Dahua en ${x.ip}") }
            }
        }
        val dest = target ?: manualIp.takeIf { Regex("(\\d{1,3}\\.){3}\\d{1,3}").matches(it) }?.let { XvrFound(it, true) }
        if (!link.scanning) {
            if (dest != null) {
                OutlinedTextField(user, { user = it }, Modifier.fillMaxWidth(), label = { Text("Usuario del XVR") }, singleLine = true)
                OutlinedTextField(pass, { pass = it }, Modifier.fillMaxWidth(), label = { Text(if (stored(c, dest.ip, user) != null) "Contraseña del XVR (guardada)" else "Contraseña del XVR") }, singleLine = true, visualTransformation = PasswordVisualTransformation(), keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password, autoCorrectEnabled = false))
                Button({ XvrLink.connect(c, dest, if (pass.isEmpty()) stored(c, dest.ip, user)!! else Credentials(user.trim(), pass)); editing = false }, Modifier.fillMaxWidth(), enabled = link.busy == null && user.isNotBlank() && (pass.isNotEmpty() || stored(c, dest.ip, user) != null)) { Text("Agregar como cámara IP") }
            }
            TextButton({ XvrLink.scan(c) }) { Text("Buscar de nuevo") }
        }
    }
    link.busy?.let { LinearProgressIndicator(Modifier.fillMaxWidth()); Text(it) }
    link.notice?.let { Text(it) }
    link.error?.let { Text(it, color = MaterialTheme.colorScheme.error) }
}

/** Cuenta ya validada para ese XVR, para reintentar sin escribirla de nuevo. */
private fun stored(c: Context, ip: String, user: String): Credentials? = Settings(c).xvr?.takeIf { it.ip == ip && it.cred.user == user.trim() }?.cred

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun QualityCard() = Section("Calidad") {
    val c = androidx.compose.ui.platform.LocalContext.current
    val settings = remember { Settings(c) }
    val link by XvrLink.state.collectAsState()
    var saved by remember(link.notice) { mutableStateOf(settings.video) }
    var v by remember(link.notice) { mutableStateOf(saved) }
    SingleChoiceSegmentedButtonRow(Modifier.fillMaxWidth()) {
        Quality.entries.forEachIndexed { i, q -> SegmentedButton(v.quality == q, { v = v.copy(quality = q) }, SegmentedButtonDefaults.itemShape(i, Quality.entries.size), icon = {}) { Text(q.label, maxLines = 1) } }
    }
    if (!v.quality.xvrOk) Text("Tu XVR recibe hasta 6 MP. En 4K probablemente no muestre imagen.", color = MaterialTheme.colorScheme.error)
    Text("${v.bitrateMbps} Mbps · hasta ${(v.bitrateMbps * 10.8).roundToInt()} GB por día de grabación")
    Slider(v.bitrateMbps.toFloat(), { v = v.copy(bitrateMbps = it.roundToInt()) }, valueRange = 2f..MAX_MBPS.toFloat())
    SingleChoiceSegmentedButtonRow(Modifier.fillMaxWidth()) {
        listOf(VideoCodec.H265 to "H.265", VideoCodec.H264 to "H.264").forEachIndexed { i, (k, t) -> SegmentedButton(v.codec == k, { v = v.copy(codec = k) }, SegmentedButtonDefaults.itemShape(i, 2), icon = {}) { Text(t) } }
    }
    Toggle("Mantener 30 fps con poca luz (más oscuro)", v.fixedFps) { v = v.copy(fixedFps = it) }
    Toggle("Transmitir audio", v.audio) { v = v.copy(audio = it) }
    Toggle("Girar imagen 180°", v.flip) { v = v.copy(flip = it) }
    if (v != saved) Button({ settings.video = v; saved = v; CameraService.reload(c) }, Modifier.fillMaxWidth()) { Text("Aplicar cambios") }
}

@Composable
private fun Toggle(text: String, on: Boolean, set: (Boolean) -> Unit) = Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) { Text(text, Modifier.weight(1f)); Switch(on, set) }

@Composable
private fun ManualCard(ip: String?) = Section("Conexión manual") {
    val c = androidx.compose.ui.platform.LocalContext.current
    var open by remember { mutableStateOf(false) }
    Text("Para agregarla a mano en otro grabador o verla en VLC.", color = Color(0xFFB4C0BB))
    TextButton({ open = !open }) { Text(if (open) "Ocultar datos" else "Mostrar datos") }
    if (open) SelectionContainer {
        val cred = remember { Settings(c).camera }
        val h = ip ?: "IP-del-teléfono"
        Text("ONVIF: $h puerto $ONVIF_PORT\nPrincipal: rtsp://$h:$RTSP_PORT/main\nSecundario: rtsp://$h:$RTSP_PORT/sub\nUsuario: ${cred.user}\nContraseña: ${cred.password}")
    }
}
