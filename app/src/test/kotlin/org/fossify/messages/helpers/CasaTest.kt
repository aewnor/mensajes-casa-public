package org.fossify.messages.helpers

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Lo de «casa» que se puede probar sin móvil: números, nombres, registro, Assist y el cambio de frecuencia de los audios. */
class CasaTest {
    @Test
    fun `los numeros ficticios se reconocen con y sin prefijo`() {
        assertEquals("+34900000100", CasaConfig.numero(0))
        assertEquals("+34900000899", CasaConfig.numero(CasaConfig.MAX_NUMEROS - 1))
        assertTrue(CasaConfig.esFicticio("+34900000100"))
        assertTrue(CasaConfig.esFicticio("900 000 001"))
        assertFalse(CasaConfig.esFicticio("+34900100200"))
        assertFalse(CasaConfig.esFicticio("112"))
        assertEquals("900000100", CasaConfig.digitos("+34 900 000 100"))
    }

    @Test
    fun `el nombre de un chat pierde el contador y las marcas invisibles, no lo demas`() {
        assertEquals("Grupo del cole", CasaConfig.nombreLimpio("‎Grupo  del cole (3 mensajes)"))
        assertEquals("Grupo (2026)", CasaConfig.nombreLimpio("Grupo (2026)"))
        assertEquals("Adiós", CasaConfig.nombreLimpio("Adiós"))
    }

    @Test
    fun `la misma conversacion cae en el mismo grupo`() {
        assertEquals(CasaChats.grupoDe("com.whatsapp|Grupo (2 mensajes)"), CasaChats.grupoDe("com.whatsapp|grupo"))
        assertFalse(CasaChats.grupoDe("com.whatsapp|Grupo") == CasaChats.grupoDe("com.whatsapp.w4b|Grupo"))
        assertEquals(CasaChats.grupoDe("@com.banco"), CasaChats.grupoDe(""))
    }

    @Test
    fun `solo avisa de http cuando el token sale de casa`() {
        assertNull(CasaHa.avisoUrl("https://ejemplo.ui.nabu.casa"))
        assertNull(CasaHa.avisoUrl("http://192.168.1.10:8123"))
        assertNull(CasaHa.avisoUrl("http://100.100.1.1:8123/"))
        assertNull(CasaHa.avisoUrl("http://homeassistant.local:8123"))
        assertNotNull(CasaHa.avisoUrl("http://ejemplo.com:8123"))
        assertNotNull(CasaHa.avisoUrl("http://172.32.0.1"))
    }

    @Test
    fun `la respuesta de Assist se lee entera, vacia o rota`() {
        val bien = CasaHa.leerAssist(
            """{"response":{"response_type":"action_done","speech":{"plain":{"speech":" Luz encendida "}}},"conversation_id":"c1"}"""
        )
        assertTrue(bien.ok)
        assertEquals(listOf("Luz encendida", "action_done", "c1"), listOf(bien.texto, bien.tipo, bien.conversacion))
        assertEquals("Hecho", CasaHa.leerAssist("""{"response":{"response_type":"action_done"},"conversation_id":null}""").texto)
        assertFalse(CasaHa.leerAssist("""{"response":{"response_type":"error"}}""").ok)
        assertFalse(CasaHa.leerAssist("<html>502</html>").ok)
    }

    @Test
    fun `el registro junta lo repetido y no pierde lo demas`() {
        var l = CasaRegistro.juntar(emptyList(), "10:00", "sin red")
        l = CasaRegistro.juntar(l, "10:01", "otra cosa")
        l = CasaRegistro.juntar(l, "10:05", "sin red")
        l = CasaRegistro.juntar(l, "10:10", "sin red")
        assertEquals(2, l.size)
        assertTrue(l[0], l[0].startsWith("10:10") && l[0].endsWith("sin red (×3 desde 10:00)"))
        assertTrue(l[1], l[1].endsWith("otra cosa"))
    }

    @Test
    fun `los audios y las fotos se distinguen por su icono`() {
        assertTrue(CasaNotasVoz.esNotaVoz("com.whatsapp", "🎤 Mensaje de voz (0:12)"))
        assertFalse(CasaNotasVoz.esNotaVoz("com.whatsapp", "Mensaje de voz"))
        assertFalse(CasaNotasVoz.esNotaVoz("com.ejemplo", "🎤 Mensaje de voz (0:12)"))
        assertEquals("", CasaImagenes.pie("📷 Foto"))
        assertEquals("Mira esto", CasaImagenes.pie("📷 Mira esto"))
    }

    @Test
    fun `el cambio a 16 kHz conserva la duracion y el volumen`() {
        for (de in intArrayOf(8_000, 16_000, 22_050, 44_100, 48_000)) {
            val salida = ArrayList<Short>()
            val r = CasaTranscripcion.Remuestreo(de, 16_000) { salida.add(it) }
            repeat(de * 2) { r.add(1000) } // dos segundos
            assertEquals("muestras desde $de Hz", 32_000.0, salida.size.toDouble(), 4.0)
            assertTrue("volumen desde $de Hz", salida.all { it == 1000.toShort() })
        }
    }
}
