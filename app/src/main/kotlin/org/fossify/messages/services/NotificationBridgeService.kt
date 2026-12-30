package org.fossify.messages.services

import android.app.Notification
import android.app.Person
import android.app.RemoteInput
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.Bundle
import android.os.Parcelable
import android.service.notification.NotificationListenerService
import android.service.notification.StatusBarNotification
import androidx.core.os.BundleCompat
import org.fossify.commons.helpers.ensureBackgroundThread
import org.fossify.messages.R
import org.fossify.messages.helpers.CasaActualizacion
import org.fossify.messages.helpers.CasaChats
import org.fossify.messages.helpers.CasaConfig
import org.fossify.messages.helpers.CasaHilos
import org.fossify.messages.helpers.CasaHistorial
import org.fossify.messages.helpers.CasaImagenes
import org.fossify.messages.helpers.CasaNotasVoz
import org.fossify.messages.helpers.CasaRegistro
import org.fossify.messages.helpers.CasaSms
import java.util.concurrent.ConcurrentHashMap

/**
 * Lee las notificaciones de las apps que el usuario elige (WhatsApp, Telegram, Signal… o cualquier otra) y las pasa a la
 * bandeja como SMS de un número propio. Hay dos tipos:
 *  - de chat (MessagingStyle): cada conversación (`paquete|chat`) se apunta en el historial y se puede activar; todas salen
 *    del número de la app, y lo que el coche le escriba vuelve a la última conversación con el botón «Responder» de la
 *    propia notificación;
 *  - genéricas: `«app: título – texto»`, un número por app, sin respuesta.
 * Las notificaciones de esta misma app se ignoran para no entrar en bucle (cada SMS insertado genera una).
 */
class NotificationBridgeService : NotificationListenerService() {

    override fun onNotificationPosted(sbn: StatusBarNotification) {
        CasaActualizacion.quizaComprobar(this)
        val paquete = sbn.packageName
        val n = sbn.notification
        val prueba = paquete == packageName && n.extras.getBoolean(EXTRA_PRUEBA) && System.currentTimeMillis() < pruebaHasta
        if (paquete == packageName && !prueba) return
        if (n.flags and (Notification.FLAG_GROUP_SUMMARY or Notification.FLAG_ONGOING_EVENT or Notification.FLAG_FOREGROUND_SERVICE) != 0) return
        val x = n.extras
        val cfg = CasaConfig(this)
        cfg.migrar()
        val mensajes = x.getParcelableArray(Notification.EXTRA_MESSAGES)
        val esChat = !mensajes.isNullOrEmpty()
        // un mensaje es un mensaje aunque la app lo marque como «estado» o «servicio»; las llamadas no
        if (n.category in CATEGORIAS_IGNORADAS && (!esChat || n.category == Notification.CATEGORY_CALL)) return
        val titulo = (x.getCharSequence(Notification.EXTRA_CONVERSATION_TITLE) ?: x.getCharSequence(Notification.EXTRA_TITLE))
            ?.toString()?.trim().orEmpty()
        // sin título pero con texto se sigue: Android tapa así los avisos que cree que llevan un código
        if (titulo.isEmpty() && !esChat && x.getCharSequence(Notification.EXTRA_TEXT).isNullOrBlank()) return
        // una app nueva con notificaciones de chat sale arriba en la pantalla de apps
        if (cfg.appVista(paquete)) CasaRegistro.anotar(this, "notificaciones: nueva app ${etiqueta(paquete)}")
        val activa = prueba || cfg.appActiva(paquete)
        if (!activa) return // sin permiso de la app no se guarda nada de su contenido
        val hora = sbn.postTime
        // en una cola y no en un hilo por aviso: dos seguidos podían llegar al coche cambiados de orden
        CasaHilos.puente.lanzar(this) {
            if (esChat) chat(cfg, paquete, n, titulo, mensajes!!, prueba, hora) else generica(cfg, paquete, n, titulo)
        }
    }

    /**
     * Por qué no pasa un aviso de una app activada, o null si pasa. Se apunta en el registro: antes se descartaba sin decir nada.
     */
    private fun porQueNo(cfg: CasaConfig, clave: String): String? = when {
        !cfg.puente -> "el interruptor general está apagado"
        !CasaSms.esPredeterminada(this) -> "no es la app de SMS predeterminada"
        CasaSms.puedePasar(this, cfg) || enCharla(clave) -> null
        cfg.silenciado -> "silenciado"
        else -> "el coche no está conectado"
    }

