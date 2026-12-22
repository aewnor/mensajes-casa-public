package org.fossify.messages.services

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.ConnectivityManager
import android.net.Network
import android.os.IBinder
import androidx.core.app.ServiceCompat
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import org.fossify.messages.R
import org.fossify.messages.activities.CasaActivity
import org.fossify.messages.helpers.CasaAvisos
import org.fossify.messages.helpers.CasaConfig
import org.fossify.messages.helpers.CasaHa
import org.fossify.messages.helpers.CasaHilos
import org.fossify.messages.helpers.CasaRegistro
import org.json.JSONObject

/**
 * Mantiene el WebSocket de Home Assistant: tras autenticarse abre el canal push de mobile_app y cada notificación
 * (`notify.mobile_app_<dispositivo>`) se confirma y se deja como SMS. Reconecta con espera creciente y al volver la red; si la
 * URL de los ajustes no responde (la de casa, yendo en el coche), prueba la remota que dio HA al registrarse.
 * Las notificaciones enviadas con el canal caído se pierden (HA no las encola).
 */
class CasaHaService : Service() {
    @Volatile
    private var ws: WebSocket? = null
    @Volatile
    private var hilo: Thread? = null
    @Volatile
    private var parado = false
    private var red: ConnectivityManager.NetworkCallback? = null
    private var ultimaRed: Network? = null
    private val cerrojo = Object()
    private var despertar = false
    private var siguienteId = 10

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val cfg = CasaConfig(this)
        if (!cfg.haMobileApp || !cfg.haRegistrado) {
            stopSelf()
            return START_NOT_STICKY
        }
        crearCanal()
        // Android puede no dejar pasar a primer plano si relanza el servicio con la app en segundo plano: antes eso la tumbaba
        val enMarcha = runCatching {
            ServiceCompat.startForeground(this, ID, notificacion(estado), ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
        }.onFailure { CasaRegistro.anotar(this, "ha: Android no deja arrancar el servicio (${it.javaClass.simpleName})") }.isSuccess
        if (!enMarcha) {
            stopSelf()
            return START_NOT_STICKY
        }
        vivo = true
        if (hilo?.isAlive == true) {
            // ajustes nuevos (token, registro): reconectar con ellos en vez de seguir con la conexión vieja
            parado = false
            reconectar()
        } else {
            red?.let { runCatching { getSystemService(ConnectivityManager::class.java).unregisterNetworkCallback(it) } }
            parado = false
            hilo = Thread({ bucle() }, "casa-ha").also { it.start() }
            val cm = getSystemService(ConnectivityManager::class.java)
            ultimaRed = cm.activeNetwork
            red = object : ConnectivityManager.NetworkCallback() {
                override fun onAvailable(network: Network) {
                    // Android anuncia la red que ya había nada más registrarse: no hay que cortar por eso
                    if (network == ultimaRed) return
                    ultimaRed = network
                    // vuelve la red (o cambia): reconectar ya, sin esperar el backoff
                    reconectar()
                }

                override fun onLost(network: Network) {
                    if (network == ultimaRed) ultimaRed = null
                }
            }.also { runCatching { cm.registerDefaultNetworkCallback(it) } }
        }
        return START_STICKY
    }

    /** Corta la conexión (si la hay) y despierta al bucle, aunque todavía no haya llegado a dormirse. */
    private fun reconectar() {
        synchronized(cerrojo) {
            despertar = true
            cerrojo.notifyAll()
        }
        ws?.cancel()
    }

    /** Duerme hasta [ms]; true si lo han despertado antes. */
    private fun dormir(ms: Long): Boolean = synchronized(cerrojo) {
        if (!despertar && !parado) runCatching { cerrojo.wait(ms) }
        despertar
    }

    override fun onDestroy() {
        parado = true
        vivo = false
        red?.let { runCatching { getSystemService(ConnectivityManager::class.java).unregisterNetworkCallback(it) } }
        ws?.close(1000, null)
        synchronized(cerrojo) { cerrojo.notifyAll() }
        hilo = null
        // solo el texto: volver a publicar la notificación dejaría una fija «Parado» que no se puede quitar
        if (estado != TOKEN_MAL) estado = "Parado"
        estadoGlobal = estado
        super.onDestroy()
    }

    @Volatile
    private var estado = "Conectando…"

