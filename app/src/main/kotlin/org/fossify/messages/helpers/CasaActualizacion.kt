package org.fossify.messages.helpers

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageInfo
import android.content.pm.PackageInstaller
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.provider.Settings
import okhttp3.OkHttpClient
import okhttp3.Request
import org.fossify.commons.helpers.ensureBackgroundThread
import org.fossify.messages.BuildConfig
import org.fossify.messages.R
import org.fossify.messages.receivers.CasaActualizacionReceiver
import org.json.JSONObject
import java.io.File
import java.security.MessageDigest
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Actualización automática desde las releases del repositorio público (sin tokens: la API pública de GitHub).
 *
 * 1. Cada [INTERVALO] (o al tocar «Buscar ahora») se lee la última release no preliminar.
 * 2. Si su `versionCode` es mayor que el instalado, se descarga el APK y se comprueba: sha256 igual al que publica GitHub
 *    para ese fichero, mismo paquete, versión mayor y misma firma que la app instalada. Si algo no cuadra, se borra.
 * 3. Se instala con el instalador de Android. En Android 12+ la app puede actualizarse a sí misma sin preguntar; si Android
 *    pide confirmación, sale una notificación «toca para instalar». Mientras el coche está conectado se espera a que se
 *    desconecte, para no cortar los mensajes en marcha.
 */
object CasaActualizacion {
    /** Repositorio público con las releases (el mismo que enlaza el README). */
    const val REPO = "aewnor/mensajes-casa-public"
    private const val API = "https://api.github.com/repos/$REPO/releases/latest"
    private const val DESCARGAS = "https://github.com/$REPO/releases/download/"
    private val INTERVALO = TimeUnit.HOURS.toMillis(6)
    private val REINTENTO = TimeUnit.HOURS.toMillis(1)
    private const val MAX_BYTES = 80L * 1024 * 1024
    private const val CANAL = "casa_actualizacion"
    private const val ID_NOTIF = 4714
    const val ACCION_ESTADO = "es.sergi.mensajescasa.ACTUALIZACION_ESTADO"

    private val enMarcha = AtomicBoolean(false)

    /** Cuándo volver a probar si la última vez falló (sin red…), o 0. Sin esto, un corte de un minuto costaba 6 horas. */
    @Volatile
    private var reintentarEn = 0L

