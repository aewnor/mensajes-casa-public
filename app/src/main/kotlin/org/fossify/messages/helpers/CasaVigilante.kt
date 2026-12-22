package org.fossify.messages.helpers

import android.app.BroadcastOptions
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.database.ContentObserver
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.provider.Telephony
import org.fossify.messages.services.NotificationBridgeService

/**
 * Lo que dicta el Tesla: escribe su mensaje en la bandeja de SMS (perfil MAP) y esta app, que es la de SMS predeterminada, lo
 * ve. Si va a un número de chat de WhatsApp, se envía a ese chat; si no, y hay una pregunta pendiente (menos de 30 min) y un
 * webhook, la respuesta va a Home Assistant con el id de la pregunta (una sola respuesta por pregunta).
 */
object CasaVigilante {
    private const val PREFS = "casa"
    private const val VALIDEZ_MS = 30 * 60_000L
    private const val ENVIADO_HA = "enviado a Home Assistant"
    private const val SIN_REGISTRO = "sin registro en Home Assistant: no se envió"
    private val SALIENTES = setOf(
        Telephony.Sms.MESSAGE_TYPE_SENT, Telephony.Sms.MESSAGE_TYPE_OUTBOX, Telephony.Sms.MESSAGE_TYPE_FAILED, Telephony.Sms.MESSAGE_TYPE_QUEUED
    )
    private var hilo: HandlerThread? = null
    @Volatile
    private var observador: ContentObserver? = null

    private fun prefs(c: Context) = c.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    /** Guarda la pregunta que espera respuesta y quién la hizo: solo vale lo que se le responda a ese remitente. */
    fun guardarPregunta(c: Context, id: String, de: String) {
        prefs(c).edit().putString("id", id).putString("de", de).putLong("hora", System.currentTimeMillis()).apply()
        CasaHilos.ha.lanzar(c) { CasaHa.preguntaPendiente(c, id) }
    }

    @Synchronized
    fun iniciar(c: Context) {
        if (observador != null) return
        val app = c.applicationContext
        val h = hilo ?: HandlerThread("casa-vigilante").also { it.start() }
        hilo = h
        val manejador = Handler(h.looper)
        val o = object : ContentObserver(manejador) {
            override fun onChange(selfChange: Boolean, uri: Uri?) {
                revisar(app)
            }
        }
        // si falla (sin permiso todavía), se vuelve a intentar con el siguiente SMS
        runCatching { app.contentResolver.registerContentObserver(Telephony.Sms.CONTENT_URI, true, o) }.onSuccess {
            observador = o
            // lo que se dictó con la app parada, y el punto de partida la primera vez
            manejador.post { revisar(app) }
        }
    }

    /** La última fila de la bandeja (0 si está vacía), o null si no se puede leer. */
    private fun ultimaFila(c: Context): Long? =
        runCatching {
            c.contentResolver.query(Telephony.Sms.CONTENT_URI, arrayOf(Telephony.Sms._ID), null, null, "_id DESC LIMIT 1")
                ?.use { if (it.moveToFirst()) it.getLong(0) else 0L }
        }.getOrNull()

    /** Reparte lo nuevo que haya en la bandeja. Los envíos van en [CasaHilos]: aquí no se espera a la red. */
    fun revisar(c: Context) {
        nuevos(c).forEach { (id, de, texto) ->
            runCatching { saliente(c, id, de, texto) }
                .onFailure { CasaRegistro.anotar(c, "respuesta del coche: error interno (${it.javaClass.simpleName})") }
        }
        marcarEnviados(c)
    }

