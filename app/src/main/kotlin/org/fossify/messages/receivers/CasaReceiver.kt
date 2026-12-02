package org.fossify.messages.receivers

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import java.net.URLDecoder
import org.fossify.commons.helpers.ensureBackgroundThread
import org.fossify.messages.helpers.CasaConfig
import org.fossify.messages.helpers.CasaSms
import org.fossify.messages.helpers.CasaAvisos

/**
 * Un SMS desde fuera (p. ej. Home Assistant con la app Companion: notify «command_broadcast_intent») que entra en la bandeja
 * como un SMS recibido, igual que uno real. Acción «es.sergi.mensajescasa.MENSAJE», extras:
 *  - clave: la que muestra la pantalla «Casa» (obligatoria);
 *  - texto, o texto_url (el mismo, codificado como URL: sirve para comas y dos puntos, que la Companion no admite);
 *  - de: remitente (por defecto el de los ajustes, «Casa»);
 *  - ts: hora del aviso (segundos desde 1970): si es más viejo que el máximo de los ajustes se descarta;
 *  - id: identificador de pregunta; lo siguiente que se escriba desde el coche se manda a Home Assistant con ese id;
 *  - aviso: si vale 1, solo se deja si el móvil va en el coche (con «solo en el coche» o con el nombre del Bluetooth puesto);
 * Resultado (para quien lo mande ordenado): 1 guardado, 2 no es la app de SMS predeterminada, 3 error, 4 clave incorrecta,
 * 5 descartado (aviso fuera del coche).
 */
class CasaReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent) {
        val cfg = CasaConfig(context)
        // la Companion puede entregar números o booleanos en vez de texto: se lee todo como texto
        fun extra(k: String): String? = intent.extras?.get(k)?.toString()
        if (extra("clave").orEmpty() != cfg.clave) {
            cfg.ultimoAviso("broadcast: clave incorrecta")
            setResult(4, "clave incorrecta", null)
            return
        }
        val body = (extra("texto_url")?.let { decodificar(it) } ?: extra("texto")).orEmpty().trim()
        if (body.isEmpty()) {
            cfg.ultimoAviso("broadcast: configuración recibida")
            setResult(OK, "configurado", null)
            return
        }
        val address = extra("de")?.trim().orEmpty().ifEmpty { cfg.remitente }
        val id = extra("id").orEmpty()
        val soloCoche = extra("aviso") == "1" || extra("aviso") == "true"
        val ts = extra("ts")?.toLongOrNull() ?: 0L

        val pending = goAsync()
        val app = context.applicationContext
        ensureBackgroundThread {
            try {
                val r = CasaAvisos.procesar(app, "broadcast", address, body, id, soloCoche, ts)
                pending.setResult(r, "predeterminada=${CasaSms.esPredeterminada(app)}", null)
            } finally {
                pending.finish()
            }
        }
    }

    private fun decodificar(s: String): String? = runCatching { URLDecoder.decode(s, "UTF-8") }.getOrNull()

    private companion object {
        const val OK = CasaSms.OK
    }
}
