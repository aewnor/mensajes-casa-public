package org.fossify.messages.helpers

import android.content.Context
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** Los últimos 100 eventos de la parte «casa» (avisos, Home Assistant, notificaciones, comandos), para diagnosticar desde la pantalla. */
object CasaRegistro {
    private const val MAX = 100
    private const val CERCA = 4
    private const val SEPARADOR = " · "
    private val REPETIDA = Regex(""" \(×(\d+) desde ([^)]*)\)$""")

    private fun fichero(c: Context) = File(c.applicationContext.filesDir, "casa_registro.txt")

    @Synchronized
    fun anotar(c: Context, texto: String) {
        val hora = SimpleDateFormat("dd/MM HH:mm:ss", Locale.getDefault()).format(Date())
        val lineas = juntar(todas(c), hora, texto.replace('\n', ' '))
        runCatching { fichero(c).cambiarPor(c, lineas.joinToString("\n")) }
    }

    /**
     * Pone la línea arriba. Si lo mismo ya está entre las últimas, se queda en una con la cuenta y desde cuándo: con Home
     * Assistant caído, los reintentos echaban del registro todo lo demás.
     */
    internal fun juntar(lineas: List<String>, hora: String, texto: String): List<String> {
        val i = lineas.take(CERCA).indexOfFirst { it.substringAfter(SEPARADOR).replace(REPETIDA, "") == texto }
        if (i < 0) return (listOf(hora + SEPARADOR + texto) + lineas).take(MAX)
        val antes = REPETIDA.find(lineas[i])
        val veces = (antes?.groupValues?.get(1)?.toIntOrNull() ?: 1) + 1
        val desde = antes?.groupValues?.get(2) ?: lineas[i].substringBefore(SEPARADOR)
        return listOf("$hora$SEPARADOR$texto (×$veces desde $desde)") + lineas.filterIndexed { j, _ -> j != i }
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
