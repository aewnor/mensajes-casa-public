package org.fossify.messages.helpers

import android.content.Context
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.fossify.messages.BuildConfig
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Home Assistant como «Mobile App»: la app se registra (`/api/mobile_app/registrations`), manda eventos y sensores por el
 * webhook que HA le da, y recibe los avisos por el canal push de WebSocket (ver CasaHaService). Sin cifrado Sodium.
 * Lo que no sale por la red se encola (50 como máximo, nada de más de 30 min) y se reintenta; lo que HA rechaza, no.
 */
object CasaHa {
    const val APP_ID = "es.sergi.mensajescasa"
    private const val COLA_MAX = 50
    private const val COLA_VIGENCIA_MS = 30 * 60_000L
    private const val REINTENTO_MS = 60_000L
    private const val TREGUA_MS = 5000L
    private val JSON = "application/json".toMediaType()

    val http: OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(10, TimeUnit.SECONDS).readTimeout(15, TimeUnit.SECONDS).writeTimeout(15, TimeUnit.SECONDS)
        .build()

    class Resultado(val codigo: Int, val cuerpo: String, val error: String? = null) {
        val ok get() = error == null && codigo in 200..299

        /** Puede salir bien más tarde: sin red, HA arrancando o saturado. Un 400 repetido daría siempre lo mismo. */
        val reintentable get() = error != null || codigo >= 500 || codigo == 404 || codigo == 408 || codigo == 429
    }

    /** En qué quedó un envío: ha llegado a HA, espera en la cola o no se va a mandar. */
    enum class Envio { ENVIADO, EN_COLA, RECHAZADO }

    /** Aviso si la URL es `http://` y no parece de la red local. */
    fun avisoUrl(url: String): String? {
        if (!url.startsWith("http://")) return null
        val host = url.removePrefix("http://").substringBefore('/').substringBefore(':')
        val local = host == "localhost" || host.endsWith(".local") || host.endsWith(".lan") || host.endsWith(".home.arpa") ||
            Regex("""^(10\.|192\.168\.|172\.(1[6-9]|2\d|3[01])\.|100\.(6[4-9]|[7-9]\d|1[01]\d|12[0-7])\.|127\.)""").containsMatchIn(host)
        return if (local) null else "http:// fuera de la red local: el token viaja sin cifrar"
    }

    // ---- registro

    private fun post(url: String, json: String, token: String? = null): Resultado = try {
        val rb = Request.Builder().url(url).post(json.toRequestBody(JSON))
        if (token != null) rb.header("Authorization", "Bearer $token")
        http.newCall(rb.build()).execute().use { Resultado(it.code, it.body?.string().orEmpty()) }
    } catch (e: Exception) {
        Resultado(0, "", e.message ?: e.toString())
    }

    private fun datosRegistro(c: Context, cfg: CasaConfig) = JSONObject()
        .put("device_id", cfg.haDeviceId).put("app_id", APP_ID).put("app_name", "Mensajes casa")
        .put("app_version", BuildConfig.VERSION_NAME).put("device_name", cfg.haNombreDispositivo)
        .put("manufacturer", Build.MANUFACTURER).put("model", Build.MODEL)
        .put("os_name", "Android").put("os_version", Build.VERSION.RELEASE)

    /** Registra el dispositivo en HA (bloquea: fuera del hilo principal). Devuelve el mensaje para la pantalla. */
    fun registrar(c: Context): String {
        val cfg = CasaConfig(c)
        if (cfg.haUrl.isEmpty() || cfg.haToken.isEmpty()) return "Error: faltan la URL y el token"
        val j = datosRegistro(c, cfg).put("supports_encryption", false).put("app_data", JSONObject().put("push_websocket_channel", true))
        val r = post(cfg.haUrl + "/api/mobile_app/registrations", j.toString(), cfg.haToken)
        val texto = when {
            r.error != null -> "Error: ${r.error}"
            r.codigo == 404 -> "Error 404: la integración mobile_app no está cargada en HA (¿default_config?)"
            r.codigo == 401 -> "Error 401: el token no vale"
            r.codigo != 201 && r.codigo != 200 -> "Error HTTP ${r.codigo}"
            else -> runCatching {
                val o = JSONObject(r.cuerpo)
                cfg.haWebhookId = o.getString("webhook_id")
                cfg.haCloudhookUrl = o.optString("cloudhook_url").takeIf { it != "null" }.orEmpty()
                cfg.haRemoteUiUrl = o.optString("remote_ui_url").takeIf { it != "null" }.orEmpty()
                cfg.haSecret = o.optString("secret").takeIf { it != "null" }.orEmpty()
                null
            }.getOrElse { "Error: respuesta no válida de HA" }
        }
        if (texto != null) {
            CasaRegistro.anotar(c, "ha: registro fallido: $texto")
            return texto
        }
        CasaRegistro.anotar(c, "ha: registrado como «${cfg.haNombreDispositivo}»")
        registrarSensores(c)
        return "OK: registrado como «${cfg.haNombreDispositivo}». La primera vez puede hacer falta reiniciar HA para que aparezca notify.mobile_app_*"
    }

