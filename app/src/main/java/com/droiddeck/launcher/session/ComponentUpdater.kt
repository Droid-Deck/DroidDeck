package com.droiddeck.launcher.session

import android.content.Context
import android.util.AtomicFile
import android.util.Log
import com.droiddeck.launcher.R
import com.droiddeck.launcher.frontend.AutoComponents
import com.droiddeck.launcher.gpu.GpuInfo
import java.io.File
import java.text.SimpleDateFormat
import java.util.Locale
import java.util.UUID
import org.json.JSONArray
import org.json.JSONObject

object ComponentUpdater {
    private const val TAG = "ComponentUpdater"
    private const val CHECK_EVERY_MS = 3_600_000L
    private const val BOOTED_KEPT = 200
    private const val FEX_HISTORY_FILE = "usr/local/share/fex-emu/.droiddeck-history"
    private const val HANDED_BACK = "handedBack"
    private const val PINNED_NOTE = "pinnedNote"
    internal const val HAND_BACK_FILES = "handBackFiles"
    private const val IMPORTED = "imported"
    private const val FEX_LINUX = "fexLinux"
    private const val FEX_WINDOWS = "fex"
    private const val PICKS = "picks"
    private const val PICKED_UNTIL = "pickedUntil"
    private const val ORIGINAL_OF = "original "
    private const val UNPICKED = "$ORIGINAL_OF/"
    private val lock = Any()
    private val io = Any()

    data class Status(val line: String, val current: String, val previous: String, val protons: List<String>, val note: String)

    private fun file(context: Context) = File(File(context.filesDir, "components").apply { mkdirs() }, "updates.json")

    private fun load(context: Context): JSONObject = synchronized(io) {
        runCatching { JSONObject(String(AtomicFile(file(context)).readFully(), Charsets.UTF_8)) }.getOrDefault(JSONObject())
    }

    private fun save(context: Context, state: JSONObject): Boolean = synchronized(io) {
        val atomic = AtomicFile(file(context))
        val output = runCatching { atomic.startWrite() }.onFailure { Log.w(TAG, "could not save", it) }.getOrNull() ?: return false
        try {
            output.write(state.toString(1).toByteArray(Charsets.UTF_8))
            output.fd.sync()
            atomic.finishWrite(output)
            true
        } catch (error: Exception) {
            atomic.failWrite(output)
            Log.w(TAG, "could not save", error)
            false
        }
    }

    private fun Map<String, Map<String, ComponentsManager.Choice>>.choiceOf(p: ComponentsManager.Proton, comp: String): ComponentsManager.Choice? =
        this[p.id]?.get(comp)?.takeIf { it.protonVersion == p.version }

    private fun Map<String, Map<String, ComponentsManager.Choice>>.fileOf(p: ComponentsManager.Proton, comp: String): String? = choiceOf(p, comp)?.file

    private class Target(val comp: String, val p: ComponentsManager.Proton, val line: ComponentUpdates.Line, val ls: JSONObject) {
        val key: String get() = line.key
    }

    private fun JSONObject.obj(key: String): JSONObject = optJSONObject(key) ?: JSONObject().also { put(key, it) }

    private fun JSONArray?.strings(): Set<String> = this?.let { a -> (0 until a.length()).map { a.optString(it) }.toSet() } ?: emptySet()

    private fun JSONObject.strings(key: String): Set<String> = optJSONArray(key).strings()

    private fun JSONObject?.ints(): Map<String, Int> = this?.keys()?.asSequence()?.associateWith { optInt(it) } ?: emptyMap()

    private fun JSONObject?.texts(): Map<String, String> = this?.keys()?.asSequence()?.associateWith { optString(it) } ?: emptyMap()

    fun settle(context: Context) {
        val owned = load(context).optJSONObject("lines")?.let { lines -> lines.keys().asSequence().flatMap { lines.optJSONObject(it).strings("owned") }.toSet() } ?: emptySet()
        val own = (runCatching { ComponentsManager.protons(context) }.getOrNull() ?: return).filter(ComponentUpdates::follows).mapTo(HashSet()) { it.id }
        val choices = ComponentsManager.activeChoices(context).filterKeys { it in own }.values.flatMap { it.entries }
        for (comp in ComponentsManager.COMPONENTS) {
            if (comp == "fex" || SessionPrefs.componentModeChosen(context, comp)) continue
            val manual = choices.any { (c, choice) -> c == comp && ComponentUpdates.manual(choice, null, owned) }
            SessionPrefs.setComponentMode(context, comp, if (manual) ComponentUpdates.MANUAL else ComponentUpdates.AUTO)
        }
    }

    private fun fexChosen(context: Context, comp: String): Boolean =
        comp == "fex" && SessionPrefs.fexChoice(context).mode != FexCatalog.AUTO

    private fun managed(context: Context, comp: String): Boolean =
        comp == "fex" || SessionPrefs.autoTakenOver(context, comp) && !(comp == "dxvk" && ComponentsManager.hardwareDxvk(context))

    private fun fexWindowsChoice(context: Context, ls: JSONObject): String? {
        val choice = SessionPrefs.fexChoice(context)
        if (choice.mode == FexCatalog.AUTO) return null
        return FexCatalog.windows(FexCatalog.cachedBuilds(context), choice, ls.strings("bad"))
    }

    internal fun pinned(choice: String?, stored: (String) -> Boolean): String? = when {
        choice != null && stored(choice) -> choice
        else -> null
    }

