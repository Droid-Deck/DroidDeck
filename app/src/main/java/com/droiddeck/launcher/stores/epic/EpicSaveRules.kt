package com.droiddeck.launcher.stores.epic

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
    private val includeMatchers: List<Matcher> = this.include.map { Matcher(it, tokenize(it)) }
    private val excludeMatchers: List<Matcher> = this.exclude.map { Matcher(it, tokenize(it)) }

    constructor(include: String, exclude: String) : this(parse(include), parse(exclude))

    fun allows(name: String): Boolean {
        val n = normalize(name)
        if (excludeMatchers.any { it.matches(n) }) return false
        if (includeMatchers.isEmpty()) return true
        return includeMatchers.any { it.matches(n) }
    }

    private sealed class Token {
        object Star : Token()
        object AnyChar : Token()
        class Literal(val ch: Char) : Token()
        class CharClass(val negated: Boolean, val spec: String) : Token() {
            fun matches(ch: Char): Boolean {
                var matched = false
                var i = 0
                while (i < spec.length) {
                    val c = spec[i]
                    if (i + 2 < spec.length && spec[i + 1] == '-') {
                        val end = spec[i + 2]
                        if (ch in c..end) {
                            matched = true
                            break
                        }
                        i += 3
                    } else {
                        if (ch == c) {
                            matched = true
                            break
                        }
                        i++
                    }
                }
                return if (negated) !matched else matched
            }
        }
    }

    private class Matcher(private val pattern: String, private val tokens: List<Token>) {
        fun matches(name: String): Boolean = when {
            pattern.endsWith("/") -> name.startsWith(pattern)
            name.endsWith(pattern) -> true
            else -> matchTokens(tokens, name)
        }
    }

    companion object {
        private fun normalize(value: String): String = value.replace('\\', '/').lowercase()

        /** Splits a comma-separated CloudIncludeList/CloudExcludeList attribute value. */
        fun parse(raw: String?): List<String> =
            raw.orEmpty().split(',').map { it.trim() }.filter { it.isNotEmpty() }

        /** Python-fnmatch style glob; `*` and `?` also match `/`, so "*.json" reaches "Saves/a.json". */
        fun fnmatch(pattern: String, name: String): Boolean =
            matchTokens(tokenize(normalize(pattern)), normalize(name))

        private fun tokenize(pattern: String): List<Token> {
            val tokens = ArrayList<Token>(pattern.length)
            var i = 0
            while (i < pattern.length) {
                when (val c = pattern[i++]) {
                    '*' -> {
                        while (i < pattern.length && pattern[i] == '*') i++
                        tokens += Token.Star
                    }
                    '?' -> tokens += Token.AnyChar
                    '[' -> {
                        var j = i
                        if (j < pattern.length && pattern[j] == '!') j++
                        if (j < pattern.length && pattern[j] == ']') j++
                        while (j < pattern.length && pattern[j] != ']') j++
                        if (j >= pattern.length) tokens += Token.Literal('[')
                        else {
                            val inner = pattern.substring(i, j)
                            val negated = inner.startsWith("!")
                            val spec = if (negated) inner.substring(1) else inner
                            tokens += Token.CharClass(negated, spec)
                            i = j + 1
                        }
                    }
                    else -> tokens += Token.Literal(c)
                }
            }
            return tokens
        }

        private fun matchTokens(tokens: List<Token>, text: String): Boolean {
            var ti = 0
            var si = 0
            var starTi = -1
            var starSi = -1
            while (si < text.length) {
                val token = tokens.getOrNull(ti)
                when {
                    token is Token.Star -> {
                        starTi = ti++
                        starSi = si
                    }
                    token is Token.AnyChar ||
                        (token is Token.Literal && token.ch == text[si]) ||
                        (token is Token.CharClass && token.matches(text[si])) -> {
                        ti++
                        si++
                    }
                    starTi != -1 -> {
                        ti = starTi + 1
                        starSi++
                        si = starSi
                    }
                    else -> return false
                }
            }
            while (ti < tokens.size && tokens[ti] is Token.Star) ti++
            return ti == tokens.size
        }
    }
}
