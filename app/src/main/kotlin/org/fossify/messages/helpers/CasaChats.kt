package org.fossify.messages.helpers

import android.app.Activity
import android.content.Context
import android.text.InputType
import android.widget.EditText
import android.widget.FrameLayout
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import org.fossify.messages.R
import org.fossify.messages.models.Message
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.concurrent.ConcurrentHashMap

/**
 * Los mensajes de una app (WhatsApp…) llegan todos del mismo número, mezclados. Aquí se sabe de qué chat es cada uno para
 * enseñarlos agrupados por contacto:
 *  - lo que entra se apunta al dejarlo en la bandeja (número, texto, hora, chat);
 *  - lo que sale (lo que dicta el coche o se escribe en el móvil) se apunta con el id del SMS cuando se manda al chat;
 *  - lo anterior a esta versión se reconoce por el «Nombre: » del principio del texto.
 * El fichero va fuera de la copia de seguridad (lleva nombres de personas y textos).
 */
object CasaChats {
    private const val FICHERO = "casa_chats.json"
    private const val MAX_ENTRANTES = 1500
    private const val MAX_SALIENTES = 800
    private const val MARGEN_S = 180
    private const val PENDIENTE_MS = 120_000L

    /** Grupo de los mensajes que no se sabe de qué chat son. */
    const val OTROS = ""

    private data class Entrante(val numero: String, val texto: String, val t: Int, val clave: String)

    private var cargado = false
    private val entrantes = ArrayList<Entrante>()
    private val salientes = LinkedHashMap<Long, String>()

    private fun fichero(c: Context) = File(c.applicationContext.filesDir, FICHERO)

    private fun cargar(c: Context) {
        if (cargado) return
        cargado = true
        val o = runCatching { JSONObject(fichero(c).readText()) }.getOrNull() ?: return
        o.optJSONArray("e")?.let { a ->
            for (i in 0 until a.length()) {
                val f = a.optJSONArray(i) ?: continue
                entrantes.add(Entrante(f.optString(0), f.optString(1), f.optInt(2), f.optString(3)))
            }
        }
        o.optJSONObject("s")?.let { s -> s.keys().forEach { k -> k.toLongOrNull()?.let { salientes[it] = s.optString(k) } } }
    }

    private fun guardar(c: Context) {
        val e = JSONArray()
        entrantes.forEach { e.put(JSONArray().put(it.numero).put(it.texto).put(it.t).put(it.clave)) }
        val s = JSONObject()
        salientes.forEach { (k, v) -> s.put(k.toString(), v) }
        runCatching { fichero(c).cambiarPor(c, JSONObject().put("e", e).put("s", s).toString()) }
    }

    /** Un mensaje del chat [clave] (`paquete|chat`) que se acaba de dejar en la bandeja con el número [numero]. */
    @Synchronized
    fun anotarEntrante(c: Context, numero: String, texto: String, clave: String) {
        cargar(c)
        entrantes.add(Entrante(CasaConfig.digitos(numero), texto, (System.currentTimeMillis() / 1000).toInt(), clave))
        while (entrantes.size > MAX_ENTRANTES) entrantes.removeAt(0)
        guardar(c)
    }

    /** El SMS saliente [id] se ha mandado al chat [clave]. */
    @Synchronized
    fun anotarSaliente(c: Context, id: Long, clave: String) {
        cargar(c)
        salientes[id] = clave
        while (salientes.size > MAX_SALIENTES) salientes.remove(salientes.keys.first())
        guardar(c)
    }

    @Synchronized
    fun borrar(c: Context) {
        entrantes.clear()
        salientes.clear()
        cargado = true
        fichero(c).delete()
    }

    // ---- respuesta escrita en el móvil dentro de un chat: el próximo SMS a la app va a ese chat y no al último que escribió

    private val pendientes = ConcurrentHashMap<String, Pair<String, Long>>()

    fun responderEn(paquete: String, clave: String) {
        pendientes[paquete] = Pair(clave, System.currentTimeMillis())
    }

    /** El chat elegido en el móvil para la respuesta que acaba de salir a esta app (una sola vez), o null. */
    fun tomarPendiente(paquete: String): String? {
        val p = pendientes.remove(paquete) ?: return null
        return if (System.currentTimeMillis() - p.second < PENDIENTE_MS) p.first else null
    }

    // ---- agrupar

    /** El grupo de una clave: mismo paquete y mismo nombre limpio sin mayúsculas (como en la pantalla de casa). */
    fun grupoDe(clave: String): String =
        if (clave.isEmpty() || clave.startsWith("@")) OTROS
        else clave.substringBefore('|') + "|" + CasaConfig.nombreLimpio(clave.substringAfter('|')).lowercase()

    data class Chat(
        val grupo: String,
        val clave: String,
        val nombre: String,
        val apodo: String,
        val mensajes: List<Message>,
    ) {
        val ultimo: Message get() = mensajes.last()
        val sinLeer: Int get() = mensajes.count { it.isReceivedMessage() && !it.read }
        val titulo: String get() = apodo.ifEmpty { nombre }
    }

