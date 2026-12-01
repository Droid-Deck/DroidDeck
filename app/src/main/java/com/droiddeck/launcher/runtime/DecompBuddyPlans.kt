package com.droiddeck.launcher.runtime

import android.util.JsonReader
import android.util.JsonToken
import java.io.File
import java.io.Reader

// Decomp Buddy's plans.json (about 16 MB) holds, per repo and platform, the release file to download, the
// program in it and the game files it needs. It is read as a stream, keeping only those fields.
object DecompBuddyPlans {
    class GameFile(
        val label: String, val filename: String?, val how: String?, val kind: String?,
        val hashes: List<Pair<String, String>> = emptyList(), val size: Long = 0,
    )

    class Target(
        val gameTitle: String?, val method: String?, val asset: String?, val tag: String?, val executable: String?,
        val sha256: String?, val pkg: String?, val files: List<GameFile>,
    )

    class Plan(val tag: String?, val targets: Map<String, Target>)

    private val WANTED = setOf("windows", "linux", "linux-arm64", "android")

    fun read(file: File): Map<String, Plan> = file.bufferedReader().use { read(it) }

    fun read(source: Reader): Map<String, Plan> {
        val out = HashMap<String, Plan>()
        JsonReader(source).use { r ->
            r.beginObject()
            while (r.hasNext()) {
                if (r.nextName() != "plans" || r.peek() != JsonToken.BEGIN_OBJECT) { r.skipValue(); continue }
                r.beginObject()
                while (r.hasNext()) {
                    val key = r.nextName()
                    plan(r)?.let { out[key.lowercase()] = it }
                }
                r.endObject()
            }
            r.endObject()
        }
        return out
    }

    private fun JsonReader.str(): String? = if (peek() == JsonToken.STRING) nextString() else { skipValue(); null }

    private fun plan(r: JsonReader): Plan? {
        if (r.peek() != JsonToken.BEGIN_OBJECT) { r.skipValue(); return null }
        var tag: String? = null
        val targets = HashMap<String, Target>()
        r.beginObject()
        while (r.hasNext()) when (r.nextName()) {
            "tag" -> tag = r.str()
            "targets" -> if (r.peek() != JsonToken.BEGIN_OBJECT) r.skipValue() else {
                r.beginObject()
                while (r.hasNext()) {
                    val id = r.nextName()
                    if (id in WANTED) target(r)?.let { targets[id] = it } else r.skipValue()
                }
                r.endObject()
            }
            else -> r.skipValue()
        }
        r.endObject()
        return if (targets.isEmpty()) null else Plan(tag, targets)
    }

    // A repo with several games under one target (a collection) is set up from its first.
    private fun target(r: JsonReader): Target? {
        if (r.peek() != JsonToken.BEGIN_OBJECT) { r.skipValue(); return null }
        var first: Target? = null
        r.beginObject()
        while (r.hasNext()) {
            if (r.nextName() != "games" || r.peek() != JsonToken.BEGIN_ARRAY) { r.skipValue(); continue }
            r.beginArray()
            while (r.hasNext()) { val g = game(r); if (first == null) first = g }
            r.endArray()
        }
        r.endObject()
        return first
    }

    private fun game(r: JsonReader): Target? {
        if (r.peek() != JsonToken.BEGIN_OBJECT) { r.skipValue(); return null }
        var title: String? = null
        var method: String? = null; var asset: String? = null; var tag: String? = null
        var exe: String? = null; var sha: String? = null; var pkg: String? = null
        val files = mutableListOf<GameFile>()
        r.beginObject()
        while (r.hasNext()) when (r.nextName()) {
            "game_title" -> title = r.str()
            "build" -> if (r.peek() != JsonToken.BEGIN_OBJECT) r.skipValue() else {
                r.beginObject()
                while (r.hasNext()) when (r.nextName()) {
                    "method" -> method = r.str()
                    "release_asset" -> asset = r.str()
                    "release_tag" -> tag = r.str()
                    "executable" -> exe = r.str()
                    "package_id" -> pkg = r.str()
                    "scanned" -> if (r.peek() != JsonToken.BEGIN_OBJECT) r.skipValue() else {
                        r.beginObject()
                        while (r.hasNext()) if (r.nextName() == "sha256") sha = r.str() else r.skipValue()
                        r.endObject()
                    }
                    else -> r.skipValue()
                }
                r.endObject()
            }
            "game_files" -> if (r.peek() != JsonToken.BEGIN_ARRAY) r.skipValue() else {
                r.beginArray()
                while (r.hasNext()) {
                    if (r.peek() != JsonToken.BEGIN_OBJECT) { r.skipValue(); continue }
                    var label = ""; var name: String? = null; var how: String? = null; var kind: String? = null
                    val hashes = mutableListOf<Pair<String, String>>(); var size = 0L
                    r.beginObject()
                    while (r.hasNext()) when (r.nextName()) {
                        "label" -> label = r.str().orEmpty()
                        "expected_filename" -> name = r.str()
                        "how_provided" -> how = r.str()
                        "kind" -> kind = r.str()
                        "expected_size" -> size = if (r.peek() == JsonToken.NUMBER) r.nextLong() else { r.skipValue(); 0L }
                        "expected_hashes" -> if (r.peek() != JsonToken.BEGIN_ARRAY) r.skipValue() else {
                            r.beginArray()
                            while (r.hasNext()) {
                                if (r.peek() != JsonToken.BEGIN_OBJECT) { r.skipValue(); continue }
                                var algo: String? = null; var value: String? = null
                                r.beginObject()
                                while (r.hasNext()) when (r.nextName()) { "algo" -> algo = r.str(); "value" -> value = r.str(); else -> r.skipValue() }
                                r.endObject()
                                if (algo != null && value != null) hashes += algo to value
                            }
                            r.endArray()
                        }
                        else -> r.skipValue()
                    }
                    r.endObject()
                    files += GameFile(label, name, how, kind, hashes, size)
                }
                r.endArray()
            }
            else -> r.skipValue()
        }
        r.endObject()
        return Target(title, method, asset, tag, exe, sha, pkg, files)
    }
}
