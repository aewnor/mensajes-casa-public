package org.fossify.messages.activities

import android.content.Intent
import android.content.pm.PackageManager
import android.os.Bundle
import android.text.Editable
import android.text.TextWatcher
import android.view.LayoutInflater
import android.view.ViewGroup
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import org.fossify.commons.extensions.toast
import org.fossify.commons.extensions.updateTextColors
import org.fossify.commons.extensions.viewBinding
import org.fossify.commons.helpers.NavigationIcon
import org.fossify.commons.helpers.ensureBackgroundThread
import org.fossify.messages.R
import org.fossify.messages.databinding.ActivityCasaAppsBinding
import org.fossify.messages.databinding.ItemCasaAppBinding
import org.fossify.messages.databinding.ItemCasaHeaderBinding
import org.fossify.messages.helpers.CasaConfig
import org.fossify.messages.helpers.CasaContactos
import org.fossify.messages.services.NotificationBridgeService

/**
 * Qué apps pasan sus notificaciones como SMS: todas las instaladas con buscador y conmutador. Arriba, las que ya han emitido
 * notificaciones. Tocando una app de chat se eligen sus conversaciones.
 */
class CasaAppsActivity : SimpleActivity() {
    private val binding by viewBinding(ActivityCasaAppsBinding::inflate)
    private lateinit var cfg: CasaConfig
    private var apps: List<App> = emptyList()
    private var chatsPorApp: Map<String, Int> = emptyMap()
    private val adaptador = Adaptador()

    private data class App(val paquete: String, val nombre: String)

