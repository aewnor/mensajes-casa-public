package org.fossify.messages.helpers

import android.content.Context
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.provider.DocumentsContract
import org.fossify.commons.helpers.ensureBackgroundThread
import java.util.ArrayDeque

/**
 * Notas de voz de WhatsApp → texto, para que el coche las lea como SMS.
 *
 * La notificación de WhatsApp solo trae «🎤 Mensaje de voz (0:07)», sin el audio. WhatsApp descarga siempre las notas de
 * voz en `Android/media/com.whatsapp/WhatsApp/Media/WhatsApp Voice Notes/<semana>/PTT-….opus`; el usuario da acceso de
 * lectura a esa carpeta una vez (selector de carpetas de Android) y aquí se busca la nota recién llegada, se espera a que
 * termine de bajar y se transcribe con [CasaTranscripcion] (con el reconocedor propio [CasaVosk], que funciona con la
 * pantalla apagada; el audio no sale del teléfono).
 *
 * Las notas se transcriben de una en una y en orden. Si algo falla (sin fichero, sin idioma, sin permiso…) se avisa con
 * null y quien llama manda el texto original de la notificación, para no perder el mensaje.
 */
object CasaNotasVoz {
    val PAQUETES = setOf("com.whatsapp", "com.whatsapp.w4b")
    private const val MICROFONO = "🎤" // 🎤
    private const val ESPERA_FICHERO_MS = 30_000L
    private const val PASO_MS = 1_500L
    private const val MARGEN_MS = 30_000L
    private const val REINTENTOS_OCUPADO = 20
    private const val PAUSA_OCUPADO_MS = 5_000L
    private val EXTENSIONES = Regex("\\.(opus|ogg|m4a|aac|amr|mp3|3gp)$", RegexOption.IGNORE_CASE)

    private val handler = Handler(Looper.getMainLooper())
    private val cola = ArrayDeque<Trabajo>()
    private var trabajando = false
    private val usados = LinkedHashSet<String>()

    private class Trabajo(val desde: Long, val alAcabar: (String?) -> Unit)

    private data class Doc(val id: String, val nombre: String, val carpeta: Boolean, val modificado: Long, val tamano: Long)

    /** ¿Es el aviso de una nota de voz de WhatsApp? (el texto empieza por 🎤 en todos los idiomas). */
    fun esNotaVoz(paquete: String, texto: String) = paquete in PAQUETES && texto.trimStart().startsWith(MICROFONO)

    /** Hay carpeta elegida y el teléfono puede transcribir. */
    fun activa(c: Context, cfg: CasaConfig) = cfg.notasVozCarpeta.isNotEmpty() && CasaTranscripcion.disponible(c)

    /** Por qué no se transcribe, para el registro. */
    fun porQueNo(c: Context, cfg: CasaConfig) = when {
        cfg.notasVozCarpeta.isEmpty() -> "no se ha elegido la carpeta de notas de voz en Ajustes › Casa"
        !CasaVosk.listo(c, cfg.vozIdioma) -> "falta descargar el reconocedor de voz en Ajustes › Casa"
        else -> "desactivada"
    }

    /** Dónde abrir el selector: la carpeta de notas de voz de WhatsApp en la memoria interna. */
    fun carpetaInicial(): Uri = DocumentsContract.buildDocumentUri(
        "com.android.externalstorage.documents",
        "primary:Android/media/com.whatsapp/WhatsApp/Media/WhatsApp Voice Notes"
    )

    /** Busca la nota que acaba de llegar, la transcribe y llama a [alAcabar] en el hilo principal (null si no se pudo). */
    fun transcribir(c: Context, alAcabar: (String?) -> Unit) {
        val app = c.applicationContext
        handler.post {
            cola.add(Trabajo(System.currentTimeMillis() - MARGEN_MS, alAcabar))
            siguiente(app)
        }
    }

    private fun siguiente(c: Context) {
        if (trabajando) return
        val t = cola.poll() ?: return
        trabajando = true
        val inicio = System.currentTimeMillis()
        ensureBackgroundThread {
            val uri = try {
                conMovilDespierto(c, ESPERA_FICHERO_MS + PASO_MS) { esperarFichero(c, t.desde) }
            } catch (e: Exception) {
                CasaRegistro.anotar(c, "audio de WhatsApp: no se pudo leer la carpeta ($e)")
                null
            }
            handler.post {
                if (uri == null) {
                    if (System.currentTimeMillis() - inicio >= ESPERA_FICHERO_MS) {
                        CasaRegistro.anotar(c, "audio de WhatsApp: no apareció el fichero de la nota; va el aviso sin transcribir")
                    }
                    acabar(c, t, null)
                } else {
                    lanzar(c, t, uri, REINTENTOS_OCUPADO)
                }
            }
        }
    }

