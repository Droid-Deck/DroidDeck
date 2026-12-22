package com.droiddeck.launcher.nexus

import java.io.File
import java.io.RandomAccessFile

/** Reads Bethesda plugin headers, to tell which other plugins (masters) a plugin needs to load. */
object NexusPlugins {
    private const val MAX_HEADER = 1 shl 20

    /**
     * The master files [plugin] names in its TES4 header, or an empty list when it is not a plugin this reads. The header
     * record is 20 bytes long in Oblivion and 24 in the later games.
     */
    fun masters(plugin: File, oblivion: Boolean = false): List<String> = runCatching {
        RandomAccessFile(plugin, "r").use { f ->
            val head = ByteArray(if (oblivion) 20 else 24)
            f.readFully(head)
            if (String(head, 0, 4, Charsets.US_ASCII) != "TES4") return emptyList()
            val size = le32(head, 4)
            if (size <= 0 || size > MAX_HEADER) return emptyList()
            val body = ByteArray(size)
            f.readFully(body)
            val out = ArrayList<String>()
            var at = 0
            var large = -1
            while (at + 6 <= body.size) {
                val type = String(body, at, 4, Charsets.US_ASCII)
                val length = if (large >= 0) large.also { large = -1 } else le16(body, at + 4)
                at += 6
                if (at + length > body.size) break
                when (type) {
                    "XXXX" -> large = le32(body, at)
                    "MAST" -> out += String(body, at, length, Charsets.ISO_8859_1).trimEnd('\u0000')
                }
                at += length
            }
            out
        }
    }.getOrDefault(emptyList())

    /** The masters of [plugins] in [data] that are not in [data], the game's Data folder. */
    fun missing(data: File, plugins: List<String>, oblivion: Boolean = false): List<String> {
        val present = data.list()?.map { it.lowercase() }?.toSet().orEmpty()
        return plugins.flatMap { p ->
            val file = data.listFiles()?.firstOrNull { it.name.equals(p, true) } ?: return@flatMap emptyList()
            masters(file, oblivion)
        }.filter { it.lowercase() !in present }.distinctBy { it.lowercase() }
    }

    private fun le16(b: ByteArray, at: Int) = (b[at].toInt() and 0xff) or ((b[at + 1].toInt() and 0xff) shl 8)
    private fun le32(b: ByteArray, at: Int) = le16(b, at) or (le16(b, at + 2) shl 16)
}