    private fun pinFexWindows(context: Context, state: JSONObject) {
        val ls = state.obj("lines").obj(FEX_WINDOWS)
        val want = pinned(fexWindowsChoice(context, ls)) { ComponentsManager.isStored(context, it) } ?: return
        if (ls.has("current") && ls.optString("current") == want) return
        ls.put("previous", ls.optString("current")).put("current", want).put("since", latestStamp(context)).put("failed", JSONObject())
        ls.remove("note")
    }

    private fun logLines(context: Context, dir: File = ComponentsManager.steamLogs(context)): Sequence<String> {
        return sequenceOf("console_log.previous.txt", "console_log.txt").map { File(dir, it) }.filter { it.isFile }
            .flatMap { f -> runCatching { f.readLines() }.getOrDefault(emptyList()).asSequence() }
    }

    private val HISTORY = Regex("""(\d{4}-\d\d-\d\d \d\d:\d\d:\d\d) (\S+)""")
    private val STAMP = Regex("""^\[(\d{4}-\d\d-\d\d \d\d:\d\d:\d\d)]""")

    private fun latestStamp(context: Context): String = latestStamp(logLines(context))

    private fun latestStamp(lines: Sequence<String>): String =
        lines.mapNotNull { STAMP.find(it)?.groupValues?.get(1) }.maxOrNull() ?: "0"

    // Steam can report a completed game after the selected package has already been repaired.
    internal fun recordFallbacks(
      context: Context, state: JSONObject, fallbacks: Set<Pair<String, String>>, liveTable: StringBuilder? = null,
    ) {
      if (fallbacks.isEmpty() && !state.has("trialFallbacks")) return
      val history = state.obj("trialFallbacks")
      val active = fallbacks.mapTo(HashSet()) { (tool, comp) -> "$tool/$comp" }
      val judged = load(context).optString("logMark")
      // Steam records only whole seconds, so launches can straddle a change at the same timestamp.
      val lines by lazy { logLines(context).toList() }
      val pending by lazy { ComponentUpdates.openStarts(lines.asSequence(), judged) }
      val boundary by lazy {
        val stamp = latestStamp(lines.asSequence())
        stamp to JSONObject(ComponentUpdates.startsAt(lines, stamp) as Map<*, *>)
      }
      fun mark(period: JSONObject, field: String) =
        period.put(field, boundary.first).put("${field}Starts", boundary.second)
      for (key in history.keys().asSequence().toSet() + active) {
        val periods = history.optJSONArray(key) ?: JSONArray()
        val open = periods.optJSONObject(periods.length() - 1)?.takeUnless { it.has("through") }
        if (key in active && open == null) {
          val period = mark(JSONObject(), "after")
          if (liveTable != null) for (run in pending) {
            if (run.tool == key.substringBeforeLast('/') && run.processId != null && run.occurrence == 1)
              period.obj("pending").put(run.startKey, UUID.randomUUID().toString().replace("-", ""))
          }
          periods.put(period)
        }
        if (key in active && liveTable != null) {
          val requests = periods.getJSONObject(periods.length() - 1).optJSONObject("pending")
          for ((start, token) in requests.texts()) {
            liveTable.append("@trial\t${key.substringBeforeLast('/')}\t${key.substringAfterLast('/')}\t")
              .append(start.replaceFirst(' ', '\t')).append('\t').append(token).append('\n')
          }
        }
        if (key !in active && open != null) mark(open, "through")
        while (periods.length() > 0) {
          val first = periods.getJSONObject(0)
          if (!first.has("through") || first.getString("through") > judged) break
          for (token in first.optJSONObject("pending").texts().values) {
            val marker = receipt(context, token) ?: continue
            if (marker.isDirectory && !marker.delete()) Log.w(TAG, "Could not retire component trial receipt")
          }
          periods.remove(0)
        }
        if (periods.length() == 0) history.remove(key) else history.put(key, periods)
      }
      if (history.length() == 0) state.remove("trialFallbacks")
    }

    private fun receipt(context: Context, token: String) = token.takeIf { it.matches(Regex("[0-9a-f]{32}")) }
      ?.let { File(ComponentsManager.launchDir(context), ".trial-$it") }

    internal fun usedFallback(context: Context, history: JSONObject?, comp: String, run: ComponentUpdates.Launch): Boolean {
      val periods = history?.optJSONArray("${run.tool}/$comp") ?: return false
      return (0 until periods.length()).any { index ->
        val period = periods.getJSONObject(index)
        val token = period.optJSONObject("pending")?.optString(run.startKey)
        if (!token.isNullOrEmpty() && run.occurrence == 1 && receipt(context, token)?.isDirectory == true) return@any true
        fun startedBy(field: String): Boolean {
          val stamp = period.getString(field)
          if (run.start != stamp) return run.start < stamp
          val starts = period.optJSONObject("${field}Starts") ?: return field == "through"
          val legacy = if (starts.optBoolean("${run.tool}/${run.app}")) 1 else 0
          return run.occurrence <= starts.optInt(run.boundaryKey, legacy)
        }
        !startedBy("after") && (!period.has("through") || startedBy("through"))
      }
    }

    private fun lineOf(context: Context, state: JSONObject, p: ComponentsManager.Proton, comp: String): ComponentUpdates.Line? {
        if (!ComponentUpdates.autoFollows(p, comp) || !ComponentsManager.supports(p, comp)) return null
        if (comp == "fex") return ComponentUpdates.fexLine(p)
        val key = "${p.id}|${p.version}"
        val flavors = state.obj("flavors").obj(key)
        val arm64ec = if (flavors.has(comp)) flavors.optBoolean(comp) else ComponentsManager.arm64ec(context, p, comp)?.also { flavors.put(comp, it) }
        return arm64ec?.let { ComponentUpdates.line(comp, it) }
    }

