package org.fossify.messages.helpers

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/** Las últimas notificaciones que ha visto el lector (WhatsApp no deja leer su historial), para la pantalla de casa. */
object CasaHistorial {
    private const val MAX = 300

    /** [clave] identifica la conversación (`paquete|chat`) o la app (`@paquete`); [app] es el nombre que se muestra. */
    data class Entrada(
        val t: Long, val clave: String, val app: String, val chat: String, val quien: String, val texto: String,
        val grupo: Boolean, val enviado: Boolean
    )

    private fun fichero(c: Context) = File(c.applicationContext.filesDir, "casa_historial.json")

    @Synchronized
    fun todas(c: Context): List<Entrada> {
        val a = runCatching { JSONArray(fichero(c).readText()) }.getOrDefault(JSONArray())
        return (0 until a.length()).mapNotNull {
            val o = a.optJSONObject(it) ?: return@mapNotNull null
            Entrada(o.optLong("t"), o.optString("clave").ifEmpty { "com.whatsapp|" + o.optString("chat") }, o.optString("app").ifEmpty { "WhatsApp" }, o.optString("chat"), o.optString("quien"), o.optString("texto"), o.optBoolean("grupo"), o.optBoolean("sms"))
        }
    }

    /** ¿Está ya este mensaje? Tras cerrar Android la app, una notificación repite los que ya se trataron. */
    fun esta(c: Context, clave: String, t: Long, texto: String): Boolean =
        todas(c).any { it.t == t && it.clave == clave && it.texto.startsWith(texto) }

    @Synchronized
    fun anadir(c: Context, e: Entrada) {
        val lista = todas(c).toMutableList().apply { add(e) }.takeLast(MAX)
        val a = JSONArray()
        lista.forEach {
            a.put(JSONObject().put("t", it.t).put("clave", it.clave).put("app", it.app).put("chat", it.chat).put("quien", it.quien).put("texto", it.texto)
                .put("grupo", it.grupo).put("sms", it.enviado))
        }
        runCatching { fichero(c).cambiarPor(c, a.toString()) }
    }

    @Synchronized
    fun borrar(c: Context) {
        fichero(c).delete()
    }
}
