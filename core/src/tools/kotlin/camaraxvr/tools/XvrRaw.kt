package camaraxvr.tools

import camaraxvr.core.Credentials
import camaraxvr.core.XvrClient

/** Muestra cómo quedó guardado cada canal IP. Solo lectura; oculta contraseñas. */
fun main() {
    XvrClient(System.getenv("XVR_IP"), true).use { x ->
        x.login(Credentials(System.getenv("LAN_XVR_USER"), System.getenv("LAN_XVR_PASS")))
        val s = x.status()
        println("analógicos=${s.analogChannels} extra=${s.extraIpEnabled}")
        s.cameras.filter { it.remote }.forEach { c ->
            println(c.raw.toString(1).replace(Regex("\"Password\": \"([^\"]*)\"")) { "\"Password\": \"<${it.groupValues[1].length} car.>\"" })
            println("estado: " + runCatching { x.call("LogicDeviceManager.getCameraState", org.json.JSONObject().put("uniqueChannels", org.json.JSONArray().put(c.index))).getJSONObject("params") })
            println("error de acceso: " + runCatching { x.call("LogicDeviceManager.getCameraLoginErrorCode", org.json.JSONObject().put("channel", c.index)).getJSONObject("params") })
        }
    }
}