    fun ensure(context: Context, force: Boolean): List<String> = synchronized(lock) {
        if (SessionState.running || SessionSnapshots.any(context)) return emptyList()
        settle(context)
        val state = load(context)
        val notes = ArrayList<String>()
        val found = runCatching { ComponentsManager.protons(context) }.getOrNull()
        val protons = found ?: emptyList()
        if (found != null) handBack(context, state, found)
        ComponentsManager.COMPONENTS.filter { SessionPrefs.takeOverPending(context, it) }.forEach { finishTakeOver(context, state, it) }
        val takingOver = ComponentsManager.COMPONENTS.any { SessionPrefs.takeOverPending(context, it) }
        if (!takingOver) judge(context, state, protons, notes)
        trialFexLinux(context, state, notes)
        if (!takingOver) pinFexWindows(context, state)
        ComponentsManager.pinnedAutoDxvk(context)?.takeIf { SessionPrefs.autoTakenOver(context, "dxvk") }?.let { pinned ->
            runCatching { ComponentsManager.ensureForcedPackages(context) }
                .onSuccess { if (it != null) Log.i(TAG, it) }.onFailure { Log.w(TAG, "pinned DXVK", it) }
            val followers = protons.filter { ComponentUpdates.follows(it) && ComponentsManager.supports(it, "dxvk") }.map { it.id to it.version }
            if (pinnedHeld(pinned, followers, ComponentsManager.activeChoices(context), pinnedBase())) state.remove(PINNED_NOTE)
            else state.put(PINNED_NOTE, context.getString(R.string.comp_auto_install_failed, pinned.removeSuffix(".wcp")))
        }
        val due = !takingOver && (force || System.currentTimeMillis() - state.optLong("checkedAt") >= CHECK_EVERY_MS)
        val wanted = ComponentsManager.COMPONENTS.filter { managed(context, it) }
        if (wanted.isEmpty() || protons.isEmpty()) {
            save(context, state)
            return notes
        }
        try {
            dropRemoved(state, protons)
            val checked = due && check(context, state, protons, wanted, force, notes)
            apply(context, state, protons, wanted, notes)
            prune(context, state)
            if (checked) state.put("checkedAt", System.currentTimeMillis())
        } finally {
            save(context, state)
        }
        notes
    }

    private fun check(
        context: Context, state: JSONObject, protons: List<ComponentsManager.Proton>, wanted: List<String>, force: Boolean, notes: MutableList<String>,
    ): Boolean {
        if (!AutoComponents.isOnline(context)) {
            state.put("note", context.getString(R.string.comp_auto_waits_network))
            return false
        }
        val catalog = runCatching { ComponentsManager.catalog(context, true).items }
            .onFailure { Log.w(TAG, "catalog", it) }.getOrDefault(emptyList())
        if (catalog.none { it.release == ComponentsManager.DD_NIGHTLY }) {
            state.put("note", context.getString(R.string.comp_auto_check_failed))
            return false
        }
        val holdBack = !force && AutoComponents.constrained(context)
        val lines = state.obj("lines")
        var complete = true
        state.remove("note")
        for (comp in wanted) for (p in protons) {
            val line = lineOf(context, state, p, comp) ?: continue
            val ls = lines.obj(line.key)
            if (rollingBack(ls)) {
                complete = false
                continue
            }
            val current = ls.optString("current")
            val requireArm64x by lazy {
              val stocks = protons.filter { lineOf(context, state, it, comp)?.key == line.key }.map { ComponentsManager.arm64x(context, it, comp) }
              ComponentUpdates.needsArm64x(line, stocks)
            }
            val missing = current.isNotEmpty() && !ComponentsManager.isStored(context, current)
            val listed = if (missing && current !in ls.strings("bad")) catalog.firstOrNull { it.file == current } else null
            var relisted = listed
            if (listed != null) {
                if (holdBack) {
                    state.put("note", context.getString(R.string.comp_auto_waits_unmetered))
                    complete = false
                    continue
                }
                when (redownload(ls, current) { ComponentsManager.downloadCandidate(context, listed, requireArm64x) }) {
                    true -> own(state, ls, current)
                    false -> relisted = null
                    null -> {
                        state.put("note", context.getString(R.string.comp_auto_check_failed))
                        complete = false
                        continue
                    }
                }
            }
            if (line.key == FEX_WINDOWS && pinned(fexWindowsChoice(context, ls)) { ComponentsManager.isStored(context, it) } != null) continue
            val target = (if (line.key == FEX_WINDOWS) FexCatalog.windows(FexCatalog.cachedBuilds(context), SessionPrefs.fexChoice(context), ls.strings("bad"))
                ?.let { file -> catalog.firstOrNull { it.file == file && it.comp == comp } } else null)
                ?: ComponentUpdates.pick(catalog, line, ls.strings("bad"))
            if (target == null || current == target.file) continue
            val stored = ComponentsManager.isStored(context, target.file)
            val admitted = if (stored) {
                !requireArm64x || ComponentsManager.packageArm64x(context, target.file, comp)
            } else {
                if (holdBack) {
                    state.put("note", context.getString(R.string.comp_auto_waits_unmetered))
                    complete = false
                    continue
                }
                val got = runCatching { ComponentsManager.downloadCandidate(context, target, requireArm64x) }
                if (got.isFailure) {
                    Log.w(TAG, "download ${target.file}", got.exceptionOrNull())
                    state.put("note", context.getString(R.string.comp_auto_check_failed))
                    complete = false
                    continue
                }
                got.getOrThrow()
            }
            if (!admitted) {
                Log.w(TAG, "${target.file} is not ARM64X like ${p.name}'s own ${line.key}; skipped")
                ls.put("bad", JSONArray(ls.strings("bad") + target.file))
                continue
            }
            ls.put("previous", if (missing && relisted == null) ComponentUpdates.ORIGINAL else current.ifEmpty { ComponentUpdates.ORIGINAL })
                .put("current", target.file).put("since", latestStamp(context)).put("failed", JSONObject())
            if (!stored) own(state, ls, target.file)
            ls.remove("note")
            notes += context.getString(R.string.comp_auto_updated, ComponentsManager.LABEL[comp], target.file.removeSuffix(".wcp"))
        }
        return complete
    }

