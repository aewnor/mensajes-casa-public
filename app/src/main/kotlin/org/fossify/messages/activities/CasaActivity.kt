package org.fossify.messages.activities

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.DocumentsContract
import android.provider.Settings
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import android.text.InputType
import android.text.format.DateFormat
import android.view.LayoutInflater
import android.widget.EditText
import androidx.core.app.NotificationCompat
import androidx.core.app.Person
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import org.fossify.commons.extensions.toast
import org.fossify.commons.extensions.updateTextColors
import org.fossify.commons.extensions.viewBinding
import org.fossify.commons.helpers.NavigationIcon
import org.fossify.commons.helpers.ensureBackgroundThread
import org.fossify.messages.BuildConfig
import org.fossify.messages.R
import org.fossify.messages.databinding.ActivityCasaBinding
import org.fossify.messages.databinding.ItemCasaChatBinding
import org.fossify.messages.databinding.ItemCasaHeaderBinding
import org.fossify.messages.databinding.ItemCasaMessageBinding
import org.fossify.messages.helpers.CasaActualizacion
import org.fossify.messages.helpers.CasaBluetooth
import org.fossify.messages.helpers.CasaChats
import org.fossify.messages.helpers.CasaCoche
import org.fossify.messages.helpers.CasaConfig
import org.fossify.messages.helpers.CasaHistorial
import org.fossify.messages.helpers.CasaNotasVoz
import org.fossify.messages.helpers.CasaVosk
import org.fossify.messages.helpers.CasaTranscripcion
import org.fossify.messages.helpers.CasaHa
import org.fossify.messages.helpers.CasaRegistro
import org.fossify.messages.helpers.CasaVigilante
import org.fossify.messages.services.CasaHaService
import android.Manifest
import android.os.PowerManager
import android.content.pm.PackageManager
import org.fossify.messages.helpers.CasaSms
import org.fossify.messages.services.NotificationBridgeService

/**
 * Pantalla «Casa»: WhatsApp como SMS (historial de lo que ha visto la app, interruptor por chat) y lo necesario para mandar SMS
 * desde Home Assistant.
 */
class CasaActivity : SimpleActivity() {
    private companion object {
        const val PRUEBA_ID = 4713 // 4712 es el aviso del coche (CasaCoche)
        const val PERMISO_BLUETOOTH = 2
    }

    private val binding by viewBinding(ActivityCasaBinding::inflate)
    private lateinit var cfg: CasaConfig

