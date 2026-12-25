package com.droiddeck.launcher.core

object LogRedactor {
    internal const val MAX_LINE_LENGTH = 64 * 1024
    internal const val OVERSIZED_LINE = "<oversized log line withheld>"

    private data class MatcherKey(val pattern: String, val options: Set<RegexOption>)

    private class MatcherCache : LinkedHashMap<MatcherKey, java.util.regex.Matcher>(32, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<MatcherKey, java.util.regex.Matcher>?): Boolean =
            size > 32
    }

    private val matchers = object : ThreadLocal<MatcherCache>() {
        override fun initialValue(): MatcherCache = MatcherCache()
    }

    private fun <T> withMatcher(
        regex: Regex,
        input: CharSequence,
        action: (java.util.regex.Matcher) -> T,
    ): T {
        val key = MatcherKey(regex.pattern, regex.options)
        val matcher = matchers.get()!!.getOrPut(key) { regex.toPattern().matcher("") }
        return try {
            action(matcher.reset(input))
        } finally {
            matcher.reset("")
        }
    }

    private fun replaceMatches(input: String, regex: Regex, replacement: String): String =
        replaceMatches(input, regex) { replacement }

    private fun replaceMatches(
        input: String,
        regex: Regex,
        replacement: (java.util.regex.Matcher) -> String,
    ): String = withMatcher(regex, input) { matcher ->
        if (!matcher.find()) return@withMatcher input
        val out = StringBuffer(input.length)
        do {
            matcher.appendReplacement(out, java.util.regex.Matcher.quoteReplacement(replacement(matcher)))
        } while (matcher.find())
        matcher.appendTail(out)
        out.toString()
    }

    private fun matchesEntire(input: String, regex: Regex): Boolean =
        withMatcher(regex, input) { it.matches() }

    private fun isHidlLoaderDiagnostic(input: String, match: java.util.regex.Matcher): Boolean {
        if (!matchesEntire(match.group(), HIDL_SHARED_LIBRARY)) return false
        val start = match.start()
        val end = match.end()
        val prefix = "library \""
        val suffix = "\" not found"
        val earliestQuote = (start - 4096).coerceAtLeast(0)
        var quote = start - 1
        while (quote >= earliestQuote && input[quote] != '"') {
            val char = input[quote]
            if (!char.isLetterOrDigit() && char !in "/._-") return false
            quote--
        }
        if (quote < earliestQuote) return false
        val pathStart = quote + 1
        if (pathStart < start && (input[start - 1] != '/' ||
                !(input.regionMatches(pathStart, "/vendor/", 0, 8) ||
                    input.regionMatches(pathStart, "/system/", 0, 8)))) return false
        val prefixStart = quote - prefix.length + 1
        val suffixEnd = end + suffix.length
        return prefixStart >= 0 && suffixEnd <= input.length &&
            input.regionMatches(prefixStart, prefix, 0, prefix.length, ignoreCase = true) &&
            input.regionMatches(end, suffix, 0, suffix.length, ignoreCase = true) &&
            (prefixStart == 0 || !(input[prefixStart - 1].isLetterOrDigit() || input[prefixStart - 1] == '_')) &&
            (suffixEnd == input.length || !(input[suffixEnd].isLetterOrDigit() || input[suffixEnd] == '_'))
    }

    private val EMAIL = Regex("[A-Za-z0-9._%+\\-]+@[A-Za-z0-9.\\-]+\\.[A-Za-z]{2,}")
    private val HIDL_SHARED_LIBRARY = Regex(
        "(?:android\\.(?:hardware|frameworks|hidl|system)|vendor\\.[A-Za-z0-9_]+\\.hardware)" +
            "(?:\\.[A-Za-z0-9_]+)+@[0-9]+\\.[0-9]+(?:-[A-Za-z0-9_]+)*\\.so"
    )

    private val JWT_LABELLED = Regex("(?i)(\\bJWT[\\s=:]+)(\\d{8,})")
    private val JWT_BASE64 = Regex("ey[A-Za-z0-9_\\-]{6,}\\.[A-Za-z0-9_\\-]{6,}\\.[A-Za-z0-9_\\-]{6,}")
    private val GUID = Regex("\\b[0-9A-Fa-f]{8}-[0-9A-Fa-f]{4}-[0-9A-Fa-f]{4}-[0-9A-Fa-f]{4}-[0-9A-Fa-f]{12}\\b")
    private fun escapedValue(group: Int) =
        "(\\\\+[\"'])(?!\\$group|<redacted)[^\\r\\n]*?(?:(?<!\\\\)\\$group|$)"
    private const val BARE = "(?!\\\\+[\"'])"
    private val SECRET_KV = Regex(
        "(?i)(\\b(?:access[_-]?token|refresh[_-]?token|auth[_-]?token|authtoken|token|authcode|" +
            "auth[_-]?ticket|ticket|sessionid|steamloginsecure|webapikey|api[_-]?key|" +
            "machine[_-]?auth(?:[_-]?token)?|machineauth|password|passwd|pwd|secret)(?:\\\\*[\"'])?\\s*[=:]\\s*)" +
            "(?:(\"(?=[^\"\\\\]*+(?:\\\\.[^\"\\\\]*+)*+\\\\?$)|'(?=[^'\\\\]*+(?:\\\\.[^'\\\\]*+)*+\\\\?$)).+|" +
            "([\"'])((?:\\\\.|(?!\\3)[^\\\\\\r\\n]){4,})\\3|$BARE([^\\s\"'<>&;,]{4,})|${escapedValue(6)})"
    )
    private val GUARD_CODE = Regex(
        "(?i)((?:steam\\s*)?guard\\s*code[\\s:=]*|two[\\s-]?factor[\\s:=]*|2fa[\\s:=]*)([A-Za-z0-9]{5})"
    )
    private val WEBAPI_KEY = Regex("\\b[0-9A-Fa-f]{32}\\b")
    private val RESIDUAL = Regex(
        "(?i)\\b(jwt|token|ticket|sessionid|steamloginsecure|machineauth)\\b[\\s=:]*([A-Za-z0-9+/=_\\-]{12,})"
    )
    private val LONG_TOKEN = Regex("[A-Za-z0-9_\\-]{88,}")
    private val STEAMID64 = Regex("\\b(76561)(\\d{8})(\\d{4})\\b")
    private val STEAMID3 = Regex("\\[U:1:(\\d+)]")
    private val EXTERNAL_ADDR = Regex("(?i)(external\\s+(?:ip\\s+)?address\\s*[:=]?\\s*|external\\s+ip\\s*[:=]?\\s*)([0-9A-Fa-f:.]{7,})")
    private val IPV4 = Regex("(?<![0-9.])(\\d{1,3})\\.(\\d{1,3})\\.(\\d{1,3})\\.(\\d{1,3})(?![0-9.])")
    private val IPV6 = Regex("(?<![0-9A-Za-z:])[0-9A-Fa-f]{0,4}(?::[0-9A-Fa-f]{0,4}){2,7}(?:%[A-Za-z0-9_.]+)?(?![0-9A-Za-z:])")
    private val MAC = Regex("(?i)(?<![0-9a-z:-])[0-9a-f]{2}([:-])(?:[0-9a-f]{2}\\1){4}[0-9a-f]{2}(?![0-9a-z:-])")
    private val MAC_FIELD = Regex(
        "(?i)(\\bmac(?:[_ ]?address)?[\"']?\\s*[:=]\\s*[\"']?)[0-9a-f]{2}([:-])" +
            "(?:[0-9a-f]{2}\\2){4}[0-9a-f]{2}(?![0-9a-z:-])"
    )
    private const val UNCLOSED = "\"(?!<redacted)[^\"\\r\\n]+$|'(?!<redacted)[^'\\r\\n]+$"
    private val DEVICE_IDENTIFIER = Regex(
        "(?i)(\\b(?:android[_ ]?id|(?:device|controller)[_ ]?serial|serial(?:[_ ]?number)?|build\\.serial)" +
            "(?:\\\\*[\"'])?\\s*[:=]\\s*)(\"[^\"\\r\\n<>]+\"|'[^'\\r\\n<>]+'|$UNCLOSED|" +
            "$BARE[^\\s\"'<>&;,\\[\\]{}]+|${escapedValue(3)})"
    )

    private val LOGIN_STATE = Regex("(?i)(OnLoginStateChange:? )([^\\s<]\\S*)")
    private val LOGIN_USERS = Regex("(OnLoginUsersChanged )(\\S.*)$")

    private val ACCOUNT_VALUE =
        "(\"[^\"<\\r\\n]+\"|'[^'<\\r\\n]+'|$UNCLOSED|$BARE[^\\s\"'<>&;,}]+|${escapedValue(4)})"
    private val ACCOUNT_KV = Regex(
        "(?i)(?<![A-Za-z0-9_])(account[_-]?name|account[_\\s-]?id|family[_\\s-]?group[_\\s-]?id|user[_-]?name|epicusername)" +
            "((?:\\\\*[\"'])?\\s*[=:]\\s*|\\\\*[\"']\\s++(?![=:]))" + ACCOUNT_VALUE
    )
    private val ACCOUNT_PATH = Regex("(?i)(\\buserdata[/\\\\]|\\bSteam Controller Configs[/\\\\])([1-9][0-9]*)(?![0-9])")
    private val VOLUME_ID = Regex("(?<![0-9A-Za-z-])[0-9A-F]{4}-[0-9A-F]{2}([0-9A-F]{2})(?=-[0-9a-f]{8}\\b|[^0-9A-Za-z-]|$)")
    private val LONG_VOLUME_ID = Regex("(?i)(?<=/(?:storage|media_rw|droiddeck-stores)/)[0-9A-F]{14}([0-9A-F]{2})(?![0-9A-Za-z])")
    private val LONG_HEX_ID = Regex("(?i)(?<![0-9A-Za-z])[0-9A-F]{14}([0-9A-F]{2})(?![0-9A-Za-z])")
    private val COUNTRY = Regex("(\\bCOUNTRY=)[A-Z]{2}\\b")
    private val LOGIN_KV = Regex(
        "(?i)(?<![A-Za-z0-9_])(login)(\\s*=\\s*|\\\\*[\"']\\s*[=:]\\s*|\\\\*[\"']\\s++(?![=:]))" + ACCOUNT_VALUE
    )

    private val STEAM_CLOUD_SYNC_ID = Regex("(\\bFile is in sync\\s+)(\\d+)(?=/)")
    private val STEAM_ACCOUNT_PROSE = Regex(
        "(?i)(\\b(?:for\\s+(?:account|user)|preferred\\s+owner|current\\s+player)\\s+)(?!0\\b)(\\d+)"
    )
    private val STEAM_FAMILY_GROUP_ID = Regex("(?i)(\\bgroupID\\s*=\\s*)(\\d+)")
    private val STEAM_FAMILY_GROUP_NAME = Regex(
        "(Loaded cached family info[^\\r\\n]*?\\bname\\s*=\\s*)(?:\"((?:\\\\.|[^\"\\\\\\r\\n])*?)([\"'](?=\\s*[,)]|\\s*$)|\")|'((?:\\\\.|[^'\\\\\\r\\n])*?)([\"'](?=\\s*[,)]|\\s*$)|'))"
    )
    private val STEAM_PEER_HOST = Regex("(Adding peer server\\s+[\"'])([^\"'\\r\\n]+)([\"'])")
    private val STEAM_REMOTE_CLIENT = Regex(
        "((?:Received broadcast message from client|Client)\\s+)(\\d+)(\\s*\\()([^)\\r\\n]+)(\\))"
    )
    private val STEAM_CLIENT_ID = Regex("(?i)(\\bLoaded client id\\s*:\\s*)(\\d+)")
    private val STEAM_CLIENT_PORT = Regex("\\b\\d{15,20}(?=:27036\\b)")

    private class Learned(val regex: Regex, val needs: String?)

    @Volatile
    private var accounts: List<Learned> = emptyList()

    internal const val MAX_LEARN_INPUT_BYTES = 2 * 1024 * 1024
    private const val MAX_LEARNED_ACCOUNTS = 2048
    private const val MAX_LEARNED_ADDRESSES = 1024
    private const val MAX_ACCOUNT_LENGTH = 256

    private fun boundedText(file: java.io.File): String? = try {
        file.inputStream().buffered().use { input ->
            val out = java.io.ByteArrayOutputStream()
            val buffer = ByteArray(16 * 1024)
            var remaining = MAX_LEARN_INPUT_BYTES
            while (remaining > 0) {
                val read = input.read(buffer, 0, minOf(buffer.size, remaining))
                if (read < 0) return out.toString(Charsets.UTF_8.name())
                if (read == 0) continue
                out.write(buffer, 0, read)
                remaining -= read
            }
            if (input.read() != -1) null else out.toString(Charsets.UTF_8.name())
        }
    } catch (_: Exception) {
        null
    }

    fun learnAccounts(vararg loginUsers: java.io.File): Boolean {
        val names = LinkedHashSet<String>()
        val kv = Regex("\"(AccountName|PersonaName)\"\\s+\"([^\"]*)\"")
        var unread = false
        for (file in loginUsers) {
            if (!file.isFile) continue
            val text = boundedText(file)
            if (text == null) {
                unread = true
                continue
            }
            for (match in kv.findAll(text)) {
                val name = match.groupValues[2].trim()
                if (name.length < 3) continue
                if (name.length > MAX_ACCOUNT_LENGTH || names.size >= MAX_LEARNED_ACCOUNTS) {
                    unread = true
                    break
                }
                names += name
            }
        }
        val learned = names.map { name ->
            val needs = name.lowercase().takeIf { name.all { it.code < 0x80 } }
            Learned(Regex("(?i)(?<![A-Za-z0-9_])" + Regex.escape(name) + "(?![A-Za-z0-9_])"), needs)
        }
        accounts = if (unread) (learned + accounts).distinctBy { it.regex.pattern }.take(MAX_LEARNED_ACCOUNTS) else learned
        return !unread
    }

    fun learnFromRuntime(root: java.io.File): Boolean {
        val addressesComplete = learnOwnAddresses(java.io.File(root, "etc/droiddeck-net"))
        val accountsComplete = learnAccounts(
            java.io.File(root, "root/.local/share/Steam/config/loginusers.vdf"),
            java.io.File(root, "root/.droiddeck-x64/.local/share/Steam/config/loginusers.vdf"),
        )
        matchers.remove()
        return addressesComplete && accountsComplete
    }

    @Volatile
    private var own: List<Learned> = emptyList()

    fun learnOwnAddresses(linkFile: java.io.File): Boolean {
        val found = ArrayList<Learned>()
        try {
            val text = if (linkFile.isFile) boundedText(linkFile) ?: return false else ""
            text.lineSequence().forEach { line ->
                val addr = line.trim().takeIf { it.startsWith("addr ") }?.split(Regex("\\s+"))?.getOrNull(1) ?: return@forEach
                if (found.size >= MAX_LEARNED_ADDRESSES) return false
                when (kind(addr)) {
                    "public IPv6" -> {
                        val groups = expand6(addr)?.take(4) ?: return@forEach
                        val prefix = groups.joinToString(":") { g -> "0{0,3}" + Regex.escape(g.trimStart('0').ifEmpty { "0" }) }
                        found += Learned(
                            Regex("(?i)(?<![0-9A-Fa-f:])$prefix(?::[0-9A-Fa-f]{0,4}){1,4}(?:%[A-Za-z0-9_.]+)?"),
                            groups[0].trimStart('0').ifEmpty { "0" },
                        )
                    }
                    "public IPv4" -> found += Learned(Regex("(?<![0-9.])" + Regex.escape(addr) + "(?![0-9.])"), addr)
                }
            }
        } catch (e: Exception) {
            return false
        }
        own = found
        return true
    }

    fun kind(address: String): String? {
        val a = address.substringBefore('%')
        IPV4.matchEntire(a)?.let { m ->
            val o = m.groupValues.drop(1).map { it.toInt() }
            if (o.any { it > 255 }) return null
            return when {
                o[0] == 127 -> "loopback IPv4"
                o[0] == 10 || (o[0] == 172 && o[1] in 16..31) || (o[0] == 192 && o[1] == 168) -> "private IPv4"
                o[0] == 169 && o[1] == 254 -> "link-local IPv4"
                o[0] == 100 && o[1] in 64..127 -> "carrier-NAT IPv4"
                else -> "public IPv4"
            }
        }
        val g = expand6(a) ?: return null
        val first = g[0].toInt(16)
        return when {
            g.all { it.toInt(16) == 0 } || (g.take(7).all { it.toInt(16) == 0 } && g[7].toInt(16) == 1) -> "loopback IPv6"
            first and 0xffc0 == 0xfe80 -> "link-local IPv6"
            first and 0xfe00 == 0xfc00 -> "private IPv6"
            else -> "public IPv6"
        }
    }

    private fun expand6(address: String): List<String>? {
        val a = address.substringBefore('%')
        if (!a.contains(':') || a.count { it == ':' } > 7 || a.contains(":::")) return null
        if (!a.all { it.isDigit() || it in 'a'..'f' || it in 'A'..'F' || it == ':' }) return null
        val parts = if (a.contains("::")) {
            val (head, tail) = a.split("::", limit = 2)
            val h = if (head.isEmpty()) emptyList() else head.split(':')
            val t = if (tail.isEmpty()) emptyList() else tail.split(':')
            if (h.size + t.size > 7) return null
            h + List(8 - h.size - t.size) { "0" } + t
        } else a.split(':')
        if (parts.size != 8 || parts.any { it.isEmpty() || it.length > 4 }) return null
        return parts.map { it.lowercase() }
    }

    fun describeAddresses(text: String): String {
        var out = replaceMatches(text, IPV6) { m -> kind(m.group())?.let { "<$it>" } ?: m.group() }
        out = replaceMatches(out, IPV4) { m -> kind(m.group())?.let { "<$it>" } ?: m.group() }
        return out
    }

    const val IN_MEMORY_SCRUB_MAX = 64L * 1024 * 1024

    fun isBinary(file: java.io.File): Boolean = try {
        file.inputStream().use { input ->
            val buf = ByteArray(4096)
            val n = input.read(buf)
            n > 0 && (0 until n).any { buf[it].toInt() == 0 }
        }
    } catch (e: Exception) {
        true
    }

    const val RULES_VERSION = 6

    private val LAN_IPV4 = Regex(
        "(?<![\\d.])(?:10\\.\\d{1,3}|192\\.168|172\\.(?:1[6-9]|2\\d|3[01])|169\\.254)\\.\\d{1,3}\\.\\d{1,3}(?!\\.?\\d)"
    )

    fun scrubTo(
        src: java.io.File,
        out: java.io.Writer,
        shouldStop: () -> Boolean = { false },
    ): Boolean = scrubLines(src, out, ::redact, shouldStop)

    private fun hasThreeDots(text: String): Boolean {
        var dots = 0
        for (i in 0 until text.length) {
            if (text[i] == '.' && ++dots >= 3) return true
        }
        return false
    }

    fun redactForShare(line: String): String {
        if (line.isEmpty()) return line
        if (line.length > MAX_LINE_LENGTH) return OVERSIZED_LINE
        return try {
            val out = SecretScrub.scrub(redact(line), SecretScrub.Urls.KEEP_PATH, "<redacted:token>")
            if (hasThreeDots(out)) replaceMatches(out, LAN_IPV4, "<lan-address>") else out
        } catch (t: Throwable) {
            "<redaction failed; line withheld>"
        }
    }

    fun scrubForShare(
        src: java.io.File,
        out: java.io.Writer,
        shouldStop: () -> Boolean = { false },
    ): Boolean {
        src.inputStream().buffered().use { input ->
            input.mark(2)
            val first = input.read()
            val second = input.read()
            input.reset()
            if ((first == 0xff && second == 0xfe) || (first == 0xfe && second == 0xff)) {
                out.write("<unsupported encoding; file withheld>\n")
                return true
            }
            val decoder = Charsets.UTF_8.newDecoder()
                .onMalformedInput(java.nio.charset.CodingErrorAction.REPORT)
                .onUnmappableCharacter(java.nio.charset.CodingErrorAction.REPORT)
            java.io.InputStreamReader(input, decoder).use { reader ->
                val buffer = CharArray(8192)
                val line = StringBuilder(4096)
                var withheld: String? = null
                var afterCr = false
                fun emit() {
                    out.write(withheld ?: redactForShare(line.toString()))
                    out.write("\n")
                    line.setLength(0)
                    withheld = null
                }
                try {
                    while (true) {
                        if (shouldStop()) return false
                        val size = reader.read(buffer)
                        if (size < 0) break
                        if (shouldStop()) return false
                        for (i in 0 until size) {
                            if (shouldStop()) return false
                            val ch = buffer[i]
                            if (afterCr) {
                                afterCr = false
                                if (ch == '\n') continue
                            }
                            if (ch == '\r' || ch == '\n') {
                                emit()
                                afterCr = ch == '\r'
                            } else if (withheld == null) {
                                if (ch == '\u0000' || line.length == MAX_LINE_LENGTH) {
                                    withheld = if (ch == '\u0000') "<unsupported or oversized line withheld>" else OVERSIZED_LINE
                                    line.setLength(0)
                                } else line.append(ch)
                            }
                        }
                    }
                    if (withheld != null || line.isNotEmpty()) emit()
                } catch (_: java.nio.charset.CharacterCodingException) {
                    out.write("<unsupported encoding; file withheld>\n")
                }
            }
        }
        return true
    }


    private fun scrubLines(
        src: java.io.File,
        out: java.io.Writer,
        scrub: (String) -> String,
        shouldStop: () -> Boolean,
    ): Boolean {
        src.bufferedReader().use { input ->
            val chunk = CharArray(8192)
            val line = StringBuilder(4096)
            var oversized = false
            var pendingContent = false
            var pendingCarriageReturn = false

            fun emit() {
                out.write(if (oversized) OVERSIZED_LINE else scrub(line.toString()))
                out.write("\n")
                line.setLength(0)
                oversized = false
                pendingContent = false
            }

            while (true) {
                if (shouldStop()) return false
                val count = input.read(chunk)
                if (count < 0) break
                if (shouldStop()) return false
                for (i in 0 until count) {
                    if (shouldStop()) return false
                    val char = chunk[i]
                    if (pendingCarriageReturn) {
                        emit()
                        pendingCarriageReturn = false
                        if (char == '\n') continue
                    }
                    when (char) {
                        '\r' -> pendingCarriageReturn = true
                        '\n' -> emit()
                        else -> {
                            pendingContent = true
                            if (!oversized) {
                                if (line.length < MAX_LINE_LENGTH) line.append(char)
                                else {
                                    line.setLength(0)
                                    oversized = true
                                }
                            }
                        }
                    }
                }
            }
            if (pendingCarriageReturn || pendingContent) {
                if (shouldStop()) return false
                emit()
            }
        }
        return true
    }

    private val OPENING_QUOTE = Regex("^\\\\*[\"']")
    private fun quoted(value: String, mask: String = "<redacted:account>"): String {
        val open = OPENING_QUOTE.find(value)?.value.orEmpty()
        return open + mask + if (value.length > open.length && value.endsWith(open)) open else ""
    }

    private class Line(var text: String) {
        private val unfolded = text.any { it.code >= 0x80 }
        private var lower: String? = null
        private val pairs = LongArray(16)

        fun has(vararg words: String): Boolean {
            if (unfolded) return true
            val folded = lower ?: fold()
            // Most words are absent: a word whose first two characters never met needs no search.
            for (word in words) if (holdsPair(word[0], word[1]) && folded.contains(word)) return true
            return false
        }

        private fun fold(): String = text.lowercase().also {
            lower = it
            pairs.fill(0L)
            for (i in 1 until it.length) {
                val pair = pair(it[i - 1], it[i])
                pairs[pair shr 6] = pairs[pair shr 6] or (1L shl (pair and 63))
            }
        }

        private fun pair(first: Char, second: Char): Int = (first.code * 37 + second.code) and 1023

        private fun holdsPair(first: Char, second: Char): Boolean {
            val pair = pair(first, second)
            return pairs[pair shr 6] and (1L shl (pair and 63)) != 0L
        }

        fun set(next: String) {
            if (next != text) {
                text = next
                lower = null
            }
        }

        fun holds(c: Char, times: Int): Boolean {
            var n = 0
            for (ch in text) if (ch == c && ++n >= times) return true
            return false
        }

        /** Whether one of [marks] appears [times] times, [step] characters apart. */
        fun spaced(marks: String, step: Int, times: Int): Boolean {
            val span = step * (times - 1)
            for (i in 0 until text.length - span) {
                val c = text[i]
                if (c !in marks) continue
                var at = i + step
                while (at <= i + span && text[at] == c) at += step
                if (at > i + span) return true
            }
            return false
        }

        /** Whether "account" is followed by the start of "name" or "id", with at most one separator. */
        fun namesAccount(): Boolean {
            if (!has("account")) return false
            val folded = lower ?: return true
            var at = folded.indexOf("account")
            while (at >= 0) {
                var next = at + 7
                if (next < folded.length && (folded[next] == '_' || folded[next] == '-' || folded[next].isWhitespace())) next++
                if (next < folded.length && (folded[next] == 'n' || folded[next] == 'i')) return true
                at = folded.indexOf("account", at + 7)
            }
            return false
        }

        inline fun hasRun(length: Int, inRun: (Char) -> Boolean): Boolean {
            var n = 0
            for (ch in text) if (!inRun(ch)) n = 0 else if (++n >= length) return true
            return false
        }
    }

    private fun isHex(c: Char) = c in '0'..'9' || c in 'a'..'f' || c in 'A'..'F'

    fun redact(line: String): String {
        if (line.isEmpty()) return line
        if (line.length > MAX_LINE_LENGTH) return OVERSIZED_LINE
        return try {
            val out = Line(line)
            if (out.has("mac")) out.set(replaceMatches(out.text, MAC_FIELD) { "${it.group(1)}<redacted:mac>" })
            if (out.spaced(":-", 3, 5)) out.set(replaceMatches(out.text, MAC, "<redacted:mac>"))
            if (out.has("serial", "android")) out.set(replaceMatches(out.text, DEVICE_IDENTIFIER) {
                "${it.group(1)}${quoted(it.group(2), "<redacted:serial>")}"
            })
            if (out.spaced("-", 5, 4)) out.set(replaceMatches(out.text, GUID, "<redacted:guid>"))
            if (out.has("jwt")) out.set(replaceMatches(out.text, JWT_LABELLED) { "${it.group(1)}<redacted:jwt>" })
            if ("ey" in out.text) out.set(replaceMatches(out.text, JWT_BASE64, "<redacted:jwt>"))
            if ((':' in out.text || '=' in out.text) &&
                out.has("token", "auth", "ticket", "sessionid", "steamloginsecure", "api", "machine", "pass", "pwd", "secret")) {
                out.set(replaceMatches(out.text, SECRET_KV) {
                    val quote = it.group(3) ?: it.group(6).orEmpty()
                    "${it.group(1)}${it.group(2) ?: quote}<redacted:token>$quote"
                })

            }
            if (out.has("guard") && out.has("code") || out.has("factor", "2fa")) out.set(replaceMatches(out.text, GUARD_CODE) { "${it.group(1)}<redacted:code>" })
            if (out.hasRun(32, ::isHex)) out.set(replaceMatches(out.text, WEBAPI_KEY, "<redacted:key>"))
            if (out.has("userdata", "controller configs")) {
                out.set(replaceMatches(out.text, ACCOUNT_PATH) { "${it.group(1)}<redacted:account>" })
            }
            if (out.has("/storage/", "/media_rw/", "/droiddeck-stores/", "/droiddeck-lib/")) {
                out.set(replaceMatches(out.text, VOLUME_ID) { "<redacted:volume-${it.group(1)}>" })
                val ids = LinkedHashSet<String>()
                out.set(replaceMatches(out.text, LONG_VOLUME_ID) {
                    ids += it.group().uppercase()
                    "<redacted:volume-${it.group(1)}>"
                })
                if (ids.isNotEmpty()) out.set(replaceMatches(out.text, LONG_HEX_ID) {
                    if (it.group().uppercase() in ids) "<redacted:volume-${it.group(1)}>" else it.group()
                })
            }
            if ("COUNTRY=" in out.text) out.set(replaceMatches(out.text, COUNTRY) { "${it.group(1)}<redacted:country>" })
            if ("76561" in out.text) out.set(replaceMatches(out.text, STEAMID64) { "${it.group(1)}********${it.group(3)}" })
            if ("[U:1:" in out.text) out.set(replaceMatches(out.text, STEAMID3) { m ->
                val id = m.group(1)
                "[U:1:${if (id.length > 4) "*".repeat(id.length - 4) + id.takeLast(4) else id}]"
            })
            if (out.has("external")) out.set(replaceMatches(out.text, EXTERNAL_ADDR) { "${it.group(1)}<redacted:ip>" })
            for (r in own) if (r.needs == null || out.has(r.needs)) out.set(replaceMatches(out.text, r.regex, "<redacted:ip>"))
            if (out.has("onloginstatechange")) out.set(replaceMatches(out.text, LOGIN_STATE) { "${it.group(1)}<redacted:account>" })
            if ("OnLoginUsersChanged " in out.text) out.set(replaceMatches(out.text, LOGIN_USERS) { "${it.group(1)}<redacted:account>" })
            if (out.namesAccount() || out.has("username", "user_name", "user-name", "family")) {
                out.set(replaceMatches(out.text, ACCOUNT_KV) { "${it.group(1)}${it.group(2)}${quoted(it.group(3))}" })
            }
            if ("File is in sync " in out.text) {
                out.set(replaceMatches(out.text, STEAM_CLOUD_SYNC_ID) { "${it.group(1)}<redacted:account>" })
            }
            if (out.has("account ", "user ", "owner ", "player ")) {
                out.set(replaceMatches(out.text, STEAM_ACCOUNT_PROSE) { "${it.group(1)}<redacted:account>" })
            }
            if (out.has("groupid", "family info")) {
                out.set(replaceMatches(out.text, STEAM_FAMILY_GROUP_ID) { "${it.group(1)}<redacted:family>" })
                out.set(replaceMatches(out.text, STEAM_FAMILY_GROUP_NAME) {
                    val q = if (it.group(2) != null) "\"" else "'"
                    val close = it.group(3) ?: it.group(5)
                    "${it.group(1)}$q<redacted:family>$close"
                })
            }
            if ("Adding peer server" in out.text) out.set(replaceMatches(out.text, STEAM_PEER_HOST) { "${it.group(1)}<redacted:host>${it.group(3)}" })
            if ("Client" in out.text || "message from client" in out.text) out.set(replaceMatches(out.text, STEAM_REMOTE_CLIENT) {
                "${it.group(1)}<redacted:client>${it.group(3)}<redacted:host>${it.group(5)}"
            })
            if (out.has("client id")) out.set(replaceMatches(out.text, STEAM_CLIENT_ID) { "${it.group(1)}<redacted:client>" })
            if (":27036" in out.text) out.set(replaceMatches(out.text, STEAM_CLIENT_PORT, "<redacted:client>"))
            if (out.has("login")) out.set(replaceMatches(out.text, LOGIN_KV) { "${it.group(1)}${it.group(2)}${quoted(it.group(3))}" })
            for (r in accounts) if (r.needs == null || out.has(r.needs)) out.set(replaceMatches(out.text, r.regex, "<redacted:account>"))
            if ('@' in out.text) out.set(replaceMatches(out.text, EMAIL) { m ->
                m.group().takeIf { isHidlLoaderDiagnostic(out.text, m) } ?: "<redacted:email>"

            })
            if (out.has("jwt", "token", "ticket", "sessionid", "steamloginsecure", "machineauth")) {
                out.set(replaceMatches(out.text, RESIDUAL) { "${it.group(1)}=<redacted:token>" })
            }
            if (out.hasRun(88) { it in 'a'..'z' || it in 'A'..'Z' || it in '0'..'9' || it == '_' || it == '-' }) {
                out.set(replaceMatches(out.text, LONG_TOKEN, "<redacted:token>"))
            }
            out.text
        } catch (t: Throwable) {
            "<redaction failed; line withheld>"
        }
    }
}