    /** Null when the download failed; false rejects a listed package that no longer fits. */
    internal fun redownload(ls: JSONObject, file: String, download: () -> Boolean): Boolean? =
        runCatching(download)
            .onFailure { Log.w(TAG, "download $file again", it) }
            .getOrNull()
            ?.also { fits -> if (!fits) ls.put("bad", JSONArray(ls.strings("bad") + file)) }

    private fun apply(context: Context, state: JSONObject, protons: List<ComponentsManager.Proton>, wanted: List<String>, notes: MutableList<String>) {
        val lines = state.obj("lines")
        val auto = placed(state)
        val choices = ComponentsManager.activeChoices(context)
        val targets = wanted.flatMap { comp ->
            protons.mapNotNull { p -> lineOf(context, state, p, comp)?.let { line -> lines.optJSONObject(line.key)?.let { Target(comp, p, line, it) } } }
        }.filterNot { t -> t.comp != "fex" && ComponentUpdates.manual(choices.choiceOf(t.p, t.comp), t.ls.optJSONObject("applied")?.optString(t.p.id), auto, t.ls.optString("current")) }
        for (t in targets) {
            val from = t.ls.optJSONObject("restore")?.optString(t.p.id).orEmpty()
            val current = t.ls.optString("current")
            if (from.isNotEmpty()) {
                if (choices.fileOf(t.p, t.comp) == from) runCatching { ComponentsManager.restore(context, t.p.id, t.comp, ComponentsManager.safeName(t.p.version)) }
                    .onFailure { Log.w(TAG, "restore ${t.p.name} ${t.key}", it) }
            } else if (current.isNotEmpty() && choices.fileOf(t.p, t.comp) != current) {
                if (ComponentUpdates.needsArm64x(t.line, listOf(ComponentsManager.arm64x(context, t.p, t.comp))) &&
                    !ComponentsManager.packageArm64x(context, current, t.comp)) continue
                runCatching { ComponentsManager.swap(context, t.p.id, current) }
                    .onFailure { Log.w(TAG, "${t.p.name} ${t.key}", it) }
            }
        }
        val after = ComponentsManager.activeChoices(context)
        val unfinished = HashSet<String>()
        for (t in targets) {
            val restore = t.ls.optJSONObject("restore")
            val from = restore?.optString(t.p.id).orEmpty()
            val current = t.ls.optString("current")
            if (from.isNotEmpty()) {
                if (after.fileOf(t.p, t.comp) == from) unfinished += t.key
                else {
                    restore?.remove(t.p.id)
                    if (after.choiceOf(t.p, t.comp)?.file?.startsWith("original ") != false) t.ls.optJSONObject("applied")?.remove(t.p.id)
                }
            } else if (current.isNotEmpty()) {
                if (after.fileOf(t.p, t.comp) == current) t.ls.obj("applied").put(t.p.id, current) else unfinished += t.key
            }
        }
        for (key in lines.keys().asSequence().toList()) {
            val ls = lines.optJSONObject(key) ?: continue
            val pending = ls.optString("pendingNote")
            if (pending.isEmpty() || key in unfinished || (ls.optJSONObject("restore")?.length() ?: 0) > 0) continue
            ls.remove("pendingNote")
            ls.put("note", pending)
            notes += pending
        }
    }

    private fun own(state: JSONObject, ls: JSONObject, file: String) {
        ls.put("owned", JSONArray(ls.strings("owned") + file))
        state.put(IMPORTED, JSONArray(state.strings(IMPORTED) - file))
    }

    fun importPackage(context: Context, source: File, name: String): ComponentsManager.Package = synchronized(lock) {
        ComponentsManager.importPackage(context, source, name).also { disown(context, it.file) }
    }

    fun disown(context: Context, file: String) = synchronized(lock) {
        val state = load(context)
        state.optJSONObject("lines")?.let { lines ->
            lines.keys().asSequence().mapNotNull { lines.optJSONObject(it) }.filter { file in it.strings("owned") }
                .forEach { it.put("owned", JSONArray(it.strings("owned") - file)) }
        }
        state.put(IMPORTED, JSONArray(state.strings(IMPORTED) + file))
        save(context, state)
    }

    fun appliedChoices(context: Context): Map<String, Set<String>> = applied(load(context))

    internal fun applied(state: JSONObject): Map<String, Set<String>> {
        val lines = state.optJSONObject("lines") ?: return emptyMap()
        val byProton = HashMap<String, MutableSet<String>>()
        for (key in lines.keys()) {
            val applied = lines.optJSONObject(key)?.optJSONObject("applied") ?: continue
            for (id in applied.keys()) applied.optString(id).takeIf { it.isNotEmpty() }?.let { byProton.getOrPut(id) { HashSet() } += it }
        }
        return byProton
    }

    internal fun placed(state: JSONObject): Set<String> {
        val remembered = state.strings(HAND_BACK_FILES)
        val lines = state.optJSONObject("lines") ?: return remembered - state.strings(IMPORTED)
        return remembered + lines.keys().asSequence().flatMap { k ->
            val ls = lines.optJSONObject(k) ?: return@flatMap emptySequence()
            (ls.strings("owned") + ls.strings("bad") + ls.optString("current") + ls.optString("previous")).asSequence()
        }.filter { it.isNotEmpty() }.toSet() - state.strings(IMPORTED)
    }

