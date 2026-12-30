package org.fossify.messages.helpers

import android.annotation.SuppressLint
import android.content.Context
import android.content.SharedPreferences
import org.json.JSONObject
import java.security.SecureRandom
import java.util.Locale

/**
 * Ajustes de la parte «casa» (WhatsApp como SMS y mensajes desde Home Assistant). Aparte de los de Fossify para no mezclarlos.
 *
 * `CasaConfig(contexto)` da siempre la misma: los `@Synchronized` son de cada objeto, y con uno nuevo en cada sitio dos avisos
 * a la vez podían leer la misma lista de chats y perder uno, o darles el mismo número.
 */
class CasaConfig private constructor(private val ctx: Context, private val p: SharedPreferences) {

    /** Interruptor general: pasar a SMS las notificaciones de las apps y chats activados. */
    var puente: Boolean
        get() = p.getBoolean("whatsapp", false)
        set(v) = p.edit().putBoolean("whatsapp", v).apply()

    /**
     * Carpeta de notas de voz de WhatsApp (URI del árbol con permiso de lectura concedido por el usuario). Si hay una, los
     * audios de WhatsApp se transcriben y el coche recibe el texto. Vacío = desactivado.
     */
    var notasVozCarpeta: String
        get() = p.getString("notas_voz_carpeta", "").orEmpty()
        set(v) = p.edit().putString("notas_voz_carpeta", v).apply()

    /** Idioma de los audios para el reconocedor de voz propio (ver [CasaVosk]): «es» o «ca». */
    var vozIdioma: String
        get() = p.getString("voz_idioma", null)?.takeIf { it in CasaVosk.idiomas() } ?: CasaVosk.idiomaPorDefecto()
        set(v) = p.edit().putString("voz_idioma", v).apply()

    /**
     * Carpeta de imágenes de WhatsApp (URI del árbol con permiso de lectura). Si hay una, el texto de las imágenes que llegan
     * se lee en el teléfono y el coche lo recibe. Vacío = desactivado.
     */
    var imagenesCarpeta: String
        get() = p.getString("imagenes_carpeta", "").orEmpty()
        set(v) = p.edit().putString("imagenes_carpeta", v).apply()

    /** Las apps nuevas nacen activadas (por defecto no). */
    var appsNuevasActivadas: Boolean
        get() = p.getBoolean("apps_nuevas", false)
        set(v) = p.edit().putBoolean("apps_nuevas", v).apply()

    // ---- apps: cuáles pasan a SMS y cuáles han emitido notificaciones de chat

    private fun appsJson(): JSONObject = runCatching { JSONObject(p.getString("apps", "{}")) }.getOrDefault(JSONObject())

    @Synchronized
    fun appActiva(paquete: String): Boolean = appsJson().optBoolean(paquete, false)

    @Synchronized
    fun appActiva(paquete: String, on: Boolean) {
        p.edit().putString("apps", appsJson().put(paquete, on).toString()).apply()
    }

    private fun appsConocidas(): Set<String> =
        runCatching { org.json.JSONArray(p.getString("apps_vistas", "[]")).let { a -> (0 until a.length()).map { a.getString(it) }.toSet() } }
            .getOrDefault(emptySet())

    /** Paquetes que ya han emitido notificaciones (de chat o no), en el orden en que se vieron. */
    @Synchronized
    fun appsVistas(): List<String> = appsConocidas().toList()

    /** Apunta que esta app ha emitido una notificación; si es nueva y se activan las nuevas, queda activada. Devuelve si es nueva. */
    @Synchronized
    fun appVista(paquete: String): Boolean {
        val vistas = appsConocidas()
        if (paquete in vistas) return false
        if (appsNuevasActivadas && !appsJson().has(paquete)) appActiva(paquete, true)
        p.edit().putString("apps_vistas", org.json.JSONArray((vistas + paquete).toList()).toString()).apply()
        return true
    }