    private fun actualizar(e: String) {
        estado = e
        estadoGlobal = e
        runCatching { getSystemService(NotificationManager::class.java).notify(ID, notificacion(e)) }
    }

    private fun bucle() {
        var espera = ESPERA_MIN
        var intento = 0
        while (!parado) {
            synchronized(cerrojo) { despertar = false }
            val cfg = CasaConfig(this)
            if (!cfg.haMobileApp || !cfg.haRegistrado) break
            val urls = listOf(cfg.haUrl, cfg.haRemoteUiUrl.trimEnd('/')).filter { it.isNotEmpty() }.distinct()
            val inicio = System.currentTimeMillis()
            // una URL mal escrita hace saltar a OkHttp: se dice y se espera, en vez de tumbar la app
            val conectado = runCatching { conectarYEsperar(cfg, urls[intento % urls.size]) }.getOrElse {
                CasaRegistro.anotar(this, "ha: " + if (urls.isEmpty()) "falta la URL" else "la URL no vale (${it.message})")
                false
            }
            if (parado) break
            intento = if (conectado) 0 else intento + 1
            // queda otra dirección por probar en esta vuelta
            if (!conectado && urls.isNotEmpty() && intento % urls.size != 0) continue
            // si estuvo conectado un buen rato, se empieza de nuevo con espera corta
            espera = if (conectado && System.currentTimeMillis() - inicio > 60_000) ESPERA_MIN else minOf(espera * 2, 60_000L)
            actualizar("Desconectado (reintento en ${espera / 1000} s)")
            if (dormir(espera)) {
                espera = ESPERA_MIN
                intento = 0
            }
        }
        // token no válido o registro borrado: no tiene sentido seguir en primer plano; al corregirlo, aplicar() lo arranca de nuevo
        if (hilo === Thread.currentThread()) stopSelf()
    }

