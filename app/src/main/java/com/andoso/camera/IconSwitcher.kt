package com.andoso.camera

import android.content.ComponentName
import android.content.Context
import android.content.pm.PackageManager

/** Troca o ícone do app na tela inicial (Íris do caminho, Pegada estrelada, AS na serra). */
object IconSwitcher {
    enum class AppIcon(val title: String, val alias: String) {
        IRIS("Íris do caminho", ".IconIris"),
        PEGADA("Pegada estrelada", ".IconPegada"),
        SERRA("AS na serra", ".IconSerra")
    }

    fun current(ctx: Context): AppIcon {
        val pm = ctx.packageManager
        for (icon in AppIcon.values()) {
            val state = pm.getComponentEnabledSetting(component(ctx, icon))
            if (state == PackageManager.COMPONENT_ENABLED_STATE_ENABLED) return icon
        }
        return AppIcon.IRIS // padrão do manifesto
    }

    fun set(ctx: Context, chosen: AppIcon) {
        val pm = ctx.packageManager
        // Liga o novo primeiro, para o app nunca ficar sem ícone
        pm.setComponentEnabledSetting(
            component(ctx, chosen),
            PackageManager.COMPONENT_ENABLED_STATE_ENABLED,
            PackageManager.DONT_KILL_APP
        )
        for (icon in AppIcon.values()) {
            if (icon == chosen) continue
            pm.setComponentEnabledSetting(
                component(ctx, icon),
                PackageManager.COMPONENT_ENABLED_STATE_DISABLED,
                PackageManager.DONT_KILL_APP
            )
        }
    }

    private fun component(ctx: Context, icon: AppIcon) =
        ComponentName(ctx.packageName, MainActivity::class.java.`package`!!.name + icon.alias)
}
