package com.droiddeck.launcher.nexus

import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.nio.file.Files
import java.nio.file.StandardCopyOption

/**
 * What Nexus mods did to one game folder, as a stack of layers in install order. Each layer lists the files it wrote and
 * keeps what was at each path before it (a copy, or nothing), so taking any layer out, not only the newest, leaves every
 * other mod's files as they were. The record is saved before each change to the game folder, so an install or removal
 * cut short by a crash is still listed and can be removed.
 */
internal class NexusLedger private constructor(private val file: File, private val keep: File, root: File) {
    /** The game folder; a game moved to another library with its files takes its record along. */
    var root: File = root
        private set

    /** A path's state before a layer wrote it: a copy kept aside, or no file. Plugins also record whether they were active. */
    enum class Before { KEPT, ABSENT, ACTIVE, INACTIVE }

    class Layer(
        val id: String,
        var mod: JSONObject,
        var complete: Boolean,
        val files: MutableList<String> = ArrayList(),
        val before: MutableMap<String, Before> = HashMap(),
        val plugins: MutableMap<String, Before> = LinkedHashMap(),
    ) {
        fun json(): JSONObject = JSONObject().put("id", id).put("mod", mod).put("complete", complete).put("files", JSONArray(files))
            .put("before", JSONObject(before.mapValues { it.value.name })).put("plugins", JSONObject(plugins.mapValues { it.value.name }))
    }

    val layers = ArrayList<Layer>()

    /** Folders, relative to [root], that mods created; only these are taken away once empty. */
    private val created = LinkedHashSet<String>()

    private fun keptCopy(layer: Layer, path: String) = File(keep, "${layer.id}/$path")

    /** Copies [from] to [to] through a file of its own in a scratch folder, so no kept copy is ever half written. */
    private fun copyInto(from: File, to: File) {
        val scratch = File(keep, SCRATCH).apply { mkdirs() }
        val partial = File.createTempFile("copy", null, scratch)
        try {
            from.copyTo(partial, overwrite = true)
            to.parentFile!!.mkdirs()
            Files.move(partial.toPath(), to.toPath(), StandardCopyOption.REPLACE_EXISTING)
        } finally {
            partial.delete()
        }
    }