    /** Una conexión con [base]: bloquea hasta que se cierra. Devuelve si llegó a abrirse el canal push. */
    private fun conectarYEsperar(cfg: CasaConfig, base: String): Boolean {
        val url = base.replaceFirst("https://", "wss://").replaceFirst("http://", "ws://") + "/api/websocket"
        val cerrada = java.util.concurrent.CountDownLatch(1)
        var abierto = false
        actualizar("Conectando…")
        val cliente = CasaHa.http.newBuilder().pingInterval(30, java.util.concurrent.TimeUnit.SECONDS).readTimeout(0, java.util.concurrent.TimeUnit.SECONDS).build()
        ws = cliente.newWebSocket(Request.Builder().url(url).build(), object : WebSocketListener() {
            override fun onMessage(webSocket: WebSocket, text: String) {
                val j = runCatching { JSONObject(text) }.getOrNull() ?: return
                when (j.optString("type")) {
                    "auth_required" -> webSocket.send(JSONObject().put("type", "auth").put("access_token", cfg.haToken).toString())
                    "auth_ok" -> {
                        webSocket.send(
                            JSONObject().put("id", CANAL_ID).put("type", "mobile_app/push_notification_channel")
                                .put("webhook_id", cfg.haWebhookId).put("support_confirm", true).toString()
                        )
                    }
                    "auth_invalid" -> {
                        CasaRegistro.anotar(this@CasaHaService, "ha: el token no vale (auth_invalid)")
                        actualizar(TOKEN_MAL)
                        parado = true
                        webSocket.close(1000, null)
                    }
                    "result" -> if (j.optInt("id") == CANAL_ID) {
                        if (j.optBoolean("success")) {
                            abierto = true
                            val remota = if (base == cfg.haUrl) "" else " por la dirección remota"
                            actualizar("Conectado$remota")
                            CasaRegistro.anotar(this@CasaHaService, "ha: canal push abierto$remota")
                            // fuera de este hilo, que es el que lee el WebSocket: parado 30 s, la conexión se da por caída
                            CasaHilos.ha.lanzar(this@CasaHaService) {
                                CasaHa.actualizarPush(this@CasaHaService, true)
                                CasaHa.vaciarCola(this@CasaHaService)
                            }
                        } else {
                            val e = j.optJSONObject("error")?.optString("message").orEmpty()
                            CasaRegistro.anotar(this@CasaHaService, "ha: no se pudo abrir el canal push: $e")
                            actualizar("Error: $e")
                            webSocket.close(1000, null)
                        }
                    }
                    "event" -> if (j.optInt("id") == CANAL_ID) notificacion(webSocket, j.optJSONObject("event") ?: return)
                }
            }

            // lo cierra HA (al reiniciarse, por ejemplo): sin contestar, el estado seguía en «Conectado» hasta fallar el ping
            override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                webSocket.close(1000, null)
                cerrada.countDown()
            }

            override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                cerrada.countDown()
            }

            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                CasaRegistro.anotar(this@CasaHaService, "ha: websocket caído (${t.message})")
                cerrada.countDown()
            }
        })
        // ajustes o red nuevos mientras se creaba la conexión: ya no vale
        if (synchronized(cerrojo) { despertar }) ws?.cancel()
        cerrada.await()
        ws = null
        if (abierto) CasaHilos.ha.lanzar(this) { CasaHa.actualizarPush(this, false) }
        return abierto
    }

    /** Llega una notificación: se confirma (hay 10 s) y se pasa a SMS. */
    private fun notificacion(webSocket: WebSocket, e: JSONObject) {
        // solo qué campos trae, no el texto: el registro no debe guardar el contenido de los avisos
        val campos = (e.keys().asSequence() + (e.optJSONObject("data")?.keys()?.asSequence() ?: emptySequence()))
            .filter { it != "message" && it != "data" }.distinct().joinToString(",")
        CasaRegistro.anotar(this, "ha: aviso recibido (campos: $campos)")
        e.optString("hass_confirm_id").takeIf { it.isNotEmpty() }?.let { id ->
            webSocket.send(
                JSONObject().put("id", siguienteId++).put("type", "mobile_app/push_notification_confirm")
                    .put("webhook_id", CasaConfig(this).haWebhookId).put("confirm_id", id).toString()
            )
        }
        val d = e.optJSONObject("data") ?: JSONObject()
        // tolera que los campos lleguen dentro de «data» o sueltos en el evento
        fun campo(k: String): String? = (if (d.has(k)) d.opt(k) else e.opt(k))?.takeIf { it != JSONObject.NULL }?.toString()
        val cfg = CasaConfig(this)
        val texto = e.optString("message").trim()
        // órdenes para la app oficial (borrar una notificación, pedir la ubicación…) que llegan si el aviso va a un grupo
        if (texto.isEmpty() || texto == "clear_notification" || texto == "request_location_update" || texto.startsWith("command_")) return
        val de = campo("de")?.trim().orEmpty().ifEmpty { e.optString("title").trim() }.ifEmpty { cfg.remitente }
        val aviso = campo("aviso")
        CasaHilos.avisos.lanzar(this) {
            CasaAvisos.procesar(
                this, "ha", de, texto, campo("id").orEmpty(), aviso == "1" || aviso == "true", campo("ts")?.toDoubleOrNull()?.toLong() ?: 0L
            )
        }
    }

    private fun crearCanal() {
        getSystemService(NotificationManager::class.java).createNotificationChannel(
            NotificationChannel(CANAL, getString(R.string.casa_ha_channel), NotificationManager.IMPORTANCE_MIN)
        )
    }

    private fun notificacion(estado: String): Notification {
        val abrir = PendingIntent.getActivity(
            this, 0, Intent(this, CasaActivity::class.java), PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        return Notification.Builder(this, CANAL)
            .setSmallIcon(android.R.drawable.stat_notify_chat)
            .setContentTitle(getString(R.string.casa_title))
            .setContentText("Home Assistant: $estado")
            .setContentIntent(abrir)
            .setOngoing(true)
            .build()
    }

    companion object {
        private const val CANAL = "casa_ha"
        private const val ID = 4711
        private const val CANAL_ID = 2
        private const val TOKEN_MAL = "Token no válido"
        private const val ESPERA_MIN = 2000L

        @Volatile
        var estadoGlobal = "Parado"
            private set

        @Volatile
        private var vivo = false

        /** Arranca o para el servicio según los ajustes (desde la pantalla o al arrancar el móvil). */
        fun aplicar(c: Context) {
            val cfg = CasaConfig(c)
            val i = Intent(c, CasaHaService::class.java)
            if (cfg.haMobileApp && cfg.haRegistrado) c.startForegroundService(i) else c.stopService(i)
        }

        /** Al conectar el coche: lo levanta si Android lo había parado; si ya está en marcha no toca la conexión. */
        fun asegurar(c: Context) {
            if (!vivo) runCatching { aplicar(c) }
        }
    }
}