    /** Lo escrito desde la última vez (fila, número y texto); cada fila sale una sola vez. */
    @Synchronized
    private fun nuevos(c: Context): List<Triple<Long, String, String>> {
        val p = prefs(c)
        val ultima = ultimaFila(c) ?: return emptyList()
        // punto de partida: lo guardado, o la última fila la primera vez. También si se ha borrado lo último: Android puede
        // volver a dar ese número de fila, y lo siguiente que se dictara no se vería
        val desde = p.getLong("desde", -1).let { if (it !in 0..ultima) ultima else it }
        val viejos = System.currentTimeMillis() - VALIDEZ_MS
        val salientes = ArrayList<Triple<Long, String, String>>()
        var caducados = 0
        var max = desde
        runCatching {
            c.contentResolver.query(
                Telephony.Sms.CONTENT_URI,
                arrayOf(Telephony.Sms._ID, Telephony.Sms.TYPE, Telephony.Sms.ADDRESS, Telephony.Sms.BODY, Telephony.Sms.DATE),
                "_id > ?", arrayOf(desde.toString()), "_id ASC"
            )?.use {
                while (it.moveToNext()) {
                    max = maxOf(max, it.getLong(0))
                    val texto = it.getString(3)?.trim().orEmpty()
                    // los borradores no son mensajes: escribir a medias en un chat no debe mandar nada
                    if (it.getInt(1) !in SALIENTES || texto.isEmpty()) continue
                    val de = it.getString(2).orEmpty()
                    // de hace rato (la app estaba parada) o de una copia restaurada: ya no toca mandarlo
                    if (it.getLong(4) in 1 until viejos) {
                        if (CasaConfig.esFicticio(de)) caducados++
                    } else {
                        salientes.add(Triple(it.getLong(0), de, texto))
                    }
                }
            }
        }
        if (max != p.getLong("desde", -1)) p.edit().putLong("desde", max).apply()
        if (caducados > 0) CasaRegistro.anotar(c, "respuesta del coche: $caducados de hace más de 30 min, no se envían")
        return salientes
    }

    /**
     * Lo que el coche escribe a un número ficticio no sale por la red, así que Android lo da por fallido («no enviado, toca para
     * volver a intentarlo»): se deja como enviado. El stack Bluetooth puede marcarlo como fallido después de que se vea la fila,
     * por eso se mira en cada cambio de la bandeja.
     */
    private fun marcarEnviados(c: Context) {
        runCatching {
            val v = android.content.ContentValues().apply { put(Telephony.Sms.TYPE, Telephony.Sms.MESSAGE_TYPE_SENT) }
            c.contentResolver.update(
                Telephony.Sms.CONTENT_URI, v,
                // termina en 900000 + tres cifras: «%900000%» también cogía móviles reales como 690 000 012
                "${Telephony.Sms.ADDRESS} LIKE ? AND ${Telephony.Sms.TYPE} IN (?, ?, ?)",
                arrayOf("%900000___", Telephony.Sms.MESSAGE_TYPE_FAILED.toString(), Telephony.Sms.MESSAGE_TYPE_OUTBOX.toString(),
                    Telephony.Sms.MESSAGE_TYPE_QUEUED.toString())
            )
        }
    }

