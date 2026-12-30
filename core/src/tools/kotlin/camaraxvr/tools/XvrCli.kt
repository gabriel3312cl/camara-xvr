package camaraxvr.tools

import camaraxvr.core.Credentials
import camaraxvr.core.XvrClient

/** Diagnóstico de solo lectura del XVR. Usa XVR_IP, LAN_XVR_USER y LAN_XVR_PASS; nunca imprime credenciales. */
fun main() {
    val ip = System.getenv("XVR_IP")
    XvrClient(ip, true).use { x ->
        x.login(Credentials(System.getenv("LAN_XVR_USER"), System.getenv("LAN_XVR_PASS")))
        println("acceso: ok")
        val s = x.status()
        println("${s.model} ${s.firmware} analógicos=${s.analogChannels} extraIP=${s.extraIpEnabled}")
        s.cameras.forEach { println("  canal ${it.index + 1}: remoto=${it.remote} activo=${it.enabled} ${it.address}") }
        println("cifrado: " + runCatching { x.secureCall("LogicDeviceManager.getCameraAll", org.json.JSONObject()).getJSONObject("params").getJSONArray("camera").length() })
        println("estado canal 1: " + runCatching { x.connectionState(0) })
        println("estado canal 3: " + runCatching { x.connectionState(2) })
        println("caps encode: " + runCatching { x.call("DevVariableCapsManager.checkStart", org.json.JSONObject().put("channel", 0).put("type", "ExtendChannel")).toString().take(300) })
    }
}