    /** Si cambian el nombre o la versión. */
    fun actualizarRegistro(c: Context) {
        val cfg = CasaConfig(c)
        if (!cfg.haRegistrado) return
        val d = datosRegistro(c, cfg).apply { remove("device_id"); remove("app_id"); remove("app_name") }
            .put("app_data", JSONObject().put("push_websocket_channel", true))
        enviar(c, "update_registration", d, encolar = false)
    }

    // ---- webhook

    private fun urlsWebhook(cfg: CasaConfig): List<String> {
        val id = cfg.haWebhookId
        return listOfNotNull(
            cfg.haCloudhookUrl.takeIf { it.isNotEmpty() },
            cfg.haRemoteUiUrl.takeIf { it.isNotEmpty() }?.trimEnd('/')?.plus("/api/webhook/$id"),
            cfg.haUrl.takeIf { it.isNotEmpty() }?.plus("/api/webhook/$id")
        )
    }

    /** Un envío al webhook, probando las URLs por orden. 410 = el registro se borró en HA. */
    private fun postWebhook(c: Context, tipo: String, data: Any): Resultado {
        val cfg = CasaConfig(c)
        val cuerpo = JSONObject().put("type", tipo).put("data", data).toString()
        var ultimo = Resultado(0, "", "sin URL")
        for (u in urlsWebhook(cfg)) {
            ultimo = post(u, cuerpo)
            if (!ultimo.reintentable) break
        }
        treguaHasta = if (ultimo.reintentable) SystemClock.elapsedRealtime() + TREGUA_MS else 0L
        if (ultimo.codigo == 410) {
            cfg.haBorrarRegistro()
            CasaRegistro.anotar(c, "ha: el registro se borró en HA (410): hay que registrar de nuevo")
        }
        return ultimo
    }

    /** Tras un fallo de red, lo siguiente va directo a la cola: una respuesta son tres envíos y cada uno esperaría lo suyo. */
    @Volatile
    private var treguaHasta = 0L

    /** Envía una petición al webhook; si falla por la red la deja en la cola. */
    fun enviar(c: Context, tipo: String, data: Any, encolar: Boolean = true): Envio {
        val cfg = CasaConfig(c)
        if (!cfg.haMobileApp || !cfg.haRegistrado) return Envio.RECHAZADO
        // lo encolado sale antes: si no, un estado viejo de la cola pisaría al nuevo en HA
        if (encolar && pendientes(c) > 0 && (SystemClock.elapsedRealtime() < treguaHasta || !vaciarCola(c))) {
            cola(c, tipo, data)
            return Envio.EN_COLA
        }
        val r = postWebhook(c, tipo, data)
        if (r.ok) return Envio.ENVIADO
        val enCola = encolar && r.reintentable
        if (enCola) cola(c, tipo, data)
        CasaRegistro.anotar(c, "ha: $tipo no enviado (" + (r.error ?: "HTTP ${r.codigo}") + ")" + if (enCola) ", en cola" else "")
        return if (enCola) Envio.EN_COLA else Envio.RECHAZADO
    }

    fun evento(c: Context, tipoEvento: String, datos: JSONObject): Envio =
        enviar(c, "fire_event", JSONObject().put("event_type", tipoEvento).put("event_data", datos))

    // ---- sensores

    private class Sensor(val tipo: String, val id: String, val nombre: String, val icono: String)

    private val SENSORES = listOf(
        Sensor("sensor", "ultima_respuesta", "Última respuesta", "mdi:message-reply-text"),
        Sensor("sensor", "ultimo_comando", "Último comando", "mdi:console-line"),
        Sensor("sensor", "pregunta_pendiente", "Pregunta pendiente", "mdi:help-circle"),
        Sensor("binary_sensor", "en_el_coche", "En el coche", "mdi:car"),
        Sensor("binary_sensor", "conexion_push", "Conexión push", "mdi:lan-connect")
    )

    /** Crea las entidades (register_sensor); volver a registrar una existente solo las actualiza. */
    fun registrarSensores(c: Context) {
        val cfg = CasaConfig(c)
        for (s in SENSORES) {
            val estado: Any = if (s.tipo == "binary_sensor") false else ""
            val d = JSONObject().put("type", s.tipo).put("unique_id", s.id).put("name", s.nombre).put("icon", s.icono)
                .put("state", estado).put("attributes", JSONObject())
            enviar(c, "register_sensor", d)
        }
        actualizarCoche(c)
        cfg.ultimoAviso("ha: sensores registrados")
    }

