package com.droiddeck.launcher.stores.epic

import java.util.regex.PatternSyntaxException

/**
 * Epic cloud-save include/exclude filters, matching the rules legendary uses against EGL's
 * CloudIncludeList/CloudExcludeList attributes:
 * - a pattern ending in `/` matches a directory prefix,
 * - otherwise a name that ends with the pattern matches (so "slot.sav" also hits "myslot.sav"),
 * - and fnmatch wildcards (`*`, `?`, `[seq]`) span path separators.
 * Every comparison is case-insensitive. Pure Kotlin so it tests without Android.
 */
class EpicSaveRules(include: List<String>, exclude: List<String>) {
    val include: List<String> = include.map { normalize(it.trim()) }.filter { it.isNotEmpty() }
    val exclude: List<String> = exclude.map { normalize(it.trim()) }.filter { it.isNotEmpty() }
    private val includeMatchers: List<Matcher> = this.include.map(::compile)
    private val excludeMatchers: List<Matcher> = this.exclude.map(::compile)

    constructor(include: String, exclude: String) : this(parse(include), parse(exclude))

    fun allows(name: String): Boolean {
        val n = normalize(name)
        if (excludeMatchers.any { it.matches(n) }) return false
        if (includeMatchers.isEmpty()) return true
        return includeMatchers.any { it.matches(n) }
    }

    private class Matcher(private val pattern: String, private val regex: Regex?) {
        fun matches(name: String): Boolean = when {
            pattern.endsWith("/") -> name.startsWith(pattern)
            name.endsWith(pattern) -> true
            else -> regex?.matches(name) == true
        }
    }

    companion object {
        private fun normalize(value: String): String = value.replace('\\', '/').lowercase()

        private fun compile(pattern: String): Matcher = Matcher(
            pattern,
            if (pattern.endsWith("/")) null
            else try {
                Regex(translate(pattern))
            } catch (_: PatternSyntaxException) {
                null
            },
        )

        /** Splits a comma-separated CloudIncludeList/CloudExcludeList attribute value. */
        fun parse(raw: String?): List<String> =
            raw.orEmpty().split(',').map { it.trim() }.filter { it.isNotEmpty() }

        /** Python-fnmatch style glob; `*` and `?` also match `/`, so "*.json" reaches "Saves/a.json". */
        fun fnmatch(pattern: String, name: String): Boolean = try {
            Regex(translate(normalize(pattern))).matches(normalize(name))
        } catch (_: PatternSyntaxException) {
            false
        }

        private fun translate(pattern: String): String {
            val out = StringBuilder()
            var i = 0
            while (i < pattern.length) {
                when (val c = pattern[i++]) {
                    '*' -> {
                        while (i < pattern.length && pattern[i] == '*') i++
                        out.append(".*")
                    }
                    '?' -> out.append('.')
                    '[' -> {
                        var j = i
                        if (j < pattern.length && pattern[j] == '!') j++
                        if (j < pattern.length && pattern[j] == ']') j++
                        while (j < pattern.length && pattern[j] != ']') j++
                        if (j >= pattern.length) out.append(Regex.escape("["))
                        else {
                            val inner = pattern.substring(i, j)
                            // fnmatch's negation is `[!...]`; a leading `^` is a class
                            // member, not a negation, and stays one in the regex.
                            val negated = inner.startsWith("!")
                            val members = (if (negated) inner.substring(1) else inner)
                                .replace("\\", "\\\\").replace("[", "\\[").replace("&", "\\&")
                            val body = if (!negated && members.startsWith("^")) "\\^${members.substring(1)}" else members
                            out.append('[').append(if (negated) "^" else "").append(body).append(']')
                            i = j + 1
                        }
                    }
                    else -> out.append(Regex.escape(c.toString()))
                }
            }
            return out.toString()
        }
    }
}
