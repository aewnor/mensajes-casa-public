package org.fossify.messages.helpers

import android.content.Context

/** Lo que pasa cuando llega un aviso de fuera (broadcast o canal push de Home Assistant): lo mismo para los dos caminos. */
object CasaAvisos {
    const val DESCARTADO = 5
    const val ANTIGUO = 6

    /**
     * Deja [texto] en la bandeja como SMS de [de]. Bloquea (escribe en la bandeja): fuera del hilo principal.
     * @param soloCoche descartar si el móvil no va en el coche (solo se comprueba si hay un coche configurado)
     * @param ts hora del aviso en segundos o milisegundos desde 1970 (0 = no consta)
     * @param id pregunta: lo siguiente que se escriba desde el coche se manda a Home Assistant con este id
     * @return [CasaSms.OK], [CasaSms.NO_PREDETERMINADA], [CasaSms.ERROR], [DESCARTADO] o [ANTIGUO]
     */
    fun procesar(c: Context, origen: String, de: String, texto: String, id: String, soloCoche: Boolean, ts: Long): Int {
        val cfg = CasaConfig(c)
        val tsMs = if (ts in 1..99_999_999_999L) ts * 1000 else ts
        if (tsMs > 0 && System.currentTimeMillis() - tsMs > cfg.avisoMaxMin * 60_000L) {
            cfg.ultimoAviso("$origen: descartado, tiene más de ${cfg.avisoMaxMin} min")
            return ANTIGUO
        }
        if (cfg.silenciado) {
            cfg.ultimoAviso("$origen: descartado, silenciado")
            return DESCARTADO
        }
        if (soloCoche && !CasaBluetooth.conectado(c, cfg)) {
            cfg.ultimoAviso("$origen: descartado, no vas en el coche")
            return DESCARTADO
        }
        // lo que se acabe de dictar es para la pregunta anterior: se reparte antes de poner la nueva
        if (id.isNotEmpty()) CasaVigilante.revisar(c)
        val r = CasaSms.insertar(c, de, texto)
        if (r == CasaSms.OK && id.isNotEmpty()) CasaVigilante.guardarPregunta(c, id, de)
        cfg.ultimoAviso(
            "$origen: " + when (r) {
                CasaSms.OK -> "guardado como SMS de «$de»" + if (id.isNotEmpty()) " (pregunta $id)" else ""
                CasaSms.NO_PREDETERMINADA -> "no es la app de SMS predeterminada"
                else -> "no se pudo guardar (código $r)"
            }
        )
        return r
    }
}
