package org.fossify.messages.receivers

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import org.fossify.messages.helpers.CasaCoche

/** Botones del aviso del coche: «Silenciar» y «Reactivar». */
class CasaCocheReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        when (intent.action) {
            CasaCoche.SILENCIAR -> CasaCoche.silenciar(context, true)
            CasaCoche.REACTIVAR -> CasaCoche.silenciar(context, false)
        }
    }
}
