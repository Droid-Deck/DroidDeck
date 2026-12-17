package com.droiddeck.launcher.session

import android.content.Context
import com.droiddeck.launcher.core.GameEnvironment
import com.droiddeck.launcher.runtime.LinuxRuntime
import java.io.File

internal data class CompatibilityLaunch(val tool: String, val settings: String) {
    companion object {
        fun trial(context: Context, id: Long) =
            File(LinuxRuntime.rootDir(context), "root/.config/droiddeck/stability-once-$id")

        fun preset(context: Context, key: String) =
            GameEnvironment.gameFexPreset(GameEnvironmentStore.read(context), key) ?: SessionPrefs.fexPreset(context)

        fun read(context: Context, key: String): CompatibilityLaunch? {
            val file = File(LinuxRuntime.sessionRoot(context), "compat-current")
            if (file.length() !in 1L..256L) return null
            val lines = runCatching { file.readLines() }.getOrNull() ?: return null
            if (lines.firstOrNull() != key || file.lastModified() < System.currentTimeMillis() - 180_000L) return null
            file.delete()
            val tool = lines.getOrNull(1)?.take(70) ?: return null
            if (tool == "Machlator") return CompatibilityLaunch(tool, "")
            if (!tool.startsWith("DroidDeck-Proton") && !tool.startsWith("DroidDeck-Bionic")) return null
            val fex = if (lines.getOrNull(2) == "STABILITY") "STABILITY (1×)" else preset(context, key).ifBlank { "Default" }
            val feature = lines.getOrNull(3)?.takeIf { it.startsWith("D3D12 · ") }
            return CompatibilityLaunch(tool, listOfNotNull("FEX · $fex", feature).joinToString(" · "))
        }
    }
}
