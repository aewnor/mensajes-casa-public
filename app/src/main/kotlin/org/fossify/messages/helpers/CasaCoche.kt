package org.fossify.messages.helpers

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import org.fossify.messages.R
import org.fossify.messages.activities.CasaActivity
import org.fossify.messages.receivers.CasaCocheReceiver

/**
 * Aviso mientras el coche está conectado, con el botón «Silenciar» (no pasar mensajes hasta la próxima conexión) o
 * «Reactivar». Cada conexión empieza sin silenciar.
 */
object CasaCoche {
    private const val CANAL = "casa_coche"
    private const val ID = 4712
    const val SILENCIAR = "es.sergi.mensajescasa.SILENCIAR"
    const val REACTIVAR = "es.sergi.mensajescasa.REACTIVAR"

    @Volatile
    private var nombre = ""

    fun conectado(c: Context, coche: String, yaEstaba: Boolean = false) {
        val cfg = CasaConfig(c)
        nombre = coche
        if (!yaEstaba) cfg.silenciado = false
        CasaRegistro.anotar(c, if (yaEstaba) "coche: ya estaba conectado «$coche»" else "coche: conectado «$coche»")
        if (cfg.avisoCoche) mostrar(c, cfg)
    }

    fun desconectado(c: Context) {
        CasaConfig(c).silenciado = false
        CasaRegistro.anotar(c, "coche: desconectado")
        quitarAviso(c)
        CasaActualizacion.alDesconectarCoche(c)
    }

    fun silenciar(c: Context, on: Boolean) {
        val cfg = CasaConfig(c)
        cfg.silenciado = on
        cfg.ultimoAviso(if (on) "coche: silenciado hasta la próxima conexión" else "coche: reactivado")
        if (cfg.avisoCoche) mostrar(c, cfg)
    }

    fun quitarAviso(c: Context) = c.getSystemService(NotificationManager::class.java).cancel(ID)

    private fun mostrar(c: Context, cfg: CasaConfig) {
        val nm = c.getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(NotificationChannel(CANAL, c.getString(R.string.casa_car_channel), NotificationManager.IMPORTANCE_LOW))
        val abrir = PendingIntent.getActivity(
            c, 0, Intent(c, CasaActivity::class.java), PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        val accion = if (cfg.silenciado) REACTIVAR else SILENCIAR
        val boton = PendingIntent.getBroadcast(
            c, 0, Intent(c, CasaCocheReceiver::class.java).setAction(accion), PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        val texto = c.getString(if (cfg.silenciado) R.string.casa_car_muted else R.string.casa_car_active)
        val n = Notification.Builder(c, CANAL)
            .setSmallIcon(android.R.drawable.stat_notify_chat)
            .setContentTitle(c.getString(R.string.casa_car_connected, nombre.ifEmpty { "Bluetooth" }))
            .setContentText(texto)
            .setContentIntent(abrir)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .addAction(
                Notification.Action.Builder(
                    null, c.getString(if (cfg.silenciado) R.string.casa_car_unmute else R.string.casa_car_mute), boton
                ).build()
            )
            .build()
        runCatching { nm.notify(ID, n) }
    }
}