    private fun handBack(context: Context, state: JSONObject, protons: List<ComponentsManager.Proton>) {
        if (state.optBoolean(HANDED_BACK)) return
        val placed = placed(state)
        state.put(HAND_BACK_FILES, JSONArray(placed.sorted()))
        val own = protons.filter(ComponentUpdates::follows).mapTo(HashSet()) { it.id }
        runCatching { ComponentsManager.dropQueuedPackages(context, placed) { it in own || ComponentUpdates.ownId(it) } }.onFailure { Log.w(TAG, "drop queued Auto builds", it) }.getOrNull() ?: return
        val strays = ComponentUpdates.strays(protons, ComponentsManager.activeChoices(context), placed)
        for ((p, comp) in strays) {
            runCatching { ComponentsManager.restoreUnlessQueued(context, p.id, comp, ComponentsManager.safeName(p.version)) }
                .onFailure { Log.w(TAG, "hand back ${p.name} $comp", it) }
        }
        val after = ComponentsManager.activeChoices(context)
        if (ComponentUpdates.strays(protons, after, placed).isEmpty() && !ComponentUpdates.unseen(protons, after, placed)) {
            state.put(HANDED_BACK, true)
            state.remove(HAND_BACK_FILES)
        }
    }

    internal fun dropRemoved(state: JSONObject, protons: List<ComponentsManager.Proton>) {
        val installed = protons.mapTo(HashSet()) { it.id }
        for (picks in pickLists(state)) for (id in picks.keys().asSequence().toList()) if (id !in installed) picks.remove(id)
        val lines = state.optJSONObject("lines") ?: return
        for (key in lines.keys().asSequence().toList()) {
            val restore = lines.optJSONObject(key)?.optJSONObject("restore") ?: continue
            for (id in restore.keys().asSequence().toList()) if (id !in installed) restore.remove(id)
        }
    }

    internal fun rollingBack(ls: JSONObject): Boolean =
        (ls.optJSONObject("restore")?.length() ?: 0) > 0 || ls.optString("pendingNote").isNotEmpty()

    private fun pickLists(state: JSONObject): List<JSONObject> =
        state.optJSONObject(PICKS)?.let { all -> all.keys().asSequence().mapNotNull(all::optJSONObject).toList() } ?: emptyList()

    private fun original(file: String): Boolean = file.startsWith(ORIGINAL_OF)

    private fun chosenFile(choice: ComponentsManager.Choice?, p: ComponentsManager.Proton): String =
        choice?.file?.takeIf { it != ORIGINAL_OF + ComponentsManager.safeName(p.version) } ?: ORIGINAL_OF

    private fun takeOver(context: Context, state: JSONObject, comp: String): Boolean {
        if (SessionPrefs.componentMode(context, comp) != ComponentUpdates.AUTO) return true
        val auto = placed(state)
        val leavingManual = state.optJSONObject(PICKS)?.has(comp) != true
        val picks = state.obj(PICKS).obj(comp)
        val now = latestStamp(context)
        val active = ComponentsManager.activeChoices(context)
        val queued = ComponentsManager.queuedChoices(context)
        val pinned = if (comp == "dxvk") ComponentsManager.pinnedAutoDxvk(context) else null
        val protons = runCatching { ComponentsManager.protons(context) }.getOrDefault(emptyList())
        for (p in protons) {
            val line = lineOf(context, state, p, comp) ?: continue
            val ls = state.obj("lines").obj(line.key)
            val applied = ls.optJSONObject("applied")?.optString(p.id).orEmpty()
            val choice = queued[p.id]?.get(comp)?.takeUnless { it.auto } ?: active.choiceOf(p, comp)
            val file = chosenFile(choice, p)
            val installed = chosenFile(active.choiceOf(p, comp), p).let { if (it == ORIGINAL_OF) ComponentUpdates.ORIGINAL else it }
            if (installed != ls.optString("current")) state.obj(PICKED_UNTIL).obj(comp).put(p.dir.name, now)
            val chosen = choice?.auto != true && ComponentsManager.chosenByHand(context, p.id, comp)
            if (chosen || if (original(file)) leavingManual else ComponentUpdates.manual(choice, applied, auto, ls.optString("current")))
                picks.put(p.id, if (choice == null && applied.isEmpty() && !chosen) UNPICKED else file)
        }
        if (!save(context, state)) return false
        for (p in protons) {
            val line = lineOf(context, state, p, comp) ?: continue
            val applied = state.obj("lines").obj(line.key).obj("applied")
            val installed = active.choiceOf(p, comp)
            ComponentsManager.forgetChosen(context, p.id, comp)
            if (queued[p.id]?.get(comp)?.auto == false) ComponentsManager.cancelQueued(context, p.id, comp)
            if (installed != null && !installed.auto) applied.put(p.id, installed.file)
            if (pinned != null && ownChoice(installed, p.version, pinned, pinnedBase()))
                runCatching { ComponentsManager.undoAutoChoice(context, p.id, comp) }.onFailure { Log.w(TAG, "take over ${p.name} $comp", it) }
        }
        return true
    }

