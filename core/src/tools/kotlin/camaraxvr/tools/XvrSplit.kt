package camaraxvr.tools

import camaraxvr.core.Credentials
import camaraxvr.core.XvrClient
import org.json.JSONObject

/** Muestra la vista del monitor y qué canal ve cada cuadro. Con un argumento (p. ej. Split16) cambia la vista. */
fun main(args: Array<String>) {
    XvrClient(System.getenv("XVR_IP"), true).use { x ->
        x.login(Credentials(System.getenv("LAN_XVR_USER"), System.getenv("LAN_XVR_PASS")))
        val o = x.call("split.factory.instance", JSONObject().put("channel", 0)).get("result")
        fun mode() = x.call("split.getMode", null, o).getJSONObject("params").getString("mode")
        fun show(t: String) = println("$t: ${mode()} canales=" + x.call("split.getSources", null, o).getJSONObject("params").getJSONArray("sources").let { s -> (0 until s.length()).map { s.getJSONObject(it).getInt("Channel") + 1 }.filter { it < 256 } })
        show("ahora")
        println("rotación: " + runCatching { x.call("split.isTourEnabled", null, o).opt("params") }.getOrElse { it.message })
        val want = args.firstOrNull() ?: return
        if (mode().equals(want, true)) return println("ya estaba en $want")
        println("setMode: " + runCatching { x.call("split.setMode", JSONObject().put("displayType", "General").put("mode", want).put("group", 0).put("workMode", "Local"), o).toString() }.getOrElse { it.message })
        Thread.sleep(1500); show("después")
    }
}