    fun save() {
        file.parentFile!!.mkdirs()
        val partial = File(file.path + ".part")
        FileOutputStream(partial).use { out ->
            out.write(JSONObject().put("root", root.path).put("layers", JSONArray(layers.map { it.json() })).put("created", JSONArray(created))
                .toString().toByteArray())
            out.fd.sync()
        }
        Files.move(partial.toPath(), file.toPath(), StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
    }

    fun owner(path: String): Layer? = layers.lastOrNull { l -> l.files.any { it.equals(path, true) } }

    fun begin(id: String, mod: JSONObject): Layer = Layer(id, mod, complete = false).also { layers += it; save() }

    /** Records [path] for [layer] before [body] writes it; the file that was there is kept aside first. */
    fun write(layer: Layer, path: String, body: (File) -> Unit) {
        val target = resolve(path)
        if (layer.files.none { it == path }) {
            if (target.exists()) {
                val kept = keptCopy(layer, path)
                kept.parentFile!!.mkdirs()
                copyInto(target, kept)
                layer.before[path] = Before.KEPT
            } else {
                layer.before[path] = Before.ABSENT
            }
            layer.files += path
            var dir = target.parentFile
            while (dir != null && dir != root && !dir.exists()) {
                created += dir.relativeTo(root).invariantSeparatorsPath
                dir = dir.parentFile
            }
            save()
        }
        target.parentFile!!.mkdirs()
        body(target)
    }

    fun finish(layer: Layer) {
        layer.complete = true
        save()
    }

    /**
     * Takes [layer] out. A path a later layer also wrote stays as that layer left it, and that layer now keeps what was
     * there before [layer]; any other path gets back what [layer] found. Running it again after a crash does the same.
     */
    fun remove(layer: Layer, plugins: (Map<String, Before>) -> Unit) {
        val at = layers.indexOf(layer)
        check(at >= 0)
        for (path in layer.files.asReversed()) {
            val above = layers.drop(at + 1).firstOrNull { l -> l.files.any { it == path } }
            val was = layer.before[path] ?: Before.ABSENT
            if (above != null) {
                // The later layer's record changes before its copy goes, so a saved KEPT always has its copy.
                val dest = keptCopy(above, path)
                if (was == Before.KEPT) copyInto(keptCopy(layer, path), dest)
                above.before[path] = was
                save()
                if (was != Before.KEPT) dest.delete()
            } else {
                val target = resolve(path)
                if (was == Before.KEPT) {
                    target.parentFile!!.mkdirs()
                    // Kept copies live in app storage and the game may be on an SD card, where a rename cannot reach.
                    keptCopy(layer, path).copyTo(target, overwrite = true)
                } else {
                    check(!target.exists() || target.delete()) { "Could not delete $path" }
                    var dir = target.parentFile
                    while (dir != null && dir != root && dir.path.startsWith(root.path)) {
                        val rel = dir.relativeTo(root).invariantSeparatorsPath
                        if (rel !in created || dir.list()?.isEmpty() != true || !dir.delete()) break
                        created -= rel
                        dir = dir.parentFile
                    }
                }
            }
        }
        val restore = LinkedHashMap<String, Before>()
        for ((name, was) in layer.plugins) {
            val above = layers.drop(at + 1).firstOrNull { l -> l.plugins.keys.any { it.equals(name, true) } }
            if (above != null) above.plugins[above.plugins.keys.first { it.equals(name, true) }] = was
            else restore[name] = was
        }
        if (restore.isNotEmpty()) plugins(restore)
        layers.remove(layer)
        save()
        File(keep, layer.id).deleteRecursively()
    }

    /** Drops [layer] without touching the game folder, for a game that was deleted. */
    fun forget(layer: Layer) {
        layers.remove(layer)
        save()
        File(keep, layer.id).deleteRecursively()
    }

    private fun resolve(path: String): File {
        val file = File(root, path).canonicalFile
        require(file.path.startsWith(root.path + File.separator)) { "$path leaves the game folder" }
        return file
    }

    companion object {
        // Layer ids start with a mod id, so none is ever named this.
        private const val SCRATCH = ".scratch"

        fun dir(base: File, key: Long) = File(base, key.toString())

        /** The ledger of game [key] under [base], or a new one for [root] when there is none. */
        fun open(base: File, key: Long, root: File?): NexusLedger? {
            val file = File(base, "$key.json")
            val keep = dir(base, key)
            if (!file.isFile) return root?.let { NexusLedger(file, keep, it.canonicalFile) }
            val json = JSONObject(file.readText())
            val saved = File(json.getString("root"))
            val ledger = NexusLedger(file, keep, saved)
            val array = json.getJSONArray("layers")
            for (i in 0 until array.length()) {
                val o = array.getJSONObject(i)
                val files = o.getJSONArray("files").let { a -> (0 until a.length()).mapTo(ArrayList()) { a.getString(it) } }
                fun states(o: JSONObject?) = o?.keys()?.asSequence()?.associateWithTo(LinkedHashMap()) { Before.valueOf(o.getString(it)) } ?: LinkedHashMap()
                ledger.layers += Layer(o.getString("id"), o.getJSONObject("mod"), o.optBoolean("complete"), files, states(o.optJSONObject("before")),
                    states(o.optJSONObject("plugins")))
            }
            json.optJSONArray("created")?.let { a -> for (i in 0 until a.length()) ledger.created += a.getString(i) }
            val now = root?.canonicalFile
            if (now != null && now != saved && (ledger.layers.isEmpty() || !saved.isDirectory)) {
                ledger.root = now
                if (ledger.layers.isEmpty()) ledger.created.clear()
            }
            return ledger
        }

        /** Every game with a ledger under [base]. */
        fun keys(base: File): List<Long> = base.listFiles()?.mapNotNull { f -> f.name.removeSuffix(".json").takeIf { f.name.endsWith(".json") }?.toLongOrNull() }.orEmpty()
    }
}
