package org.fossify.messages.helpers

import android.content.Context
import android.os.Handler
import android.os.Looper
import org.json.JSONObject
import org.vosk.LibVosk
import org.vosk.LogLevel
import org.vosk.Model
import org.vosk.Recognizer
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.util.Locale
import java.util.zip.ZipInputStream
import kotlin.math.min

/**
 * Reconocedor de voz propio (Vosk, sin conexión) para transcribir audios con la pantalla apagada.
 *
 * El reconocedor de Android exige el permiso del micrófono «mientras se usa la app» aunque el audio le llegue de un fichero,
 * así que en segundo plano (un audio de WhatsApp con el móvil en el bolsillo) Android lo corta con «permiso insuficiente».
 * Vosk lee el PCM directamente, en el propio teléfono, sin micrófono y sin enviar el audio a nadie.
 *
 * El modelo de idioma (unos 40 MB) se descarga una vez desde la web de Vosk al activar la transcripción y se guarda en los
 * ficheros privados de la app (fuera de la copia de seguridad).
 */
object CasaVosk {
    /** Idioma → modelo pequeño de Vosk (licencia Apache 2.0). */
    private val MODELOS = linkedMapOf(
        "es" to "vosk-model-small-es-0.42",
        "ca" to "vosk-model-small-ca-0.4"
    )
    private const val URL_BASE = "https://alphacephei.com/vosk/models/"
    private const val LISTO = ".completo"
    private const val RATE = 16000f
    private const val TROZO = 8000

    private val handler = Handler(Looper.getMainLooper())
    private val descarga = Any()

    /** Progreso de la descarga en curso (0–100) o null si no se está descargando. */
    @Volatile
    var progreso: Int? = null
        private set

    /** La pantalla de ajustes se apunta aquí para repintar el progreso. */
    @Volatile
    var alCambiar: (() -> Unit)? = null

    fun idiomas(): List<String> = MODELOS.keys.toList()

    /** El idioma por defecto: catalán si el teléfono está en catalán, si no español. */
    fun idiomaPorDefecto() = if (Locale.getDefault().language == "ca") "ca" else "es"

    fun nombreIdioma(idioma: String): String = Locale.forLanguageTag(idioma).let { it.getDisplayLanguage(it) }
        .replaceFirstChar { it.uppercase() }

    private fun carpeta(c: Context, idioma: String) = File(File(c.applicationContext.filesDir, "vosk"), MODELOS[idioma] ?: MODELOS.getValue("es"))

    fun listo(c: Context, idioma: String) = File(carpeta(c, idioma), LISTO).exists()

    /** Descarga y descomprime el modelo de [idioma] (en segundo plano; no hace nada si ya hay una descarga). */
    fun descargar(c: Context, idioma: String) {
        val app = c.applicationContext
        // con cerrojo propio: con el de transcribir, la pantalla se quedaba parada hasta acabar el audio en curso
        synchronized(descarga) {
            if (progreso != null || listo(c, idioma)) return
            progreso = 0
        }
        avisar()
        Thread {
            val ok = try {
                bajar(app, idioma)
                true
            } catch (e: Exception) {
                CasaRegistro.anotar(app, "reconocedor de voz: no se pudo descargar el modelo ($e)")
                false
            }
            if (ok) CasaRegistro.anotar(app, "reconocedor de voz: modelo «${nombreIdioma(idioma)}» descargado")
            progreso = null
            avisar()
        }.apply { name = "casa-vosk-descarga" }.start()
    }

    private fun avisar() {
        handler.post { alCambiar?.invoke() }
    }

    private fun bajar(c: Context, idioma: String) {
        val nombre = MODELOS[idioma] ?: return
        val destino = carpeta(c, idioma)
        val tmp = File(destino.parentFile, "$nombre.tmp")
        tmp.deleteRecursively()
        destino.deleteRecursively()
        tmp.mkdirs()
        val raizTmp = tmp.canonicalPath + File.separator
        val con = URL("$URL_BASE$nombre.zip").openConnection() as HttpURLConnection
        con.connectTimeout = 20_000
        con.readTimeout = 60_000
        try {
            if (con.responseCode != 200) throw IllegalStateException("HTTP ${con.responseCode}")
            val total = con.contentLengthLong.coerceAtLeast(1)
            var leidos = 0L
            val contador = object : java.io.FilterInputStream(con.inputStream.buffered()) {
                override fun read(b: ByteArray, off: Int, len: Int): Int {
                    val n = super.read(b, off, len)
                    if (n > 0) {
                        leidos += n
                        val p = (leidos * 100 / total).toInt().coerceIn(0, 99)
                        if (p != progreso) {
                            progreso = p
                            avisar()
                        }
                    }
                    return n
                }
            }
            ZipInputStream(contador).use { zip ->
                while (true) {
                    val e = zip.nextEntry ?: break
                    // el zip trae todo dentro de «<nombre>/»: se quita para que el modelo quede en la carpeta del idioma
                    val ruta = e.name.substringAfter('/', "")
                    if (ruta.isEmpty()) continue
                    val f = File(tmp, ruta)
                    // nada fuera de la carpeta (rutas con «..»)
                    if (!f.canonicalPath.startsWith(raizTmp)) throw SecurityException("ruta no válida en el zip: ${e.name}")
                    if (e.isDirectory) {
                        f.mkdirs()
                    } else {
                        f.parentFile?.mkdirs()
                        f.outputStream().use { zip.copyTo(it) }
                    }
                }
            }
        } finally {
            con.disconnect()
        }
        if (!File(tmp, "am").isDirectory) throw IllegalStateException("el zip no trae un modelo de Vosk")
        if (!tmp.renameTo(destino)) throw IllegalStateException("no se pudo guardar el modelo")
        File(destino, LISTO).writeText("ok")
    }

    /** Borra los modelos de otros idiomas (para no ocupar espacio de más). */
    fun borrarOtros(c: Context, idioma: String) {
        MODELOS.keys.filter { it != idioma }.forEach { carpeta(c, it).deleteRecursively() }
    }

    /** Transcribe PCM 16 bits mono a 16 kHz. Devuelve el texto (vacío si no hay voz) o null si no hay modelo. */
    @Synchronized
    fun transcribir(c: Context, idioma: String, pcm: ShortArray): String? {
        if (!listo(c, idioma)) return null
        runCatching { LibVosk.setLogLevel(LogLevel.WARNINGS) }
        val texto = StringBuilder()
        fun anadir(json: String) {
            val t = runCatching { JSONObject(json).optString("text") }.getOrDefault("").trim()
            if (t.isNotEmpty()) {
                if (texto.isNotEmpty()) texto.append(' ')
                texto.append(t)
            }
        }
        Model(carpeta(c, idioma).absolutePath).use { model ->
            Recognizer(model, RATE).use { rec ->
                var i = 0
                while (i < pcm.size) {
                    val n = min(TROZO, pcm.size - i)
                    val trozo = if (i == 0 && n == pcm.size) pcm else pcm.copyOfRange(i, i + n)
                    if (rec.acceptWaveForm(trozo, n)) anadir(rec.result)
                    i += n
                }
                anadir(rec.finalResult)
            }
        }
        return texto.toString().replaceFirstChar { it.uppercase() }
    }
}
