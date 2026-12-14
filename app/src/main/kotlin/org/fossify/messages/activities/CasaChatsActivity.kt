package org.fossify.messages.activities

import android.content.Intent
import android.os.Bundle
import android.view.LayoutInflater
import android.view.ViewGroup
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import org.fossify.commons.extensions.applyColorFilter
import org.fossify.commons.extensions.beGone
import org.fossify.commons.extensions.beVisible
import org.fossify.commons.extensions.beVisibleIf
import org.fossify.commons.extensions.formatDateOrTime
import org.fossify.commons.extensions.getProperTextColor
import org.fossify.commons.extensions.updateTextColors
import org.fossify.commons.extensions.viewBinding
import org.fossify.commons.helpers.NavigationIcon
import org.fossify.commons.helpers.ensureBackgroundThread
import org.fossify.messages.R
import org.fossify.messages.databinding.ActivityCasaChatsBinding
import org.fossify.messages.databinding.ItemCasaConversacionBinding
import org.fossify.messages.extensions.config
import org.fossify.messages.extensions.getMessages
import org.fossify.messages.extensions.messagesDB
import org.fossify.messages.helpers.CasaChats
import org.fossify.messages.helpers.CasaConfig
import org.fossify.messages.helpers.THREAD_ID
import org.fossify.messages.helpers.THREAD_TITLE
import org.fossify.messages.models.Message
import org.fossify.messages.services.NotificationBridgeService

/**
 * La conversación de una app (WhatsApp…) separada por chats: todos sus mensajes llegan del mismo número y aquí se enseñan
 * agrupados por contacto o grupo, el más reciente arriba. Tocando uno se abren solo sus mensajes; el lápiz pone su apodo
 * (lo que lee el coche). Arriba, «Todos los mensajes» abre la conversación completa.
 */
class CasaChatsActivity : SimpleActivity() {
    companion object {
        const val EXTRA_PAQUETE = "casa_paquete"
        private const val LIMITE = 3000

        /** Abre la lista de chats de la app [paquete], cuya conversación (número de la app) es [threadId]. */
        fun abrir(a: android.app.Activity, threadId: Long, titulo: String, paquete: String) {
            a.startActivity(
                Intent(a, CasaChatsActivity::class.java)
                    .putExtra(THREAD_ID, threadId)
                    .putExtra(THREAD_TITLE, titulo)
                    .putExtra(EXTRA_PAQUETE, paquete)
            )
        }
    }

    private val binding by viewBinding(ActivityCasaChatsBinding::inflate)
    private lateinit var cfg: CasaConfig
    private var threadId = 0L
    private var titulo = ""
    private var paquete = ""
    private var chats: List<CasaChats.Chat> = emptyList()
    private val adaptador = Adaptador()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(binding.root)
        cfg = CasaConfig(this)
        threadId = intent.getLongExtra(THREAD_ID, 0L)
        paquete = intent.getStringExtra(EXTRA_PAQUETE).orEmpty()
        titulo = intent.getStringExtra(THREAD_TITLE).orEmpty().ifEmpty { NotificationBridgeService.etiquetaDe(this, paquete) }
        if (threadId == 0L || paquete.isEmpty()) {
            finish()
            return
        }
        binding.casaChatsToolbar.title = titulo
        setupEdgeToEdge(padBottomImeAndSystem = listOf(binding.casaChatsList))
        binding.casaChatsList.layoutManager = LinearLayoutManager(this)
        binding.casaChatsList.adapter = adaptador
    }

    override fun onResume() {
        super.onResume()
        setupTopAppBar(binding.casaChatsAppbar, NavigationIcon.Arrow)
        updateTextColors(binding.casaChatsWrapper)
        cargar()
    }

    private fun cargar() {
        ensureBackgroundThread {
            var mensajes: List<Message> = getMessages(threadId, limit = LIMITE)
            if (config.useRecycleBin) {
                val papelera = runCatching { messagesDB.getThreadMessagesFromRecycleBin(threadId) }.getOrDefault(emptyList())
                    .map { it.getStableId() }.toSet()
                mensajes = mensajes.filter { it.getStableId() !in papelera }
            }
            val numero = cfg.numeroDeApp(paquete)
            val lista = CasaChats.agrupar(this, cfg, paquete, numero, mensajes)
            runOnUiThread {
                chats = lista
                adaptador.notifyDataSetChanged()
            }
        }
    }

    /** Abre la conversación de la app; con [chat], solo los mensajes de ese chat. */
    private fun abrirConversacion(chat: CasaChats.Chat?) {
        Intent(this, ThreadActivity::class.java).apply {
            putExtra(THREAD_ID, threadId)
            putExtra(THREAD_TITLE, chat?.let { tituloDe(it) } ?: titulo)
            if (chat != null) {
                putExtra(ThreadActivity.CASA_CHAT, chat.clave.ifEmpty { CasaChats.OTROS })
                putExtra(EXTRA_PAQUETE, paquete)
            }
            startActivity(this)
        }
    }

    private fun tituloDe(c: CasaChats.Chat) = if (c.grupo == CasaChats.OTROS) getString(R.string.casa_chats_other) else c.titulo

    private inner class Adaptador : RecyclerView.Adapter<RecyclerView.ViewHolder>() {
        override fun getItemCount() = chats.size + 1

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): RecyclerView.ViewHolder =
            object : RecyclerView.ViewHolder(ItemCasaConversacionBinding.inflate(LayoutInflater.from(parent.context), parent, false).root) {}

        override fun onBindViewHolder(holder: RecyclerView.ViewHolder, position: Int) {
            val item = ItemCasaConversacionBinding.bind(holder.itemView)
            item.casaConvEdit.applyColorFilter(getProperTextColor())
            if (position == 0) {
                val total = chats.sumOf { it.mensajes.size }
                val sinLeer = chats.sumOf { it.sinLeer }
                item.casaConvName.text = getString(R.string.casa_chats_all)
                item.casaConvOriginal.beGone()
                item.casaConvSnippet.text = resources.getQuantityString(R.plurals.casa_chats_count, chats.size, chats.size) +
                    " · $total" + if (sinLeer > 0) " · " + getString(R.string.casa_chats_unread, sinLeer) else ""
                item.casaConvDate.text = ""
                item.casaConvEdit.beGone()
                item.root.setOnClickListener { abrirConversacion(null) }
                item.root.setOnLongClickListener(null)
            } else {
                val c = chats[position - 1]
                item.casaConvName.text = tituloDe(c) + if (c.sinLeer > 0) " (${c.sinLeer})" else ""
                // con apodo, debajo el nombre de verdad
                item.casaConvOriginal.text = c.nombre
                item.casaConvOriginal.beVisibleIf(c.apodo.isNotEmpty())
                item.casaConvSnippet.text = c.ultimo.body
                item.casaConvDate.text = (c.ultimo.date * 1000L).formatDateOrTime(
                    context = this@CasaChatsActivity, hideTimeOnOtherDays = true, showCurrentYear = false
                )
                val editable = c.grupo != CasaChats.OTROS
                if (editable) item.casaConvEdit.beVisible() else item.casaConvEdit.beGone()
                val editar = { CasaChats.editarApodo(this@CasaChatsActivity, cfg, paquete, c.nombre) { cargar() } }
                item.casaConvEdit.setOnClickListener { editar() }
                item.root.setOnClickListener { abrirConversacion(c) }
                item.root.setOnLongClickListener {
                    if (editable) editar()
                    editable
                }
            }
            updateTextColors(item.root)
        }
    }
}