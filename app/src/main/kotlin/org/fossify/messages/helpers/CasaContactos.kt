package org.fossify.messages.helpers

import android.Manifest
import android.content.ContentProviderOperation
import android.content.Context
import android.content.pm.PackageManager
import android.provider.ContactsContract

/**
 * Contactos de comando: un nombre (lo que se dice en el coche, «enviar mensaje a home1») con un número ficticio. Lo que el coche
 * escribe a ese número va a Home Assistant como comando con el id del contacto. El Tesla sincroniza la agenda del móvil por
 * Bluetooth (PBAP), así que cada contacto se crea también en los contactos del sistema, con la organización «Casa» para poder
 * reconocerlos.
 */
object CasaContactos {
    const val ORGANIZACION = "Casa"
    private val CHAT = Regex("""^\+?34900000(\d{3})$""")

    fun tienePermiso(c: Context): Boolean =
        c.checkSelfPermission(Manifest.permission.WRITE_CONTACTS) == PackageManager.PERMISSION_GRANTED &&
            c.checkSelfPermission(Manifest.permission.READ_CONTACTS) == PackageManager.PERMISSION_GRANTED

    /** Primer número libre del rango reservado +34900000001…099. */
    fun siguienteNumero(cfg: CasaConfig): String {
        val usados = cfg.contactos().map { CasaConfig.digitos(it.numero) }.toSet()
        for (n in 1..99) {
            val num = String.format(java.util.Locale.ROOT, "+34900000%03d", n)
            if (CasaConfig.digitos(num) !in usados) return num
        }
        return ""
    }

    /** null si vale; si no, el motivo. Un número escrito por el usuario nunca se corrige: solo se avisa. */
    fun validar(cfg: CasaConfig, anterior: CasaConfig.Contacto?, nuevo: CasaConfig.Contacto): String? {
        if (nuevo.nombre.isBlank()) return "Falta el nombre"
        if (!Regex("""^\+\d{9,15}$""").matches(nuevo.numero)) return "El número debe empezar por + y llevar de 9 a 15 dígitos (los españoles: +34 y 9 dígitos)"
        CHAT.matchEntire(nuevo.numero)?.let {
            if (it.groupValues[1].toInt() >= 100) return "Ese número está reservado para chats (100…899)"
        }
        val otros = cfg.contactos().filter { it != anterior }
        if (otros.any { CasaConfig.digitos(it.numero) == CasaConfig.digitos(nuevo.numero) }) return "Ya hay un contacto con ese número"
        if (otros.any { it.nombre.equals(nuevo.nombre, ignoreCase = true) }) return "Ya hay un contacto con ese nombre"
        if (nuevo.id.isBlank()) return "Falta el id"
        return null
    }

    fun guardar(c: Context, anterior: CasaConfig.Contacto?, nuevo: CasaConfig.Contacto) {
        val cfg = CasaConfig(c)
        cfg.contactos(cfg.contactos().filter { it != anterior } + nuevo)
        if (tienePermiso(c)) {
            if (anterior != null) borrarDelSistema(c, anterior)
            crearEnSistema(c, nuevo)
        }
    }

    fun borrar(c: Context, contacto: CasaConfig.Contacto) {
        val cfg = CasaConfig(c)
        cfg.contactos(cfg.contactos().filter { it != contacto })
        if (tienePermiso(c)) borrarDelSistema(c, contacto)
    }

    /** Añade a la agenda del sistema el contacto de una app («WhatsApp», «Telegram»…) con su número: el coche dirá «mensaje de WhatsApp». */
    fun anadirApp(c: Context, nombre: String, numero: String): Boolean {
        if (!tienePermiso(c)) return false
        val k = CasaConfig.Contacto(nombre, numero, "", false, "")
        borrarDelSistema(c, k)
        crearEnSistema(c, k)
        return true
    }

    /** Crea todos los que falten en el sistema (al conceder el permiso por primera vez). */
    fun sincronizar(c: Context) {
        if (!tienePermiso(c)) return
        CasaConfig(c).contactos().forEach { borrarDelSistema(c, it); crearEnSistema(c, it) }
    }

