package org.fossify.messages.helpers

import android.content.Context
import android.net.Uri
import android.os.Bundle
import android.provider.DocumentsContract
import com.google.android.gms.tasks.Tasks
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.text.TextRecognition
import com.google.mlkit.vision.text.latin.TextRecognizerOptions
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * Imágenes que llegan por WhatsApp (u otra app) → su texto, para que el coche lo lea: «Envío una imagen con el texto: …».
 *
 * El texto se saca en el propio teléfono con ML Kit, con el modelo de Google Play Services (lo baja Play Services al instalar;
 * la imagen no sale del móvil y no cuesta nada). Mientras el modelo no esté, falla y va el aviso de siempre.
 * La imagen se busca:
 *  1. en la propia notificación, si la app la adjunta y deja leerla;
 *  2. si no, en la carpeta de imágenes de WhatsApp (`Android/media/com.whatsapp/WhatsApp/Media/WhatsApp Images`), que el
 *     usuario elige una vez: se coge la recién descargada (WhatsApp solo la baja sola si la descarga automática de fotos
 *     está activada).
 * Si no hay imagen, no hay texto o algo falla, se devuelve null y quien llama manda el aviso de siempre.
 */
object CasaImagenes {
    private const val CAMARA = "📷" // 📷
    private const val ESPERA_FICHERO_MS = 30_000L
    private const val PASO_MS = 1_500L
    private const val MARGEN_MS = 30_000L
    private const val MAX_DESPIERTO_MS = 2 * 60_000L
    private const val MAX_TEXTO = 500
    private val EXTENSIONES = Regex("\\.(jpe?g|png|webp)$", RegexOption.IGNORE_CASE)
    /** Lo que pone WhatsApp detrás de 📷 cuando la foto no lleva pie (es/ca/en). */
    private val SIN_PIE = setOf("foto", "photo", "imagen", "imatge", "image", "")

    /** De una en una y en orden de llegada (ML Kit y la espera del fichero). */
    private val cola = Executors.newSingleThreadExecutor()
    private val usados = LinkedHashSet<String>()

    /** Hay carpeta elegida: se leen las imágenes. */
    fun activa(cfg: CasaConfig) = cfg.imagenesCarpeta.isNotEmpty()

    /** La imagen adjunta al mensaje de la notificación (MessagingStyle: «type» image/… y «uri»), o null. */
    fun uriAdjunta(b: Bundle): Uri? {
        val tipo = b.getString("type").orEmpty()
        if (!tipo.startsWith("image/")) return null
        @Suppress("DEPRECATION")
        return b.getParcelable("uri") as? Uri
    }

    /** ¿Es el aviso de una imagen? WhatsApp pone «📷 Foto» o «📷 pie de foto». */
    fun esImagen(paquete: String, texto: String, adjunta: Uri?) =
        adjunta != null || (paquete in CasaNotasVoz.PAQUETES && texto.trimStart().startsWith(CAMARA))

    /** El pie de la foto (lo que va tras 📷), o vacío si es el «Foto» genérico. */
    fun pie(texto: String): String {
        val t = texto.trim().removePrefix(CAMARA).trim()
        return if (t.lowercase() in SIN_PIE) "" else t
    }

    /** Dónde abrir el selector: la carpeta de imágenes de WhatsApp en la memoria interna. */
    fun carpetaInicial(): Uri = DocumentsContract.buildDocumentUri(
        "com.android.externalstorage.documents",
        "primary:Android/media/com.whatsapp/WhatsApp/Media/WhatsApp Images"
    )

    /**
     * Saca el texto de la imagen que acaba de llegar y llama a [alAcabar] en un hilo de fondo con el texto (una línea, recortado)
     * o null si no hay.
     */
    fun leer(c: Context, adjunta: Uri?, buscarEnCarpeta: Boolean, alAcabar: (String?) -> Unit) {
        val app = c.applicationContext
        val desde = System.currentTimeMillis() - MARGEN_MS
        cola.execute {
            val texto = try {
                conMovilDespierto(app, MAX_DESPIERTO_MS) { sacarTexto(app, adjunta, buscarEnCarpeta, desde) }
            } catch (e: Exception) {
                CasaRegistro.anotar(app, "imagen: no se pudo leer el texto ($e)")
                null
            }
            val limpio = texto?.replace(Regex("\\s+"), " ")?.trim()?.takeIf { it.isNotEmpty() }
                ?.let { if (it.length > MAX_TEXTO) it.substring(0, MAX_TEXTO) + "…" else it }
            alAcabar(limpio)
        }
    }

    private fun sacarTexto(c: Context, adjunta: Uri?, buscarEnCarpeta: Boolean, desde: Long): String? {
        adjunta?.let { u -> runCatching { reconocer(c, u) }.getOrNull() }?.let { return it }
        if (!buscarEnCarpeta || !activa(CasaConfig(c))) return null
        val u = esperarFichero(c, desde)
        if (u == null) CasaRegistro.anotar(c, "imagen: no apareció el fichero; va el aviso sin texto")
        return u?.let { reconocer(c, it) }
    }

    private fun reconocer(c: Context, uri: Uri): String {
        val imagen = InputImage.fromFilePath(c, uri)
        val lector = TextRecognition.getClient(TextRecognizerOptions.DEFAULT_OPTIONS)
        try {
            return Tasks.await(lector.process(imagen), 30, TimeUnit.SECONDS).text
        } finally {
            lector.close()
        }
    }

    private data class Doc(val id: String, val nombre: String, val carpeta: Boolean, val modificado: Long, val tamano: Long)

    /** Espera a que aparezca una imagen nueva (sin usar, posterior a [desde]) y a que su tamaño deje de crecer. */
    private fun esperarFichero(c: Context, desde: Long): Uri? {
        val arbol = Uri.parse(CasaConfig(c).imagenesCarpeta)
        val limite = System.currentTimeMillis() + ESPERA_FICHERO_MS
        var anterior: Doc? = null
        while (System.currentTimeMillis() < limite) {
            val candidata = imagenesRecientes(c, arbol)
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

    /** Imágenes de la carpeta elegida (WhatsApp las deja en la raíz; «Sent» y «Private» no cuentan). */
    private fun imagenesRecientes(c: Context, arbol: Uri): List<Doc> {
        val raiz = DocumentsContract.getTreeDocumentId(arbol)
        val uri = DocumentsContract.buildChildDocumentsUriUsingTree(arbol, raiz)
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
        return lista.filter { !it.carpeta && EXTENSIONES.containsMatchIn(it.nombre) }
    }
}