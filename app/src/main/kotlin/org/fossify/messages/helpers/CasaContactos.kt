package org.fossify.messages.helpers

import android.Manifest
import android.content.ContentProviderOperation
import android.content.Context
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.drawable.AdaptiveIconDrawable
import android.provider.ContactsContract
import java.io.ByteArrayOutputStream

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
        // con un número de verdad, lo que se le escribe desde el móvil o el coche sale además como SMS a esa persona
        if (!CHAT.matches(nuevo.numero)) return "Usa un número de casa (+34900000001…099): uno de verdad recibiría tus mensajes por SMS"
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

    /** ¿Hay ya en la agenda un contacto con este número? (Sin permiso de lectura: no se sabe, false.) */
    fun existe(c: Context, numero: String): Boolean = runCatching {
        val uri = android.net.Uri.withAppendedPath(ContactsContract.PhoneLookup.CONTENT_FILTER_URI, android.net.Uri.encode(numero))
        c.contentResolver.query(uri, arrayOf(ContactsContract.PhoneLookup._ID), null, null, null)?.use { it.count > 0 } ?: false
    }.getOrDefault(false)

    /**
     * La cuenta donde guardar los contactos: la de Google si hay, si no la que más contactos tiene. Un contacto sin cuenta
     * («solo en el teléfono») no lo enseñan todas las agendas y puede no llegar al coche.
     */
    private fun cuenta(c: Context): Pair<String?, String?> = runCatching {
        val cuentas = HashMap<Pair<String, String>, Int>()
        c.contentResolver.query(
            ContactsContract.RawContacts.CONTENT_URI,
            arrayOf(ContactsContract.RawContacts.ACCOUNT_TYPE, ContactsContract.RawContacts.ACCOUNT_NAME),
            "${ContactsContract.RawContacts.DELETED} = 0", null, null
        )?.use {
            while (it.moveToNext()) {
                val tipo = it.getString(0) ?: continue
                val nombre = it.getString(1) ?: continue
                cuentas.merge(Pair(tipo, nombre), 1, Int::plus)
            }
        }
        val elegida = cuentas.keys.firstOrNull { it.first == "com.google" } ?: cuentas.maxByOrNull { it.value }?.key
        Pair<String?, String?>(elegida?.first, elegida?.second)
    }.getOrDefault(Pair(null, null))

    /** Crea todos los que falten en el sistema (al conceder el permiso por primera vez). */
    fun sincronizar(c: Context) {
        if (!tienePermiso(c)) return
        CasaConfig(c).contactos().filterNot { existe(c, it.numero) }.forEach { crearEnSistema(c, it) }
    }

    private fun crearEnSistema(c: Context, k: CasaConfig.Contacto) {
        val ops = ArrayList<ContentProviderOperation>()
        val (tipo, nombre) = cuenta(c)
        ops.add(
            ContentProviderOperation.newInsert(ContactsContract.RawContacts.CONTENT_URI)
                .withValue(ContactsContract.RawContacts.ACCOUNT_TYPE, tipo)
                .withValue(ContactsContract.RawContacts.ACCOUNT_NAME, nombre).build()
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
        icono(c, c.packageName)?.let { ops.add(fotoOp(it).withValueBackReference(ContactsContract.Data.RAW_CONTACT_ID, 0).build()) }
        runCatching { c.contentResolver.applyBatch(ContactsContract.AUTHORITY, ops) }
            .onFailure { CasaRegistro.anotar(c, "contactos: no se pudo crear «${k.nombre}» (${it.message})") }
    }

    /**
     * El icono de la app como foto de contacto (JPEG cuadrado, fondo blanco). Los iconos adaptativos se pintan a sangre para
     * que el recorte redondo de la agenda los deje como el icono del escritorio.
     */
    fun icono(c: Context, paquete: String): ByteArray? = runCatching {
        val d = c.packageManager.getApplicationIcon(paquete)
        val tam = 512
        val bmp = Bitmap.createBitmap(tam, tam, Bitmap.Config.ARGB_8888)
        val lienzo = Canvas(bmp)
        lienzo.drawColor(Color.WHITE)
        if (d is AdaptiveIconDrawable) {
            // capas de 108 dp de las que se ven 72: se agrandan para que esos 72 llenen la foto
            val m = tam / 4
            listOfNotNull(d.background, d.foreground).forEach { it.setBounds(-m, -m, tam + m, tam + m); it.draw(lienzo) }
        } else {
            val m = tam / 8
            d.setBounds(m, m, tam - m, tam - m)
            d.draw(lienzo)
        }
        ByteArrayOutputStream().use { bmp.compress(Bitmap.CompressFormat.JPEG, 90, it); it.toByteArray() }
    }.getOrNull()

    /** La app de un número ficticio: la del chat o la app que tiene ese número; los contactos de comando, esta misma. */
    fun appDeNumero(c: Context, cfg: CasaConfig, numero: String): String? {
        if (!CasaConfig.esFicticio(numero)) return null
        cfg.chatDe(numero)?.let { return it.removePrefix("@").substringBefore('|') }
        return if (cfg.contactoDe(numero) != null) c.packageName else null
    }

    /**
     * Pone el icono de su app a los contactos de la agenda con número ficticio que no tengan foto (los creados a mano desde
     * «Apps» y los de comando). Solo toca números ficticios y nunca cambia una foto puesta.
     */
    fun ponerIconos(c: Context) {
        if (!tienePermiso(c)) return
        runCatching {
            val cfg = CasaConfig(c)
            val conFoto = HashSet<Long>()
            c.contentResolver.query(
                ContactsContract.Data.CONTENT_URI, arrayOf(ContactsContract.Data.RAW_CONTACT_ID),
                "${ContactsContract.Data.MIMETYPE} = ? AND (${ContactsContract.CommonDataKinds.Photo.PHOTO} IS NOT NULL OR " +
                    "${ContactsContract.CommonDataKinds.Photo.PHOTO_FILE_ID} IS NOT NULL)",
                arrayOf(ContactsContract.CommonDataKinds.Photo.CONTENT_ITEM_TYPE), null
            )?.use { while (it.moveToNext()) conFoto.add(it.getLong(0)) }
            val faltan = HashMap<Long, String>()
            c.contentResolver.query(
                ContactsContract.CommonDataKinds.Phone.CONTENT_URI,
                arrayOf(ContactsContract.CommonDataKinds.Phone.RAW_CONTACT_ID, ContactsContract.CommonDataKinds.Phone.NUMBER), null, null, null
            )?.use {
                while (it.moveToNext()) {
                    val raw = it.getLong(0)
                    if (raw in conFoto || raw in faltan) continue
                    appDeNumero(c, cfg, it.getString(1).orEmpty())?.let { app -> faltan[raw] = app }
                }
            }
            val fotos = HashMap<String, ByteArray?>()
            val ops = ArrayList<ContentProviderOperation>()
            faltan.forEach { (raw, app) ->
                val foto = fotos.getOrPut(app) { icono(c, app) } ?: return@forEach
                // si ya hay una fila de foto vacía, fuera: la nueva será la principal
                ops.add(
                    ContentProviderOperation.newDelete(ContactsContract.Data.CONTENT_URI)
                        .withSelection(
                            "${ContactsContract.Data.RAW_CONTACT_ID} = ? AND ${ContactsContract.Data.MIMETYPE} = ?",
                            arrayOf(raw.toString(), ContactsContract.CommonDataKinds.Photo.CONTENT_ITEM_TYPE)
                        ).build()
                )
                ops.add(fotoOp(foto).withValue(ContactsContract.Data.RAW_CONTACT_ID, raw).build())
            }
            if (ops.isNotEmpty()) {
                c.contentResolver.applyBatch(ContactsContract.AUTHORITY, ops)
                CasaRegistro.anotar(c, "contactos: icono puesto a ${faltan.size} de la agenda")
            }
        }.onFailure { CasaRegistro.anotar(c, "contactos: no se pudieron poner los iconos (${it.message})") }
    }

    private fun fotoOp(foto: ByteArray) = ContentProviderOperation.newInsert(ContactsContract.Data.CONTENT_URI)
        .withValue(ContactsContract.Data.MIMETYPE, ContactsContract.CommonDataKinds.Photo.CONTENT_ITEM_TYPE)
        .withValue(ContactsContract.Data.IS_SUPER_PRIMARY, 1)
        .withValue(ContactsContract.CommonDataKinds.Photo.PHOTO, foto)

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
