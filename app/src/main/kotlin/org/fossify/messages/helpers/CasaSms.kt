package org.fossify.messages.helpers

import android.app.role.RoleManager
import android.content.Context
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.provider.Telephony
import org.fossify.messages.extensions.getThreadId
import org.fossify.messages.receivers.SmsReceiver

/** Deja mensajes en la bandeja como SMS recibidos (solo puede la app de SMS predeterminada) y detecta el coche. */
object CasaSms {
    const val OK = 1
    const val NO_PREDETERMINADA = 2
    const val ERROR = 3

    fun esPredeterminada(c: Context): Boolean {
        val rol = runCatching { c.getSystemService(RoleManager::class.java).isRoleHeld(RoleManager.ROLE_SMS) }.getOrDefault(false)
        return rol || runCatching { Telephony.Sms.getDefaultSmsPackage(c) }.getOrNull() == c.packageName
    }

    /** Bloquea (escribe en la bandeja): fuera del hilo principal. */
    fun insertar(c: Context, de: String, texto: String): Int {
        if (!esPredeterminada(c)) return NO_PREDETERMINADA
        return try {
            val app = c.applicationContext
            CasaVigilante.iniciar(app)
            SmsReceiver().handleMessageSync(
                context = app, address = de, subject = "", body = texto, date = System.currentTimeMillis(),
                threadId = app.getThreadId(de), subscriptionId = -1, status = 0
            )
            OK
        } catch (e: Exception) {
            CasaRegistro.anotar(c, "sms: no se pudo guardar (${e.javaClass.simpleName})")
            ERROR
        }
    }

    /** ¿Hay un audio Bluetooth conectado cuyo nombre contiene [nombre]? */
    fun enCoche(c: Context, nombre: String): Boolean {
        if (nombre.isBlank()) return false
        val am = c.getSystemService(Context.AUDIO_SERVICE) as AudioManager
        return runCatching {
            am.getDevices(AudioManager.GET_DEVICES_OUTPUTS).any {
                it.type == AudioDeviceInfo.TYPE_BLUETOOTH_A2DP && it.productName?.contains(nombre, ignoreCase = true) == true
            }
        }.getOrDefault(false)
    }

    /** ¿Toca pasar mensajes ahora? Nunca silenciado; sin la opción «solo en el coche» siempre; con ella, solo con el coche conectado. */
    fun puedePasar(c: Context, cfg: CasaConfig): Boolean = !cfg.silenciado && (!cfg.soloEnCoche || CasaBluetooth.conectado(c, cfg))
}