    /** Selector de la carpeta de notas de voz de WhatsApp: se guarda con permiso de lectura permanente. */
    private val elegirCarpetaNotas = registerForActivityResult(ActivityResultContracts.OpenDocumentTree()) { uri ->
        if (uri == null) return@registerForActivityResult
        runCatching { contentResolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION) }
            .onFailure {
                toast(R.string.casa_voice_notes_error)
                return@registerForActivityResult
            }
        cfg.notasVozCarpeta = uri.toString()
        // el reconocedor propio, para que funcione con la pantalla apagada
        CasaVosk.descargar(this, cfg.vozIdioma)
        setupAjustes()
    }

    /** Selector de la carpeta de imágenes de WhatsApp, también con permiso de lectura permanente. */
    private val elegirCarpetaImagenes = registerForActivityResult(ActivityResultContracts.OpenDocumentTree()) { uri ->
        if (uri == null) return@registerForActivityResult
        runCatching { contentResolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION) }
            .onFailure {
                toast(R.string.casa_voice_notes_error)
                return@registerForActivityResult
            }
        cfg.imagenesCarpeta = uri.toString()
        setupAjustes()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(binding.root)
        cfg = CasaConfig(this)
        cfg.migrar()
        setupEdgeToEdge(padBottomImeAndSystem = listOf(binding.casaScrollview))
        setupMaterialScrollListener(scrollingView = binding.casaScrollview, topAppBar = binding.casaAppbar)
    }

    override fun onPause() {
        super.onPause()
        CasaVosk.alCambiar = null
    }

    override fun onResume() {
        super.onResume()
        // el progreso de la descarga del reconocedor de voz se ve en la fila de los audios
        CasaVosk.alCambiar = { if (!isFinishing && !isDestroyed) setupAjustes() }
        setupTopAppBar(binding.casaAppbar, NavigationIcon.Arrow)
        setupAjustes()
        setupHa()
        setupPruebas()
        pintarListas()
        updateTextColors(binding.casaHolder)
    }

    private fun accesoConcedido(): Boolean =
        Settings.Secure.getString(contentResolver, "enabled_notification_listeners").orEmpty().contains(packageName)

    /** Una pantalla de ajustes de Android (en algún móvil puede no existir). */
    private fun abrirAjustes(accion: String) {
        runCatching { startActivity(Intent(accion)) }.onFailure { toast(org.fossify.commons.R.string.no_app_found) }
    }

    private fun setupAjustes() { binding.apply {
        casaAccess.text = getString(if (accesoConcedido()) R.string.casa_on else R.string.casa_off)
        casaAccessHolder.setOnClickListener { abrirAjustes(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS) }

        casaDefault.text = getString(if (CasaSms.esPredeterminada(this@CasaActivity)) R.string.casa_on else R.string.casa_off_default)
        casaDefaultHolder.setOnClickListener { abrirAjustes(Settings.ACTION_MANAGE_DEFAULT_APPS_SETTINGS) }

        casaWhatsapp.isChecked = cfg.puente
        casaWhatsappHolder.setOnClickListener {
            casaWhatsapp.toggle()
            cfg.puente = casaWhatsapp.isChecked
        }
        casaUpdate.isChecked = cfg.actualizarSola
        casaUpdateHolder.setOnClickListener {
            casaUpdate.toggle()
            cfg.actualizarSola = casaUpdate.isChecked
            if (cfg.actualizarSola) {
                if (!packageManager.canRequestPackageInstalls()) {
                    toast(R.string.casa_update_permission_text)
                    runCatching { startActivity(CasaActualizacion.intentPermiso(this@CasaActivity)) }
                }
                buscarActualizacion(manual = false)
            }
        }
        pintarEstadoActualizacion()
        casaUpdateCheckHolder.setOnClickListener { buscarActualizacion(manual = true) }
        casaDonateHolder.setOnClickListener {
            runCatching { startActivity(Intent(Intent.ACTION_VIEW, Uri.parse("https://www.paypal.me/sergigavilan"))) }
        }
        casaContacts.text = getString(R.string.casa_contacts_summary, cfg.contactos().size)
        casaContactsHolder.setOnClickListener { startActivity(Intent(this@CasaActivity, CasaContactosActivity::class.java)) }
        casaApps.text = getString(R.string.casa_apps_summary, cfg.appsVistas().count { cfg.appActiva(it) })
        casaAppsHolder.setOnClickListener { startActivity(Intent(this@CasaActivity, CasaAppsActivity::class.java)) }
        casaNewApps.isChecked = cfg.appsNuevasActivadas
        casaNewAppsHolder.setOnClickListener {
            casaNewApps.toggle()
            cfg.appsNuevasActivadas = casaNewApps.isChecked
        }
        casaNewChats.isChecked = cfg.chatsNuevosActivados
        casaNewChatsHolder.setOnClickListener {
            casaNewChats.toggle()
            cfg.chatsNuevosActivados = casaNewChats.isChecked
        }
        casaOnlyCar.isChecked = cfg.soloEnCoche
        casaOnlyCarHolder.setOnClickListener {
            casaOnlyCar.toggle()
            cfg.soloEnCoche = casaOnlyCar.isChecked
        }
        casaCarNotice.isChecked = cfg.avisoCoche
        casaCarNoticeHolder.setOnClickListener {
            casaCarNotice.toggle()
            cfg.avisoCoche = casaCarNotice.isChecked
            if (!cfg.avisoCoche) CasaCoche.quitarAviso(this@CasaActivity)
        }
        CasaBluetooth.migrar(this@CasaActivity, cfg)
        casaBluetooth.text = cfg.bluetoothDispositivos().joinToString { it.nombre }
            .ifEmpty { cfg.bluetoothCoche.ifEmpty { getString(R.string.casa_not_set) } }
        casaBluetoothHolder.setOnClickListener { elegirBluetooth() }
        val descarga = CasaVosk.progreso
        casaVoiceNotes.text = when {
            cfg.notasVozCarpeta.isEmpty() -> getString(R.string.casa_voice_notes_off)
            descarga != null -> getString(R.string.casa_voice_notes_downloading, descarga)
            !CasaVosk.listo(this@CasaActivity, cfg.vozIdioma) -> getString(R.string.casa_voice_notes_model_missing)
            else -> getString(
                R.string.casa_voice_notes_on, carpetaLegible(cfg.notasVozCarpeta), CasaVosk.nombreIdioma(cfg.vozIdioma)
            )
        }
        casaVoiceNotesHolder.setOnClickListener { notasDeVoz() }
        casaImages.text = if (cfg.imagenesCarpeta.isEmpty()) getString(R.string.casa_images_off)
        else getString(R.string.casa_images_on, carpetaLegible(cfg.imagenesCarpeta))
        casaImagesHolder.setOnClickListener { imagenes() }

        casaSender.text = cfg.remitente
        casaSenderHolder.setOnClickListener {
            pedirTexto(R.string.casa_default_sender, cfg.remitente) {
                cfg.remitente = it
                setupAjustes()
            }
        }
        casaKey.text = cfg.clave
        casaKeyHolder.setOnClickListener {
            MaterialAlertDialogBuilder(this@CasaActivity)
                .setMessage(R.string.casa_new_key_confirm)
                .setPositiveButton(org.fossify.commons.R.string.ok) { _, _ ->
                    cfg.nuevaClave()
                    setupAjustes()
                }
                .setNegativeButton(org.fossify.commons.R.string.cancel, null)
                .show()
        }
        casaHaExampleHolder.setOnClickListener {
            (getSystemService(CLIPBOARD_SERVICE) as ClipboardManager)
                .setPrimaryClip(ClipData.newPlainText("Mensajes casa", ejemploHa()))
            toast(R.string.casa_copied)
        }
        casaClearHolder.setOnClickListener {
            ensureBackgroundThread {
                CasaHistorial.borrar(this@CasaActivity)
                runOnUiThread { pintarListas() }
            }
        }
    } }

    private fun pintarEstadoActualizacion() {
        val ultima = cfg.actualizacionUltima
        val cuando = if (ultima == 0L) getString(R.string.casa_update_never)
        else DateFormat.getDateFormat(this).format(ultima) + " " + DateFormat.getTimeFormat(this).format(ultima)
        val estado = cfg.actualizacionEstado.ifEmpty { getString(R.string.casa_update_current, BuildConfig.VERSION_NAME) }
        binding.casaUpdateStatus.text = getString(R.string.casa_update_status, estado, cuando)
    }

    private fun buscarActualizacion(manual: Boolean) {
        binding.casaUpdateStatus.text = getString(R.string.casa_update_checking)
        CasaActualizacion.comprobar(this, manual) { runOnUiThread { if (!isFinishing) pintarEstadoActualizacion() } }
    }

    private fun setupHa(): Unit = with(binding) {
        val aviso = CasaHa.avisoUrl(cfg.haUrl)?.let { " · $it" }.orEmpty()
        casaHaStatus.text = when {
            !cfg.haMobileApp -> getString(R.string.casa_off)
            !cfg.haRegistrado -> getString(R.string.casa_ha_not_registered)
            else -> CasaHaService.estadoGlobal + " · " + getString(R.string.casa_ha_queue, CasaHa.pendientes(this@CasaActivity))
        } + aviso
        casaHaOn.isChecked = cfg.haMobileApp
        casaHaOnHolder.setOnClickListener {
            casaHaOn.toggle()
            cfg.haModo = if (casaHaOn.isChecked) "mobile_app" else "heredado"
            if (cfg.haMobileApp && Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
                checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
            ) {
                toast(R.string.casa_notif_permission)
                requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), 1)
            }
            CasaHaService.aplicar(this@CasaActivity)
            casaHaStatus.postDelayed({ setupHa() }, 1500)
        }
        casaHaUrl.text = cfg.haUrl.ifEmpty { getString(R.string.casa_not_set) }
        casaHaUrlHolder.setOnClickListener { pedirTexto(R.string.casa_ha_url, cfg.haUrl) { cfg.haUrl = it; setupHa() } }
        casaHaToken.text = if (cfg.haToken.isEmpty()) getString(R.string.casa_not_set) else getString(R.string.casa_set)
        casaHaTokenHolder.setOnClickListener { pedirTexto(R.string.casa_ha_token, "", contrasena = true) { cfg.haToken = it; setupHa() } }
        casaHaName.text = cfg.haNombreDispositivo
        casaHaNameHolder.setOnClickListener {
            pedirTexto(R.string.casa_ha_name, cfg.haNombreDispositivo) {
                cfg.haNombreDispositivo = it
                ensureBackgroundThread { CasaHa.actualizarRegistro(this@CasaActivity) }
                setupHa()
            }
        }
        casaHaRegister.text = if (cfg.haRegistrado) getString(R.string.casa_ha_registered_hint) else getString(R.string.casa_ha_register_hint)
        casaHaRegisterHolder.setOnClickListener {
            casaHaRegister.text = "…"
            ensureBackgroundThread {
                val r = CasaHa.registrar(this@CasaActivity)
                cfg.ultimoAviso("registro en HA: $r")
                runOnUiThread {
                    casaHaRegister.text = r
                    if (r.startsWith("OK")) CasaHaService.aplicar(this@CasaActivity)
                    casaHaStatus.postDelayed({ setupHa() }, 1500)
                    pintarRegistro()
                }
            }
        }
        casaBatteryHolder.setOnClickListener {
            val pm = getSystemService(PowerManager::class.java)
            val intent = if (pm.isIgnoringBatteryOptimizations(packageName)) {
                Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS)
            } else {
                Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, Uri.parse("package:$packageName"))
            }
            runCatching { startActivity(intent) }
        }
    }

    /** Activa (eligiendo la carpeta de notas de voz de WhatsApp), cambia o desactiva la transcripción de audios. */
    private fun notasDeVoz() {
        if (cfg.notasVozCarpeta.isEmpty()) {
            elegirCarpeta()
            return
        }
        // falta el reconocedor propio (o falló la descarga): se descarga al tocar
        if (CasaVosk.progreso == null && !CasaVosk.listo(this, cfg.vozIdioma)) {
            CasaVosk.descargar(this, cfg.vozIdioma)
            setupAjustes()
            return
        }
        val otro = CasaVosk.idiomas().firstOrNull { it != cfg.vozIdioma } ?: cfg.vozIdioma
        MaterialAlertDialogBuilder(this)
            .setTitle(R.string.casa_voice_notes)
            .setMessage(getString(R.string.casa_voice_notes_hint, CasaVosk.nombreIdioma(cfg.vozIdioma)))
            .setPositiveButton(R.string.casa_voice_notes_change) { _, _ -> elegirCarpeta() }
            .setNeutralButton(getString(R.string.casa_voice_notes_language, CasaVosk.nombreIdioma(otro))) { _, _ ->
                // un idioma cada vez: se baja el nuevo y se borra el otro para no ocupar espacio de más
                cfg.vozIdioma = otro
                CasaVosk.borrarOtros(this, otro)
                CasaVosk.descargar(this, otro)
                setupAjustes()
            }
            .setNegativeButton(R.string.casa_voice_notes_disable) { _, _ ->
                runCatching {
                    contentResolver.releasePersistableUriPermission(Uri.parse(cfg.notasVozCarpeta), Intent.FLAG_GRANT_READ_URI_PERMISSION)
                }
                cfg.notasVozCarpeta = ""
                setupAjustes()
            }
            .show()
    }

    /** Activa (eligiendo la carpeta de imágenes de WhatsApp), cambia o desactiva la lectura del texto de las imágenes. */
    private fun imagenes() {
        if (cfg.imagenesCarpeta.isEmpty()) {
            elegirCarpetaDeImagenes()
            return
        }
        MaterialAlertDialogBuilder(this)
            .setTitle(R.string.casa_images)
            .setMessage(R.string.casa_images_hint)
            .setPositiveButton(R.string.casa_voice_notes_change) { _, _ -> elegirCarpetaDeImagenes() }
            .setNegativeButton(R.string.casa_voice_notes_disable) { _, _ ->
                runCatching {
                    contentResolver.releasePersistableUriPermission(Uri.parse(cfg.imagenesCarpeta), Intent.FLAG_GRANT_READ_URI_PERMISSION)
                }
                cfg.imagenesCarpeta = ""
                setupAjustes()
            }
            .setNeutralButton(org.fossify.commons.R.string.cancel, null)
            .show()
    }

    private fun elegirCarpetaDeImagenes() {
        toast(R.string.casa_images_pick, Toast.LENGTH_LONG)
        runCatching { elegirCarpetaImagenes.launch(org.fossify.messages.helpers.CasaImagenes.carpetaInicial()) }
            .onFailure { toast(R.string.casa_voice_notes_error) }
    }

    private fun elegirCarpeta() {
        toast(R.string.casa_voice_notes_pick, Toast.LENGTH_LONG)
        runCatching { elegirCarpetaNotas.launch(CasaNotasVoz.carpetaInicial()) }
            .onFailure { toast(R.string.casa_voice_notes_error) }
    }

    /** «primary:Android/media/com.whatsapp/…/WhatsApp Voice Notes» → «WhatsApp Voice Notes». */
    private fun carpetaLegible(arbol: String): String =
        runCatching { DocumentsContract.getTreeDocumentId(Uri.parse(arbol)).substringAfterLast('/').substringAfter(':') }
            .getOrDefault(arbol)

    /** Lista de dispositivos emparejados con selección múltiple (hace falta BLUETOOTH_CONNECT). */
    private fun elegirBluetooth() {
        if (!CasaBluetooth.tienePermiso(this)) {
            toast(R.string.casa_bt_permission)
            requestPermissions(arrayOf(Manifest.permission.BLUETOOTH_CONNECT), PERMISO_BLUETOOTH)
            return
        }
        val lista = CasaBluetooth.emparejados(this)
        if (lista.isEmpty()) {
            toast(R.string.casa_bt_none)
            return
        }
        val marcados = cfg.bluetoothDispositivos().map { it.mac }.toSet()
        val estado = BooleanArray(lista.size) { lista[it].mac in marcados }
        MaterialAlertDialogBuilder(this)
            .setTitle(R.string.casa_car_bluetooth)
            .setMultiChoiceItems(lista.map { "${it.nombre}  (${it.mac})" }.toTypedArray(), estado) { _, i, on -> estado[i] = on }
            .setPositiveButton(org.fossify.commons.R.string.ok) { _, _ ->
                cfg.bluetoothDispositivos(lista.filterIndexed { i, _ -> estado[i] })
                CasaBluetooth.releer(this)
                setupAjustes()
            }
            .setNegativeButton(org.fossify.commons.R.string.cancel, null)
            .show()
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode != PERMISO_BLUETOOTH || !CasaBluetooth.tienePermiso(this)) return
        CasaBluetooth.releer(this)
        elegirBluetooth()
    }

    private fun setupPruebas(): Unit = with(binding) {
        casaTestSms.text = getString(R.string.casa_not_tested)
        casaTestSmsHolder.setOnClickListener {
            casaTestSms.text = "…"
            ensureBackgroundThread {
                val r = org.fossify.messages.helpers.CasaSms.insertar(this@CasaActivity, cfg.remitente, "Prueba de Mensajes casa")
                val t = when (r) {
                    CasaSms.OK -> "OK: SMS de prueba guardado"
                    CasaSms.NO_PREDETERMINADA -> "Error: no es la app de SMS predeterminada (NO_PREDETERMINADA)"
                    else -> "Error: no se pudo guardar (código $r)"
                }
                cfg.ultimoAviso("prueba SMS local: $t")
                runOnUiThread {
                    casaTestSms.text = t
                    if (r == CasaSms.NO_PREDETERMINADA) abrirAjustes(Settings.ACTION_MANAGE_DEFAULT_APPS_SETTINGS)
                    pintarRegistro()
                }
            }
        }
        casaTestHa.text = getString(R.string.casa_not_tested)
        casaTestHaHolder.setOnClickListener {
            casaTestHa.text = "…"
            ensureBackgroundThread {
                val t = when {
                    !cfg.haMobileApp -> "Error: activa la integración Mobile App"
                    !cfg.haRegistrado -> "Error: el dispositivo no está registrado en HA"
                    CasaHa.prueba(this@CasaActivity, "boton") -> "OK: evento mensajes_casa_test enviado · push " + CasaHaService.estadoGlobal
                    else -> "Error: no se pudo enviar el evento (mira el registro)"
                }
                cfg.ultimoAviso("prueba HA: $t")
                runOnUiThread {
                    casaTestHa.text = t
                    pintarRegistro()
                }
            }
        }
        casaTestReply.text = getString(R.string.casa_not_tested)
        casaTestReplyHolder.setOnClickListener {
            ensureBackgroundThread {
                val t = CasaVigilante.enviarRespuesta(this@CasaActivity, "test", "+34900000000", "Respuesta de prueba")
                runOnUiThread {
                    casaTestReply.text = t
                    pintarRegistro()
                }
            }
        }
        casaTestNotif.text = getString(R.string.casa_not_tested)
        casaTestNotifHolder.setOnClickListener { probarNotificacion() }
        pintarRegistro()
    }

    /** Lanza una notificación de chat de esta misma app (se acepta unos segundos) y mira si el lector la pasa a SMS. */
    private fun probarNotificacion() {
        if (!accesoConcedido()) {
            binding.casaTestNotif.text = getString(R.string.casa_test_notif_noaccess)
            return
        }
        binding.casaTestNotif.text = "…"
        val nm = getSystemService(android.app.NotificationManager::class.java)
        nm.createNotificationChannel(android.app.NotificationChannel("prueba", getString(R.string.casa_test_channel), android.app.NotificationManager.IMPORTANCE_LOW))
        val persona = Person.Builder().setName("Prueba").build()
        val yo = Person.Builder().setName("Yo").build()
        val estilo = NotificationCompat.MessagingStyle(yo)
            .addMessage("Mensaje de prueba del lector de notificaciones", System.currentTimeMillis(), persona)
        val n = NotificationCompat.Builder(this, "prueba")
            .setSmallIcon(android.R.drawable.stat_notify_chat)
            .setContentTitle("Prueba")
            .setStyle(estilo)
            .addExtras(Bundle().apply { putBoolean(NotificationBridgeService.EXTRA_PRUEBA, true) })
            .setAutoCancel(true)
            .build()
        NotificationBridgeService.pruebaHasta = System.currentTimeMillis() + 20_000
        val antes = System.currentTimeMillis()
        nm.notify(PRUEBA_ID, n)
        ensureBackgroundThread {
            Thread.sleep(4000)
            val paso = CasaHistorial.todas(this).any { it.t >= antes - 1000 && it.chat == "Prueba" && it.enviado }
            val t = if (paso) "OK: el lector vio la notificación y la pasó a SMS" else "Error: no pasó (¿acceso a notificaciones, app de SMS predeterminada?)"
            cfg.ultimoAviso("prueba notificación: $t")
            nm.cancel(PRUEBA_ID)
            runOnUiThread {
                binding.casaTestNotif.text = t
                pintarRegistro()
            }
        }
    }

    private fun pintarRegistro() {
        ensureBackgroundThread {
            val l = CasaRegistro.todas(this).joinToString("\n")
            runOnUiThread {
                binding.casaLog.text = l.ifEmpty { "-" }
                plegable(binding.casaLogLabel, getString(R.string.casa_log), "registro", listOf(binding.casaLog))
            }
        }
    }

    /** Un script de Home Assistant listo para pegar: manda un SMS a este móvil con la app Companion. */
    private fun ejemploHa(): String = """
        # Cambia notify.mobile_app_TU_MOVIL por el servicio de la app Companion de este móvil.
        # El texto va codificado (urlencode) para admitir comas y dos puntos.
        sequence:
          - action: notify.mobile_app_TU_MOVIL
            data:
              message: command_broadcast_intent
              data:
                intent_action: es.sergi.mensajescasa.MENSAJE
                intent_package_name: $packageName
                intent_extras: "clave:${cfg.clave},de:${cfg.remitente},texto_url:{{ texto | urlencode }}"
        # Extras opcionales: aviso:1 (solo si el móvil va en el coche), id:abc (la respuesta del coche va a Home Assistant con ese id)
    """.trimIndent()

    private fun pedirTexto(titulo: Int, actual: String, contrasena: Boolean = false, alGuardar: (String) -> Unit) {
        val campo = EditText(this).apply {
            setText(actual)
            inputType = InputType.TYPE_CLASS_TEXT or if (contrasena) InputType.TYPE_TEXT_VARIATION_PASSWORD else 0
            setSingleLine()
        }
        MaterialAlertDialogBuilder(this)
            .setTitle(titulo)
            .setView(campo)
            .setPositiveButton(org.fossify.commons.R.string.ok) { _, _ -> alGuardar(campo.text.toString()) }
            .setNegativeButton(org.fossify.commons.R.string.cancel, null)
            .show()
    }

    /** Lo plegado o desplegado de la pantalla (historial, registro, conversaciones abiertas del historial). */
    private val ui by lazy { getSharedPreferences("casa_ui", MODE_PRIVATE) }
    private val abiertas = HashSet<String>()

    private fun plegable(etiqueta: android.widget.TextView, texto: String, clave: String, contenido: List<android.view.View>, alCambiar: () -> Unit = {}) {
        val abierto = ui.getBoolean(clave, false)
        etiqueta.text = (if (abierto) "▾ " else "▸ ") + texto
        contenido.forEach { it.visibility = if (abierto) android.view.View.VISIBLE else android.view.View.GONE }
        etiqueta.setOnClickListener {
            ui.edit().putBoolean(clave, !abierto).apply()
            plegable(etiqueta, texto, clave, contenido, alCambiar)
            alCambiar()
        }
    }

    /** La conversación de una clave sin repetidos; aquí cada app va aparte, no en un «Otros» común. */
    private fun grupoDe(clave: String): String =
        if (clave.startsWith("@")) clave else CasaChats.grupoDe(clave)

    private fun pintarListas() {
        ensureBackgroundThread {
            cfg.juntarRepetidos()
            val historial = CasaHistorial.todas(this).asReversed()
            val chats = cfg.chats().filter { !it.startsWith("@") }
            val etiquetas = (chats.map { it.substringBefore('|') } + historial.map { it.clave.removePrefix("@").substringBefore('|') }).toSet()
                .associateWith { NotificationBridgeService.etiquetaDe(this, it) }
            val activos = chats.associateWith { cfg.chatActivo(it) }
            val apodos = chats.associateWith { cfg.apodo(it.substringBefore('|'), it.substringAfter('|')) }.filterValues { it.isNotEmpty() }
            runOnUiThread {
                binding.casaChats.removeAllViews()
                binding.casaChatsEmpty.visibility = if (chats.isEmpty()) android.view.View.VISIBLE else android.view.View.GONE
                // agrupado por app y sin repetir: la misma conversación en dos paquetes (o repetida) sale una vez y las dos claves cambian juntas
                val porApp = chats.groupBy { etiquetas[it.substringBefore('|')].orEmpty() }.toSortedMap(String.CASE_INSENSITIVE_ORDER)
                porApp.forEach { (app, claves) ->
                    val cabecera = ItemCasaHeaderBinding.inflate(LayoutInflater.from(this), binding.casaChats, false)
                    cabecera.casaHeader.text = app
                    binding.casaChats.addView(cabecera.root)
                    claves.groupBy { CasaConfig.nombreLimpio(it.substringAfter('|')).lowercase() }.toSortedMap().forEach { (_, grupo) ->
                        val item = ItemCasaChatBinding.inflate(LayoutInflater.from(this), binding.casaChats, false)
                        item.casaChatSwitch.text = CasaConfig.nombreLimpio(grupo[0].substringAfter('|'))
                        item.casaChatSwitch.isChecked = grupo.any { activos[it] == true }
                        item.root.setOnClickListener {
                            item.casaChatSwitch.toggle()
                            grupo.forEach { k -> cfg.chatActivo(k, item.casaChatSwitch.isChecked) }
                        }
                        // pulsación larga: el apodo que lee el coche
                        val paquete = grupo[0].substringBefore('|')
                        val nombre = CasaConfig.nombreLimpio(grupo[0].substringAfter('|'))
                        apodos[grupo[0]]?.let { item.casaChatSwitch.text = "$nombre · $it" }
                        val apodo = android.view.View.OnLongClickListener {
                            CasaChats.editarApodo(this, cfg, paquete, nombre) { pintarListas() }
                            true
                        }
                        item.root.setOnLongClickListener(apodo)
                        item.casaChatSwitch.setOnLongClickListener(apodo)
                        binding.casaChats.addView(item.root)
                    }
                }
                pintarHistorial(historial)
                updateTextColors(binding.casaHolder)
            }
        }
    }

    /** Historial plegable y agrupado por conversación: cada una muestra su último mensaje y se abre para ver el resto. */
    private fun pintarHistorial(historial: List<CasaHistorial.Entrada>) {
        val lista = binding.casaHistory
        lista.removeAllViews()
        val formato = DateFormat.getMediumDateFormat(this)
        val hora = DateFormat.getTimeFormat(this)
        fun cuando(t: Long) = java.util.Date(t).let { "${formato.format(it)} ${hora.format(it)}" }
        val inflater = LayoutInflater.from(this)

        val pista = ItemCasaMessageBinding.inflate(inflater, lista, false)
        pista.casaMessageHead.visibility = android.view.View.GONE
        pista.casaMessageText.text = getString(R.string.casa_history_hint)
        pista.casaMessageText.alpha = 0.7f
        lista.addView(pista.root)

        // la más reciente arriba (el historial ya viene del más nuevo al más viejo)
        historial.groupBy { grupoDe(it.clave) }.forEach { (grupo, mensajes) ->
            val ultimo = mensajes.first()
            val nombre = if (ultimo.clave.startsWith("@")) ultimo.app else CasaConfig.nombreLimpio(ultimo.chat)
            val abierta = grupo in abiertas
            val cab = ItemCasaMessageBinding.inflate(inflater, lista, false)
            cab.casaMessageHead.text = (if (abierta) "▾ " else "▸ ") + "${ultimo.app} · $nombre · ${mensajes.size} · ${cuando(ultimo.t)}"
            cab.casaMessageText.text = "${ultimo.quien}: ${ultimo.texto}"
            cab.casaMessageText.maxLines = 2
            cab.casaMessageText.ellipsize = android.text.TextUtils.TruncateAt.END
            cab.casaMessageText.visibility = if (abierta) android.view.View.GONE else android.view.View.VISIBLE
            cab.root.setOnClickListener {
                if (!abiertas.remove(grupo)) abiertas.add(grupo)
                pintarHistorial(historial)
                updateTextColors(binding.casaHistory)
            }
            lista.addView(cab.root)
            if (!abierta) return@forEach
            mensajes.forEach { e ->
                val item = ItemCasaMessageBinding.inflate(inflater, lista, false)
                item.root.setPaddingRelative(item.root.paddingStart * 2, item.root.paddingTop, item.root.paddingEnd, item.root.paddingBottom)
                item.casaMessageHead.text = "${e.quien} · ${cuando(e.t)}" + if (e.enviado) " · SMS" else ""
                item.casaMessageText.text = e.texto
                item.root.setOnClickListener { alternar(e) }
                lista.addView(item.root)
            }
        }
        plegable(binding.casaHistoryLabel, getString(R.string.casa_history) + " (${historial.size})", "historial", listOf(lista, binding.casaClearHolder))
        updateTextColors(lista)
    }

    /** Activa o desactiva la conversación (o la app, si era genérica) de un mensaje desde el propio historial. */
    private fun alternar(e: CasaHistorial.Entrada) {
        if (e.clave.startsWith("@")) {
            val on = !cfg.appActiva(e.clave.substring(1))
            cfg.appActiva(e.clave.substring(1), on)
            toast(getString(if (on) R.string.casa_chat_on else R.string.casa_chat_off, e.app))
        } else {
            // los registros viejos pueden traer el nombre sin limpiar: se usa la clave que hay ahora
            val clave = cfg.chats().firstOrNull { grupoDe(it) == grupoDe(e.clave) } ?: e.clave
            val on = !cfg.chatActivo(clave)
            cfg.chatVisto(clave)
            cfg.chatActivo(clave, on)
            toast(getString(if (on) R.string.casa_chat_on else R.string.casa_chat_off, CasaConfig.nombreLimpio(e.chat)))
        }
        pintarListas()
    }
}
