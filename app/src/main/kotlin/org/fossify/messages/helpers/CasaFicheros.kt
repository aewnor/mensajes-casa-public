package org.fossify.messages.helpers

import android.content.Context
import java.io.File

/**
 * Cambia el contenido del fichero de una vez: se escribe aparte (en la caché, que no va en la copia de seguridad) y se pone en
 * su sitio. Con `writeText` directo, si Android mataba la app a medias, el fichero quedaba cortado y se perdía entero.
 */
internal fun File.cambiarPor(c: Context, texto: String) {
    val nuevo = File(c.applicationContext.cacheDir, "$name.nuevo")
    nuevo.writeText(texto)
    if (!nuevo.renameTo(this)) {
        writeText(texto)
        nuevo.delete()
    }
}
