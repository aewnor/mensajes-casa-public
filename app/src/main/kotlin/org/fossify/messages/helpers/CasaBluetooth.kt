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
import android.os.Build
import androidx.core.content.IntentCompat
import org.fossify.messages.services.CasaHaService
import java.util.concurrent.ConcurrentHashMap

/**
 * Qué dispositivos Bluetooth (el coche) están conectados. Se comparan por dirección MAC. El estado sale de los avisos
 * ACL_CONNECTED/DISCONNECTED (mientras la app está viva), de los perfiles A2DP y HEADSET al arrancar y del audio Bluetooth
 * que ve el AudioManager.
 */
object CasaBluetooth {
    data class Dispositivo(val mac: String, val nombre: String)

    private val conectados = ConcurrentHashMap.newKeySet<String>()
    private var vigilando = false

    /** ¿Hay algún coche elegido conectado? Lo último que se avisó. */
    private var enCoche = false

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
        val app = c.applicationContext
        val filtro = IntentFilter().apply {
            addAction(BluetoothDevice.ACTION_ACL_CONNECTED)
            addAction(BluetoothDevice.ACTION_ACL_DISCONNECTED)
            addAction(BluetoothAdapter.ACTION_STATE_CHANGED)
        }
        val receptor = object : BroadcastReceiver() {
            override fun onReceive(ctx: Context, i: Intent) {
                if (i.action == BluetoothAdapter.ACTION_STATE_CHANGED) {
                    if (i.getIntExtra(BluetoothAdapter.EXTRA_STATE, -1) != BluetoothAdapter.STATE_OFF) return
                    conectados.clear() // Bluetooth apagado: no queda nada conectado
                } else {
                    val d = IntentCompat.getParcelableExtra(i, BluetoothDevice.EXTRA_DEVICE, BluetoothDevice::class.java) ?: return
                    val mac = d.address.uppercase()
                    if (i.action == BluetoothDevice.ACTION_ACL_CONNECTED) conectados.add(mac) else conectados.remove(mac)
                }
                revisarCoche(app, yaEstaba = false)
            }
        }
        // exportado: estos avisos los manda el proceso de Bluetooth, que no es el del sistema, y a un receptor sin exportar no
        // le llegan. Solo puede mandarlos Android (son avisos protegidos), así que ninguna otra app puede imitarlos
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            app.registerReceiver(receptor, filtro, Context.RECEIVER_EXPORTED)
        } else {
            app.registerReceiver(receptor, filtro)
        }
        vigilando = true
        leerPerfiles(app)
    }

    /** Tras dar el permiso o cambiar los dispositivos elegidos: vuelve a mirar qué hay conectado. */
    fun releer(c: Context) {
        revisarCoche(c.applicationContext, yaEstaba = true)
        leerPerfiles(c.applicationContext)
    }

    /**
     * Avisa si ha cambiado que haya un coche elegido conectado. [yaEstaba]: lo estaba antes de mirarlo (la app acaba de
     * arrancar), así que no es un viaje nuevo y se respeta lo que se hubiera silenciado.
     */
    @Synchronized
    private fun revisarCoche(c: Context, yaEstaba: Boolean) {
        val cfg = CasaConfig(c)
        val coche = cfg.bluetoothDispositivos().firstOrNull { it.mac in conectados }
        if ((coche != null) == enCoche) return
        enCoche = coche != null
        if (coche == null) CasaCoche.desconectado(c) else CasaCoche.conectado(c, coche.nombre, yaEstaba)
        if (coche != null) CasaHaService.asegurar(c)
        if (cfg.haMobileApp && cfg.haRegistrado) CasaHilos.ha.lanzar(c) { CasaHa.actualizarCoche(c) }
    }

    /** Los dispositivos que ya estaban conectados cuando arrancó la app. */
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
                        revisarCoche(c, yaEstaba = true)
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