    fun returnPicks(context: Context, comp: String): Unit = synchronized(lock) {
        if (SessionPrefs.componentMode(context, comp) != ComponentUpdates.MANUAL) return
        val state = load(context)
        val picks = state.optJSONObject(PICKS)?.optJSONObject(comp) ?: return
        for (p in runCatching { ComponentsManager.protons(context) }.getOrDefault(emptyList())) {
            val saved = picks.optString(p.id).ifEmpty { null } ?: continue
            val pick = if (saved == UNPICKED) ORIGINAL_OF else saved
            val line = lineOf(context, state, p, comp) ?: continue
            val ls = state.obj("lines").obj(line.key)
            val applied = ls.obj("applied")
            if (applied.optString(p.id) == pick) applied.remove(p.id)
            runCatching {
                ComponentsManager.unlessChosenByHand(context, p.id, comp) {
                    if (saved == UNPICKED) applied.remove(p.id)
                    val kept = original(pick) || ComponentsManager.isStored(context, pick)
                    when {
                        chosenFile(ComponentsManager.activeChoices(context).choiceOf(p, comp), p) == pick -> ComponentsManager.cancelQueued(context, p.id, comp)
                        original(pick) -> ComponentsManager.restore(context, p.id, comp, pick.removePrefix(ORIGINAL_OF).ifEmpty { ComponentsManager.safeName(p.version) })
                        kept -> ComponentsManager.swap(context, p.id, pick)
                        else -> Log.w(TAG, "$pick is no longer stored; ${p.name} keeps its $comp")
                    }
                    kept && saved != UNPICKED
                }
            }.onSuccess { picks.remove(p.id) }.onFailure { Log.w(TAG, "return $pick to ${p.name}", it) }
        }
        if (picks.length() == 0) state.obj(PICKS).remove(comp)
        save(context, state)
    }

    fun carryPicks(context: Context, fromDir: String, toDir: String): Boolean = synchronized(lock) {
        val state = load(context)
        val from = ComponentsManager.safeName(fromDir)
        val to = ComponentsManager.safeName(toDir)
        val moved = pickLists(state).filter { it.has(from) && it.optString(to, UNPICKED) == UNPICKED }
        if (moved.isEmpty()) return true
        for (picks in moved) picks.put(to, picks.getString(from).let { if (original(it) && it != UNPICKED) ORIGINAL_OF else it })
        save(context, state)
    }

    private fun finishTakeOver(context: Context, state: JSONObject, comp: String): Boolean {
        val request = SessionPrefs.takeOverRequest(context, comp) ?: return true
        if (comp != "fex" && !ComponentsManager.exclusively { takeOver(context, state, comp) }) return false
        val lines = state.optJSONObject("lines")
        val tracked = ComponentUpdates.LINES.filter { it.comp == comp }.mapNotNull { lines?.optJSONObject(it.key) } +
            listOfNotNull(if (comp == "fex") state.optJSONObject(FEX_LINUX) else null)
        for (ls in tracked) {
            if (rollingBack(ls)) continue
            ls.remove("bad")
            ls.remove("note")
        }
        if (!save(context, state)) return false
        SessionPrefs.endTakeOver(context, comp, request)
        return true
    }

    fun retry(context: Context, comp: String): Boolean = synchronized(lock) {
        val request = SessionPrefs.takeOverRequest(context, comp)
        finishTakeOver(context, load(context), comp).also {
            if (!it && comp != "fex" && request != null && SessionPrefs.abandonTakeOver(context, comp, request)) returnPicks(context, comp)
        }
    }

    private fun judge(context: Context, state: JSONObject, protons: List<ComponentsManager.Proton>, notes: MutableList<String>) {
        val mark = state.optString("logMark")
        val runs = ComponentUpdates.launches(logLines(context), mark)
        if (runs.isEmpty()) return
        state.put("logMark", runs.maxOf { it.start })
        val byTool = protons.associateBy { it.dir.name }
        val fallbacks = ComponentsManager.trialFallbacks(context)
        val lines = state.obj("lines")
        for (comp in ComponentsManager.COMPONENTS) {
            val pickedUntil = state.optJSONObject(PICKED_UNTIL)?.optJSONObject(comp).texts()
            val onLine = HashMap<String, MutableList<ComponentUpdates.Launch>>()
            for (run in runs) {
                val p = byTool[run.tool] ?: continue
                if (run.start <= pickedUntil[run.tool].orEmpty()) continue
                if (usedFallback(context, fallbacks, comp, run)) continue
                if (ComponentsManager.gameComponents(context, run.app).containsKey(comp)) continue
                val line = lineOf(context, state, p, comp) ?: continue
                onLine.getOrPut(line.key) { ArrayList() } += run
            }
            for ((key, list) in onLine) {
                val ls = lines.obj(key)
                val verdict = ComponentUpdates.judge(ComponentUpdates.Trial(
                    ls.optString("current"), ls.optString("previous"), ls.optString("since"),
                    ls.optJSONObject("booted").texts(), ls.optJSONObject("failed").ints(),
                ), list)
                ls.put("booted", JSONObject(verdict.booted.entries.toList().takeLast(BOOTED_KEPT).associate { it.key to it.value } as Map<*, *>))
                ls.put("failed", JSONObject(verdict.failed as Map<*, *>))
                if (verdict.rollBack && managed(context, comp) && !(key == FEX_WINDOWS && fexChosen(context, comp))) rollBack(context, state, protons, comp, key, notes)
            }
        }
    }

