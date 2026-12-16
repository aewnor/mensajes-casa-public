package org.fossify.messages.activities

import android.Manifest
import android.os.Bundle
import android.text.InputType
import android.view.LayoutInflater
import android.widget.CheckBox
import android.widget.EditText
import android.widget.LinearLayout
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import org.fossify.commons.extensions.toast
import org.fossify.commons.extensions.updateTextColors
import org.fossify.commons.extensions.viewBinding
import org.fossify.commons.helpers.NavigationIcon
import org.fossify.commons.helpers.ensureBackgroundThread
import org.fossify.messages.R
import org.fossify.messages.databinding.ActivityCasaContactosBinding
import org.fossify.messages.databinding.ItemCasaMessageBinding
import org.fossify.messages.helpers.CasaConfig
import org.fossify.messages.helpers.CasaContactos

/** Contactos de comando («home1» → +34900000001): lo que se les escribe desde el coche va a Home Assistant con su id. */
class CasaContactosActivity : SimpleActivity() {
    private val binding by viewBinding(ActivityCasaContactosBinding::inflate)
    private lateinit var cfg: CasaConfig

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(binding.root)
        cfg = CasaConfig(this)
        setupEdgeToEdge(padBottomImeAndSystem = listOf(binding.casaContactsScroll))
        setupMaterialScrollListener(scrollingView = binding.casaContactsScroll, topAppBar = binding.casaContactsAppbar)
        binding.casaContactsAddHolder.setOnClickListener { editar(null) }
        if (!CasaContactos.tienePermiso(this)) {
            // el Tesla solo ve los contactos del sistema: sin permiso el comando sigue valiendo por el número
            requestPermissions(arrayOf(Manifest.permission.WRITE_CONTACTS, Manifest.permission.READ_CONTACTS), 3)
        }
    }

    override fun onResume() {
        super.onResume()
        setupTopAppBar(binding.casaContactsAppbar, NavigationIcon.Arrow)
        pintar()
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == 3) {
            if (CasaContactos.tienePermiso(this)) ensureBackgroundThread { CasaContactos.sincronizar(this) } else toast(R.string.casa_contacts_no_permission)
        }
    }

    private fun pintar() {
        binding.casaContactsList.removeAllViews()
        cfg.contactos().forEach { k ->
            val item = ItemCasaMessageBinding.inflate(LayoutInflater.from(this), binding.casaContactsList, false)
            item.casaMessageHead.text = (if (k.assist) getString(R.string.casa_contact_assist_short) else "id ${k.id}") + " · ${k.numero}" +
                if (k.prefijo.isNotEmpty()) " · «${k.prefijo}»" else ""
            item.casaMessageText.text = k.nombre
            item.root.setOnClickListener { editar(k) }
            binding.casaContactsList.addView(item.root)
        }
        updateTextColors(binding.casaContactsHolder)
    }

    private fun campo(titulo: Int, valor: String, cuerpo: LinearLayout): EditText =
        EditText(this).apply {
            hint = getString(titulo)
            setText(valor)
            inputType = InputType.TYPE_CLASS_TEXT
            setSingleLine()
            cuerpo.addView(this)
        }

    private fun editar(anterior: CasaConfig.Contacto?) {
        val cuerpo = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            val m = (16 * resources.displayMetrics.density).toInt()
            setPadding(m, m / 2, m, 0)
        }
        // el primero nace como «Casa» con Assist: lo que le dictes («encender calefacción») lo entiende Home Assistant
        val primero = anterior == null && cfg.contactos().isEmpty()
        val nombre = campo(R.string.casa_contact_name, anterior?.nombre ?: if (primero) "Casa" else "", cuerpo)
        val numero = campo(R.string.casa_contact_number, anterior?.numero ?: CasaContactos.siguienteNumero(cfg), cuerpo)
        val id = campo(R.string.casa_contact_id, anterior?.id.orEmpty(), cuerpo)
        val prefijo = campo(R.string.casa_contact_prefix, anterior?.prefijo.orEmpty(), cuerpo)
        val assist = CheckBox(this).apply {
            text = getString(R.string.casa_contact_assist)
            isChecked = anterior?.assist ?: primero
            cuerpo.addView(this)
        }
        val agente = campo(R.string.casa_contact_agent, anterior?.agente.orEmpty(), cuerpo)
        val respuesta = CheckBox(this).apply {
            isChecked = anterior?.respuesta ?: primero
            cuerpo.addView(this)
        }
        // con Assist la respuesta es lo que contesta Home Assistant; sin él, «Enviado». El agente solo cuenta con Assist.
        val ajustar = {
            respuesta.text = getString(if (assist.isChecked) R.string.casa_contact_reply_assist else R.string.casa_contact_reply)
            agente.isEnabled = assist.isChecked
            id.isEnabled = !assist.isChecked
        }
        ajustar()
        assist.setOnCheckedChangeListener { _, _ -> ajustar() }
        val b = MaterialAlertDialogBuilder(this)
            .setTitle(if (anterior == null) R.string.casa_contacts_add else R.string.casa_contact_edit)
            .setView(cuerpo)
            .setPositiveButton(org.fossify.commons.R.string.ok, null)
            .setNegativeButton(org.fossify.commons.R.string.cancel, null)
        if (anterior != null) b.setNeutralButton(R.string.casa_contact_delete) { _, _ ->
            ensureBackgroundThread {
                CasaContactos.borrar(this, anterior)
                runOnUiThread { pintar() }
            }
        }
        val d = b.show()
        // el botón OK no cierra el diálogo si hay un error: se enseña el motivo
        d.getButton(android.app.AlertDialog.BUTTON_POSITIVE).setOnClickListener {
            val n = nombre.text.toString().trim()
            val nuevo = CasaConfig.Contacto(
                n, numero.text.toString().trim(), id.text.toString().trim().ifEmpty { n }, respuesta.isChecked, prefijo.text.toString().trim(),
                assist.isChecked, agente.text.toString().trim()
            )
            val error = CasaContactos.validar(cfg, anterior, nuevo)
            if (error != null) {
                toast(error)
                return@setOnClickListener
            }
            d.dismiss()
            ensureBackgroundThread {
                CasaContactos.guardar(this, anterior, nuevo)
                runOnUiThread {
                    pintar()
                    if (!CasaContactos.tienePermiso(this)) toast(R.string.casa_contacts_no_permission)
                }
            }
        }
    }
}