    private fun crearEnSistema(c: Context, k: CasaConfig.Contacto) {
        val ops = ArrayList<ContentProviderOperation>()
        // sin cuenta: contacto local del móvil
        ops.add(
            ContentProviderOperation.newInsert(ContactsContract.RawContacts.CONTENT_URI)
                .withValue(ContactsContract.RawContacts.ACCOUNT_TYPE, null)
                .withValue(ContactsContract.RawContacts.ACCOUNT_NAME, null).build()
        )
        ops.add(
            ContentProviderOperation.newInsert(ContactsContract.Data.CONTENT_URI)
                .withValueBackReference(ContactsContract.Data.RAW_CONTACT_ID, 0)
                .withValue(ContactsContract.Data.MIMETYPE, ContactsContract.CommonDataKinds.StructuredName.CONTENT_ITEM_TYPE)
                .withValue(ContactsContract.CommonDataKinds.StructuredName.DISPLAY_NAME, k.nombre).build()
        )
        ops.add(
            ContentProviderOperation.newInsert(ContactsContract.Data.CONTENT_URI)
                .withValueBackReference(ContactsContract.Data.RAW_CONTACT_ID, 0)
                .withValue(ContactsContract.Data.MIMETYPE, ContactsContract.CommonDataKinds.Phone.CONTENT_ITEM_TYPE)
                .withValue(ContactsContract.CommonDataKinds.Phone.NUMBER, k.numero)
                .withValue(ContactsContract.CommonDataKinds.Phone.TYPE, ContactsContract.CommonDataKinds.Phone.TYPE_MOBILE).build()
        )
        ops.add(
            ContentProviderOperation.newInsert(ContactsContract.Data.CONTENT_URI)
                .withValueBackReference(ContactsContract.Data.RAW_CONTACT_ID, 0)
                .withValue(ContactsContract.Data.MIMETYPE, ContactsContract.CommonDataKinds.Organization.CONTENT_ITEM_TYPE)
                .withValue(ContactsContract.CommonDataKinds.Organization.COMPANY, ORGANIZACION).build()
        )
        runCatching { c.contentResolver.applyBatch(ContactsContract.AUTHORITY, ops) }
            .onFailure { CasaRegistro.anotar(c, "contactos: no se pudo crear «${k.nombre}» (${it.message})") }
    }

    /** Borra del sistema los contactos de la organización «Casa» que tengan el nombre o el número de [k]. */
    private fun borrarDelSistema(c: Context, k: CasaConfig.Contacto) {
        runCatching {
            val ids = HashSet<Long>()
            // los de la organización «Casa»
            val casa = HashSet<Long>()
            c.contentResolver.query(
                ContactsContract.Data.CONTENT_URI, arrayOf(ContactsContract.Data.RAW_CONTACT_ID),
                "${ContactsContract.Data.MIMETYPE} = ? AND ${ContactsContract.CommonDataKinds.Organization.COMPANY} = ?",
                arrayOf(ContactsContract.CommonDataKinds.Organization.CONTENT_ITEM_TYPE, ORGANIZACION), null
            )?.use { while (it.moveToNext()) casa.add(it.getLong(0)) }
            c.contentResolver.query(
                ContactsContract.Data.CONTENT_URI,
                arrayOf(ContactsContract.Data.RAW_CONTACT_ID, ContactsContract.Data.MIMETYPE, ContactsContract.Data.DATA1),
                null, null, null
            )?.use {
                while (it.moveToNext()) {
                    val raw = it.getLong(0)
                    if (raw !in casa) continue
                    val mime = it.getString(1)
                    val dato = it.getString(2).orEmpty()
                    if ((mime == ContactsContract.CommonDataKinds.Phone.CONTENT_ITEM_TYPE && CasaConfig.digitos(dato) == CasaConfig.digitos(k.numero)) ||
                        (mime == ContactsContract.CommonDataKinds.StructuredName.CONTENT_ITEM_TYPE && dato.equals(k.nombre, ignoreCase = true))
                    ) ids.add(raw)
                }
            }
            ids.forEach {
                c.contentResolver.delete(
                    ContactsContract.RawContacts.CONTENT_URI.buildUpon().appendQueryParameter(ContactsContract.CALLER_IS_SYNCADAPTER, "true").build(),
                    "${ContactsContract.RawContacts._ID} = ?", arrayOf(it.toString())
                )
            }
        }
    }
}
