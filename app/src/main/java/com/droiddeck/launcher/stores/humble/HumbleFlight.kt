package com.droiddeck.launcher.stores.humble

import org.json.JSONArray
import org.json.JSONObject

/**
 * Reads Humble's Next.js pages and server-action replies (React "flight" data). Follows Heroic Games Launcher's
 * `humble_bundle/flight.ts` (GPL-3.0).
 */
internal object HumbleFlight {
    private val CHUNK = Regex("""/_next/static/chunks/[A-Za-z0-9._-]+\.js""")
    private val PUSH = Regex("""self\.__next_f\.push\(\[1,"((?:[^"\\]|\\.)*)"\]\)""")

    fun chunkUrls(html: String): List<String> =
        CHUNK.findAll(html).map { HumbleApi.SITE + it.value }.distinct().toList()

    /** The id Next.js gave the server action [name] in a page chunk. */
    fun actionId(javascript: String, name: String): String? =
        Regex("""createServerReference\)\("([0-9a-f]+)"[^)]*?"${Regex.escape(name)}"""").find(javascript)?.groupValues?.get(1)

    /** The value of row 1 of a server-action reply, which is what the action returned. */
    fun payload(text: String): Any? {
        for (line in text.lineSequence()) {
            if (!line.startsWith("1:")) continue
            return runCatching { JSONArray("[" + line.substring(2) + "]").get(0) }.getOrNull()
        }
        return null
    }

    /** The flight data a server-rendered page carries in its `self.__next_f.push` scripts. */
    fun pageData(html: String): String {
        val out = StringBuilder()
        for (m in PUSH.findAll(html)) runCatching { out.append(JSONArray("[\"" + m.groupValues[1] + "\"]").getString(0)) }
        return out.toString()
    }

    /** The JSON object that follows [key] in [text], read by brace matching since flight rows are not one JSON document. */
    fun objectAfter(text: String, key: String): JSONObject? {
        val at = text.indexOf(key)
        if (at < 0) return null
        val start = text.indexOf('{', at + key.length)
        if (start < 0) return null
        var depth = 0
        var inString = false
        var escaped = false
        for (i in start until text.length) {
            val c = text[i]
            if (inString) {
                if (escaped) escaped = false
                else if (c == '\\') escaped = true
                else if (c == '"') inString = false
                continue
            }
            when (c) {
                '"' -> inString = true
                '{' -> depth++
                '}' -> if (--depth == 0) return runCatching { JSONObject(text.substring(start, i + 1)) }.getOrNull()
            }
        }
        return null
    }
}