    private fun rollBack(context: Context, state: JSONObject, protons: List<ComponentsManager.Proton>, comp: String, key: String, notes: MutableList<String>) {
        val ls = state.obj("lines").obj(key)
        val bad = ls.optString("current")
        val onLine = protons.filter { lineOf(context, state, it, comp)?.key == key }
        val line = ComponentUpdates.LINES.first { it.key == key }
        val back = ls.optString("previous").takeIf { prev -> prev == ComponentUpdates.ORIGINAL || (ComponentsManager.isStored(context, prev) &&
            (!ComponentUpdates.needsArm64x(line, onLine.map { ComponentsManager.arm64x(context, it, comp) }) || ComponentsManager.packageArm64x(context, prev, comp))) }
            ?: ComponentUpdates.ORIGINAL
        val choices = ComponentsManager.activeChoices(context)
        val targets = onLine.filter { choices.fileOf(it, comp) == bad }
        for (p in targets) {
            runCatching {
                if (back == ComponentUpdates.ORIGINAL) ComponentsManager.restore(context, p.id, comp, ComponentsManager.safeName(p.version))
                else ComponentsManager.swap(context, p.id, back)
            }.onFailure { Log.w(TAG, "roll back ${p.name} $key", it) }
        }
        val after = ComponentsManager.activeChoices(context)
        val unfinished = targets.filter { after.fileOf(it, comp) == bad }
        for (p in targets - unfinished.toSet()) {
            if (back == ComponentUpdates.ORIGINAL) ls.optJSONObject("applied")?.remove(p.id)
            else if (after.fileOf(p, comp) == back) ls.obj("applied").put(p.id, back)
        }
        ls.put("bad", JSONArray(ls.strings("bad") + bad)).put("current", back).put("previous", ComponentUpdates.ORIGINAL)
            .put("since", latestStamp(context)).put("failed", JSONObject())
        if (back == ComponentUpdates.ORIGINAL) ls.obj("restore").let { restore -> unfinished.forEach { restore.put(it.id, bad) } }
        val label = ComponentsManager.LABEL[comp]
        val shown = back.ifEmpty { context.getString(R.string.comp_tag_original) }.removeSuffix(".wcp")
        val note = context.getString(R.string.comp_auto_rolled_back, label, bad.removeSuffix(".wcp"), shown)
        Log.w(TAG, note)
        if (unfinished.isNotEmpty()) {
            ls.put("pendingNote", note)
            return
        }
        ls.remove("pendingNote")
        ls.put("note", note)
        notes += note
        prune(context, state)
    }

    internal fun x86Tool(steam: File, name: String): Boolean {
        val dir = listOf(File(steam, "compatibilitytools.d/$name"), File(steam, "steamapps/common/$name")).firstOrNull { it.isDirectory }
            ?: return name.startsWith("Proton ") && "ARM64" !in name
        return ProtonExtras.x86_64Build(dir)
    }

    internal fun fexRuns(x64: List<ComponentUpdates.Launch>, arm64: List<ComponentUpdates.Launch>, x86: (String) -> Boolean): List<ComponentUpdates.Launch> =
        (x64 + arm64.filter { x86(it.tool) }).sortedBy { it.start }

    private fun fexLogs(context: Context): Pair<Sequence<String>, Sequence<String>> =
        logLines(context, File(SessionPrefs.steamRoot(context, "x86_64"), "logs")) to logLines(context)

