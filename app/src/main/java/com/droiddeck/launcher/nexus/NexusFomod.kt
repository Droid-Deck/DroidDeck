package com.droiddeck.launcher.nexus

import org.w3c.dom.Element
import java.io.File
import javax.xml.parsers.DocumentBuilderFactory

/**
 * A FOMOD installer: the `fomod/ModuleConfig.xml` script some mods ship, which asks its user to pick options over a few
 * steps and installs the files those options name. [root] is the folder holding `fomod`.
 */
internal class NexusFomod(
    val name: String,
    val image: String?,
    val condition: Condition,
    val required: List<Entry>,
    val steps: List<Step>,
    val conditional: List<Pair<Condition, List<Entry>>>,
) {
    /** What an option is to the user: [REQUIRED] is always on, [NOT_USABLE] can't be turned on, the rest are a free choice. */
    enum class Kind { REQUIRED, RECOMMENDED, OPTIONAL, NOT_USABLE, COULD_BE_USABLE }

    enum class Rule { AT_LEAST_ONE, AT_MOST_ONE, EXACTLY_ONE, ALL, ANY }

    enum class FileState { MISSING, INACTIVE, ACTIVE }

    /** A file or folder to copy: [source] in the archive, [destination] in the game's mod folder. */
    data class Entry(
        val source: String, val destination: String, val folder: Boolean, val priority: Int,
        val always: Boolean = false, val ifUsable: Boolean = false,
    )

    class Option(
        val name: String, val description: String, val image: String?, val files: List<Entry>, val flags: List<Pair<String, String>>,
        private val kind: Kind, private val patterns: List<Pair<Condition, Kind>>,
    ) {
        fun kind(state: State): Kind = patterns.firstOrNull { it.first.test(state) }?.second ?: kind
    }

    class Group(val name: String, val rule: Rule, val options: List<Option>)

    class Step(val name: String, val visible: Condition, val groups: List<Group>)

    /** What a condition reads: the flags the options picked so far set, and the state of files in the game. */
    class State(val flags: Map<String, String>, val file: (String) -> FileState)

    sealed interface Condition {
        fun test(state: State): Boolean
    }

    private object Always : Condition {
        override fun test(state: State) = true
    }

    private class Flag(val flag: String, val value: String) : Condition {
        override fun test(state: State) = (state.flags[flag] ?: "") == value
    }

    private class FileIs(val path: String, val wanted: FileState) : Condition {
        override fun test(state: State) = state.file(path) == wanted
    }

    private class Composite(val parts: List<Condition>, val any: Boolean) : Condition {
        override fun test(state: State) = if (any) parts.any { it.test(state) } else parts.all { it.test(state) }
    }

    /** The user's picks, step by step. Steps whose condition fails given the earlier picks are skipped. */
    class Session(val fomod: NexusFomod, private val file: (String) -> FileState) {
        private val picked = fomod.steps.map { s -> s.groups.map { HashSet<Int>() } }
        private val started = BooleanArray(fomod.steps.size)

        /** Flags set by the options picked on the visible steps before [step]. */
        fun state(step: Int = fomod.steps.size): State {
            val flags = HashMap<String, String>()
            for (i in 0 until step) {
                if (!visible(i, flags)) continue
                fomod.steps[i].groups.forEachIndexed { g, group ->
                    for (o in picked[i][g].sorted()) for ((k, v) in group.options[o].flags) flags[k] = v
                }
            }
            return State(flags, file)
        }

        private fun visible(step: Int, flags: Map<String, String>) = fomod.steps[step].visible.test(State(flags, file))

        fun visible(step: Int) = visible(step, state(step).flags)

        fun next(after: Int): Int? = (after + 1 until fomod.steps.size).firstOrNull { visible(it) }?.also { start(it) }
        fun previous(before: Int): Int? = (before - 1 downTo 0).firstOrNull { visible(it) }

        fun first(): Int? = next(-1)

        /** An option's type, which can depend on flags set by earlier steps and by the picks on its own step. */
        fun kind(step: Int, group: Int, option: Int): Kind = fomod.steps[step].groups[group].options[option].kind(state(step + 1))

        /**
         * Turns on options that are now required (or usable, in a group that takes every option) and turns off ones that are
         * now unusable, until nothing changes.
         */
        private fun settle(step: Int) {
            repeat(fomod.steps[step].groups.sumOf { it.options.size } + 1) {
                var changed = false
                fomod.steps[step].groups.forEachIndexed { g, group ->
                    val set = picked[step][g]
                    for (o in group.options.indices) when (kind(step, g, o)) {
                        Kind.NOT_USABLE -> if (set.remove(o)) changed = true
                        Kind.REQUIRED -> if (o !in set) {
                            if (group.rule == Rule.EXACTLY_ONE || group.rule == Rule.AT_MOST_ONE) set.clear()
                            set += o
                            changed = true
                        }
                        else -> if (group.rule == Rule.ALL && set.add(o)) changed = true
                    }
                }
                if (!changed) return
            }
        }

        fun isPicked(step: Int, group: Int, option: Int) = option in picked[step][group]

        /**
         * Picks a step's defaults the first time it is shown: required and recommended options, within each group's rule.
         * Later visits keep the user's picks but follow what earlier steps now make required or unusable.
         */
        private fun start(step: Int) {
            if (started[step]) return settle(step)
            started[step] = true
            fomod.steps[step].groups.forEachIndexed { g, group ->
                val kinds = group.options.indices.map { kind(step, g, it) }
                val usable = group.options.indices.filter { kinds[it] != Kind.NOT_USABLE }
                val wanted = usable.filter { kinds[it] == Kind.REQUIRED || kinds[it] == Kind.RECOMMENDED }
                picked[step][g] += when (group.rule) {
                    Rule.ALL -> usable
                    Rule.EXACTLY_ONE -> listOfNotNull(wanted.firstOrNull() ?: usable.firstOrNull())
                    Rule.AT_MOST_ONE -> listOfNotNull(wanted.firstOrNull())
                    Rule.AT_LEAST_ONE -> wanted.ifEmpty { listOfNotNull(usable.firstOrNull()) }
                    Rule.ANY -> wanted
                }
            }
            settle(step)
        }

        /** Whether the user may change [option]: required options, a group that takes every option, and unusable ones are fixed. */
        fun canChange(step: Int, group: Int, option: Int): Boolean {
            val g = fomod.steps[step].groups[group]
            val k = kind(step, group, option)
            if (g.rule == Rule.ALL || k == Kind.REQUIRED) return false
            if (k == Kind.NOT_USABLE) return option in picked[step][group]
            // The one pick of an exactly-one group changes by picking another.
            return !(g.rule == Rule.EXACTLY_ONE && option in picked[step][group])
        }

        fun set(step: Int, group: Int, option: Int, on: Boolean) {
            if (!canChange(step, group, option)) return
            val set = picked[step][group]
            val rule = fomod.steps[step].groups[group].rule
            if (on) {
                if (rule == Rule.EXACTLY_ONE || rule == Rule.AT_MOST_ONE) set.clear()
                set += option
            } else if (!(rule == Rule.AT_LEAST_ONE && set.size == 1)) {
                set -= option
            }
            settle(step)
        }

        /** Whether every group on [step] meets its rule, so the user can go on. */
        fun ready(step: Int): Boolean = fomod.steps[step].groups.indices.all { g ->
            val n = picked[step][g].size
            when (fomod.steps[step].groups[g].rule) {
                Rule.EXACTLY_ONE -> n == 1
                Rule.AT_LEAST_ONE -> n >= 1
                else -> true
            }
        }

        /** The files to install, lowest priority first, so a later entry for the same destination wins. */
        fun entries(): List<Entry> {
            val out = ArrayList(fomod.required)
            for (i in fomod.steps.indices) {
                if (!visible(i)) continue
                start(i)
                val state = state(i + 1)
                fomod.steps[i].groups.forEachIndexed { g, group ->
                    group.options.forEachIndexed { o, option ->
                        val on = o in picked[i][g]
                        val usable = option.kind(state) != Kind.NOT_USABLE
                        out += option.files.filter { on || it.always || (it.ifUsable && usable) }
                    }
                }
            }
            val end = state()
            for ((condition, files) in fomod.conditional) if (condition.test(end)) out += files
            return out.withIndex().sortedWith(compareBy({ it.value.priority }, { it.index })).map { it.value }
        }
    }

    companion object {
        private val PLUGIN = Regex(".*\\.(esp|esm|esl)", RegexOption.IGNORE_CASE)

        /** Where `fomod/ModuleConfig.xml` is among [paths], as the folder that holds `fomod` ("" at the top), or null. */
        fun root(paths: List<String>): String? = paths.map { it.replace('\\', '/') }
            .filter { p -> p.endsWith("/ModuleConfig.xml", true) && p.split('/').let { it.size >= 2 && it[it.size - 2].equals("fomod", true) } }
            .minByOrNull { it.length }
            ?.let { it.substring(0, it.length - "fomod/ModuleConfig.xml".length) }

        fun parse(config: File): NexusFomod {
            val factory = DocumentBuilderFactory.newInstance()
            // The script is read from a downloaded archive; it never needs a DTD or outside entities.
            runCatching { factory.setFeature("http://apache.org/xml/features/disallow-doctype-decl", true) }
            runCatching { factory.setFeature("http://xml.org/sax/features/external-general-entities", false) }
            runCatching { factory.setFeature("http://xml.org/sax/features/external-parameter-entities", false) }
            factory.isExpandEntityReferences = false
            val doc = config.inputStream().use { factory.newDocumentBuilder().parse(it) }
            val root = doc.documentElement
            val steps = child(root, "installSteps")?.let { s -> ordered(children(s, "installStep"), s) { it.getAttribute("name") } }.orEmpty()
            return NexusFomod(
                name = child(root, "moduleName")?.textContent?.trim().orEmpty(),
                image = child(root, "moduleImage")?.getAttribute("path")?.takeIf { it.isNotBlank() }?.let(::clean),
                condition = child(root, "moduleDependencies")?.let(::condition) ?: Always,
                required = child(root, "requiredInstallFiles")?.let(::entries).orEmpty(),
                steps = steps.map(::step),
                conditional = child(root, "conditionalFileInstalls")?.let { c -> child(c, "patterns") }?.let { p ->
                    children(p, "pattern").map { pattern ->
                        (child(pattern, "dependencies")?.let(::condition) ?: Always) to (child(pattern, "files")?.let(::entries).orEmpty())
                    }
                }.orEmpty(),
            )
        }

        /**
         * [entries] as archive path to game path pairs. [files] are the archive's files relative to the installer's root;
         * [base] is where the game reads mods from ("Data/" for Bethesda games). A destination named again later replaces
         * the earlier one.
         */
        fun place(entries: List<Entry>, files: List<String>, base: String): List<Pair<String, String>> {
            val byLower = files.associateBy { it.lowercase() }
            val out = LinkedHashMap<String, Pair<String, String>>()
            for (e in entries) {
                val dest = e.destination
                if (e.folder) {
                    val prefix = if (e.source.isEmpty()) "" else e.source.lowercase() + "/"
                    for (f in files) if (f.lowercase().startsWith(prefix)) {
                        val rel = f.substring(prefix.length)
                        if (rel.split('/').firstOrNull().equals("fomod", true) && e.source.isEmpty()) continue
                        val to = base + (if (dest.isEmpty()) rel else "$dest/$rel")
                        out.remove(to.lowercase())
                        out[to.lowercase()] = f to to
                    }
                } else {
                    val from = byLower[e.source.lowercase()] ?: continue
                    val to = base + dest.ifEmpty { e.source.substringAfterLast('/') }
                    out.remove(to.lowercase())
                    out[to.lowercase()] = from to to
                }
            }
            return out.values.toList()
        }

        /** The plugins among installed paths: plugin files directly in [base]. */
        fun plugins(placed: List<Pair<String, String>>, base: String): List<String> = placed.map { it.second }
            .filter { it.startsWith(base, true) && '/' !in it.substring(base.length) && PLUGIN.matches(it) }
            .map { it.substring(base.length) }

        private fun clean(path: String) = path.replace('\\', '/').trim().trim('/')
            .split('/').filter { it.isNotEmpty() && it != "." }.joinToString("/")

        private fun children(e: Element, tag: String): List<Element> {
            val out = ArrayList<Element>()
            val nodes = e.childNodes
            for (i in 0 until nodes.length) (nodes.item(i) as? Element)?.takeIf { it.tagName.equals(tag, true) }?.let(out::add)
            return out
        }

        private fun child(e: Element, tag: String) = children(e, tag).firstOrNull()

        /** Sorts [items] by the `order` attribute of [parent]: by name unless it says Explicit, which keeps the file's order. */
        private fun <T> ordered(items: List<T>, parent: Element, name: (T) -> String): List<T> = when (parent.getAttribute("order")) {
            "Explicit" -> items
            "Descending" -> items.sortedByDescending { name(it).lowercase() }
            else -> items.sortedBy { name(it).lowercase() }
        }

        private fun step(e: Element): Step {
            val groups = child(e, "optionalFileGroups")?.let { g -> ordered(children(g, "group"), g) { it.getAttribute("name") } }.orEmpty()
            return Step(e.getAttribute("name"), child(e, "visible")?.let(::condition) ?: Always, groups.map(::group))
        }

        private fun group(e: Element): Group {
            val rule = when (e.getAttribute("type")) {
                "SelectAtLeastOne" -> Rule.AT_LEAST_ONE
                "SelectAtMostOne" -> Rule.AT_MOST_ONE
                "SelectExactlyOne" -> Rule.EXACTLY_ONE
                "SelectAll" -> Rule.ALL
                else -> Rule.ANY
            }
            val options = child(e, "plugins")?.let { p -> ordered(children(p, "plugin"), p) { it.getAttribute("name") } }.orEmpty()
            return Group(e.getAttribute("name"), rule, options.map(::option))
        }

        private fun option(e: Element): Option {
            val descriptor = child(e, "typeDescriptor")
            val plain = descriptor?.let { child(it, "type") }
            val dependent = descriptor?.let { child(it, "dependencyType") }
            val kind = kind(plain ?: dependent?.let { child(it, "defaultType") })
            val patterns = dependent?.let { child(it, "patterns") }?.let { p ->
                children(p, "pattern").map { (child(it, "dependencies")?.let(::condition) ?: Always) to kind(child(it, "type")) }
            }.orEmpty()
            return Option(
                name = e.getAttribute("name"),
                description = child(e, "description")?.textContent?.trim().orEmpty(),
                image = child(e, "image")?.getAttribute("path")?.takeIf { it.isNotBlank() }?.let(::clean),
                files = child(e, "files")?.let(::entries).orEmpty(),
                flags = child(e, "conditionFlags")?.let { f -> children(f, "flag").map { it.getAttribute("name") to it.textContent.trim() } }.orEmpty(),
                kind = kind, patterns = patterns,
            )
        }

        private fun kind(type: Element?) = when (type?.getAttribute("name")) {
            "Required" -> Kind.REQUIRED
            "Recommended" -> Kind.RECOMMENDED
            "NotUsable" -> Kind.NOT_USABLE
            "CouldBeUsable" -> Kind.COULD_BE_USABLE
            else -> Kind.OPTIONAL
        }

        private fun entries(e: Element): List<Entry> {
            val out = ArrayList<Entry>()
            val nodes = e.childNodes
            for (i in 0 until nodes.length) {
                val n = nodes.item(i) as? Element ?: continue
                val folder = n.tagName.equals("folder", true)
                if (!folder && !n.tagName.equals("file", true)) continue
                val source = clean(n.getAttribute("source"))
                // A missing destination means the source's own path; an empty one means the mod folder itself.
                val destination = if (n.hasAttribute("destination")) clean(n.getAttribute("destination")) else source
                out += Entry(source, destination, folder, n.getAttribute("priority").toIntOrNull() ?: 0,
                    always = n.getAttribute("alwaysInstall") == "true", ifUsable = n.getAttribute("installIfUsable") == "true")
            }
            return out
        }

        private fun condition(e: Element): Condition {
            val parts = ArrayList<Condition>()
            val nodes = e.childNodes
            for (i in 0 until nodes.length) {
                val n = nodes.item(i) as? Element ?: continue
                parts += when (n.tagName) {
                    "fileDependency" -> FileIs(clean(n.getAttribute("file")), when (n.getAttribute("state")) {
                        "Missing" -> FileState.MISSING
                        "Inactive" -> FileState.INACTIVE
                        else -> FileState.ACTIVE
                    })
                    "flagDependency" -> Flag(n.getAttribute("flag"), n.getAttribute("value"))
                    "dependencies" -> condition(n)
                    // Game, script extender and mod manager versions: DroidDeck installs for the game as it is.
                    else -> Always
                }
            }
            return Composite(parts, any = e.getAttribute("operator") == "Or")
        }
    }
}
