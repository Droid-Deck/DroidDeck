package com.droiddeck.launcher.stores

import android.content.Context
import com.droiddeck.launcher.core.AppLanguage
import com.droiddeck.launcher.session.SessionPrefs
import org.json.JSONArray
import java.util.Locale

object StoreLanguage {
    const val EXTRA = "installLanguage"

    val KNOWN: List<String> = listOf(
        "en", "pl", "de", "fr", "es", "es-419", "pt", "pt-BR", "it", "ru", "uk", "cs", "hu",
        "nl", "sv", "da", "fi", "nb", "ro", "bg", "el", "tr", "ar", "th", "vi", "ja", "ko",
        "zh-Hans", "zh-Hant",
    )

    private val ALIASES = mapOf(
        "english" to "en", "polish" to "pl", "german" to "de", "french" to "fr", "spanish" to "es",
        "italian" to "it", "russian" to "ru", "ukrainian" to "uk", "czech" to "cs", "hungarian" to "hu",
        "dutch" to "nl", "swedish" to "sv", "danish" to "da", "finnish" to "fi", "norwegian" to "nb",
        "no" to "nb", "romanian" to "ro", "bulgarian" to "bg", "greek" to "el", "turkish" to "tr",
        "arabic" to "ar", "thai" to "th", "vietnamese" to "vi", "japanese" to "ja", "korean" to "ko",
        "schinese" to "zh-hans", "tchinese" to "zh-hant", "chinese" to "zh-hans",
        "brazilian" to "pt-br", "portuguese" to "pt",
    )

    fun selectable(store: Store): Boolean = store == Store.GOG || store == Store.EPIC

    @JvmStatic
    fun preferredCode(context: Context): String {
        val chosen = SessionPrefs.storesInstallLanguage(context)
        if (chosen.isNotEmpty()) return chosen
        return tagFor(AppLanguage.effective(context))
    }

    @JvmStatic
    fun preferredCode(): String = tagFor(Locale.getDefault())

    fun tagFor(locale: Locale): String {
        val language = locale.language.ifEmpty { "en" }
        val country = locale.country
        val script = locale.script
        return when {
            language == "zh" && (script == "Hant" || country == "TW" || country == "HK" || country == "MO") -> "zh-Hant"
            language == "zh" -> "zh-Hans"
            language == "pt" && (country.isEmpty() || country == "BR") -> "pt-BR"
            language == "es" && country.isNotEmpty() && country != "ES" -> "es-419"
            country.isNotEmpty() -> "$language-$country"
            else -> language
        }
    }

    fun localeFor(code: String?, context: Context): Locale {
        val tag = code?.takeIf { it.isNotBlank() } ?: preferredCode(context)
        return Locale.forLanguageTag(tag.replace('_', '-'))
    }

    private val UBI_REGION = mapOf(
        "en" to "US", "ja" to "JP", "ko" to "KR", "pl" to "PL", "ru" to "RU", "uk" to "UA",
        "cs" to "CZ", "hu" to "HU", "nl" to "NL", "sv" to "SE", "da" to "DK", "fi" to "FI",
        "nb" to "NO", "ro" to "RO", "bg" to "BG", "el" to "GR", "tr" to "TR", "ar" to "AE",
        "th" to "TH", "vi" to "VN", "de" to "DE", "fr" to "FR", "it" to "IT", "id" to "ID",
        "ms" to "MY",
    )

    /** The language Connect asks a game for: its codes name a region, and `zh-Hans` is not one of them. */
    @JvmStatic
    fun ubisoftTag(code: String): String {
        val raw = primary(code)?.takeIf { it != "*" } ?: return "en-US"
        val language = raw.substringBefore('-')
        val region = raw.substringAfter('-', "")
        return when (language) {
            "zh" -> if (region == "tw" || region == "hk" || region == "mo" || raw == "zh-hant") "zh-TW" else "zh-CN"
            "pt" -> if (region == "br") "pt-BR" else "pt-PT"
            "es" -> if (region.isEmpty() || region == "es") "es-ES" else "es-419"
            else -> if (region.isNotEmpty()) "$language-${region.uppercase()}" else "$language-${UBI_REGION[language] ?: "US"}"
        }
    }

    fun fallbackList(store: Store): List<String> = if (selectable(store)) KNOWN else emptyList()

    @JvmStatic
    fun pick(available: List<String>, preferred: String): String {
        if (available.isEmpty()) return preferred
        val want = primary(preferred) ?: return available.first()
        return available.firstOrNull { primary(it) == want }
            ?: available.firstOrNull { depotAccepted(arrayOf(it), preferred) }
            ?: available.firstOrNull { depotAccepted(arrayOf(it), "en") }
            ?: available.first()
    }

    @JvmStatic
    fun depotAccepted(listed: Array<String>?, chosen: String): Boolean {
        if (listed.isNullOrEmpty()) return true
        val want = tokens(chosen)
        return listed.any { have ->
            val parts = tokens(have)
            parts.contains("*") || parts.any { it in want }
        }
    }

    @JvmStatic
    fun depotMatchesResolved(listed: Array<String>?, resolved: String): Boolean {
        if (listed.isNullOrEmpty()) return true
        if (listed.any { it.trim() == "*" }) return true
        val want = primary(resolved) ?: return false
        return listed.any { primary(it) == want }
    }

    internal fun primary(code: String): String? {
        val raw = code.trim().lowercase().replace('_', '-')
        if (raw.isEmpty()) return null
        if (raw == "*") return "*"
        return ALIASES[raw] ?: raw
    }

    @JvmStatic
    fun codesFromDepots(depots: JSONArray?): List<String> {
        if (depots == null) return emptyList()
        val seen = LinkedHashSet<String>()
        for (i in 0 until depots.length()) {
            val langs = depots.optJSONObject(i)?.optJSONArray("languages") ?: continue
            for (j in 0 until langs.length()) {
                val raw = langs.optString(j, "").trim()
                if (raw.isEmpty() || raw == "*") continue
                val key = raw.lowercase()
                if (seen.none { it.lowercase() == key }) seen.add(raw)
            }
        }
        return seen.toList()
    }

    fun displayName(code: String): String {
        if (code.isEmpty()) return ""
        val locale = Locale.forLanguageTag(code.replace('_', '-'))
        AppLanguage.supportedTag(locale)?.let { return AppLanguage.nativeName(it) }
        val name = locale.getDisplayName(locale)
        return name.replaceFirstChar { if (it.isLowerCase()) it.titlecase(locale) else it.toString() }
    }

    internal fun tokens(code: String): Set<String> {
        val raw = code.trim().lowercase().replace('_', '-')
        if (raw.isEmpty()) return emptySet()
        if (raw == "*") return setOf("*")
        val mapped = ALIASES[raw] ?: raw
        val lang = mapped.substringBefore('-').let { ALIASES[it] ?: it }
        val out = mutableSetOf(mapped, lang)
        if (mapped.startsWith("zh-hant") || mapped == "zh-tw" || mapped == "zh-hk") {
            out.add("zh-hant"); out.add("zh")
        }
        if (mapped.startsWith("zh-hans") || mapped == "zh-cn") {
            out.add("zh-hans"); out.add("zh")
        }
        if (mapped == "pt-br" || mapped == "br") out.add("pt-br")
        return out
    }
}
