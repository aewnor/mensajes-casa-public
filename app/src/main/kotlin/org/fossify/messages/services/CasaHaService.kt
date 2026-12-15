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
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import org.fossify.commons.helpers.ensureBackgroundThread
import org.fossify.messages.R
import org.fossify.messages.activities.CasaActivity
import org.fossify.messages.helpers.CasaAvisos
import org.fossify.messages.helpers.CasaConfig
import org.fossify.messages.helpers.CasaHa
import org.fossify.messages.helpers.CasaRegistro
import org.json.JSONObject

/**
 * Mantiene el WebSocket de Home Assistant: tras autenticarse abre el canal push de mobile_app y cada notificación
 * (`notify.mobile_app_<dispositivo>`) se confirma y se deja como SMS. Reconecta con espera creciente y al volver la red.
 * Las notificaciones enviadas con el canal caído se pierden (HA no las encola).
 */
class CasaHaService : Service() {
    private var ws: WebSocket? = null
    @Volatile
    private var hilo: Thread? = null
    @Volatile
    private var parado = false
    private var red: ConnectivityManager.NetworkCallback? = null
    private val cerrojo = Object()
    private var siguienteId = 10

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val cfg = CasaConfig(this)
        if (!cfg.haMobileApp || !cfg.haRegistrado) {
            stopSelf()
            return START_NOT_STICKY
        }
        crearCanal()
        startForeground(ID, notificacion(estado), ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
        if (hilo?.isAlive == true) {
            // ajustes nuevos (token, registro): reconectar con ellos en vez de seguir con la conexión vieja
            parado = false
            ws?.cancel()
            synchronized(cerrojo) { cerrojo.notifyAll() }
        } else {
            red?.let { runCatching { getSystemService(ConnectivityManager::class.java).unregisterNetworkCallback(it) } }
            parado = false
            hilo = Thread({ bucle() }, "casa-ha").also { it.start() }
            val cm = getSystemService(ConnectivityManager::class.java)
            red = object : ConnectivityManager.NetworkCallback() {
                override fun onAvailable(network: Network) {
                    // vuelve la red (o cambia): reconectar ya, sin esperar el backoff
                    ws?.cancel()
                    synchronized(cerrojo) { cerrojo.notifyAll() }
                }
            }.also { runCatching { cm.registerDefaultNetworkCallback(it) } }
        }
        return START_STICKY
    }

    override fun onDestroy() {
        parado = true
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
        var espera = 2000L
        while (!parado) {
            val cfg = CasaConfig(this)
            if (!cfg.haMobileApp || !cfg.haRegistrado) break
            val inicio = System.currentTimeMillis()
            conectarYEsperar(cfg)
            if (parado) break
            // si estuvo conectado un buen rato, se empieza de nuevo con espera corta
            espera = if (System.currentTimeMillis() - inicio > 60_000) 2000L else minOf(espera * 2, 60_000L)
            actualizar("Desconectado (reintento en ${espera / 1000} s)")
            synchronized(cerrojo) { runCatching { cerrojo.wait(espera) } }
        }
        // token no válido o registro borrado: no tiene sentido seguir en primer plano; al corregirlo, aplicar() lo arranca de nuevo
        if (hilo === Thread.currentThread()) stopSelf()
    }

    /** Una conexión: bloquea hasta que se cierra. */
    private fun conectarYEsperar(cfg: CasaConfig) {
        val url = cfg.haUrl.replaceFirst("https://", "wss://").replaceFirst("http://", "ws://") + "/api/websocket"
        val cerrada = java.util.concurrent.CountDownLatch(1)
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
                            actualizar("Conectado")
                            CasaRegistro.anotar(this@CasaHaService, "ha: canal push abierto")
                            ensureBackgroundThread {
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

            override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                cerrada.countDown()
            }

            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                CasaRegistro.anotar(this@CasaHaService, "ha: websocket caído (${t.message})")
                cerrada.countDown()
            }
        })
        cerrada.await()
        ws = null
        ensureBackgroundThread { runCatching { CasaHa.actualizarPush(this, false) } }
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
        if (texto.isEmpty()) return
        val de = campo("de")?.trim().orEmpty().ifEmpty { e.optString("title").trim() }.ifEmpty { cfg.remitente }
        val aviso = campo("aviso")
        ensureBackgroundThread {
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

        @Volatile
        var estadoGlobal = "Parado"
            private set

        /** Arranca o para el servicio según los ajustes (desde la pantalla o al arrancar el móvil). */
        fun aplicar(c: Context) {
            val cfg = CasaConfig(c)
            val i = Intent(c, CasaHaService::class.java)
            if (cfg.haMobileApp && cfg.haRegistrado) c.startForegroundService(i) else c.stopService(i)
        }
    }
}