    /** Lo que escribe el coche: a un chat de WhatsApp si el número es de uno, y si no al webhook. */
    private fun saliente(c: Context, id: Long, de: String, texto: String) {
        val cfg = CasaConfig(c)
        var chat = cfg.chatDe(de)
        chat?.let { NotificationBridgeService.charlando(it) }
        // sin esto no se sabía si la respuesta del coche había llegado a la app (solo el destino, nunca el texto)
        if (chat == null && CasaConfig.esFicticio(de) && cfg.contactoDe(de) == null) {
            CasaRegistro.anotar(c, "respuesta del coche a un número de la app que no es de ningún chat: no se envió")
        }
        if (chat != null && chat.startsWith("@")) {
            // número de una app: la respuesta va al chat elegido en el móvil (escrita dentro de ese chat) o a la última
            // conversación que escribió; si no tiene chats (un asistente…), directamente a la app
            val ultima = CasaChats.tomarPendiente(chat.substring(1)) ?: cfg.ultimaConversacion(chat.substring(1))
            CasaRegistro.anotar(
                c, "respuesta del coche a ${NotificationBridgeService.etiquetaDe(c, chat.substring(1))}: va a " +
                    (ultima?.let { "«${it.substringAfter('|')}»" } ?: "la propia app (no hay ningún chat reciente)")
            )
            if (ultima == null) {
                aApp(c, cfg, de, chat.substring(1), texto.replaceFirstChar { it.uppercase() })
                return
            }
            chat = ultima
        }
        if (chat != null) {
            val destino = chat
            // para enseñarla luego dentro de su chat
            CasaChats.anotarSaliente(c, id, destino)
            val t = texto.replaceFirstChar { it.uppercase() }
            CasaHilos.chats.lanzar(c) {
                val r = NotificationBridgeService.responder(c, destino, t)
                val nombre = destino.substringAfter('|')
                cfg.ultimoAviso("respuesta a «$nombre»: $r")
                if (!r.startsWith("enviado")) avisarFallo(c, de, destino, cfg.nombreCoche(destino.substringBefore('|'), nombre))
            }
            return
        }
        // 2) contacto de comando: va a HA con su id, sin tocar la pregunta pendiente
        cfg.contactoDe(de)?.let { k ->
            val t = (k.prefijo + " " + texto).trim()
            if (k.assist) {
                CasaHilos.assist.lanzar(c) { aAssist(c, cfg, k, de, t) }
                return
            }
            CasaHilos.ha.lanzar(c) {
                val r = enviarComando(c, k, de, t)
                // sin el texto dictado: puede ser privado, y ya se ve en la conversación
                cfg.ultimoAviso("comando para ${k.nombre} (id ${k.id}): $r")
                // «Enviado» solo si lo está; si ha fallado se dice siempre, como con Assist
                if (r == ENVIADO_HA) {
                    if (k.respuesta) CasaSms.insertar(c, k.numero, "Enviado")
                } else CasaSms.insertar(c, k.numero, r.replaceFirstChar { it.uppercase() })
            }
            return
        }
        // 3) respuesta a la pregunta pendiente
        val p = prefs(c)
        val id = p.getString("id", "").orEmpty()
        if (id.isEmpty() || System.currentTimeMillis() - p.getLong("hora", 0) > VALIDEZ_MS) return
        // un SMS normal a otra persona no es la respuesta (antes cualquier SMS enviado en esos 30 min se iba a HA)
        val pregunta = p.getString("de", "").orEmpty()
        if (!mismoRemitente(pregunta, de)) return
        p.edit().putString("id", "").apply() // una respuesta por pregunta
        CasaHilos.ha.lanzar(c) {
            val r = enviarRespuesta(c, id, de, texto)
            if (r != ENVIADO_HA) CasaSms.insertar(c, pregunta.ifEmpty { cfg.remitente }, r.replaceFirstChar { it.uppercase() })
        }
    }

    /** La respuesta no ha salido: se dice con un SMS del mismo número, porque en el coche no se ve el registro. */
    private fun avisarFallo(c: Context, de: String, clave: String, nombre: String) {
        val cuerpo = "No se ha enviado tu respuesta a $nombre"
        if (CasaSms.insertar(c, de, cuerpo) == CasaSms.OK) CasaChats.anotarEntrante(c, de, cuerpo, clave)
    }