    /** Antes solo había WhatsApp y los chats se llamaban por su nombre: pasa a `paquete|chat` sin perder los activados. */
    @Synchronized
    fun migrar() {
        if (p.getBoolean("migrado_apps", false)) return
        val viejo = chatsJson()
        val nuevo = JSONObject()
        viejo.keys().forEach { k -> nuevo.put(if (k.contains('|') || k.startsWith("@")) k else "com.whatsapp|$k", viejo.get(k)) }
        val e = p.edit().putString("chats", nuevo.toString()).putBoolean("migrado_apps", true)
        if (viejo.length() > 0 || p.getBoolean("whatsapp", false)) {
            e.putString("apps", appsJson().put("com.whatsapp", true).put("com.whatsapp.w4b", true).toString())
            e.putString("apps_vistas", org.json.JSONArray(listOf("com.whatsapp")).toString())
        }
        e.apply()
    }

    /**
     * Junta las conversaciones repetidas: el mismo chat apuntado con caracteres invisibles o con «(3 mensajes)» al final.
     * Se queda la primera clave (la de número más bajo) y se activa si alguna lo estaba.
     */
    @Synchronized
    fun juntarRepetidos() {
        val o = chatsJson()
        val porNombre = o.keys().asSequence().filter { !it.startsWith("@") }
            .groupBy { it.substringBefore('|') + "|" + nombreLimpio(it.substringAfter('|')).lowercase() }
        var cambios = false
        porNombre.values.filter { it.size > 1 || nombreLimpio(it[0].substringAfter('|')) != it[0].substringAfter('|') }.forEach { claves ->
            val orden = claves.sortedBy { o.getJSONObject(it).optInt("n") }
            val base = o.getJSONObject(orden[0])
            val on = claves.any { o.getJSONObject(it).optBoolean("on") }
            if (claves.any { o.getJSONObject(it).optBoolean("elegido") }) base.put("elegido", true)
            claves.forEach { o.remove(it) }
            val limpia = orden[0].substringBefore('|') + "|" + nombreLimpio(orden[0].substringAfter('|'))
            o.put(limpia, base.put("on", on))
            cambios = true
        }
        if (cambios) p.edit().putString("chats", o.toString()).apply()
    }

    /** Los chats que aparezcan por primera vez nacen activados. */
    var chatsNuevosActivados: Boolean
        get() = p.getBoolean("chats_nuevos", false)
        set(v) = p.edit().putBoolean("chats_nuevos", v).apply()

    /** Pasar los mensajes solo mientras el móvil está conectado por Bluetooth al coche. */
    var soloEnCoche: Boolean
        get() = p.getBoolean("solo_coche", false)
        set(v) = p.edit().putBoolean("solo_coche", v).apply()

    /** Al conectar el coche, notificación con el botón «Silenciar». */
    var avisoCoche: Boolean
        get() = p.getBoolean("aviso_coche", true)
        set(v) = p.edit().putBoolean("aviso_coche", v).apply()

    /** Buscar e instalar sola las versiones nuevas publicadas en el repositorio público. */
    var actualizarSola: Boolean
        get() = p.getBoolean("actualizar_sola", false)
        set(v) = p.edit().putBoolean("actualizar_sola", v).apply()

    /** Última comprobación de versiones nuevas (ms). */
    var actualizacionUltima: Long
        get() = p.getLong("actualizacion_ultima", 0L)
        set(v) = p.edit().putLong("actualizacion_ultima", v).apply()

    /** Texto del último resultado de la actualización automática, para la pantalla de ajustes. */
    var actualizacionEstado: String
        get() = p.getString("actualizacion_estado", "").orEmpty()
        set(v) = p.edit().putString("actualizacion_estado", v).apply()

    /** Versión descargada y comprobada que espera a instalarse (p. ej. hasta que se desconecte el coche). */
    var actualizacionPendiente: String
        get() = p.getString("actualizacion_pendiente", "").orEmpty()
        set(v) = p.edit().putString("actualizacion_pendiente", v).apply()

    /** Última release que se descargó y no pasó la comprobación: no se vuelve a bajar sola. */
    var actualizacionDescartada: String
        get() = p.getString("actualizacion_descartada", "").orEmpty()
        set(v) = p.edit().putString("actualizacion_descartada", v).apply()

