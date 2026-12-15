package org.fossify.messages.helpers

import android.content.Context
import android.content.Intent
import android.media.AudioFormat
import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.ParcelFileDescriptor
import android.speech.RecognitionListener
import android.speech.RecognitionSupport
import android.speech.RecognitionSupportCallback
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import androidx.annotation.ChecksSdkIntAtLeast
import androidx.annotation.RequiresApi
import org.fossify.commons.helpers.ensureBackgroundThread
import java.io.FileOutputStream
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.Locale
import kotlin.math.min

/**
 * Transcripción de audios a texto en el propio teléfono.
 *
 * Si está descargado el reconocedor propio ([CasaVosk]) se usa ese: funciona con la pantalla apagada y en cualquier Android.
 * Si no, el reconocedor del teléfono, como el dictado del teclado de Google, que solo funciona con la app delante (ver abajo).
 *
 * Usa solo el reconocedor «en el dispositivo» de Android (Android 13+): el audio se decodifica aquí a PCM 16 kHz mono y se
 * le pasa por una tubería, sin grabar el micrófono y sin enviarlo a ningún servidor. Si el idioma no está descargado en el
 * teléfono, se pide su descarga y se avisa. Idioma: el del teléfono si es español o catalán; si no, español.
 *
 * Las transcripciones se guardan por URI del adjunto para no repetirlas.
 */
object CasaTranscripcion {
    sealed class Resultado {
        data class Texto(val texto: String) : Resultado()
        object SinVoz : Resultado()
        object NoDisponible : Resultado()
        object DescargandoIdioma : Resultado()
        object Ocupado : Resultado()
        object FaltaPermiso : Resultado()
        object Error : Resultado()
    }

    private const val PREFS = "casa_transcripciones"
    private const val RATE = 16000
    private const val MAX_SEGUNDOS = 5 * 60
    private const val IDIOMA_POR_DEFECTO = "es-ES"
    private const val TIMEOUT_EXTRA_MS = 60_000L
    private const val TIMEOUT_US = 10_000L

    private val handler = Handler(Looper.getMainLooper())
    private val oyentes = mutableMapOf<String, (Resultado) -> Unit>()
    private var enCurso: String? = null
    private var alAcabarActual: ((Resultado) -> Unit)? = null
    private var guardarActual = true

    /** ¿Puede este Android transcribir? (hace falta Android 13 por la entrada de audio desde un fichero). */
    @ChecksSdkIntAtLeast(api = Build.VERSION_CODES.TIRAMISU)
    fun soportado() = Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU

    /** ¿Se puede transcribir? Con el reconocedor propio descargado, o con el del teléfono (Android 13+). */
    fun disponible(c: Context) = CasaVosk.listo(c, CasaConfig(c).vozIdioma) || soportado()

    fun guardada(c: Context, uri: Uri): String? = prefs(c).getString(uri.toString(), null)

    fun enCurso(uri: Uri) = enCurso == uri.toString()

    /** El último que pide noticias de [uri] las recibe (las vistas de la lista se recrean al hacer scroll). */
    fun escuchar(uri: Uri, oyente: (Resultado) -> Unit) {
        oyentes[uri.toString()] = oyente
    }

    fun olvidar(uri: Uri, oyente: (Resultado) -> Unit) {
        if (oyentes[uri.toString()] === oyente) oyentes.remove(uri.toString())
    }