    private fun trialFexLinux(context: Context, state: JSONObject, notes: MutableList<String>) {
        val builds = FexCatalog.cachedBuilds(context)
        if (builds.isEmpty()) return
        val ls = state.obj(FEX_LINUX)
        val (x64, arm64) = fexLogs(context)
        val mark = ls.optString("logMark")
        val steam = SessionPrefs.steamRoot(context, "arm64")
        val runs = fexRuns(ComponentUpdates.launches(x64, mark), ComponentUpdates.launches(arm64, mark)) { x86Tool(steam, it) }
        val choice = SessionPrefs.fexChoice(context)
        val choiceAt = SessionPrefs.fexChoiceAt(context)
        if (runs.isNotEmpty()) {
            ls.put("logMark", runs.maxOf { it.start })
            if (choice.mode != FexCatalog.AUTO) return
        }
        val format = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US)
        val autoRuns = runs.filter { run -> (runCatching { format.parse(run.start)?.time }.getOrNull() ?: Long.MAX_VALUE) >= choiceAt / 1000 * 1000 }
        val history = fexHistory(context)
        if (!ls.has("current")) history.lastOrNull()?.let { ls.put("current", it.second).put("previous", it.second) }
        fun builtAt(start: String) = history.lastOrNull { it.first <= start }?.second
        val tracked = setOf(ls.optString("current"), ls.optString("previous"))
        val judged = autoRuns.filter { builtAt(it.start) in tracked }
        if (judged.isNotEmpty()) {
            val verdict = ComponentUpdates.judge(ComponentUpdates.Trial(
                ls.optString("current"), ls.optString("previous"), ls.optString("since"),
                ls.optJSONObject("booted").texts(), ls.optJSONObject("failed").ints(),
            ), judged) { builtAt(it.start).orEmpty() }
            ls.put("booted", JSONObject(verdict.booted.entries.toList().takeLast(BOOTED_KEPT).associate { it.key to it.value } as Map<*, *>))
            ls.put("failed", JSONObject(verdict.failed as Map<*, *>))
            if (verdict.rollBack) {
                val bad = ls.optString("current")
                val back = ls.optString("previous")
                ls.put("bad", JSONArray(ls.strings("bad") + bad)).put("current", back).put("previous", ComponentUpdates.ORIGINAL)
                    .put("since", fexStamp(x64, arm64)).put("failed", JSONObject())
                val note = context.getString(R.string.comp_auto_rolled_back, context.getString(R.string.fex_slot_linux), bad, back.ifEmpty { context.getString(R.string.comp_tag_original) })
                Log.w(TAG, note)
                ls.put("note", note)
                notes += note
            }
        }
        if (choice.mode != FexCatalog.AUTO) return
        val target = FexCatalog.autoLinux(builds, ls.strings("bad")) ?: return
        val current = ls.optString("current")
        if (target.tag == current) return
        val trial = ls.has("current")
        val back = FexCatalog.linux(builds, choice, target.tag, "", ls.strings("bad"))?.previous?.tag ?: target.tag
        ls.put("previous", if (trial && builds.any { it.tag == current }) current else back).put("current", target.tag).put("since", fexStamp(x64, arm64)).put("failed", JSONObject())
        if (trial) notes += context.getString(R.string.comp_auto_updated, context.getString(R.string.fex_slot_linux), target.tag).also { ls.put("note", it) }
    }

    private fun fexHistory(context: Context): List<Pair<String, String>> =
        runCatching { File(com.droiddeck.launcher.runtime.LinuxRuntime.rootDir(context), FEX_HISTORY_FILE).readLines() }.getOrDefault(emptyList())
            .mapNotNull { line -> HISTORY.matchEntire(line.trim())?.let { it.groupValues[1] to it.groupValues[2] } }

    private fun fexStamp(x64: Sequence<String>, arm64: Sequence<String>): String =
        (x64 + arm64).mapNotNull { STAMP.find(it)?.groupValues?.get(1) }.maxOrNull() ?: "0"

    fun fexLinux(context: Context): FexCatalog.Pick? {
        val ls = load(context).optJSONObject(FEX_LINUX) ?: JSONObject()
        return FexCatalog.linux(FexCatalog.cachedBuilds(context), SessionPrefs.fexChoice(context), ls.optString("current"), ls.optString("previous"), ls.strings("bad"))
    }

    fun fexLinuxStatus(context: Context): Status? {
        val pick = fexLinux(context) ?: return null
        val note = load(context).optJSONObject(FEX_LINUX)?.optString("note").orEmpty()
        return Status(FEX_LINUX, pick.build.tag, pick.previous?.tag.orEmpty(), listOf(context.getString(R.string.fex_slot_linux)), note)
    }

    private fun prune(context: Context, state: JSONObject) {
        val lines = state.obj("lines")
        val selected = ComponentsManager.selectedPackages(context) + pickLists(state).flatMap { it.texts().values }
        val keep = lines.keys().asSequence().flatMap { k ->
            val ls = lines.optJSONObject(k) ?: return@flatMap emptySequence()
            ComponentUpdates.keep(ls.optString("current"), ls.optString("previous"), selected).asSequence()
        }.toSet()
        val stored = ComponentsManager.storedFiles(context)
        val followed = ComponentUpdates.LINES.filter { managed(context, it.comp) }
        for (k in lines.keys().asSequence().toList()) {
            val ls = lines.optJSONObject(k) ?: continue
            val owned = ls.strings("owned")
            val line = followed.firstOrNull { it.key == k }
            val stale = ComponentUpdates.stale(line, owned, if (line?.comp == "fex") emptyList() else stored, keep, ls.optString("current"), ls.strings("bad").toSet())
            val gone = stale.filter { runCatching { ComponentsManager.deleteUnused(context, it) }.getOrDefault(false) }
            ls.put("owned", JSONArray(owned - gone.toSet()))
        }
    }

    internal fun pinnedHeld(pinned: String, followers: List<Pair<String, String>>, choices: Map<String, Map<String, ComponentsManager.Choice>>, base: String?): Boolean =
        followers.all { (id, version) ->
            val choice = choices[id]?.get("dxvk")
            ownChoice(choice, version, pinned, base) || choice?.let { it.file == ComponentsManager.safeName(pinned) && it.protonVersion == version } == true
        }

    internal fun ownChoice(choice: ComponentsManager.Choice?, version: String, pinned: String, base: String?): Boolean =
        choice != null && !choice.auto && choice.protonVersion == version && choice.file != ComponentsManager.safeName(pinned) &&
            (base == null || choice.file != ComponentsManager.safeName(base))

    private fun pinnedBase(): String? = ComponentsManager.forcedDxvk(GpuInfo.detect())?.file

    fun status(context: Context, comp: String): List<Status> {
        val pinned = if (comp == "dxvk") ComponentsManager.pinnedAutoDxvk(context) else null
        if (pinned != null) {
            val on = runCatching { ComponentsManager.protons(context) }.getOrDefault(emptyList())
                .filter { ComponentUpdates.follows(it) && ComponentsManager.supports(it, comp) }
            if (on.isEmpty()) return emptyList()
            val choices = ComponentsManager.activeChoices(context)
            val base = pinnedBase()
            val (own, auto) = on.partition { ownChoice(choices[it.id]?.get(comp), it.version, pinned, base) }
            val held = pinnedHeld(pinned, auto.map { it.id to it.version }, choices, base)
            val pinnedLine = if (auto.isEmpty()) emptyList()
                else listOf(Status(comp, pinned, pinned, auto.map { it.name }, if (held) "" else load(context).optString(PINNED_NOTE)))
            return pinnedLine + own.groupBy { choices.getValue(it.id).getValue(comp).file }.map { (file, ps) -> Status(comp, file, file, ps.map { it.name }, "") }
        }
        val state = load(context)
        val lines = state.optJSONObject("lines") ?: JSONObject()
        val protons = runCatching { ComponentsManager.protons(context) }.getOrDefault(emptyList())
        val byLine = protons.groupBy { lineOf(context, state, it, comp)?.key }
        return ComponentUpdates.LINES.filter { it.comp == comp }.mapNotNull { line ->
            val on = byLine[line.key].orEmpty()
            val ls = lines.optJSONObject(line.key)
            if (on.isEmpty() && ls == null) return@mapNotNull null
            val note = ls?.optString("note").orEmpty().ifEmpty { state.optString("note") }
            Status(line.key, ls?.optString("current").orEmpty(), ls?.optString("previous").orEmpty(), on.map { it.name }, note)
        }
    }
}