    /**
     * Al (re)conectar el servicio (arranque, o Android cerró el proceso) el mapa de acciones «Responder» está vacío: se rehace
     * con las notificaciones que siguen en la barra, sin pasar nada al coche ni tocar el historial.
     */
    override fun onListenerConnected() {
        super.onListenerConnected()
        instancia = this
        CasaActualizacion.quizaComprobar(this)
        val activas = runCatching { activeNotifications }.getOrNull() ?: return
        val cfg = CasaConfig(this)
        cfg.migrar()
        var n = 0
        for (sbn in activas) {
            val paquete = sbn.packageName
            if (paquete == packageName || !cfg.appActiva(paquete)) continue
            val notif = sbn.notification
            if (notif.flags and Notification.FLAG_GROUP_SUMMARY != 0) continue
            val accion = accionResponder(notif) ?: continue
            val x = notif.extras
            val clave = if (x.getParcelableArray(Notification.EXTRA_MESSAGES) != null) {
                val titulo = (x.getCharSequence(Notification.EXTRA_CONVERSATION_TITLE) ?: x.getCharSequence(Notification.EXTRA_TITLE))
                    ?.toString()?.trim().orEmpty()
                val nombre = CasaConfig.nombreLimpio(titulo)
                if (nombre.isEmpty()) continue
                "$paquete|$nombre"
            } else "@$paquete"
            // lo que llegue después por onNotificationPosted manda: aquí solo se rellena lo que falta
            if (acciones.putIfAbsent(clave, accion) == null) n++
        }
        if (n > 0) CasaRegistro.anotar(this, "notificaciones: recuperadas $n respuestas pendientes")
    }

    override fun onListenerDisconnected() {
        if (instancia === this) instancia = null
        super.onListenerDisconnected()
    }

    override fun onDestroy() {
        if (instancia === this) instancia = null
        super.onDestroy()
    }

    private fun chat(
        cfg: CasaConfig, paquete: String, n: Notification, titulo: String, mensajes: Array<Parcelable>, prueba: Boolean, hora: Long,
    ) {
        val x = n.extras
        // WhatsApp mete marcas de dirección invisibles y «(3 mensajes)»: sin limpiar, el mismo chat saldría repetido
        val app = etiqueta(paquete)
        val nombre = CasaConfig.nombreLimpio(titulo).ifEmpty { app }
        val clave = "$paquete|$nombre"
        val grupo = x.getBoolean(Notification.EXTRA_IS_GROUP_CONVERSATION)
        val yo = x.getCharSequence(Notification.EXTRA_SELF_DISPLAY_NAME)?.toString()
        accionResponder(n)?.let { acciones[clave] = it }

        val nuevos = ArrayList<Nuevo>()
        var deOtros = 0
        for (p: Parcelable in mensajes) {
            val b = p as? Bundle ?: continue
            val texto = b.getCharSequence("text")?.toString() ?: continue
            val suya = b.getLong("time")
            val t = CasaConfig.horaMensaje(suya, hora)
            val persona = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                BundleCompat.getParcelable(b, "sender_person", Person::class.java)?.name
            } else null
            val quien = (b.getCharSequence("sender") ?: persona)?.toString()
            // sin remitente (o el propio usuario) = lo que ha escrito él
            if (quien == null || quien == yo) continue
            deOtros++
            if (vistos.putIfAbsent("$clave|$suya|$texto", System.currentTimeMillis()) != null) continue
            if (CasaHistorial.esta(this, clave, t, texto)) continue
            nuevos.add(Nuevo(t, quien, texto, CasaImagenes.uriAdjunta(b)))
        }
        // olvidar solo lo viejo: vaciarlo de golpe hacía que los mensajes que repite la notificación volvieran al historial
        if (vistos.size > 600) vistos.entries.removeIf { System.currentTimeMillis() - it.value > OLVIDAR_MS }
        if (deOtros == 0 && !enCharla(clave)) {
            // la app no dice de quién es ningún mensaje (un asistente): vale lo que enseña el aviso
            generica(cfg, paquete, n, titulo)
            return
        }
        if (nuevos.isEmpty()) return

