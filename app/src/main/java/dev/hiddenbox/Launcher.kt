package dev.hiddenbox

import android.annotation.TargetApi
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.PackageManager.COMPONENT_ENABLED_STATE_DEFAULT as DEFAULT
import android.content.pm.PackageManager.COMPONENT_ENABLED_STATE_DISABLED as DISABLED
import android.content.pm.PackageManager.COMPONENT_ENABLED_STATE_ENABLED as ENABLED
import android.content.pm.PackageManager.DONT_KILL_APP
import android.os.Build
import androidx.annotation.DrawableRes
import androidx.annotation.StringRes

internal enum class LauncherStyle(val alias: String, @get:StringRes val title: Int, @get:DrawableRes val icon: Int) {
    BOX("dev.hiddenbox.CollectionActivity", R.string.launcher_box, R.mipmap.launcher_box),
    NOTES("dev.hiddenbox.launcher.Notes", R.string.launcher_notes, R.mipmap.launcher_notes),
    CALCULATOR("dev.hiddenbox.launcher.Calculator", R.string.launcher_calc, R.mipmap.launcher_calc),
    DOCUMENTS("dev.hiddenbox.launcher.Documents", R.string.launcher_docs, R.mipmap.launcher_docs),
    TOOLS("dev.hiddenbox.launcher.Tools", R.string.launcher_tools, R.mipmap.launcher_tools)
}

// The OS owns the choice, independently of the vault and its backup.
internal class Launcher(context: Context) {
    private val pm = context.packageManager
    private val pkg = context.packageName
    private fun component(style: LauncherStyle) = ComponentName(pkg, style.alias)

    @Suppress("DEPRECATION")
    private fun visible(): List<LauncherStyle> {
        val intent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER).setPackage(pkg)
        val resolved = pm.queryIntentActivities(intent, 0).map { it.activityInfo.name }
        return LauncherStyle.entries.filter { it.alias in resolved }
    }

    fun current(): LauncherStyle = visible().firstOrNull() ?: LauncherStyle.BOX

    fun select(style: LauncherStyle): Boolean {
        val before = visible()
        if (before == listOf(style)) return true
        return try {
            applyStyle(style)
            check(visible() == listOf(style))
            true
        } catch (_: RuntimeException) {
            runCatching { applyStyle(before.firstOrNull() ?: LauncherStyle.BOX) }
            false
        }
    }

    private fun applyStyle(style: LauncherStyle) {
        val states = LauncherStyle.entries.associate { item ->
            component(item) to when {
                style == LauncherStyle.BOX -> DEFAULT
                item == style -> ENABLED
                item == LauncherStyle.BOX -> DISABLED
                else -> DEFAULT
            }
        }.filter { (name, state) -> pm.getComponentEnabledSetting(name) != state }
        if (states.isEmpty()) return
        if (Build.VERSION.SDK_INT >= 33) {
            updateTogether(states)
        } else {
            // Android 8–12 cannot batch changes. Verify the new entry before retiring the old one.
            val target = component(style)
            states[target]?.let { pm.setComponentEnabledSetting(target, it, DONT_KILL_APP) }
            check(style in visible())
            for ((name, state) in states) {
                if (name != target) pm.setComponentEnabledSetting(name, state, DONT_KILL_APP)
            }
        }
    }

    @TargetApi(33)
    private fun updateTogether(states: Map<ComponentName, Int>) {
        pm.setComponentEnabledSettings(states.map { (name, state) ->
            PackageManager.ComponentEnabledSetting(name, state, DONT_KILL_APP)
        })
    }
}