    /**
     * SMS al número de una app sin chats: se le pasa con el broadcast ordenado «<paquete>.COCHE_SMS» (extra «texto»), con la
     * identidad de esta app para que la otra pueda comprobar quién lo manda, y ella contesta con una notificación que vuelve
     * como SMS. Si no lo atiende (resultado distinto de 1, o Android < 14), por el «Responder» de su última notificación.
     */
    private fun aApp(c: Context, cfg: CasaConfig, de: String, paquete: String, t: String) {
        val nombre = NotificationBridgeService.etiquetaDe(c, paquete)
        val porAviso = {
            CasaHilos.chats.lanzar(c) {
                val r = NotificationBridgeService.responder(c, "@$paquete", t)
                cfg.ultimoAviso("a $nombre (por su aviso): $r")
                if (!r.startsWith("enviado")) avisarFallo(c, de, "@$paquete", nombre)
            }
        }
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            porAviso()
            return
        }
        val i = Intent("$paquete.COCHE_SMS").setPackage(paquete).putExtra("texto", t)
        val opciones = BroadcastOptions.makeBasic().setShareIdentityEnabled(true).toBundle()
        c.sendOrderedBroadcast(i, null, opciones, object : BroadcastReceiver() {
            override fun onReceive(ctx: Context, r: Intent) {
                if (resultCode == 1) cfg.ultimoAviso("a $nombre: entregado") else porAviso()
            }
        }, null, 0, null, null)
    }

    /**
     * ¿Va a quien hizo la pregunta? Lo que se descarta es un SMS a un número de teléfono de verdad que no es el de la pregunta;
     * a un remitente de texto («Casa») o sin dirección se acepta, porque no se sabe cómo lo apunta el coche.
     */
    private fun mismoRemitente(pregunta: String, de: String): Boolean {
        val b = CasaConfig.digitos(de)
        if (b.length < 6) return true
        return CasaConfig.digitos(pregunta) == b
    }

    /** La respuesta a una pregunta va a HA como «Mobile App» (evento + sensor) o, en modo heredado, al webhook https. */
    fun enviarRespuesta(c: Context, id: String, de: String, texto: String): String {
        val cfg = CasaConfig(c)
        val resultado = if (cfg.haMobileApp && cfg.haRegistrado) enPalabras(CasaHa.respuesta(c, id, de, texto)) else SIN_REGISTRO
        cfg.ultimoAviso("respuesta (id $id): $resultado")
        return resultado
    }

    /** En qué quedó el envío, como lo lee el coche. */
    private fun enPalabras(r: CasaHa.Envio): String = when (r) {
        CasaHa.Envio.ENVIADO -> ENVIADO_HA
        CasaHa.Envio.EN_COLA -> "sin conexión con Home Assistant: queda en cola"
        CasaHa.Envio.RECHAZADO -> "Home Assistant no lo ha aceptado: no se envió"
    }

    /** Un comando dictado a un contacto de comando. */
    fun enviarComando(c: Context, k: CasaConfig.Contacto, de: String, texto: String): String {
        val cfg = CasaConfig(c)
        return if (cfg.haMobileApp && cfg.haRegistrado) enPalabras(CasaHa.comando(c, k.id, k.nombre, de, texto)) else SIN_REGISTRO
    }

    /** Una conversación de Assist sigue viva este tiempo: «enciende la luz del salón» y luego «y apágala». */
    private const val CONVERSACION_MS = 5 * 60_000L

    /**
     * Contacto con Assist: la frase va a Home Assistant, que la entiende y la ejecuta, y su respuesta («He encendido la
     * calefacción») vuelve como SMS del contacto, que el coche lee. Si no hay respuesta de HA, también se avisa por SMS.
     */
    private fun aAssist(c: Context, cfg: CasaConfig, k: CasaConfig.Contacto, de: String, t: String) {
        val p = prefs(c)
        val clave = "assist_" + CasaConfig.digitos(k.numero)
        val previa = p.getString(clave, "").orEmpty().takeIf {
            System.currentTimeMillis() - p.getLong(clave + "_hora", 0) < CONVERSACION_MS
        }.orEmpty()
        val a = CasaHa.assist(c, t, k.agente, previa)
        if (a.conversacion.isNotEmpty()) p.edit().putString(clave, a.conversacion).putLong(clave + "_hora", System.currentTimeMillis()).apply()
        // en el registro, solo el resultado: la frase y lo que contesta HA pueden ser privados
        cfg.ultimoAviso("assist para ${k.nombre}: " + if (a.ok) "hecho (${a.tipo.ifEmpty { "sin tipo" }})" else "no se hizo")
        CasaHa.comandoAssist(c, k.id, k.nombre, de, t, a)
        if (k.respuesta || !a.ok) CasaSms.insertar(c, k.numero, a.texto)
    }
}
