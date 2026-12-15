package org.fossify.messages.receivers

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import org.fossify.messages.helpers.CasaActualizacion

/** Recibe el resultado del instalador de Android para la actualización automática. */
class CasaActualizacionReceiver : BroadcastReceiver() {
    companion object {
        const val EXTRA_TAG = "casa_tag"
    }

    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != CasaActualizacion.ACCION_ESTADO) return
        CasaActualizacion.resultado(context, intent)
    }
}
