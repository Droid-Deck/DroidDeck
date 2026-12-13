package com.droiddeck.launcher.gameport.core.install

// Adapted from GamePort (gameport-project/gameport-app, GPLv3): core/install/ApkEngine.kt

import com.droiddeck.launcher.gameport.hook.ObbRule
import java.io.File
import java.io.InputStream
import java.util.zip.ZipFile

/**
 * What the installed APK of a game says about its expansion files, read from the APK itself and never from a list of games: the engine sheet (how the engine names
 * each part, see [ObbRule.Sheet]), the sizes an Unreal game expects (written in its dex by the packaging step), and the GUID a Unity game expects in its main file.
 */
object ApkEngine {
    /** The facts read from one APK (and its splits). [sizes] is null when they are not read (not Unreal), [unityGuid] null when the APK has none. */
    class Facts(val sheet: ObbRule.Sheet, val sizes: Set<Long>?, val unityGuid: String?) {
        /** The written form kept in GamePort's settings, so an APK is read once per update. */
        fun encode(): String = listOf(
            HEADER,
            sheet.encode(),
            sizes?.sorted()?.joinToString(",") ?: "-",
            unityGuid ?: "-",
        ).joinToString("\n")

        companion object {
            private const val HEADER = "apk-engine 1"

            fun decode(text: String?): Facts? = runCatching {
                val lines = text?.split("\n") ?: return null
                if (lines.size != 4 || lines[0] != HEADER || !lines[1].startsWith("engine=")) return null
                val sizes = lines[2].takeUnless { it == "-" }?.let { list -> list.split(",").filter { it.isNotEmpty() }.map { it.toLong() }.toSet() }
                Facts(ObbRule.Sheet.decode(lines[1]), sizes, lines[3].takeUnless { it == "-" })
            }.getOrNull()
        }
    }

    private val UNREAL_LIBRARIES = Regex("lib/[^/]+/lib(UE4|Unreal)\\.so")
    private val UNITY_LIBRARY = Regex("lib/[^/]+/libunity\\.so")
    private val DEX = Regex("classes\\d*\\.dex")

    /** The smallest and largest size taken from the dex: a part of an expansion file is never a few bytes, nor larger than any storage. */
    private const val MIN_SIZE = 1L shl 20
    private const val MAX_SIZE = 1L shl 40

    /**
     * Reads [apks] (the base APK then its splits). An APK that cannot be opened gives [ObbRule.Sheet.UNREAD] (engine `unknown`): the rule then confirms nothing.
     * An APK without a known engine library gives the engine `other`, every role unknown.
     */
    fun read(apks: List<File>): Facts {
        val zips = apks.mapNotNull { apk -> runCatching { ZipFile(apk) }.getOrNull() }
        if (zips.isEmpty()) return Facts(ObbRule.Sheet.UNREAD, null, null)
        try {
            val entries = zips.flatMap { zip -> zip.entries().asSequence().filter { !it.isDirectory }.map { zip to it }.toList() }
            val unreal = entries.firstOrNull { UNREAL_LIBRARIES.matches(it.second.name) }
            val unity = entries.firstOrNull { UNITY_LIBRARY.matches(it.second.name) }
            val library = unreal ?: unity
            val engine = when {
                unreal != null -> "unreal"
                unity != null -> "unity"
                else -> "other"
            }
            val formats = sortedSetOf<String>()
            if (library != null) runCatching { library.first.getInputStream(library.second).use { ObbRule.Formats.scan(it, formats) } }
                .onFailure { return Facts(ObbRule.Sheet.UNREAD, null, null) }
            val sizes = if (unreal == null) null else entries.filter { DEX.matches(it.second.name) }
                .flatMap { (zip, entry) -> runCatching { zip.getInputStream(entry).use { wideConstants(it) } }.getOrDefault(emptySet()) }
                .toSet()
            val guid = entries.firstOrNull { it.second.name == "assets/unity_obb_guid" }
                ?.let { (zip, entry) -> runCatching { zip.getInputStream(entry).use { guidOf(it) } }.getOrNull() }
            return Facts(ObbRule.Sheet.fromFormats(engine, formats), sizes, guid)
        } finally {
            zips.forEach { runCatching { it.close() } }
        }
    }

    /** The GUID a Unity expansion file carries (an entry whose name ends with `unity_obb_guid`), or null when there is none or the file cannot be read. */
    fun unityGuidOfObb(obb: File): String? = runCatching {
        ZipFile(obb).use { zip ->
            val entry = zip.entries().asSequence().firstOrNull { !it.isDirectory && it.name.endsWith("unity_obb_guid") } ?: return null
            zip.getInputStream(entry).use { guidOf(it) }
        }
    }.getOrNull()

    private fun guidOf(input: InputStream): String? =
        String(ByteArray(256).let { buffer -> buffer.copyOf(input.read(buffer).coerceAtLeast(0)) }, Charsets.US_ASCII).trim().takeIf { it.isNotEmpty() && it.length <= 64 && it.all { c -> c.isLetterOrDigit() || c == '-' } }

    /**
     * See hook/OBB-GAMES.md: a size the dex carries can differ from the real file by a few bytes (Red Matter 2), so a missing size never proves two builds.
     * The values of `const-wide` (opcode 0x18, eight bytes) and `const-wide/32` (opcode 0x17, four bytes, sign-extended) found at even places of a dex, kept between
     * [MIN_SIZE] and [MAX_SIZE]. The packaging step of Unreal writes the sizes of the expansion files it built with them; other constants of that range are rare
     * enough not to matter: a size counts only when a file of exactly that size is found.
     */
    private fun wideConstants(input: InputStream): Set<Long> {
        val bytes = input.readBytes()
        val found = HashSet<Long>()
        var i = 0
        while (i + 6 <= bytes.size) {
            when (bytes[i].toInt() and 0xff) {
                0x18 -> if (i + 10 <= bytes.size) found += littleEndian(bytes, i + 2, 8)
                0x17 -> found += littleEndian(bytes, i + 2, 4).toInt().toLong()
            }
            i += 2
        }
        return found.filterTo(HashSet()) { it in MIN_SIZE..MAX_SIZE }
    }

    private fun littleEndian(bytes: ByteArray, at: Int, count: Int): Long {
        var value = 0L
        for (k in count - 1 downTo 0) value = (value shl 8) or (bytes[at + k].toLong() and 0xff)
        return value
    }
}

/**
 * How many times GamePort downloads again the expansion files a game is missing, per build and set of missing files: a download that does not settle the matter is
 * not repeated at every start. The stored form is `key<TAB>count`.
 */
object ExpansionRepairAttempts {
    const val MAX = 2

    /** Whether one more try is allowed for [key], and the stored form to keep when it is made. */
    fun next(stored: String?, key: String): Pair<Boolean, String> {
        val parts = stored?.split('\t')
        val count = if (parts != null && parts.size == 2 && parts[0] == key) parts[1].toIntOrNull() ?: 0 else 0
        return if (count >= MAX) false to stored!! else true to "$key\t${count + 1}"
    }
}