        cfg.chatVisto(clave) // apunta el chat aunque no se pase: así sale en la pantalla
        // todos los mensajes de la app salen del mismo número (el contacto «WhatsApp», «Telegram»…); la respuesta va a la última conversación
        val numero = cfg.chatVisto("@$paquete")
        if (numero.isEmpty()) CasaRegistro.anotar(this, "notificaciones: no quedan números libres para «$app»")
        val motivo = when {
            prueba -> null
            !cfg.chatActivo(clave) -> "la conversación «$nombre» está desactivada en Aplicaciones"
            else -> porQueNo(cfg, clave)
        }
        if (motivo != null) CasaRegistro.anotar(this, "aviso de $app sin pasar: $motivo")
        val pasar = numero.isNotEmpty() && motivo == null
        val transcribir = CasaNotasVoz.activa(this, cfg)
        val imagenes = CasaImagenes.activa(cfg)
        val c = applicationContext
        // lo que lee el coche: el apodo si se le ha puesto (al chat, o a quien escribe en un grupo), si no el nombre
        val nombreCoche = cfg.nombreCoche(paquete, nombre)
        /** Deja el mensaje en la bandeja, lo apunta en su chat (para agruparlo) y en el historial. */
        fun dejar(t: Long, quien: String, cuerpo: String, anotado: String): Boolean {
            val ok = CasaSms.insertar(c, numero, cuerpo) == CasaSms.OK
            if (ok) {
                // la respuesta dictada al número de la app va al último chat que de verdad se ha pasado al coche;
                // un chat desactivado o silenciado que escribe después no debe quedarse con ella
                cfg.ultimaConversacion(paquete, clave)
                CasaChats.anotarEntrante(c, numero, cuerpo, clave)
            }
            CasaHistorial.anadir(c, CasaHistorial.Entrada(t, clave, app, nombre, quien, anotado, grupo, ok))
            return ok
        }
        // una notificación repite los mensajes anteriores: solo los recientes y, de esos, los tres últimos (contando desde el
        // más antiguo, tras reiniciarse la app el mensaje que acababa de llegar se quedaba fuera). El último tiene más margen:
        // sin cobertura (un túnel) o con el móvil dormido llega minutos después de escrito
        val ahora = System.currentTimeMillis()
        val ultimo = nuevos.last()
        val pasan = if (pasar) {
            nuevos.filter { prueba || ahora - it.t < if (it === ultimo) RETRASO_MS else RECIENTE_MS }.takeLast(MAX_POR_AVISO).toSet()
        } else emptySet()
        if (pasar && pasan.isEmpty()) {
            CasaRegistro.anotar(this, "aviso de $app sin pasar: el mensaje tiene más de ${RETRASO_MS / 60_000} min")
        }
        nuevos.forEach { m ->
            val (t, quien, texto) = m
            val va = m in pasan
            val remitente = if (grupo) "$nombreCoche, ${cfg.nombreCoche(paquete, quien)}"
            else cfg.apodo(paquete, nombre).ifEmpty { cfg.nombreCoche(paquete, quien) }
            if (va && !transcribir && CasaNotasVoz.esNotaVoz(paquete, texto)) {
                // sin esto no había forma de saber por qué un audio llega sin transcribir
                CasaRegistro.anotar(c, "audio de WhatsApp: sin transcribir, ${CasaNotasVoz.porQueNo(c, cfg)}")
            }
            if (va && transcribir && CasaNotasVoz.esNotaVoz(paquete, texto)) {
                // nota de voz: se transcribe y el coche recibe el texto (o el aviso original si no se pudo)
                CasaNotasVoz.transcribir(c) { transcrito ->
                    ensureBackgroundThread {
                        val cuerpo = if (transcrito != null) "$remitente (audio): ${recortar(transcrito, 600)}" else "$remitente: $texto"
                        dejar(t, quien, cuerpo, if (transcrito != null) "$texto $transcrito" else texto)
                    }
                }
                return@forEach
            }
            if (va && imagenes && CasaImagenes.esImagen(paquete, texto, m.imagen)) {
                // imagen: se lee su texto en el teléfono; sin texto (o si falla) va el aviso de siempre
                CasaImagenes.leer(c, m.imagen, paquete in CasaNotasVoz.PAQUETES) { leido ->
                    val cuerpo = if (leido != null) {
                        val pie = CasaImagenes.pie(texto)
                        val frase = c.getString(R.string.casa_image_text, leido)
                        "$remitente: " + (if (pie.isNotEmpty()) "${recortar(pie, 200)}. " else "") + frase
                    } else "$remitente: ${recortar(texto, 300)}"
                    dejar(t, quien, cuerpo, if (leido != null) "$texto [$leido]" else texto)
                }
                return@forEach
            }
            if (va) dejar(t, quien, "$remitente: ${recortar(texto, 300)}", texto)
            else CasaHistorial.anadir(c, CasaHistorial.Entrada(t, clave, app, nombre, quien, texto, grupo, false))
        }
    }

    private data class Nuevo(val t: Long, val quien: String, val texto: String, val imagen: android.net.Uri?)

    private fun generica(cfg: CasaConfig, paquete: String, n: Notification, titulo: String) {
        val x = n.extras
        val texto = (x.getCharSequence(Notification.EXTRA_BIG_TEXT) ?: x.getCharSequence(Notification.EXTRA_TEXT))?.toString()?.trim().orEmpty()
        if (titulo.isEmpty() && texto.isEmpty()) return
        // avisos de mantenimiento de la app («Comprobando si hay mensajes nuevos», copia de seguridad…): no son mensajes
        if (AVISOS_INTERNOS.containsMatchIn(texto) || (texto.isEmpty() && AVISOS_INTERNOS.containsMatchIn(titulo))) return
        val app = etiqueta(paquete)
        val clave = "@$paquete"
        // con botón «Responder» (un asistente…) lo que el coche escriba al número de la app vuelve por él
        accionResponder(n)?.let { acciones[clave] = it }
        val ahora = System.currentTimeMillis()
        val huella = "$paquete|$titulo|$texto"
        if (ahora - (genericas[huella] ?: 0) < DEDUPLICAR_MS) return
        genericas[huella] = ahora
        if (genericas.size > 300) genericas.entries.removeIf { ahora - it.value > DEDUPLICAR_MS }
        val numero = cfg.chatVisto(clave)
        val motivo = if (numero.isEmpty()) "no quedan números libres" else porQueNo(cfg, clave)
        if (motivo != null) CasaRegistro.anotar(this, "aviso de $app sin pasar: $motivo")
        // «App: App – hola» → «App: hola»
        val cuerpo = when {
            texto.isEmpty() -> "$app: $titulo"
            titulo.isEmpty() || titulo.equals(app, ignoreCase = true) -> "$app: $texto"
            else -> "$app: $titulo – $texto"
        }
        val corto = if (cuerpo.length > 300) cuerpo.substring(0, 300) + "…" else cuerpo
        val va = motivo == null && CasaSms.insertar(this, numero, corto) == CasaSms.OK
        CasaHistorial.anadir(this, CasaHistorial.Entrada(ahora, clave, app, app, titulo, texto, false, va))
    }

    private fun recortar(texto: String, max: Int) = if (texto.length > max) texto.substring(0, max) + "…" else texto

    private fun accionResponder(n: Notification): Notification.Action? =
        n.actions?.firstOrNull { a -> a.remoteInputs?.isNotEmpty() == true }

    private fun etiqueta(paquete: String): String = etiquetaDe(this, paquete)

    companion object {
        private const val CHARLA_MS = 10 * 60_000L

        /** Chats y apps (clave) a los que se ha escrito y cuándo: sus respuestas pasan aunque no se esté en el coche. */
        private val charlas = java.util.concurrent.ConcurrentHashMap<String, Long>()

        fun charlando(clave: String) {
            charlas[clave] = System.currentTimeMillis()
            // la respuesta puede venir de la conversación concreta o del número de la app
            charlas["@" + clave.removePrefix("@").substringBefore('|')] = System.currentTimeMillis()
        }

        private fun enCharla(clave: String) = System.currentTimeMillis() - (charlas[clave] ?: 0L) < CHARLA_MS

        const val EXTRA_PRUEBA = "es.sergi.mensajescasa.PRUEBA"

        /** La notificación de prueba solo se acepta mientras dure esta ventana (la abre el botón de prueba). */
        @Volatile
        var pruebaHasta = 0L

        private val CATEGORIAS_IGNORADAS = setOf(
            Notification.CATEGORY_TRANSPORT, Notification.CATEGORY_PROGRESS, Notification.CATEGORY_SERVICE,
            Notification.CATEGORY_CALL, Notification.CATEGORY_STATUS
        )
        /** Textos de servicio de WhatsApp y similares (es/ca/en) que llegan como notificación genérica. */
        private val AVISOS_INTERNOS = Regex(
            "^(" +
                "comprobando (si hay )?(mensajes|notificaciones) nuev|buscando mensajes nuev|recuperando mensajes|" +
                "comprovant si hi ha (missatges|notificacions) nou|cercant missatges nous|" +
                "checking for new (messages|notifications)|" +
                "conectando|connectant|connecting|" +
                "(creando|haciendo|fent|creating) (una )?(copia|còpia|backup)|copia de seguridad|còpia de seguretat|backing up|" +
                "enviando (el |un )?mensaje|enviant (el |un )?missatge|sending (a )?message|" +
                "whatsapp web (está|està|is)|" +
                "\\d+ (mensajes|missatges|messages) (nuevos|nous|new)|\\d+ (mensajes|missatges|messages) de \\d+ chats" +
                ")",
            RegexOption.IGNORE_CASE
        )
        private const val MAX_POR_AVISO = 3
        private const val RECIENTE_MS = 120_000L
        private const val RETRASO_MS = 15 * 60_000L
        private const val DEDUPLICAR_MS = 60_000L
        private const val OLVIDAR_MS = 6 * 3600_000L
        private val vistos = ConcurrentHashMap<String, Long>()
        private val genericas = ConcurrentHashMap<String, Long>()

        /**
         * Conversación (`paquete|chat`) o app (`@paquete`) → su acción «Responder» (vale mientras la app no la invalide;
         * si se cierra el proceso, onListenerConnected la rehace con las notificaciones que siguen en la barra).
         */
        private val acciones = ConcurrentHashMap<String, Notification.Action>()

        /** El servicio conectado, para leer las notificaciones que siguen en la barra al responder. */
        @Volatile
        private var instancia: NotificationBridgeService? = null

        /**
         * La acción «Responder» de la notificación que sigue en la barra para [clave]: la de ahora y no la guardada, porque una
         * app puede rehacer el aviso y dejar sin valor el botón de antes (y entonces la respuesta no llega a nadie).
         */
        private fun accionViva(clave: String): Notification.Action? {
            val servicio = instancia ?: return null
            val paquete = clave.removePrefix("@").substringBefore('|')
            val activas = runCatching { servicio.activeNotifications }.getOrNull() ?: return null
            return activas.asSequence()
                .filter { it.packageName == paquete && it.notification.flags and Notification.FLAG_GROUP_SUMMARY == 0 }
                .filter { sbn ->
                    if (clave.startsWith("@")) return@filter true
                    val x = sbn.notification.extras
                    val titulo = (x.getCharSequence(Notification.EXTRA_CONVERSATION_TITLE) ?: x.getCharSequence(Notification.EXTRA_TITLE))
                        ?.toString()?.trim().orEmpty()
                    "$paquete|${CasaConfig.nombreLimpio(titulo)}" == clave
                }
                .sortedByDescending { it.postTime }
                .firstNotNullOfOrNull { servicio.accionResponder(it.notification) }
        }

        fun etiquetaDe(c: Context, paquete: String): String = runCatching {
            val pm = c.packageManager
            pm.getApplicationLabel(pm.getApplicationInfo(paquete, 0)).toString()
        }.getOrDefault(paquete)

        /**
         * Responde a la conversación [clave] (`paquete|chat`) o a la app (`@paquete`, si su última notificación traía
         * «Responder»). Devuelve qué pasó, para el registro y la pantalla.
         */
        fun responder(c: Context, clave: String, texto: String): String {
            val viva = accionViva(clave)
            if (viva != null) acciones[clave] = viva
            val a = viva ?: acciones[clave]
                ?: return if (clave.startsWith("@")) "la app no ha mandado ningún aviso con «Responder» desde que arrancó el móvil: no se envió"
                else "su aviso ya no está: no se envió"
            return try {
                val ris = a.remoteInputs
                val res = Bundle()
                ris.forEach { res.putCharSequence(it.resultKey, texto) }
                val i = Intent()
                RemoteInput.addResultsToIntent(ris, i, res)
                if (android.os.Build.VERSION.SDK_INT >= 28) RemoteInput.setResultsSource(i, RemoteInput.SOURCE_FREE_FORM_INPUT)
                a.actionIntent.send(c, 0, i)
                if (viva != null) "enviado" else "enviado con el botón guardado (el aviso ya no está en la barra)"
            } catch (e: Exception) {
                acciones.remove(clave)
                "falló: $e"
            }
        }
    }
}