    private fun lanzar(c: Context, t: Trabajo, uri: Uri, reintentos: Int) {
        CasaTranscripcion.transcribir(c, uri, guardar = false) { r ->
            when (r) {
                is CasaTranscripcion.Resultado.Texto -> acabar(c, t, r.texto)
                // otra transcripción (un audio de la app) está en marcha: se espera a que acabe
                CasaTranscripcion.Resultado.Ocupado -> if (reintentos > 0) {
                    handler.postDelayed({ lanzar(c, t, uri, reintentos - 1) }, PAUSA_OCUPADO_MS)
                } else {
                    CasaRegistro.anotar(c, "audio de WhatsApp: el reconocedor sigue ocupado; va el aviso sin transcribir")
                    acabar(c, t, null)
                }
                else -> {
                    CasaRegistro.anotar(c, "audio de WhatsApp: sin transcripción (${r.javaClass.simpleName}); va el aviso sin transcribir")
                    acabar(c, t, null)
                }
            }
        }
    }

    private fun acabar(c: Context, t: Trabajo, texto: String?) {
        try {
            t.alAcabar(texto)
        } finally {
            trabajando = false
            siguiente(c)
        }
    }

    /**
     * Espera hasta [ESPERA_FICHERO_MS] a que aparezca una nota nueva (sin usar, modificada después de [desde]) y a que
     * su tamaño deje de crecer. Se coge la más antigua de las nuevas para respetar el orden de llegada.
     */
    private fun esperarFichero(c: Context, desde: Long): Uri? {
        val arbol = Uri.parse(CasaConfig(c).notasVozCarpeta)
        val limite = System.currentTimeMillis() + ESPERA_FICHERO_MS
        var anterior: Doc? = null
        while (System.currentTimeMillis() < limite) {
            val candidata = notasRecientes(c, arbol)
                .filter { it.modificado >= desde && it.tamano > 0 && it.id !in usados }
                .minByOrNull { it.modificado }
            val previa = anterior
            if (candidata != null && previa != null && previa.id == candidata.id && previa.tamano == candidata.tamano) {
                usados.add(candidata.id)
                while (usados.size > 200) usados.remove(usados.first())
                return DocumentsContract.buildDocumentUriUsingTree(arbol, candidata.id)
            }
            anterior = candidata
            Thread.sleep(PASO_MS)
        }
        return null
    }

    /** Notas de la carpeta elegida y de sus dos subcarpetas más nuevas (WhatsApp hace una por semana: 202650…). */
    private fun notasRecientes(c: Context, arbol: Uri): List<Doc> {
        val raiz = DocumentsContract.getTreeDocumentId(arbol)
        val enRaiz = hijos(c, arbol, raiz)
        val semanas = enRaiz.filter { it.carpeta && !it.nombre.startsWith(".") && !it.nombre.equals("Sent", true) }
            .sortedByDescending { it.nombre }
            .take(2)
        return (enRaiz + semanas.flatMap { hijos(c, arbol, it.id) })
            .filter { !it.carpeta && EXTENSIONES.containsMatchIn(it.nombre) }
    }

    private fun hijos(c: Context, arbol: Uri, docId: String): List<Doc> {
        val uri = DocumentsContract.buildChildDocumentsUriUsingTree(arbol, docId)
        val columnas = arrayOf(
            DocumentsContract.Document.COLUMN_DOCUMENT_ID,
            DocumentsContract.Document.COLUMN_DISPLAY_NAME,
            DocumentsContract.Document.COLUMN_MIME_TYPE,
            DocumentsContract.Document.COLUMN_LAST_MODIFIED,
            DocumentsContract.Document.COLUMN_SIZE
        )
        val lista = ArrayList<Doc>()
        c.contentResolver.query(uri, columnas, null, null, null)?.use { cur ->
            while (cur.moveToNext()) {
                lista.add(
                    Doc(
                        id = cur.getString(0),
                        nombre = cur.getString(1).orEmpty(),
                        carpeta = cur.getString(2) == DocumentsContract.Document.MIME_TYPE_DIR,
                        modificado = if (cur.isNull(3)) 0L else cur.getLong(3),
                        tamano = if (cur.isNull(4)) 0L else cur.getLong(4)
                    )
                )
            }
        }
        return lista
    }
}