    private sealed interface Fila {
        data class Cabecera(val texto: String) : Fila
        data class Aplicacion(val app: App, val vista: Boolean) : Fila
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(binding.root)
        cfg = CasaConfig(this)
        cfg.migrar()
        setupEdgeToEdge(padBottomImeAndSystem = listOf(binding.casaAppsList))
        binding.casaAppsList.layoutManager = LinearLayoutManager(this)
        binding.casaAppsList.adapter = adaptador
        binding.casaAppsSearch.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
            override fun onTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
            override fun afterTextChanged(s: Editable?) = pintar()
        })
        ensureBackgroundThread {
            val pm = packageManager
            val launcher = pm.queryIntentActivities(
                Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER), PackageManager.ResolveInfoFlags.of(0)
            ).map { it.activityInfo.packageName }
            val todas = (launcher + cfg.appsVistas()).toSet().filter { it != packageName }
                .map { App(it, NotificationBridgeService.etiquetaDe(this, it)) }
            runOnUiThread {
                apps = todas
                pintar()
            }
        }
    }

    override fun onResume() {
        super.onResume()
        setupTopAppBar(binding.casaAppsAppbar, NavigationIcon.Arrow)
        updateTextColors(binding.casaAppsWrapper)
        // al volver de la ficha de contacto: si la app de contactos no guardó la foto, se pone aquí
        ensureBackgroundThread { CasaContactos.ponerIconos(this) }
    }

    private fun pintar() {
        val q = binding.casaAppsSearch.text.toString().trim()
        val vistas = cfg.appsVistas().toSet()
        // una vez por pintado, no una por fila (cada lectura parsea el JSON de los chats)
        chatsPorApp = cfg.chats().filter { !it.startsWith("@") }.groupingBy { it.substringBefore('|') }.eachCount()
        val orden = compareByDescending<App> { cfg.appActiva(it.paquete) }.thenBy { it.nombre.lowercase() }
        val filtradas = apps.filter { q.isEmpty() || it.nombre.contains(q, ignoreCase = true) || it.paquete.contains(q, ignoreCase = true) }
        val filas = ArrayList<Fila>()
        val con = filtradas.filter { it.paquete in vistas }.sortedWith(orden)
        val sin = filtradas.filter { it.paquete !in vistas }.sortedWith(orden)
        if (con.isNotEmpty()) {
            filas.add(Fila.Cabecera(getString(R.string.casa_apps_seen)))
            con.forEach { filas.add(Fila.Aplicacion(it, true)) }
        }
        if (sin.isNotEmpty()) {
            filas.add(Fila.Cabecera(getString(R.string.casa_apps_all)))
            sin.forEach { filas.add(Fila.Aplicacion(it, false)) }
        }
        adaptador.poner(filas)
    }

    /**
     * Abre la ficha de «nuevo contacto» de la app de contactos con el nombre y el número de la app: el coche anunciará «mensaje
     * de WhatsApp». Así se guarda en la cuenta que el usuario elige (Google…); un contacto creado sin cuenta no lo muestran
     * todas las agendas ni siempre llega al coche.
     */
    private fun anadirAgenda(app: App) {
        ensureBackgroundThread {
            val numero = cfg.chatVisto("@" + app.paquete)
            val existe = numero.isNotEmpty() && CasaContactos.existe(this, numero)
            val foto = CasaContactos.icono(this, app.paquete)
            runOnUiThread {
                when {
                    numero.isEmpty() -> toast(R.string.casa_apps_contact_error)
                    existe -> {
                        toast(getString(R.string.casa_apps_contact_exists, numero))
                        ensureBackgroundThread { CasaContactos.ponerIconos(this) }
                    }
                    else -> {
                        val i = Intent(android.provider.ContactsContract.Intents.Insert.ACTION)
                            .setType(android.provider.ContactsContract.RawContacts.CONTENT_TYPE)
                            .putExtra(android.provider.ContactsContract.Intents.Insert.NAME, app.nombre)
                            .putExtra(android.provider.ContactsContract.Intents.Insert.PHONE, numero)
                            .putExtra(android.provider.ContactsContract.Intents.Insert.COMPANY, CasaContactos.ORGANIZACION)
                            .putExtra("finishActivityOnSaveCompleted", true)
                        if (foto != null) i.putParcelableArrayListExtra(
                            android.provider.ContactsContract.Intents.Insert.DATA,
                            arrayListOf(android.content.ContentValues().apply {
                                put(android.provider.ContactsContract.Data.MIMETYPE, android.provider.ContactsContract.CommonDataKinds.Photo.CONTENT_ITEM_TYPE)
                                put(android.provider.ContactsContract.CommonDataKinds.Photo.PHOTO, foto)
                            })
                        )
                        runCatching { startActivity(i) }.onFailure { toast(R.string.casa_apps_contact_error) }
                    }
                }
                pintar()
            }
        }
    }

    /** Conversaciones vistas de esta app, con un conmutador cada una. */
    private fun conversaciones(app: App) {
        cfg.juntarRepetidos()
        // un chat repetido (mismo nombre limpio) sale una vez y sus claves cambian juntas
        val grupos = cfg.chats().filter { it.startsWith(app.paquete + "|") }
            .groupBy { CasaConfig.nombreLimpio(it.substringAfter('|')).lowercase() }.toSortedMap().values.toList()
        if (grupos.isEmpty()) {
            toast(R.string.casa_apps_no_chats)
            return
        }
        val estado = BooleanArray(grupos.size) { i -> grupos[i].any { cfg.chatActivo(it) } }
        MaterialAlertDialogBuilder(this)
            .setTitle(getString(R.string.casa_apps_chats, app.nombre))
            .setMultiChoiceItems(grupos.map { CasaConfig.nombreLimpio(it[0].substringAfter('|')) }.toTypedArray(), estado) { _, i, on -> estado[i] = on }
            .setPositiveButton(org.fossify.commons.R.string.ok) { _, _ -> grupos.forEachIndexed { i, g -> g.forEach { cfg.chatActivo(it, estado[i]) } } }
            .setNegativeButton(org.fossify.commons.R.string.cancel, null)
            .show()
    }

    private inner class Adaptador : RecyclerView.Adapter<RecyclerView.ViewHolder>() {
        private var filas: List<Fila> = emptyList()

        fun poner(l: List<Fila>) {
            filas = l
            notifyDataSetChanged()
        }

        override fun getItemCount() = filas.size
        override fun getItemViewType(position: Int) = if (filas[position] is Fila.Cabecera) 0 else 1

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): RecyclerView.ViewHolder {
            val inflater = LayoutInflater.from(parent.context)
            return if (viewType == 0) {
                object : RecyclerView.ViewHolder(ItemCasaHeaderBinding.inflate(inflater, parent, false).root) {}
            } else {
                object : RecyclerView.ViewHolder(ItemCasaAppBinding.inflate(inflater, parent, false).root) {}
            }
        }

        override fun onBindViewHolder(holder: RecyclerView.ViewHolder, position: Int) {
            when (val f = filas[position]) {
                is Fila.Cabecera -> (holder.itemView as android.widget.TextView).text = f.texto
                is Fila.Aplicacion -> {
                    val item = ItemCasaAppBinding.bind(holder.itemView)
                    item.casaAppName.text = f.app.nombre
                    val n = chatsPorApp[f.app.paquete] ?: 0
                    val num = cfg.numeroDeApp(f.app.paquete)
                    item.casaAppSub.text = f.app.paquete + (if (num.isNotEmpty()) " · $num" else "") + if (n > 0) " · $n" else ""
                    runCatching { item.casaAppIcon.setImageDrawable(packageManager.getApplicationIcon(f.app.paquete)) }
                    item.casaAppSwitch.setOnCheckedChangeListener(null)
                    item.casaAppSwitch.isChecked = cfg.appActiva(f.app.paquete)
                    item.casaAppSwitch.setOnCheckedChangeListener { _, on -> cfg.appActiva(f.app.paquete, on) }
                    item.casaAppAgenda.setOnClickListener { anadirAgenda(f.app) }
                    item.root.setOnClickListener { if (n > 0) conversaciones(f.app) else item.casaAppSwitch.toggle() }
                    updateTextColors(item.root)
                }
            }
        }
    }
}