    /** Silenciado hasta la próxima conexión del coche: no se pasan mensajes. */
    var silenciado: Boolean
        get() = p.getBoolean("silenciado", false)
        set(v) = p.edit().putBoolean("silenciado", v).apply()

    /** Ajuste antiguo: parte del nombre del Bluetooth del coche. Hoy se eligen dispositivos; esto solo vale mientras no se elija ninguno. */
    var bluetoothCoche: String
        get() = p.getString("bluetooth_coche", "").orEmpty()
        set(v) = p.edit().putString("bluetooth_coche", v.trim()).apply()

    /** Dispositivos Bluetooth elegidos (dirección MAC y nombre). */
    @Synchronized
    fun bluetoothDispositivos(): List<CasaBluetooth.Dispositivo> {
        val a = runCatching { org.json.JSONArray(p.getString("bluetooth_lista", "[]")) }.getOrDefault(org.json.JSONArray())
        return (0 until a.length()).mapNotNull { a.optJSONObject(it) }.map { CasaBluetooth.Dispositivo(it.optString("mac"), it.optString("nombre")) }
    }

    @Synchronized
    fun bluetoothDispositivos(l: List<CasaBluetooth.Dispositivo>) {
        val a = org.json.JSONArray()
        l.forEach { a.put(JSONObject().put("mac", it.mac).put("nombre", it.nombre)) }
        p.edit().putString("bluetooth_lista", a.toString()).apply()
    }

    /** Remitente de los mensajes de Home Assistant cuando no indican otro. */
    var remitente: String
        get() = p.getString("remitente", "").orEmpty().ifEmpty { "Casa" }
        set(v) = p.edit().putString("remitente", v.trim()).apply()

    /** Clave que deben llevar los avisos externos (Home Assistant); se genera sola la primera vez. */
    val clave: String
        @Synchronized get() {
            var k = p.getString("clave", "").orEmpty()
            if (k.isEmpty()) {
                val b = ByteArray(10).also { SecureRandom().nextBytes(it) }
                k = b.joinToString("") { "%02x".format(it) }
                p.edit().putString("clave", k).apply()
            }
            return k
        }

    /** Lo último que pasó con un aviso externo (para diagnosticar desde la pantalla). */
    fun ultimoAviso(): String = p.getString("ultimo_aviso", "").orEmpty().ifEmpty { "-" }

    fun ultimoAviso(texto: String) {
        val hora = java.text.SimpleDateFormat("dd/MM HH:mm:ss", Locale.getDefault()).format(java.util.Date())
        p.edit().putString("ultimo_aviso", "$hora · $texto").apply()
        CasaRegistro.anotar(ctx, texto)
    }

    // ---- contactos de comando (ver CasaContactos)

    /**
     * [assist]: lo que se le escribe no va como evento sino a Assist de Home Assistant, que entiende la frase y la ejecuta; con
     * [respuesta], lo que contesta Assist vuelve como SMS del contacto. [agente]: el agente de conversación de HA (vacío = el de
     * por defecto).
     */
    data class Contacto(
        val nombre: String, val numero: String, val id: String, val respuesta: Boolean, val prefijo: String,
        val assist: Boolean = false, val agente: String = ""
    )

    @Synchronized
    fun contactos(): List<Contacto> {
        val a = runCatching { org.json.JSONArray(p.getString("contactos", "[]")) }.getOrDefault(org.json.JSONArray())
        return (0 until a.length()).mapNotNull {
            val o = a.optJSONObject(it) ?: return@mapNotNull null
            Contacto(
                o.optString("nombre"), o.optString("numero"), o.optString("id"), o.optBoolean("respuesta"), o.optString("prefijo"),
                o.optBoolean("assist"), o.optString("agente")
            )
        }
    }

    @Synchronized
    fun contactos(l: List<Contacto>) {
        val a = org.json.JSONArray()
        l.forEach {
            a.put(JSONObject().put("nombre", it.nombre).put("numero", it.numero).put("id", it.id).put("respuesta", it.respuesta).put("prefijo", it.prefijo)
                    .put("assist", it.assist).put("agente", it.agente))
        }
        p.edit().putString("contactos", a.toString()).apply()
    }

