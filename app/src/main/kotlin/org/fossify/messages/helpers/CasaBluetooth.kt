package org.fossify.messages.helpers

import android.annotation.SuppressLint
import android.bluetooth.BluetoothA2dp
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothHeadset
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.media.AudioDeviceInfo
import android.media.AudioManager
import java.util.concurrent.ConcurrentHashMap

/**
 * Qué dispositivos Bluetooth (el coche) están conectados. Se comparan por dirección MAC. El estado sale de los avisos
 * ACL_CONNECTED/DISCONNECTED (mientras la app está viva), de los perfiles A2DP y HEADSET al arrancar y del audio Bluetooth
 * que ve el AudioManager.
 */
object CasaBluetooth {
    data class Dispositivo(val mac: String, val nombre: String)

    private val conectados = ConcurrentHashMap.newKeySet<String>()
    @Volatile
    private var vigilando = false

    fun tienePermiso(c: Context): Boolean =
        android.os.Build.VERSION.SDK_INT < 31 ||
            c.checkSelfPermission(android.Manifest.permission.BLUETOOTH_CONNECT) == PackageManager.PERMISSION_GRANTED

    private fun adaptador(c: Context): BluetoothAdapter? =
        c.getSystemService(BluetoothManager::class.java)?.adapter

    /** Dispositivos emparejados (hace falta el permiso BLUETOOTH_CONNECT). */
    @SuppressLint("MissingPermission")
    fun emparejados(c: Context): List<Dispositivo> {
        if (!tienePermiso(c)) return emptyList()
        return runCatching {
            adaptador(c)?.bondedDevices.orEmpty().map { Dispositivo(it.address.uppercase(), it.name ?: it.address) }
                .sortedBy { it.nombre.lowercase() }
        }.getOrDefault(emptyList())
    }

    /** Empieza a seguir las conexiones (desde App.onCreate); es seguro llamarlo varias veces. */
    @Synchronized
    fun vigilar(c: Context) {
        if (vigilando) return
        vigilando = true
        val app = c.applicationContext
        val filtro = IntentFilter().apply {
            addAction(BluetoothDevice.ACTION_ACL_CONNECTED)
            addAction(BluetoothDevice.ACTION_ACL_DISCONNECTED)
        }
        app.registerReceiver(object : BroadcastReceiver() {
            override fun onReceive(ctx: Context, i: Intent) {
                val d = i.getParcelableExtra(BluetoothDevice.EXTRA_DEVICE, BluetoothDevice::class.java) ?: return
                val mac = d.address.uppercase()
                val cfg = CasaConfig(ctx)
                val elegidos = cfg.bluetoothDispositivos().map { it.mac }
                val antes = elegidos.any { it in conectados }
                if (i.action == BluetoothDevice.ACTION_ACL_CONNECTED) conectados.add(mac) else conectados.remove(mac)
                val ahora = elegidos.any { it in conectados }
                if (!antes && ahora) CasaCoche.conectado(ctx, cfg.bluetoothDispositivos().first { it.mac == mac }.nombre)
                if (antes && !ahora) CasaCoche.desconectado(ctx)
                if (cfg.haMobileApp && cfg.haRegistrado && cfg.bluetoothDispositivos().any { it.mac == mac }) {
                    org.fossify.commons.helpers.ensureBackgroundThread { CasaHa.actualizarCoche(ctx) }
                }
            }
        }, filtro, Context.RECEIVER_NOT_EXPORTED) // avisos del sistema: llegan igual y ninguna otra app puede imitarlos
        leerPerfiles(app)
    }

    /** Estado inicial: los dispositivos que ya estaban conectados cuando arrancó la app. */
    @SuppressLint("MissingPermission")
    private fun leerPerfiles(c: Context) {
        if (!tienePermiso(c)) return
        val ad = adaptador(c) ?: return
        for (perfil in intArrayOf(BluetoothProfile.A2DP, BluetoothProfile.HEADSET)) {
            runCatching {
                ad.getProfileProxy(c, object : BluetoothProfile.ServiceListener {
                    override fun onServiceConnected(profile: Int, proxy: BluetoothProfile) {
                        runCatching { proxy.connectedDevices.forEach { conectados.add(it.address.uppercase()) } }
                        ad.closeProfileProxy(profile, proxy)
                    }

                    override fun onServiceDisconnected(profile: Int) {}
                }, perfil)
            }
        }
    }

    /** Direcciones de los audios Bluetooth que ve el AudioManager ahora mismo. */
    private fun porAudio(c: Context): Set<String> {
        val am = c.getSystemService(Context.AUDIO_SERVICE) as AudioManager
        return runCatching {
            am.getDevices(AudioManager.GET_DEVICES_OUTPUTS)
                .filter { it.type == AudioDeviceInfo.TYPE_BLUETOOTH_A2DP || it.type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO }
                .map { it.address.uppercase() }.toSet()
        }.getOrDefault(emptySet())
    }

    /**
     * ¿Hay conectado alguno de los dispositivos elegidos? Sin ninguno elegido (ni nombre antiguo) no hay filtro: true.
     */
    fun conectado(c: Context, cfg: CasaConfig): Boolean {
        val elegidos = cfg.bluetoothDispositivos().map { it.mac }
        if (elegidos.isEmpty() && cfg.bluetoothCoche.isEmpty()) return true
        val ahora = conectados + porAudio(c)
        if (elegidos.any { it in ahora }) return true
        // ajuste antiguo por nombre, mientras no se haya elegido ningún dispositivo
        return elegidos.isEmpty() && CasaSms.enCoche(c, cfg.bluetoothCoche)
    }

    /** Si había un nombre antiguo y ninguna selección, intenta preseleccionar el emparejado que lo contenga. */
    fun migrar(c: Context, cfg: CasaConfig) {
        if (cfg.bluetoothDispositivos().isNotEmpty() || cfg.bluetoothCoche.isEmpty()) return
        val d = emparejados(c).filter { it.nombre.contains(cfg.bluetoothCoche, ignoreCase = true) }
        if (d.isNotEmpty()) {
            cfg.bluetoothDispositivos(d)
            CasaRegistro.anotar(c, "bluetooth: preseleccionado «${d.joinToString { it.nombre }}» a partir de «${cfg.bluetoothCoche}»")
        }
    }
}