    /**
     * De qué chat es cada mensaje de la conversación de la app [paquete] (número [numero]): id estable del mensaje → grupo
     * ([grupoDe]) o [OTROS]. Los que salen sin apuntar y son posteriores a [desdeS] van a [actual] (lo que se acaba de escribir
     * en ese chat y aún no se ha apuntado).
     */
    fun asignar(
        c: Context, cfg: CasaConfig, paquete: String, numero: String, mensajes: List<Message>, actual: String? = null, desdeS: Int = Int.MAX_VALUE,
    ): Map<Long, String> {
        val digitos = CasaConfig.digitos(numero)
        val (ent, sal) = synchronized(this) {
            cargar(c)
            Pair(entrantes.filter { it.numero == digitos }.groupBy { it.texto }, HashMap(salientes))
        }
        val claves = cfg.chats().filter { it.startsWith("$paquete|") }
        val apodos = cfg.apodos(paquete)
        // «Nombre: », «Nombre (audio): » y «Grupo, Quien: », con el nombre y con el apodo; primero los más largos
        val prefijos = claves.flatMap { k ->
            val nombre = CasaConfig.nombreLimpio(k.substringAfter('|'))
            val g = grupoDe(k)
            listOfNotNull(nombre, apodos[nombre.lowercase()]).filter { it.isNotEmpty() }.distinct()
                .flatMap { n -> listOf("$n: ", "$n (audio): ", "$n, ") }.map { it to g }
        }.sortedByDescending { it.first.length }

        val res = HashMap<Long, String>()
        var anterior = OTROS
        mensajes.sortedBy { it.date }.forEach { m ->
            val id = m.getStableId()
            val g = if (m.isReceivedMessage()) {
                ent[m.body]?.minByOrNull { kotlin.math.abs(it.t - m.date) }?.takeIf { kotlin.math.abs(it.t - m.date) <= MARGEN_S }
                    ?.let { grupoDe(it.clave) }
                    ?: CasaConfig.sinInvisibles(m.body).let { b -> prefijos.firstOrNull { b.startsWith(it.first) }?.second }
                    ?: OTROS
            } else {
                (if (!m.isMMS) sal[m.id] else null)?.let { grupoDe(it) }
                    ?: actual?.takeIf { m.date >= desdeS }?.let { grupoDe(it) }
                    ?: anterior // lo de antes de apuntar las salidas: iba al último chat que había escrito
            }
            if (m.isReceivedMessage()) anterior = g
            res[id] = g
        }
        return res
    }

    /** Los chats de la conversación de la app, el más reciente primero, con sus mensajes en orden. */
    fun agrupar(c: Context, cfg: CasaConfig, paquete: String, numero: String, mensajes: List<Message>): List<Chat> {
        val asignados = asignar(c, cfg, paquete, numero, mensajes)
        val claves = cfg.chats().filter { it.startsWith("$paquete|") }.associateBy { grupoDe(it) }
        return mensajes.sortedBy { it.date }.groupBy { asignados[it.getStableId()] ?: OTROS }
            .map { (g, l) ->
                val clave = claves[g].orEmpty()
                val nombre = if (g == OTROS) "" else CasaConfig.nombreLimpio(clave.ifEmpty { g }.substringAfter('|'))
                Chat(g, clave, nombre, if (g == OTROS) "" else cfg.apodo(paquete, nombre), l)
            }
            .sortedByDescending { it.ultimo.date }
    }

    /** Diálogo para poner o quitar el apodo de [nombre] en la app [paquete]. */
    fun editarApodo(a: Activity, cfg: CasaConfig, paquete: String, nombre: String, alCambiar: () -> Unit) {
        val campo = EditText(a).apply {
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_CAP_WORDS
            setSingleLine()
            hint = nombre
            setText(cfg.apodo(paquete, nombre))
            setSelection(text.length)
        }
        val margen = a.resources.getDimensionPixelSize(org.fossify.commons.R.dimen.activity_margin)
        val caja = FrameLayout(a).apply {
            setPadding(margen, margen / 2, margen, 0)
            addView(campo)
        }
        MaterialAlertDialogBuilder(a)
            .setTitle(a.getString(R.string.casa_nickname_title, nombre))
            .setMessage(R.string.casa_nickname_hint)
            .setView(caja)
            .setPositiveButton(org.fossify.commons.R.string.ok) { _, _ ->
                cfg.apodo(paquete, nombre, campo.text.toString())
                alCambiar()
            }
            .setNeutralButton(R.string.casa_nickname_remove) { _, _ ->
                cfg.apodo(paquete, nombre, "")
                alCambiar()
            }
            .setNegativeButton(org.fossify.commons.R.string.cancel, null)
            .show()
    }
}