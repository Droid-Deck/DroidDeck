package com.droiddeck.launcher.core

object SecretScrub {
    enum class Urls { SHORT, KEEP_PATH }

    private val URL = Regex("""[A-Za-z][A-Za-z0-9+.\-]*://[^\s"'<>]+""")
    private val SAFE_SEGMENT = Regex("""[A-Za-z0-9._\-]{1,40}""")
    private val TOKEN_SEGMENT = Regex("""(?i)(token|hdnts|hmac|signature|sig|exp)=""")
    private val TOKEN = Regex("""(?i)(?<![A-Za-z0-9_])(__token__|f_token|hdnts|access_token|refresh_token|id_token|token)(["']?\s*[=:]\s*["']?)[^\s&;,"'<>}]+""")
    private val GRANT_CODE = Regex("""(?i)(?<![A-Za-z0-9_])(exchange_code|authorization_?code)(["']?\s*=\s*["']?)[^\s&;,"'<>}]{4,}""")
    private val CODE = Regex("""(?i)(?<![A-Za-z0-9_])(code)(["']?\s*=\s*["']?)([^\s&;,"'<>}]{4,})""")
    private val OAUTH_CONTEXT = Regex("""(?i)(?<![A-Za-z0-9_])(client_id|client_secret|redirect_uri|state|grant_type|response_type|access_token|refresh_token|id_token)["']?\s*[=:]""")
    private val STATUS_CODE = Regex("""(?i)(0x)?[0-9a-f]{8}""")
    private val HEADER = Regex("""(?i)\b(authorization|cookie|set-cookie)(\s*[:=]\s*).+""")

    fun scrub(text: String, urls: Urls, mark: String): String {
        if (text.isEmpty()) return text
        var out = if (text.contains("://")) {
            URL.replace(text) { m -> if (urls == Urls.SHORT) short(m.value) else keepPath(m.value, mark) }
        } else {
            text
        }
        val hasEq = out.indexOf('=') >= 0
        val hasColon = out.indexOf(':') >= 0
        if (!hasEq && !hasColon) return out
        if (out.contains("token", ignoreCase = true) || out.contains("hdnts", ignoreCase = true)) {
            out = TOKEN.replace(out) { m -> m.groupValues[1] + m.groupValues[2] + mark }
        }
        if (hasEq && out.contains("code", ignoreCase = true)) {
            out = GRANT_CODE.replace(out) { m -> m.groupValues[1] + m.groupValues[2] + mark }
            val oauth = OAUTH_CONTEXT.containsMatchIn(text)
            val src = out
            out = CODE.replace(src) { m ->
                val inQuery = m.range.first > 0 && src[m.range.first - 1] in "?&"
                val grant = !STATUS_CODE.matches(m.groupValues[3]) && (oauth || inQuery)
                if (grant) m.groupValues[1] + m.groupValues[2] + mark else m.value
            }
        }
        if (out.contains("authorization", ignoreCase = true) || out.contains("cookie", ignoreCase = true)) {
            out = HEADER.replace(out) { m -> m.groupValues[1] + m.groupValues[2] + mark }
        }
        return out
    }

    private fun split(url: String): Triple<String, String, String?> {
        val schemeEnd = url.indexOf("://")
        val rest = url.substring(schemeEnd + 3).substringBefore('#').substringBefore('?')
        val slash = rest.indexOf('/')
        val authority = (if (slash >= 0) rest.substring(0, slash) else rest).substringAfterLast('@')
        return Triple(url.substring(0, schemeEnd), authority, if (slash >= 0) rest.substring(slash + 1) else null)
    }

    private fun short(url: String): String {
        val (scheme, authority, path) = split(url)
        if (path == null) return "$scheme://$authority"
        val first = path.substringBefore('/')
        if (first.isEmpty()) return "$scheme://$authority/"
        val shown = if (SAFE_SEGMENT.matches(first)) first else "…"
        return "$scheme://$authority/$shown" + if (path.length > first.length && shown != "…") "/…" else ""
    }

    private fun keepPath(url: String, mark: String): String {
        val (scheme, authority, path) = split(url)
        val clean = path?.split('/')?.joinToString("/") { seg -> if (TOKEN_SEGMENT.containsMatchIn(seg)) mark else seg }
        return "$scheme://$authority" + (clean?.let { "/$it" } ?: "")
    }
}
