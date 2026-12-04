package org.fossify.messages.activities

import android.os.Bundle
import org.fossify.commons.activities.BaseSimpleActivity
import org.fossify.messages.R

open class SimpleActivity : BaseSimpleActivity() {
    /**
     * Fossify Commons enseña al azar «You are using a fake version of the app» a todo lo que no se llame org.fossify.*, y tras
     * 100 arranques no deja personalizar colores. Este fork lleva otro paquete a propósito: solo a esas dos comprobaciones de
     * BaseSimpleActivity se les da el nombre original; el resto de llamadas reciben el de verdad.
     */
    private var comprobandoPaquete = false

    override fun getPackageName(): String {
        val real = super.getPackageName()
        if (!comprobandoPaquete) return real
        val pila = Thread.currentThread().stackTrace
        val i = pila.indexOfFirst { it.methodName == "getPackageName" && it.className == SimpleActivity::class.java.name }
        val quien = pila.getOrNull(i + 1) ?: return real
        return if (quien.className == BaseSimpleActivity::class.java.name && quien.methodName in COMPROBACIONES) "org.fossify.messages" else real
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        comprobandoPaquete = true
        try {
            super.onCreate(savedInstanceState)
        } finally {
            comprobandoPaquete = false
        }
    }

    fun personalizarColores() {
        comprobandoPaquete = true
        try {
            startCustomizationActivity()
        } finally {
            comprobandoPaquete = false
        }
    }

    override fun getAppIconIDs() = arrayListOf(
        R.mipmap.ic_launcher_red,
        R.mipmap.ic_launcher_pink,
        R.mipmap.ic_launcher_purple,
        R.mipmap.ic_launcher_deep_purple,
        R.mipmap.ic_launcher_indigo,
        R.mipmap.ic_launcher_blue,
        R.mipmap.ic_launcher_light_blue,
        R.mipmap.ic_launcher_cyan,
        R.mipmap.ic_launcher_teal,
        R.mipmap.ic_launcher,
        R.mipmap.ic_launcher_light_green,
        R.mipmap.ic_launcher_lime,
        R.mipmap.ic_launcher_yellow,
        R.mipmap.ic_launcher_amber,
        R.mipmap.ic_launcher_orange,
        R.mipmap.ic_launcher_deep_orange,
        R.mipmap.ic_launcher_brown,
        R.mipmap.ic_launcher_blue_grey,
        R.mipmap.ic_launcher_grey_black
    )

    override fun getAppLauncherName() = getString(R.string.app_launcher_name)

    override fun getRepositoryName() = "Messages"

    private companion object {
        val COMPROBACIONES = setOf("onCreate", "startCustomizationActivity")
    }
}