    private fun estado(c: Context, id: String, tipo: String, estado: Any, atributos: JSONObject = JSONObject(), encolar: Boolean = true) {
        val d = JSONArray().put(
            JSONObject().put("type", tipo).put("unique_id", id).put("state", estado).put("attributes", atributos)
        )
        enviar(c, "update_sensor_states", d, encolar)
    }

    /** Estados que cambian solos: no se encolan (uno viejo reenviado más tarde diría lo contrario de lo que pasa). */
    fun actualizarCoche(c: Context) {
        val cfg = CasaConfig(c)
        estado(c, "en_el_coche", "binary_sensor", CasaBluetooth.conectado(c, cfg), encolar = false)
    }

    fun actualizarPush(c: Context, conectado: Boolean) {
        estado(c, "conexion_push", "binary_sensor", conectado, encolar = false)
    }

    fun preguntaPendiente(c: Context, id: String) {
        estado(c, "pregunta_pendiente", "sensor", id, JSONObject().put("id", id))
    }

    // ---- lo que ve HA de las respuestas y comandos del coche

    private fun ahora() = System.currentTimeMillis() / 1000

    fun respuesta(c: Context, id: String, de: String, texto: String): Envio {
        val d = JSONObject().put("id", id).put("de", de).put("texto", texto).put("ts", ahora())
        val r = evento(c, "mensajes_casa_respuesta", d)
        estado(c, "ultima_respuesta", "sensor", texto.take(255), d)
        preguntaPendiente(c, "")
        return r
    }

    fun comando(c: Context, id: String, contacto: String, de: String, texto: String): Envio {
        val d = JSONObject().put("id", id).put("contacto", contacto).put("de", de).put("texto", texto).put("ts", ahora())
        val r = evento(c, "mensajes_casa_comando", d)
        estado(c, "ultimo_comando", "sensor", texto.take(255), d)
        return r
    }

    // ---- Assist: la frase la entiende Home Assistant («encender calefacción») y contesta

    /** Lo que contesta Assist: [texto] para leer en el coche; [ok] = HA lo ha hecho o ha respondido a la pregunta. */
    class Assist(val ok: Boolean, val texto: String, val tipo: String = "", val conversacion: String = "")

    /** Más margen que el resto: un agente con un modelo de lenguaje puede tardar en contestar. */
    private val httpAssist: OkHttpClient by lazy { http.newBuilder().readTimeout(40, TimeUnit.SECONDS).build() }

    /**
     * Pasa [texto] a `/api/conversation/process` con el token de larga duración, por la URL de HA y, si no responde, por la
     * remota. No se encola: una orden como «abre el garaje» no debe ejecutarse media hora tarde. Bloquea: fuera del hilo
     * principal. [conversacion] es el id de la conversación anterior (para «y apágala»), o vacío.
     */
    fun assist(c: Context, texto: String, agente: String, conversacion: String): Assist {
        val cfg = CasaConfig(c)
        val token = cfg.haToken
        if (cfg.haUrl.isEmpty() || token.isEmpty()) return Assist(false, "Falta la URL o el token de Home Assistant en la app")
        val cuerpo = JSONObject().put("text", texto)
        if (agente.isNotBlank()) cuerpo.put("agent_id", agente.trim())
        if (conversacion.isNotEmpty()) cuerpo.put("conversation_id", conversacion)
        val urls = listOfNotNull(cfg.haUrl, cfg.haRemoteUiUrl.takeIf { it.isNotEmpty() }?.trimEnd('/')).distinct()
        var fallo = "sin URL"
        for (u in urls) {
            val r = try {
                val req = Request.Builder().url("$u/api/conversation/process").header("Authorization", "Bearer $token")
                    .post(cuerpo.toString().toRequestBody(JSON)).build()
                httpAssist.newCall(req).execute().use { Resultado(it.code, it.body?.string().orEmpty()) }
            } catch (e: Exception) {
                Resultado(0, "", e.message ?: e.toString())
            }
            when {
                r.error != null || r.codigo >= 500 || r.codigo == 404 -> {
                    fallo = r.error ?: "HTTP ${r.codigo}"
                    continue
                }
                r.codigo == 401 -> return Assist(false, "Home Assistant no acepta el token (401)")
                !r.ok -> return Assist(false, "Home Assistant ha respondido con un error (HTTP ${r.codigo})")
            }
            return leerAssist(r.cuerpo)
        }
        CasaRegistro.anotar(c, "ha: assist sin respuesta ($fallo)")
        return Assist(false, "No he podido hablar con Home Assistant ($fallo)")
    }