    /**
     * Transcribe [uri]. El resultado llega en el hilo principal a quien escuche ese URI y a [alAcabar]. Con [guardar] se
     * apunta el texto para no repetirlo (los audios de la conversación; las notas de WhatsApp no hace falta).
     */
    fun transcribir(c: Context, uri: Uri, guardar: Boolean = true, alAcabar: ((Resultado) -> Unit)? = null) {
        val idioma = CasaConfig(c).vozIdioma
        if (CasaVosk.listo(c, idioma)) {
            transcribirVosk(c, uri, idioma, guardar, alAcabar)
        } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            transcribir33(c, uri, guardar, alAcabar)
        } else {
            rechazar(uri.toString(), Resultado.NoDisponible, alAcabar)
        }
    }

    private fun rechazar(clave: String, r: Resultado, alAcabar: ((Resultado) -> Unit)?) {
        avisar(clave, r)
        if (alAcabar != null) handler.post { alAcabar(r) }
    }

    /** Con el reconocedor propio: no necesita micrófono ni tener la app delante. */
    private fun transcribirVosk(c: Context, uri: Uri, idioma: String, guardar: Boolean, alAcabar: ((Resultado) -> Unit)?) {
        val clave = uri.toString()
        if (enCurso != null) {
            rechazar(clave, Resultado.Ocupado, alAcabar)
            return
        }
        enCurso = clave
        alAcabarActual = alAcabar
        guardarActual = guardar
        val app = c.applicationContext
        ensureBackgroundThread {
            // con la pantalla apagada el móvil podría dormirse a mitad: se le mantiene despierto como mucho 3 minutos
            val despierto = (app.getSystemService(Context.POWER_SERVICE) as android.os.PowerManager)
                .newWakeLock(android.os.PowerManager.PARTIAL_WAKE_LOCK, "mensajescasa:transcripcion")
                .apply { setReferenceCounted(false); acquire(3 * 60_000L) }
            val r = try {
                val pcm = decodificar(app, uri)
                if (pcm == null || pcm.isEmpty()) {
                    Resultado.Error
                } else {
                    val texto = CasaVosk.transcribir(app, idioma, pcm)
                    when {
                        texto == null -> Resultado.NoDisponible
                        texto.isBlank() -> Resultado.SinVoz
                        else -> Resultado.Texto(texto)
                    }
                }
            } catch (e: Throwable) {
                CasaRegistro.anotar(app, "reconocedor de voz: falló ($e)")
                Resultado.Error
            } finally {
                runCatching { despierto.release() }
            }
            handler.post { terminar(app, clave, r) }
        }
    }

    @RequiresApi(Build.VERSION_CODES.TIRAMISU)
    private fun transcribir33(c: Context, uri: Uri, guardar: Boolean, alAcabar: ((Resultado) -> Unit)?) {
        val clave = uri.toString()
        if (!SpeechRecognizer.isOnDeviceRecognitionAvailable(c)) {
            rechazar(clave, Resultado.NoDisponible, alAcabar)
            return
        }
        if (enCurso != null) {
            rechazar(clave, Resultado.Ocupado, alAcabar)
            return
        }
        enCurso = clave
        alAcabarActual = alAcabar
        guardarActual = guardar
        val app = c.applicationContext
        ensureBackgroundThread {
            val pcm = try {
                decodificar(app, uri)
            } catch (_: Exception) {
                null
            }
            handler.post {
                if (pcm == null || pcm.isEmpty()) {
                    terminar(app, clave, Resultado.Error)
                } else {
                    try {
                        Sesion(app, clave, pcm).empezar()
                    } catch (_: Exception) {
                        terminar(app, clave, Resultado.NoDisponible)
                    }
                }
            }
        }
    }

    private fun prefs(c: Context) = c.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    private fun avisar(clave: String, r: Resultado) {
        handler.post { oyentes[clave]?.invoke(r) }
    }

    private fun terminar(c: Context, clave: String, r: Resultado) {
        if (r is Resultado.Texto && guardarActual) prefs(c).edit().putString(clave, r.texto).apply()
        val alAcabar = alAcabarActual
        if (enCurso == clave) {
            enCurso = null
            alAcabarActual = null
            guardarActual = true
        }
        avisar(clave, r)
        if (alAcabar != null) handler.post { alAcabar(r) }
    }

    /** Idiomas a probar: el del teléfono si es español o catalán, y si no o no está, español. */
    private fun candidatos(): List<String> {
        val l = Locale.getDefault()
        val propio = if (l.language == "es" || l.language == "ca") {
            if (l.country.isNullOrEmpty()) "${l.language}-ES" else l.toLanguageTag()
        } else {
            null
        }
        return listOfNotNull(propio, IDIOMA_POR_DEFECTO).distinct()
    }

    private fun buscar(lista: List<String>, tag: String): String? =
        lista.firstOrNull { it.equals(tag, true) }
            ?: lista.firstOrNull { it.substringBefore('-').equals(tag.substringBefore('-'), true) }

    @RequiresApi(Build.VERSION_CODES.TIRAMISU)
    private class Sesion(val c: Context, val clave: String, val pcm: ShortArray) {
        private val reconocedor = SpeechRecognizer.createOnDeviceSpeechRecognizer(c)
        private val texto = StringBuilder()
        private var tuberia: Array<ParcelFileDescriptor>? = null
        private var acabada = false
        private val timeout = Runnable { acabar(if (texto.isNotBlank()) null else Resultado.Error) }

        fun empezar() {
            val candidatos = candidatos()
            reconocedor.checkRecognitionSupport(intent(candidatos.first(), null), c.mainExecutor, object : RecognitionSupportCallback {
                override fun onSupportResult(s: RecognitionSupport) {
                    candidatos.firstNotNullOfOrNull { buscar(s.installedOnDeviceLanguages, it) }?.let {
                        lanzar(it)
                        return
                    }
                    if (candidatos.any { buscar(s.pendingOnDeviceLanguages, it) != null }) {
                        acabar(Resultado.DescargandoIdioma)
                        return
                    }
                    candidatos.firstNotNullOfOrNull { buscar(s.supportedOnDeviceLanguages, it) }?.let {
                        descargar(it)
                        return
                    }
                    acabar(Resultado.NoDisponible)
                }

                // Hay reconocedores que no responden a la consulta: se prueba directamente.
                override fun onError(error: Int) = lanzar(candidatos.first())
            })
        }

        private fun descargar(idioma: String) {
            try {
                reconocedor.triggerModelDownload(intent(idioma, null))
            } catch (_: Exception) {
            }
            acabar(Resultado.DescargandoIdioma)
        }

        private fun intent(idioma: String, fuente: ParcelFileDescriptor?) = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
            putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
            putExtra(RecognizerIntent.EXTRA_LANGUAGE, idioma)
            putExtra(RecognizerIntent.EXTRA_PREFER_OFFLINE, true)
            putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, false)
            putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 1)
            if (fuente != null) {
                putExtra(RecognizerIntent.EXTRA_AUDIO_SOURCE, fuente)
                putExtra(RecognizerIntent.EXTRA_AUDIO_SOURCE_CHANNEL_COUNT, 1)
                putExtra(RecognizerIntent.EXTRA_AUDIO_SOURCE_ENCODING, AudioFormat.ENCODING_PCM_16BIT)
                putExtra(RecognizerIntent.EXTRA_AUDIO_SOURCE_SAMPLING_RATE, RATE)
                // Sesión por segmentos: el audio entero, aunque tenga pausas, en vez de cortar en el primer silencio.
                putExtra(RecognizerIntent.EXTRA_SEGMENTED_SESSION, RecognizerIntent.EXTRA_AUDIO_SOURCE)
            }
        }

        private fun lanzar(idioma: String) {
            if (acabada) return
            val par = try {
                ParcelFileDescriptor.createPipe()
            } catch (_: IOException) {
                acabar(Resultado.Error)
                return
            }
            tuberia = par
            reconocedor.setRecognitionListener(oyente(idioma))
            reconocedor.startListening(intent(idioma, par[0]))
            escribir(par[1])
            handler.postDelayed(timeout, pcm.size * 1000L / RATE + TIMEOUT_EXTRA_MS)
        }

        /** Escribe el PCM (y un segundo de silencio para que el reconocedor cierre la última frase) en la tubería. */
        private fun escribir(destino: ParcelFileDescriptor) {
            ensureBackgroundThread {
                try {
                    FileOutputStream(destino.fileDescriptor).use { out ->
                        val buf = ByteBuffer.allocate(RATE * 2).order(ByteOrder.LITTLE_ENDIAN)
                        var i = 0
                        while (i < pcm.size) {
                            buf.clear()
                            val fin = min(i + RATE, pcm.size)
                            for (j in i until fin) buf.putShort(pcm[j])
                            out.write(buf.array(), 0, buf.position())
                            i = fin
                        }
                        out.write(ByteArray(RATE * 2))
                    }
                } catch (_: IOException) {
                    // El reconocedor cerró su lado (terminó o falló): no hay nada más que hacer.
                } finally {
                    try {
                        destino.close()
                    } catch (_: IOException) {
                    }
                }
            }
        }

        private fun oyente(idioma: String) = object : RecognitionListener {
            override fun onSegmentResults(segmentResults: Bundle) = anadir(segmentResults)

            override fun onEndOfSegmentedSession() = acabar(null)

            override fun onResults(results: Bundle) {
                anadir(results)
                acabar(null)
            }

            override fun onError(error: Int) {
                when {
                    texto.isNotBlank() -> acabar(null)
                    error == SpeechRecognizer.ERROR_NO_MATCH || error == SpeechRecognizer.ERROR_SPEECH_TIMEOUT -> acabar(Resultado.SinVoz)
                    error == SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS -> acabar(Resultado.FaltaPermiso)
                    error == SpeechRecognizer.ERROR_RECOGNIZER_BUSY -> acabar(Resultado.Ocupado)
                    error == SpeechRecognizer.ERROR_LANGUAGE_NOT_SUPPORTED || error == SpeechRecognizer.ERROR_LANGUAGE_UNAVAILABLE -> descargar(idioma)
                    else -> acabar(Resultado.Error)
                }
            }

            override fun onReadyForSpeech(params: Bundle?) = Unit
            override fun onBeginningOfSpeech() = Unit
            override fun onRmsChanged(rmsdB: Float) = Unit
            override fun onBufferReceived(buffer: ByteArray?) = Unit
            override fun onEndOfSpeech() = Unit
            override fun onPartialResults(partialResults: Bundle?) = Unit
            override fun onEvent(eventType: Int, params: Bundle?) = Unit
        }

        private fun anadir(b: Bundle) {
            val frase = b.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)?.firstOrNull()?.trim().orEmpty()
            if (frase.isNotEmpty()) {
                if (texto.isNotEmpty()) texto.append(' ')
                texto.append(frase)
            }
        }

        /** [r] null = lo que se haya reconocido (o «sin voz» si nada). */
        private fun acabar(r: Resultado?) {
            if (acabada) return
            acabada = true
            handler.removeCallbacks(timeout)
            try {
                reconocedor.cancel()
                reconocedor.destroy()
            } catch (_: Exception) {
            }
            tuberia?.forEach {
                try {
                    it.close()
                } catch (_: IOException) {
                }
            }
            val final = r ?: if (texto.isNotBlank()) Resultado.Texto(texto.toString()) else Resultado.SinVoz
            terminar(c, clave, final)
        }
    }

    /** Decodifica el audio (AMR, AAC, Opus, MP3…) a PCM 16 bits mono a 16 kHz. */
    private fun decodificar(c: Context, uri: Uri): ShortArray? {
        val extractor = MediaExtractor()
        var codec: MediaCodec? = null
        try {
            extractor.setDataSource(c, uri, null)
            val pista = (0 until extractor.trackCount).firstOrNull {
                extractor.getTrackFormat(it).getString(MediaFormat.KEY_MIME)?.startsWith("audio/") == true
            } ?: return null
            extractor.selectTrack(pista)
            val formato = extractor.getTrackFormat(pista)
            var rate = formato.getInteger(MediaFormat.KEY_SAMPLE_RATE)
            var canales = formato.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
            var flotante = false
            val decoder = MediaCodec.createDecoderByType(formato.getString(MediaFormat.KEY_MIME)!!)
            codec = decoder
            decoder.configure(formato, null, null, 0)
            decoder.start()

            val salida = Muestras()
            val info = MediaCodec.BufferInfo()
            var finEntrada = false
            while (true) {
                if (!finEntrada) {
                    val entrada = decoder.dequeueInputBuffer(TIMEOUT_US)
                    if (entrada >= 0) {
                        val n = extractor.readSampleData(decoder.getInputBuffer(entrada)!!, 0)
                        if (n < 0) {
                            decoder.queueInputBuffer(entrada, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                            finEntrada = true
                        } else {
                            decoder.queueInputBuffer(entrada, 0, n, extractor.sampleTime, 0)
                            extractor.advance()
                        }
                    }
                }
                val idx = decoder.dequeueOutputBuffer(info, TIMEOUT_US)
                if (idx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                    val f = decoder.outputFormat
                    rate = f.getInteger(MediaFormat.KEY_SAMPLE_RATE)
                    canales = f.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
                    flotante = f.containsKey(MediaFormat.KEY_PCM_ENCODING) &&
                        f.getInteger(MediaFormat.KEY_PCM_ENCODING) == AudioFormat.ENCODING_PCM_FLOAT
                } else if (idx >= 0) {
                    val buf = decoder.getOutputBuffer(idx)!!.order(ByteOrder.nativeOrder())
                    buf.position(info.offset)
                    buf.limit(info.offset + info.size)
                    leerMono(buf, canales, flotante, salida)
                    decoder.releaseOutputBuffer(idx, false)
                    val lleno = salida.size >= MAX_SEGUNDOS.toLong() * rate
                    if (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0 || lleno) break
                }
            }
            return remuestrear(salida.toArray(), rate, RATE)
        } finally {
            try {
                codec?.stop()
            } catch (_: Exception) {
            }
            codec?.release()
            extractor.release()
        }
    }

    private fun leerMono(buf: ByteBuffer, canales: Int, flotante: Boolean, salida: Muestras) {
        val ch = canales.coerceAtLeast(1)
        if (flotante) {
            val f = buf.asFloatBuffer()
            while (f.remaining() >= ch) {
                var suma = 0f
                repeat(ch) { suma += f.get() }
                salida.add(((suma / ch).coerceIn(-1f, 1f) * Short.MAX_VALUE).toInt().toShort())
            }
        } else {
            val s = buf.asShortBuffer()
            while (s.remaining() >= ch) {
                var suma = 0
                repeat(ch) { suma += s.get() }
                salida.add((suma / ch).toShort())
            }
        }
    }

    /** Cambio de frecuencia sencillo: media por ventana al bajar, interpolación lineal al subir. Basta para voz. */
    private fun remuestrear(entrada: ShortArray, de: Int, a: Int): ShortArray {
        if (de == a || entrada.isEmpty() || de <= 0) return entrada
        val ratio = de.toDouble() / a
        val n = (entrada.size / ratio).toInt()
        val salida = ShortArray(n)
        for (i in 0 until n) {
            salida[i] = if (ratio > 1) {
                val ini = (i * ratio).toInt()
                val fin = min(((i + 1) * ratio).toInt(), entrada.size).coerceAtLeast(ini + 1)
                var suma = 0L
                for (j in ini until fin) suma += entrada[j]
                (suma / (fin - ini)).toInt().toShort()
            } else {
                val pos = i * ratio
                val j = pos.toInt()
                val a0 = entrada[j]
                val a1 = entrada[min(j + 1, entrada.size - 1)]
                (a0 + (a1 - a0) * (pos - j)).toInt().toShort()
            }
        }
        return salida
    }

    private class Muestras {
        private var datos = ShortArray(RATE * 8)
        var size = 0
            private set

        fun add(v: Short) {
            if (size == datos.size) datos = datos.copyOf(datos.size * 2)
            datos[size++] = v
        }

        fun toArray(): ShortArray = datos.copyOf(size)
    }
}
