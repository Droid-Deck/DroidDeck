package com.droiddeck.launcher.gameport.core.sync

// Adapted from GamePort (gameport-project/gameport-app, GPLv3): core/sync/XrStrings.kt

import java.io.InputStream

/**
 * The strings of a game's engine that say which controllers it knows (xr-strings.txt in the report): the OpenXR profiles and input paths written in its code, and the
 * names of the keys an engine gives the controllers' buttons (Unreal's `OculusTouch_Left_X_Click`...). A library too large to be sent with the report (the engine's,
 * 200 MB) still says this much. Only fixed texts of the game's files: nothing of the player. Pure, so it is tested on a computer.
 */
internal object XrStrings {
    const val MAX_FOUND = 600
    const val MAX_BYTES = 16_000
    private const val MIN_RUN = 6
    private const val MAX_RUN = 4096

    private val PROFILE = Regex("""/interaction_profiles/[a-z0-9_\-/]+""")
    private val PATH = Regex("""/user/(?:hand|gamepad|head|eyes_ext)/[a-z0-9_/]+""")
    private val KEY = Regex("""(?:OculusTouch|ValveIndex|ValveFrame|SteamFrame|MotionController|PicoTouch|Pico4|PicoNeo3|Vive|MixedReality|HPMixedReality)_(?:Left|Right)_[A-Za-z0-9_]+""")

    /** Reads [input] to its end and adds what it finds to [found] (at most [MAX_FOUND] strings). */
    fun scan(input: InputStream, found: MutableSet<String>) {
        val run = StringBuilder()
        val buffer = ByteArray(64 * 1024)
        while (true) {
            val read = input.read(buffer)
            if (read < 0) break
            for (i in 0 until read) {
                val b = buffer[i].toInt() and 0xff
                if (b in 0x20..0x7e) {
                    run.append(b.toChar())
                    if (run.length >= MAX_RUN) { take(run, found); run.setLength(0) }
                } else if (run.isNotEmpty()) {
                    take(run, found)
                    run.setLength(0)
                }
            }
        }
        take(run, found)
    }

    private fun take(run: CharSequence, found: MutableSet<String>) {
        if (run.length < MIN_RUN || found.size >= MAX_FOUND) return
        val text = run.toString()
        val candidates = mutableListOf<String>()
        if (text.contains("/interaction_profiles/")) PROFILE.findAll(text).forEach { candidates += it.value }
        if (text.contains("/user/")) PATH.findAll(text).forEach { candidates += it.value }
        if (text.contains("_Left_") || text.contains("_Right_")) KEY.findAll(text).forEach { candidates += it.value }
        for (candidate in candidates) {
            // Strings written one after another without a separator are told apart where the next one starts.
            for (piece in candidate.split(Regex("(?=/interaction_profiles/)|(?=/user/)"))) {
                val clean = piece.trimEnd('/')
                if (clean.length >= MIN_RUN && clean.length <= 160 && found.size < MAX_FOUND) found += clean
            }
        }
    }

    /** The text of xr-strings.txt: one string a line, by kind, sorted; what it was read from first. */
    fun text(sources: List<String>, found: Set<String>): String = buildString {
        appendLine("Read from: " + if (sources.isEmpty()) "(no engine library or metadata found in the APK)" else sources.joinToString(", "))
        if (found.isEmpty()) { appendLine("(no OpenXR profile, input path or controller key name found)"); return@buildString }
        val groups = listOf(
            "OpenXR interaction profiles" to found.filter { it.startsWith("/interaction_profiles/") },
            "OpenXR input paths" to found.filter { it.startsWith("/user/") },
            "Controller key names of the engine" to found.filter { !it.startsWith("/") },
        )
        for ((title, list) in groups) {
            if (list.isEmpty()) continue
            appendLine()
            appendLine("$title (${list.size}):")
            list.sorted().forEach { appendLine("  $it") }
        }
        if (found.size >= MAX_FOUND) appendLine("\n(cut: at most $MAX_FOUND strings are kept)")
    }.let { if (it.length > MAX_BYTES) it.take(it.lastIndexOf('\n', MAX_BYTES).coerceAtLeast(0)) + "\n(cut at $MAX_BYTES bytes)\n" else it }

    /** Whether an entry of the APK is one to read: the engine's own libraries, and Unity's metadata (where a game's C# texts are). */
    fun isScanned(name: String): Boolean = name == "assets/bin/Data/Managed/Metadata/global-metadata.dat" ||
        (name.startsWith("lib/arm64-v8a/") && name.substringAfterLast('/') in setOf("libUE4.so", "libUnreal.so", "libunity.so", "libil2cpp.so", "libUnityOpenXR.so"))
}