    private val http: OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS).readTimeout(60, TimeUnit.SECONDS)
        .build()

    private fun fichero(c: Context) = File(File(c.cacheDir, "actualizacion").apply { mkdirs() }, "mensajes-casa.apk")

    /** Llamada barata desde el servicio de notificaciones o al abrir Ajustes: comprueba solo si toca. */
    fun quizaComprobar(c: Context) {
        val cfg = CasaConfig(c)
        if (!cfg.actualizarSola) return
        val cuando = if (reintentarEn > 0) reintentarEn else cfg.actualizacionUltima + INTERVALO
        if (System.currentTimeMillis() < cuando) return
        comprobar(c, manual = false)
    }

    /** Comprueba en segundo plano. [manual] = desde «Buscar ahora»: también funciona con el ajuste apagado y no espera al coche. */
    fun comprobar(c: Context, manual: Boolean, alAcabar: (() -> Unit)? = null) {
        if (!enMarcha.compareAndSet(false, true)) {
            alAcabar?.invoke()
            return
        }
        val ctx = c.applicationContext
        ensureBackgroundThread {
            try {
                buscar(ctx, manual)
                reintentarEn = 0L
            } catch (e: Exception) {
                reintentarEn = System.currentTimeMillis() + REINTENTO
                estado(ctx, ctx.getString(R.string.casa_update_error, e.javaClass.simpleName))
                CasaRegistro.anotar(ctx, "actualización: error ${e.javaClass.simpleName}: ${e.message}")
            } finally {
                enMarcha.set(false)
                alAcabar?.invoke()
            }
        }
    }

    private class Release(val tag: String, val versionCode: Long?, val url: String, val tamano: Long, val sha256: String?)

    private fun buscar(c: Context, manual: Boolean) {
        val cfg = CasaConfig(c)
        val r = ultimaRelease()
        cfg.actualizacionUltima = System.currentTimeMillis()
        if (r == null) return estado(c, c.getString(R.string.casa_update_none_found))
        val instalada = BuildConfig.VERSION_CODE.toLong()
        // sin versionCode en la release, el nombre de la etiqueta decide si hay algo que mirar; la versión real se mira en el APK
        val nueva = r.versionCode?.let { it > instalada } ?: (r.tag.removePrefix("v") != BuildConfig.VERSION_NAME)
        // una release ya descartada (más vieja, firma distinta…) no se vuelve a descargar hasta que cambie
        if (!nueva || (!manual && r.tag == cfg.actualizacionDescartada)) {
            fichero(c).delete()
            return estado(c, c.getString(R.string.casa_update_up_to_date, BuildConfig.VERSION_NAME))
        }
        if (r.sha256 == null) return estado(c, c.getString(R.string.casa_update_no_digest, r.tag))
        if (!r.url.startsWith(DESCARGAS)) return estado(c, c.getString(R.string.casa_update_bad_source))
        if (r.tamano > MAX_BYTES) return estado(c, c.getString(R.string.casa_update_too_big))

        val apk = fichero(c)
        if (!(apk.exists() && sha256(apk) == r.sha256)) {
            estado(c, c.getString(R.string.casa_update_downloading, r.tag))
            descargar(r.url, apk)
            val sha = sha256(apk)
            if (sha != r.sha256) {
                apk.delete()
                CasaRegistro.anotar(c, "actualización: sha256 distinto en ${r.tag}, descartado")
                return estado(c, c.getString(R.string.casa_update_bad_hash, r.tag))
            }
        }
        val motivo = verificar(c, apk)
        if (motivo != null) {
            apk.delete()
            cfg.actualizacionDescartada = r.tag
            CasaRegistro.anotar(c, "actualización: ${r.tag} descartada: $motivo")
            return estado(c, c.getString(R.string.casa_update_rejected, r.tag, motivo))
        }
        cfg.actualizacionPendiente = r.tag
        CasaRegistro.anotar(c, "actualización: ${r.tag} descargada y comprobada")
        if (!manual && cocheConectado(c, cfg)) {
            return estado(c, c.getString(R.string.casa_update_waiting_car, r.tag))
        }
        instalar(c, apk, r.tag)
    }

    private fun ultimaRelease(): Release? {
        val req = Request.Builder().url(API)
            .header("Accept", "application/vnd.github+json")
            .header("User-Agent", "mensajes-casa")
            .build()
        http.newCall(req).execute().use { res ->
            if (res.code == 404) return null
            if (!res.isSuccessful) throw IllegalStateException("HTTP ${res.code}")
            val j = JSONObject(res.body!!.string())
            val tag = j.optString("tag_name")
            val cuerpo = j.optString("body")
            val vc = Regex("""versionCode:\s*(\d+)""").find(cuerpo)?.groupValues?.get(1)?.toLongOrNull()
            val assets = j.optJSONArray("assets") ?: return null
            for (i in 0 until assets.length()) {
                val a = assets.getJSONObject(i)
                if (!a.optString("name").endsWith(".apk")) continue
                val digest = a.optString("digest").takeIf { it.startsWith("sha256:") }?.removePrefix("sha256:")?.lowercase()
                return Release(tag, vc, a.optString("browser_download_url"), a.optLong("size"), digest)
            }
            return null
        }
    }

    private fun descargar(url: String, destino: File) {
        val tmp = File(destino.parentFile, destino.name + ".part")
        http.newCall(Request.Builder().url(url).header("User-Agent", "mensajes-casa").build()).execute().use { res ->
            if (!res.isSuccessful) throw IllegalStateException("HTTP ${res.code}")
            res.body!!.byteStream().use { input ->
                tmp.outputStream().use { out ->
                    val buf = ByteArray(64 * 1024)
                    var total = 0L
                    while (true) {
                        val n = input.read(buf)
                        if (n < 0) break
                        total += n
                        if (total > MAX_BYTES) throw IllegalStateException("APK demasiado grande")
                        out.write(buf, 0, n)
                    }
                }
            }
        }
        if (!tmp.renameTo(destino)) throw IllegalStateException("no se pudo guardar el APK")
    }

    private fun sha256(f: File): String {
        val md = MessageDigest.getInstance("SHA-256")
        f.inputStream().use { input ->
            val buf = ByteArray(64 * 1024)
            while (true) {
                val n = input.read(buf)
                if (n < 0) break
                md.update(buf, 0, n)
            }
        }
        return md.digest().joinToString("") { "%02x".format(it) }
    }

    /** null si el APK es una versión mayor de esta misma app firmada con la misma clave; si no, el motivo. */
    @Suppress("DEPRECATION")
    private fun verificar(c: Context, apk: File): String? {
        val pm = c.packageManager
        val flags = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) PackageManager.GET_SIGNING_CERTIFICATES else 0
        val info: PackageInfo = pm.getPackageArchiveInfo(apk.path, flags) ?: return "APK ilegible"
        if (info.packageName != c.packageName) return "otro paquete (${info.packageName})"
        val versionApk = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) info.longVersionCode else info.versionCode.toLong()
        if (versionApk <= BuildConfig.VERSION_CODE) return "no es más nueva ($versionApk)"
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            val firmas = info.signingInfo?.apkContentsSigners
            if (firmas.isNullOrEmpty()) return "sin firma"
            val todas = firmas.all { pm.hasSigningCertificate(c.packageName, it.toByteArray(), PackageManager.CERT_INPUT_RAW_X509) }
            if (!todas) return "firma distinta"
        }
        // en Android 8 la firma v2 no se puede leer del fichero: la comprueba el propio Android al instalar (no deja
        // actualizar con otra clave)
        return null
    }

    private fun cocheConectado(c: Context, cfg: CasaConfig): Boolean =
        cfg.bluetoothDispositivos().isNotEmpty() && CasaBluetooth.conectado(c, cfg)

    /** Al desconectar el coche: si había una versión esperando, se instala ahora. */
    fun alDesconectarCoche(c: Context) {
        val cfg = CasaConfig(c)
        val tag = cfg.actualizacionPendiente
        if (tag.isEmpty() || !cfg.actualizarSola) return
        val apk = fichero(c)
        if (!apk.exists()) return
        ensureBackgroundThread {
            runCatching { instalar(c.applicationContext, apk, tag) }
                .onFailure { CasaRegistro.anotar(c, "actualización: error al instalar ${it.message}") }
        }
    }

    /** Tras actualizarse la app: limpia el APK descargado. */
    fun alActualizarse(c: Context) {
        val cfg = CasaConfig(c)
        cfg.actualizacionPendiente = ""
        fichero(c).delete()
        cancelarAviso(c)
        estado(c, c.getString(R.string.casa_update_installed, BuildConfig.VERSION_NAME))
        CasaRegistro.anotar(c, "actualización: instalada ${BuildConfig.VERSION_NAME}")
    }

    private fun instalar(c: Context, apk: File, tag: String) {
        val pm = c.packageManager
        if (!pm.canRequestPackageInstalls()) {
            avisar(
                c, c.getString(R.string.casa_update_permission_title), c.getString(R.string.casa_update_permission_text),
                Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, Uri.parse("package:${c.packageName}"))
            )
            return estado(c, c.getString(R.string.casa_update_needs_permission, tag))
        }
        val instalador = pm.packageInstaller
        val params = PackageInstaller.SessionParams(PackageInstaller.SessionParams.MODE_FULL_INSTALL).apply {
            setAppPackageName(c.packageName)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                setRequireUserAction(PackageInstaller.SessionParams.USER_ACTION_NOT_REQUIRED)
            }
        }
        val id = instalador.createSession(params)
        try {
            entregar(c, instalador, id, apk, tag)
        } catch (e: Exception) {
            runCatching { instalador.abandonSession(id) } // si no, se queda ocupando sitio la copia a medias
            throw e
        }
    }

    private fun entregar(c: Context, instalador: PackageInstaller, id: Int, apk: File, tag: String) {
        instalador.openSession(id).use { s ->
            apk.inputStream().use { input ->
                s.openWrite("mensajes-casa.apk", 0, apk.length()).use { out ->
                    input.copyTo(out, 64 * 1024)
                    s.fsync(out)
                }
            }
            val retorno = PendingIntent.getBroadcast(
                c, id,
                Intent(c, CasaActualizacionReceiver::class.java).setAction(ACCION_ESTADO).putExtra(CasaActualizacionReceiver.EXTRA_TAG, tag),
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_MUTABLE
            )
            estado(c, c.getString(R.string.casa_update_installing, tag))
            CasaRegistro.anotar(c, "actualización: instalando $tag")
            s.commit(retorno.intentSender)
        }
    }

    /** Resultado del instalador de Android (desde [CasaActualizacionReceiver]). */
    fun resultado(c: Context, i: Intent) {
        val tag = i.getStringExtra(CasaActualizacionReceiver.EXTRA_TAG).orEmpty()
        when (val st = i.getIntExtra(PackageInstaller.EXTRA_STATUS, PackageInstaller.STATUS_FAILURE)) {
            PackageInstaller.STATUS_PENDING_USER_ACTION -> {
                @Suppress("DEPRECATION")
                val confirmar = (if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU)
                    i.getParcelableExtra(Intent.EXTRA_INTENT, Intent::class.java) else i.getParcelableExtra(Intent.EXTRA_INTENT))
                    ?: return
                avisar(c, c.getString(R.string.casa_update_ready_title, tag), c.getString(R.string.casa_update_ready_text), confirmar)
                estado(c, c.getString(R.string.casa_update_ready, tag))
            }
            PackageInstaller.STATUS_SUCCESS -> CasaRegistro.anotar(c, "actualización: $tag instalada")
            else -> {
                val msg = i.getStringExtra(PackageInstaller.EXTRA_STATUS_MESSAGE).orEmpty()
                CasaRegistro.anotar(c, "actualización: $tag no instalada ($st $msg)")
                estado(c, c.getString(R.string.casa_update_install_failed, tag, msg.ifEmpty { st.toString() }))
            }
        }
    }

    private fun avisar(c: Context, titulo: String, texto: String, destino: Intent) {
        val nm = c.getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(
            NotificationChannel(CANAL, c.getString(R.string.casa_update_channel), NotificationManager.IMPORTANCE_DEFAULT)
        )
        val pi = PendingIntent.getActivity(
            c, ID_NOTIF, destino.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        val n = Notification.Builder(c, CANAL)
            .setSmallIcon(android.R.drawable.stat_sys_download_done)
            .setContentTitle(titulo)
            .setContentText(texto)
            .setStyle(Notification.BigTextStyle().bigText(texto))
            .setContentIntent(pi)
            .setAutoCancel(true)
            .build()
        runCatching { nm.notify(ID_NOTIF, n) }
    }

    private fun cancelarAviso(c: Context) = c.getSystemService(NotificationManager::class.java).cancel(ID_NOTIF)

    private fun estado(c: Context, texto: String) {
        CasaConfig(c).actualizacionEstado = texto
    }

    /** Para la pantalla de ajustes: abrir el ajuste de Android que permite a la app instalar actualizaciones. */
    fun intentPermiso(c: Context) = Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, Uri.parse("package:${c.packageName}"))
}
