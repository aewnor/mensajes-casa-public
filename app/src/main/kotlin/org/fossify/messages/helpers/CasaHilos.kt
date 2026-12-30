package org.fossify.messages.helpers

import android.content.Context
import android.os.PowerManager
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.ThreadFactory
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit

/**
 * Trabajo de fondo de la parte «casa». `ensureBackgroundThread` solo abre un hilo si se llama desde el principal: desde
 * cualquier otro lo hace ahí mismo, y una petición lenta a Home Assistant paraba el vigilante de la bandeja (y con él todos
 * los SMS) o la lectura del WebSocket. Cada cola hace lo suyo por orden, y un fallo se apunta en vez de tumbar la app.
 */
object CasaHilos {
    /** Envíos a Home Assistant: respuestas, comandos y sensores. */
    val ha = Cola("casa-ha-envios")

    /** Assist, aparte: una frase puede tardar más de un minuto en volver. */
    val assist = Cola("casa-assist")

    /** Lo que se dicta a un chat o a una app. */
    val chats = Cola("casa-chats")

    /** Notificaciones de otras apps, en el orden en que llegan. */
    val puente = Cola("casa-puente")

    /** Avisos que llegan de Home Assistant, para dejarlos en la bandeja. */
    val avisos = Cola("casa-avisos")

    class Cola internal constructor(private val nombre: String) {
        // un hilo que se va si no hay nada que hacer
        private val ejecutor = ThreadPoolExecutor(1, 1, 30, TimeUnit.SECONDS, LinkedBlockingQueue(), ThreadFactory { Thread(it, nombre) })
            .apply { allowCoreThreadTimeOut(true) }

        fun lanzar(c: Context, trabajo: () -> Unit) {
            val app = c.applicationContext
            ejecutor.execute {
                runCatching(trabajo).onFailure { CasaRegistro.anotar(app, "error interno en $nombre: ${it.javaClass.simpleName}") }
            }
        }
    }
}

/** Hace [trabajo] sin que el móvil se duerma a mitad con la pantalla apagada (como mucho [maxMs]). */
internal inline fun <T> conMovilDespierto(c: Context, maxMs: Long, trabajo: () -> T): T {
    val despierto = (c.applicationContext.getSystemService(Context.POWER_SERVICE) as PowerManager)
        .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "mensajescasa:trabajo")
        .apply { setReferenceCounted(false); acquire(maxMs) }
    try {
        return trabajo()
    } finally {
        runCatching { despierto.release() }
    }
}