    /** El contacto de comando que tiene este número (se compara por los últimos 9 dígitos), o null. */
    fun contactoDe(numero: String): Contacto? = contactos().firstOrNull { digitos(it.numero) == digitos(numero) }

    // ---- Home Assistant como «Mobile App» (ver CasaHa)

    /** `mobile_app` (la app se registra en HA y usa su canal push) o vacío (desactivado). */
    var haModo: String
        get() = p.getString("ha_modo", "").orEmpty()
        set(v) = p.edit().putString("ha_modo", v).apply()

    val haMobileApp: Boolean get() = haModo == "mobile_app"

    var haUrl: String
        get() = p.getString("ha_url", "").orEmpty()
        set(v) = p.edit().putString("ha_url", v.trim().trimEnd('/')).apply()

    /** Token de acceso de larga duración (cifrado con el Keystore). */
    var haToken: String
        get() = CasaSecreto.descifrar(p.getString("ha_token", "").orEmpty())
        set(v) = p.edit().putString("ha_token", CasaSecreto.cifrar(v.trim())).apply()

    /** Determina el servicio `notify.mobile_app_<nombre>` en HA. */
    var haNombreDispositivo: String
        get() = p.getString("ha_nombre", "").orEmpty().ifEmpty { "Mensajes casa" }
        set(v) = p.edit().putString("ha_nombre", v.trim()).apply()

    /** Estable: HA identifica el dispositivo por app_id + device_id. */
    val haDeviceId: String
        @Synchronized get() {
            var id = p.getString("ha_device_id", "").orEmpty()
            if (id.isEmpty()) {
                id = java.util.UUID.randomUUID().toString()
                p.edit().putString("ha_device_id", id).apply()
            }
            return id
        }

    /** El webhook_id, la cloudhook_url, la remote_ui_url y el secret de la respuesta del registro, cifrados. */
    private fun secreto(k: String) = CasaSecreto.descifrar(p.getString(k, "").orEmpty())
    private fun secreto(k: String, v: String) = p.edit().putString(k, CasaSecreto.cifrar(v)).apply()

    var haWebhookId: String
        get() = secreto("ha_webhook_id")
        set(v) = secreto("ha_webhook_id", v)
    var haCloudhookUrl: String
        get() = secreto("ha_cloudhook_url")
        set(v) = secreto("ha_cloudhook_url", v)
    var haRemoteUiUrl: String
        get() = secreto("ha_remote_ui_url")
        set(v) = secreto("ha_remote_ui_url", v)
    var haSecret: String
        get() = secreto("ha_secret")
        set(v) = secreto("ha_secret", v)

    /** ¿Hay un registro en HA? */
    val haRegistrado: Boolean get() = haWebhookId.isNotEmpty()

    fun haBorrarRegistro() {
        haWebhookId = ""
        haCloudhookUrl = ""
        haRemoteUiUrl = ""
        haSecret = ""
    }

    /** Un aviso con `ts` más viejo que esto (minutos) se descarta: no se lee en el coche algo de hace una hora. */
    var avisoMaxMin: Int
        get() = p.getInt("aviso_max_min", 10)
        set(v) = p.edit().putInt("aviso_max_min", v.coerceIn(1, 1440)).apply()

    fun nuevaClave() {
        p.edit().remove("clave").apply()
    }

    // ---- chats de WhatsApp: cada uno tiene su número ficticio (el Tesla solo deja responder a números)

    private fun chatsJson(): JSONObject = runCatching { JSONObject(p.getString("chats", "{}")) }.getOrDefault(JSONObject())

    /** Apunta el chat si es nuevo y devuelve su número. */
    @Synchronized
    fun chatVisto(chat: String): String {
        val o = repartirRepetidos(chatsJson())
        val c = o.optJSONObject(chat) ?: run {
            // el primer número libre: tras juntar repetidos hay huecos y «tantos como claves» podía repetir uno ya dado
            val n = libre(o) ?: return ""
            JSONObject().put("n", n).put("on", chatsNuevosActivados).also {
                o.put(chat, it)
                p.edit().putString("chats", o.toString()).apply()
            }
        }
        return numero(c.optInt("n"))
    }

