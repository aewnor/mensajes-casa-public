package org.fossify.messages.helpers

import android.content.Context
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** Los últimos 100 eventos de la parte «casa» (avisos, MQTT, notificaciones, comandos), para diagnosticar desde la pantalla. */
object CasaRegistro {
    private const val MAX = 100

    private fun fichero(c: Context) = File(c.applicationContext.filesDir, "casa_registro.txt")

    @Synchronized
    fun anotar(c: Context, texto: String) {
        val hora = SimpleDateFormat("dd/MM HH:mm:ss", Locale.getDefault()).format(Date())
        val linea = "$hora · ${texto.replace('\n', ' ')}"
        val lineas = (listOf(linea) + todas(c)).take(MAX)
        runCatching { fichero(c).writeText(lineas.joinToString("\n")) }
    }

    /** La más nueva primero. */
    @Synchronized
    fun todas(c: Context): List<String> =
        runCatching { fichero(c).readLines().filter { it.isNotBlank() } }.getOrDefault(emptyList())

    @Synchronized
    fun borrar(c: Context) {
        fichero(c).delete()
    }
}
