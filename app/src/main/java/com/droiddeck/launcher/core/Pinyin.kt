package com.droiddeck.launcher.core

import android.content.Context
import android.content.res.Resources
import android.view.inputmethod.InputMethodManager
import java.util.Locale

internal object Pinyin {
    @JvmStatic
    fun needsDownload(context: Context): Boolean =
        AddonPack.IME.available && !AddonPack.IME.installed(context) && requested(context)

    @Suppress("DEPRECATION")
    internal fun requested(context: Context): Boolean {
        if (AppLanguage.effective(context).language == "zh") return true
        val locales = Resources.getSystem().configuration.locales
        if ((0 until locales.size()).any { locales[it].language == "zh" }) return true
        val manager = context.getSystemService(InputMethodManager::class.java) ?: return false
        return runCatching {
            manager.enabledInputMethodList.any { keyboard ->
                manager.getEnabledInputMethodSubtypeList(keyboard, true).any {
                    chineseSubtype(it.languageTag, it.locale)
                }
            }
        }.getOrDefault(false)
    }

    internal fun chineseSubtype(tag: String, legacy: String): Boolean =
        Locale.forLanguageTag(tag.ifBlank { legacy }.replace('_', '-')).language == "zh"
}