    private fun libre(o: JSONObject): Int? {
        val usados = o.keys().asSequence().map { o.getJSONObject(it).optInt("n") }.toSet()
        return (0 until MAX_NUMEROS).firstOrNull { it !in usados }
    }

    /**
     * Arregla números dados a dos claves (versiones hasta casa28): se queda el número la app («@paquete», el que se guarda en la
     * agenda) o la primera clave, y las demás pasan a un número libre.
     */
    private fun repartirRepetidos(o: JSONObject): JSONObject {
        val porNumero = o.keys().asSequence().toList().groupBy { o.getJSONObject(it).optInt("n") }.filterValues { it.size > 1 }
        if (porNumero.isEmpty()) return o
        porNumero.values.forEach { claves ->
            val queda = claves.firstOrNull { it.startsWith("@") } ?: claves[0]
            claves.filter { it != queda }.forEach { k -> libre(o)?.let { o.getJSONObject(k).put("n", it) } }
        }
        p.edit().putString("chats", o.toString()).apply()
        CasaRegistro.anotar(ctx, "chats: ${porNumero.size} número(s) repetido(s) repartidos")
        return o
    }

    /** El número de la app si ya tiene uno (no lo crea). */
    @Synchronized
    fun numeroDeApp(paquete: String): String = chatsJson().optJSONObject("@$paquete")?.let { numero(it.optInt("n")) }.orEmpty()

    /** ¿Pasan los mensajes de este chat? (ver [pasa]) */
    @Synchronized
    fun chatActivo(chat: String): Boolean = pasa(chatsJson(), chat)

    @Synchronized
    fun chatActivo(chat: String, on: Boolean) {
        val o = chatsJson()
        if (!elegir(o, chat, on)) return
        p.edit().putString("chats", o.toString()).apply()
    }

    @Synchronized
    fun chats(): List<String> = chatsJson().keys().asSequence().toList()

    /** Última conversación de la app de la que llegó un mensaje: a ella van las respuestas dictadas al número de la app. */
    @Synchronized
    fun ultimaConversacion(paquete: String): String? = p.getString("ultima_$paquete", null)

    @Synchronized
    fun ultimaConversacion(paquete: String, clave: String) {
        p.edit().putString("ultima_$paquete", clave).apply()
    }

    // ---- apodos: el nombre corto que lee el coche en lugar del nombre completo (solo en este móvil: casa_ajustes no va en
    // la copia de seguridad)

    private fun apodosJson(): JSONObject = runCatching { JSONObject(p.getString("apodos", "{}")) }.getOrDefault(JSONObject())

    private fun claveApodo(paquete: String, nombre: String) = paquete + "|" + nombreLimpio(nombre).lowercase()

    /** El apodo de un contacto o chat de esta app, o vacío. Vale para su chat y para sus mensajes en los grupos. */
    @Synchronized
    fun apodo(paquete: String, nombre: String): String = apodosJson().optString(claveApodo(paquete, nombre)).trim()

    /** Pone el apodo (vacío lo quita). */
    @Synchronized
    fun apodo(paquete: String, nombre: String, apodo: String) {
        val o = apodosJson()
        val k = claveApodo(paquete, nombre)
        val a = nombreLimpio(apodo)
        if (a.isEmpty() || a == nombreLimpio(nombre)) o.remove(k) else o.put(k, a)
        p.edit().putString("apodos", o.toString()).apply()
    }

    /** Lo que lee el coche para este nombre: su apodo, o el nombre limpio. */
    fun nombreCoche(paquete: String, nombre: String): String = apodo(paquete, nombre).ifEmpty { nombreLimpio(nombre) }

    /** Todos los apodos de la app: nombre limpio en minúsculas → apodo. */
    @Synchronized
    fun apodos(paquete: String): Map<String, String> {
        val o = apodosJson()
        return o.keys().asSequence().filter { it.startsWith("$paquete|") }.associate { it.substringAfter('|') to o.optString(it) }
    }