    /** Lee la respuesta de Assist. Separado para poder probarlo sin red. */
    fun leerAssist(json: String): Assist = runCatching {
        val o = JSONObject(json)
        val r = o.getJSONObject("response")
        val tipo = r.optString("response_type")
        val dicho = r.optJSONObject("speech")?.optJSONObject("plain")?.optString("speech").orEmpty().trim()
        val texto = dicho.ifEmpty { if (tipo == "error") "Home Assistant no lo ha entendido" else "Hecho" }
        Assist(tipo != "error", texto, tipo, o.optString("conversation_id").takeIf { it != "null" }.orEmpty())
    }.getOrElse { Assist(false, "Respuesta no válida de Home Assistant") }

    /** Para HA: el último comando con lo que contestó Assist (en el sensor, sin disparar el evento de los comandos). */
    fun comandoAssist(c: Context, id: String, contacto: String, de: String, texto: String, a: Assist) {
        if (!CasaConfig(c).haMobileApp || !CasaConfig(c).haRegistrado) return
        val d = JSONObject().put("id", id).put("contacto", contacto).put("de", de).put("texto", texto).put("ts", ahora())
            .put("assist", true).put("respuesta", a.texto).put("resultado", a.tipo)
        estado(c, "ultimo_comando", "sensor", texto.take(255), d, encolar = false)
    }

    fun prueba(c: Context, origen: String): Boolean =
        evento(c, "mensajes_casa_test", JSONObject().put("ts", ahora()).put("origen", origen)) == Envio.ENVIADO

    // ---- cola de envíos pendientes

    private fun ficheroCola(c: Context) = File(c.applicationContext.filesDir, "casa_ha_cola.json")

    @Synchronized
    private fun leerCola(c: Context): MutableList<JSONObject> {
        val a = runCatching { JSONArray(ficheroCola(c).readText()) }.getOrDefault(JSONArray())
        val limite = System.currentTimeMillis() - COLA_VIGENCIA_MS
        return (0 until a.length()).mapNotNull { a.optJSONObject(it) }.filter { it.optLong("t") > limite && it.has("data") }.toMutableList()
    }

    @Synchronized
    private fun guardarCola(c: Context, l: List<JSONObject>) {
        val a = JSONArray()
        l.takeLast(COLA_MAX).forEach { a.put(it) }
        runCatching { ficheroCola(c).cambiarPor(c, a.toString()) }
    }

    @Synchronized
    private fun cola(c: Context, tipo: String, data: Any) {
        guardarCola(c, leerCola(c).apply { add(JSONObject().put("tipo", tipo).put("data", data).put("t", System.currentTimeMillis())) })
        reintentarLuego(c)
    }

    @Synchronized
    private fun quitarDeCola(c: Context, e: JSONObject) {
        val l = leerCola(c)
        val i = l.indexOfFirst { it.toString() == e.toString() }
        if (i >= 0) l.removeAt(i)
        guardarCola(c, l)
    }

    private val reintento = AtomicBoolean(false)

    /** Si solo falló el webhook y el canal push sigue abierto, nadie más vaciaría la cola: se prueba cada minuto. */
    private fun reintentarLuego(c: Context) {
        if (!reintento.compareAndSet(false, true)) return
        val app = c.applicationContext
        Handler(Looper.getMainLooper()).postDelayed({
            reintento.set(false)
            CasaHilos.ha.lanzar(app) { if (!vaciarCola(app) && CasaConfig(app).haRegistrado) reintentarLuego(app) }
        }, REINTENTO_MS)
    }

    fun pendientes(c: Context): Int = leerCola(c).size

    private val vaciando = Any()

    /**
     * Reintenta lo encolado, por orden; se para si no hay red y salta lo que HA rechaza (se quedaba delante de todo lo demás
     * hasta caducar). Tiene su propio cerrojo: con el del fichero cogido, la pantalla «Casa» se congelaba durante la petición.
     */
    fun vaciarCola(c: Context): Boolean = synchronized(vaciando) {
        var enviados = 0
        while (true) {
            val e = leerCola(c).firstOrNull() ?: break
            val cfg = CasaConfig(c)
            if (!cfg.haMobileApp || !cfg.haRegistrado) return@synchronized false
            val r = postWebhook(c, e.optString("tipo"), e.get("data"))
            if (r.reintentable || r.codigo == 410) return@synchronized false
            if (r.ok) enviados++ else CasaRegistro.anotar(c, "ha: ${e.optString("tipo")} de la cola rechazado (HTTP ${r.codigo})")
            quitarDeCola(c, e)
        }
        if (enviados > 0) CasaRegistro.anotar(c, "ha: cola enviada")
        true
    }
}
