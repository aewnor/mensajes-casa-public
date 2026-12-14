package org.fossify.messages.receivers

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import org.fossify.messages.helpers.CasaActualizacion
import org.fossify.messages.helpers.CasaConfig
import org.fossify.messages.services.CasaHaService

/** Al arrancar el móvil o actualizar la app, vuelve a levantar la conexión con Home Assistant si estaba activada. */
class CasaBootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val cfg = CasaConfig(context)
        if (intent.action == Intent.ACTION_MY_PACKAGE_REPLACED) runCatching { CasaActualizacion.alActualizarse(context) }
        if (cfg.haMobileApp && cfg.haRegistrado) runCatching { CasaHaService.aplicar(context) }
    }
}