    /** El chat que tiene este número (con o sin prefijo), o null. */
    @Synchronized
    fun chatDe(numero: String): String? {
        val d = digitos(numero)
        val o = repartirRepetidos(chatsJson())
        return o.keys().asSequence().firstOrNull { digitos(numero(o.getJSONObject(it).optInt("n"))) == d }
    }

    /**
     * ¿La conversación es de la app y no un SMS de verdad? Números ficticios, el remitente de los avisos («Casa») y los
     * contactos de comando con un número propio.
     */
    fun esSimulado(numero: String): Boolean {
        if (esFicticio(numero) || numero.trim().equals(remitente.trim(), ignoreCase = true)) return true
        val d = digitos(numero)
        return d.isNotEmpty() && contactos().any { digitos(it.numero) == d }
    }

    companion object {
        @SuppressLint("StaticFieldLeak") // es el contexto de la aplicación
        @Volatile
        private var unica: CasaConfig? = null

        operator fun invoke(c: Context): CasaConfig = unica ?: synchronized(this) {
            unica ?: c.applicationContext.let { CasaConfig(it, it.getSharedPreferences("casa_ajustes", Context.MODE_PRIVATE)) }
                .also { unica = it }
        }

        /** Números 100…899 para chats y apps; 001…099 quedan para los contactos de comando. */
        const val MAX_NUMEROS = 800

        fun numero(n: Int): String = String.format(Locale.ROOT, "+34900000%03d", 100 + n)

        /**
         * ¿Pasan los mensajes de [chat]? Si está activado, sí. Y también si de su app no se ha activado ni elegido ninguno: con
         * la app activada y todos sus chats apagados de nacimiento no llegaba nada, y no había forma de saberlo (le pasó a Muse).
         */
        internal fun pasa(o: JSONObject, chat: String): Boolean {
            val c = o.optJSONObject(chat) ?: return false
            return c.optBoolean("on") || deLaApp(o, chat).none { val k = o.getJSONObject(it); k.optBoolean("on") || k.optBoolean("elegido") }
        }

        private fun deLaApp(o: JSONObject, chat: String): List<String> =
            o.keys().asSequence().filter { it.startsWith(chat.substringBefore('|') + "|") }.toList()

        /** El usuario activa o apaga [chat]; los demás de la app se quedan como estaban. Devuelve si el chat existe. */
        internal fun elegir(o: JSONObject, chat: String, on: Boolean): Boolean {
            val c = o.optJSONObject(chat) ?: return false
            deLaApp(o, chat).filter { pasa(o, it) }.forEach { o.getJSONObject(it).put("on", true) }
            c.put("on", on).put("elegido", true)
            return true
        }

        /** La hora de un mensaje en milisegundos: hay apps que la mandan en segundos o a cero (entonces, la del aviso). */
        internal fun horaMensaje(t: Long, delAviso: Long): Long = when {
            t <= 0 -> delAviso
            t < 100_000_000_000L -> t * 1000
            else -> t
        }

        /** ¿Es uno de los números ficticios de la app (chats, apps, contactos de comando)? */
        fun esFicticio(n: String): Boolean = digitos(n).startsWith("900000")

        private val INVISIBLES = Regex("[\\u200B-\\u200F\\u202A-\\u202E\\u2060-\\u2069\\uFEFF]")
        private val CONTADOR = Regex("\\s*[(\\[]\\s*\\d+\\s+[^)\\]]*[)\\]]\\s*$")

        /** Sin las marcas de dirección invisibles que mete WhatsApp. */
        fun sinInvisibles(s: String): String = s.replace(INVISIBLES, "")

        /** El nombre de un chat sin marcas de dirección invisibles, sin «(3 mensajes)» al final y con espacios normales. */
        fun nombreLimpio(s: String): String =
            java.text.Normalizer.normalize(s, java.text.Normalizer.Form.NFC).replace(INVISIBLES, "").replace(CONTADOR, "")
                .replace(Regex("\\s+"), " ").trim()

        fun digitos(n: String): String {
            val d = n.filter { it.isDigit() }
            return if (d.length > 9) d.substring(d.length - 9) else d
        }
    }
}
