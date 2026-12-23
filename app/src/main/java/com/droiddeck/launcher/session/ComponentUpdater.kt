package com.droiddeck.launcher.session

import android.content.Context
import android.util.AtomicFile
import android.util.Log
import com.droiddeck.launcher.R
import com.droiddeck.launcher.frontend.AutoComponents
import com.droiddeck.launcher.gpu.GpuInfo
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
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
    private val lock = Any()
    private val io = Any()

    data class Status(val line: String, val current: String, val previous: String, val protons: List<String>, val note: String)

    private fun file(context: Context) = File(File(context.filesDir, "components").apply { mkdirs() }, "updates.json")

    private fun load(context: Context): JSONObject = synchronized(io) {
        runCatching { JSONObject(String(AtomicFile(file(context)).readFully(), Charsets.UTF_8)) }.getOrDefault(JSONObject())
    }

    private fun save(context: Context, state: JSONObject): Boolean = synchronized(io) {
        val atomic = AtomicFile(file(context))
        val output = runCatching { atomic.startWrite() }.onFailure { Log.w(TAG, "could not save", it) }.getOrNull() ?: return@synchronized false
        try {
            output.write(state.toString(1).toByteArray(Charsets.UTF_8))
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
        comp == "fex" || SessionPrefs.componentMode(context, comp) == ComponentUpdates.AUTO && !(comp == "dxvk" && ComponentsManager.hardwareDxvk(context))

    internal fun rejectedDxvkNightlies(context: Context): Set<String> = rejectedDxvkNightlies(load(context))

    internal fun hasPendingRestoreForProton(context: Context, protonId: String): Boolean {
        val lines = load(context).optJSONObject("lines") ?: return false
        val choices = ComponentsManager.activeChoices(context)[protonId].orEmpty()
        return lines.keys().asSequence().filter { it.startsWith("dxvk") || it.startsWith("vkd3d") }.any { key ->
            val line = lines.optJSONObject(key) ?: return@any false
            val comp = if (key.startsWith("vkd3d")) "vkd3d" else "dxvk"
            val legacyTarget = line.optJSONObject("restore")?.optString(protonId)
            if (legacyTarget != null && choices[comp]?.file == legacyTarget) return@any true
            val target = line.optJSONObject("restoreTargets")?.optJSONObject(protonId) ?: return@any false
            target.optString("comp", comp) in setOf("dxvk", "vkd3d")
        }
    }

    internal fun withProtonRestoreGuard(context: Context, protonId: String, action: () -> Boolean): Boolean {
        // Give already-journaled recovery a chance to settle before deciding whether retirement is safe.
        ensure(context, false)
        return synchronized(lock) {
            if (hasPendingRestoreForProton(context, protonId)) false else action()
        }
    }

    internal fun hasPendingComponentRestore(context: Context): Boolean {
        val state = load(context)
        val lines = state.optJSONObject("lines") ?: return false
        val choices = ComponentsManager.activeChoices(context)
        return lines.keys().asSequence().filter { it.startsWith("dxvk") || it.startsWith("vkd3d") }.any { key ->
            val line = lines.optJSONObject(key) ?: return@any false
            if ((line.optJSONObject("restoreTargets")?.length() ?: 0) > 0) return@any true
            val comp = if (key.startsWith("vkd3d")) "vkd3d" else "dxvk"
            val legacy = line.optJSONObject("restore") ?: return@any false
            legacy.keys().asSequence().any { id ->
                legacy.optString(id).isNotEmpty() && choices[id]?.get(comp)?.file == legacy.optString(id)
            }
        }
    }

    internal fun hasPendingDxvkRestore(context: Context): Boolean = hasPendingDxvkRestore(load(context))

    private fun hasPendingDxvkRestore(state: JSONObject): Boolean {
        val lines = state.optJSONObject("lines") ?: return false
        return lines.keys().asSequence().filter { it.startsWith("dxvk") }.any { key ->
            (lines.optJSONObject(key)?.optJSONObject("restoreTargets")?.length() ?: 0) > 0
        }
    }

    internal fun <T> withRejectedDxvkNightlies(
        context: Context, rejected: Set<String> = emptySet(), action: (Set<String>) -> T,
    ): T = synchronized(lock) {
        action(rejected + rejectedDxvkNightlies(load(context)))
    }

    internal fun rejectedDxvkNightlies(state: JSONObject): Set<String> {
        val lines = state.optJSONObject("lines") ?: return emptySet()
        return lines.keys().asSequence().filter { it.startsWith("dxvk") }
            .mapNotNull { lines.optJSONObject(it) }
            .flatMap { it.strings("bad").asSequence() }.toSet()
    }

    internal fun recordForcedDxvkTrial(
        context: Context, proton: ComponentsManager.Proton, previous: String, target: String, generation: Long,
    ): Boolean = synchronized(lock) {
        val active = ComponentsManager.activeChoices(context)[proton.id]?.get("dxvk")
        if (active == null || active.file != target || !active.auto || !target.startsWith("DD-dxvk-") ||
            ComponentsManager.activeTrialGeneration(context, proton.id) != generation || generation < 0L) return@synchronized false
        val state = load(context)
        if (!ComponentsManager.supports(proton, "dxvk")) return@synchronized false
        val line = ComponentUpdates.line("dxvk", target.startsWith("DD-dxvk-arm64ec-"))
        val ls = state.obj("lines").obj(line.key)
        val rejected = ls.strings("bad")
        if (target in rejected) return@synchronized false
        val predecessor = previous.takeIf { it.isNotEmpty() && it !in rejected } ?: ComponentUpdates.ORIGINAL
        val trialBoundary = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US).format(Date(generation))
        if (ls.optString("current") == target) {
            ls.put("generation", maxOf(ls.optLong("generation", -1L), generation))
            val previousByProton = ls.obj("previousByProton")
            val sinceByProton = ls.obj("sinceByProton")
            val generationByProton = ls.obj("generationByProton")
            if (generationByProton.optLong(proton.id, -1L) != generation) {
                previousByProton.put(proton.id, predecessor)
                sinceByProton.put(proton.id, trialBoundary)
                generationByProton.put(proton.id, generation)
            }
            return@synchronized save(context, state)
        }
        if (ls.optLong("generation", -1L) >= generation) return@synchronized true
        ls.put("generation", generation).put("previous", predecessor)
             .put("current", target).put("since", trialBoundary).put("failed", JSONObject())
            .put("previousByProton", JSONObject().put(proton.id, predecessor))
            .put("sinceByProton", JSONObject().put(proton.id, trialBoundary))
            .put("generationByProton", JSONObject().put(proton.id, generation))
        ls.remove("note")
        save(context, state)
    }

    private fun mergeForcedDxvkTrials(state: JSONObject, persisted: JSONObject) {
        val currentLines = state.obj("lines")
        val savedLines = persisted.optJSONObject("lines") ?: return
        for (key in savedLines.keys().asSequence().toList().filter { it.startsWith("dxvk") }) {
            val saved = savedLines.optJSONObject(key) ?: continue
            val current = currentLines.optJSONObject(key) ?: currentLines.obj(key)
            val generation = saved.optLong("generation", -1L)
            val currentGeneration = current.optLong("generation", -1L)
            if (generation < currentGeneration) continue
            if (generation == currentGeneration) {
                for (field in listOf("previousByProton", "sinceByProton", "generationByProton")) {
                    val savedValues = saved.optJSONObject(field) ?: continue
                    val currentValues = current.obj(field)
                    for (id in savedValues.keys()) currentValues.put(id, savedValues.get(id))
                }
                continue
            }
            for (field in listOf("generation", "current", "previous", "previousByProton", "sinceByProton", "generationByProton", "since", "failed", "note")) {
                if (saved.has(field)) current.put(field, saved.get(field)) else current.remove(field)
            }
        }
    }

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

    private fun forcedDxvkLine(
        choice: ComponentsManager.Choice?, gpu: GpuInfo = GpuInfo.detect(),
    ): ComponentUpdates.Line? {
        val fallbackFiles = listOfNotNull(
            ComponentsManager.forcedDxvk(gpu)?.file,
            ComponentsManager.autoDxvk(gpu)?.file,
        )
        return choice?.takeIf { it.auto && (it.file.startsWith("DD-dxvk-") || it.file in fallbackFiles) }
            ?.let {
                ComponentUpdates.line(
                    "dxvk",
                    it.file.startsWith("DD-dxvk-arm64ec-") || it.file.startsWith("dxvk-gplasync-arm64ec-"),
                )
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
        var state = load(context)
        val notes = ArrayList<String>()
        val found = runCatching { ComponentsManager.protons(context) }.getOrNull()
        val protons = found ?: emptyList()
        if (found != null) {
            handBack(context, state, found)
            dropRemoved(state, protons)
        }
        // Reconcile already-installed forced trials before judge advances the shared log cursor.
        ComponentsManager.pendingForcedDxvkTrials(context).forEach { trial ->
            recordForcedDxvkTrial(context, trial.proton, trial.previous, trial.target, trial.generation)
        }
        mergeForcedDxvkTrials(state, load(context))
        judge(context, state, protons, notes)
        trialFexLinux(context, state, notes)
        pinFexWindows(context, state)
        val rejectedNightlies = rejectedDxvkNightlies(state)
        if (!hasPendingDxvkRestore(state)) ComponentsManager.pinnedAutoDxvk(context, rejectedNightlies)?.let { pinned ->
            val saveSucceeded = save(context, state)
            runCatching { ComponentsManager.ensureForcedPackages(context, rejectedNightlies) }
                .onSuccess { if (it != null) Log.i(TAG, it) }.onFailure { Log.w(TAG, "pinned DXVK", it) }
            val persisted = load(context)
            if (saveSucceeded) state = persisted else mergeForcedDxvkTrials(state, persisted)
            val followers = protons.filter { ComponentUpdates.follows(it) && ComponentsManager.supports(it, "dxvk") }.map { it.id to it.version }
            if (pinnedHeld(pinned, followers, ComponentsManager.activeChoices(context), pinnedBase())) state.remove(PINNED_NOTE)
            else state.put(PINNED_NOTE, context.getString(R.string.comp_auto_install_failed, pinned.removeSuffix(".wcp")))
        }
        val due = force || System.currentTimeMillis() - state.optLong("checkedAt") >= CHECK_EVERY_MS
        val wanted = ComponentsManager.COMPONENTS.filter { managed(context, it) }
        if (found == null) {
            save(context, state)
            return notes
        }
        if (protons.isEmpty()) {
            save(context, state)
            return notes
        }
        try {
            val checked = due && wanted.isNotEmpty() && check(context, state, protons, wanted, force, notes)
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
        val byId = protons.associateBy { it.id }
        for (key in lines.keys().asSequence().toList()) {
            val ls = lines.optJSONObject(key) ?: continue
            val pending = ls.optJSONObject("restoreTargets") ?: continue
            for (id in pending.keys().asSequence().toList()) {
                fun clearRestore(id: String) {
                    pending.remove(id)
                    ls.optJSONObject("restore")?.remove(id)
                    if ((ls.optJSONObject("restore")?.length() ?: 0) == 0) ls.remove("restore")
                }
                val work = pending.optJSONObject(id)
                if (work == null) {
                    clearRestore(id)
                    continue
                }
                val p = byId[id] ?: continue
                val comp = work.optString("comp", "dxvk")
                val from = work.optString("from")
                val to = work.optString("to")
                if (work.optString("version") != p.version) {
                    clearRestore(id)
                    continue
                }
                val active = ComponentsManager.activeChoices(context)[id]?.get(comp)
                val expectedSelectionGeneration = work.optLong("selectionGeneration", -1L)
                if (expectedSelectionGeneration >= 0L &&
                    ComponentsManager.activeSelectionGeneration(context, id, comp) != expectedSelectionGeneration) {
                    clearRestore(id)
                    continue
                }
                if (active?.file == to || (to == ComponentUpdates.ORIGINAL && active == null)) {
                    clearRestore(id)
                    continue
                }
                if (active == null || active.file != from || active.protonVersion != p.version) {
                    clearRestore(id)
                    continue
                }
                val guarded = work.optBoolean("guarded")
                if (guarded && SessionPrefs.componentMode(context, "dxvk") != ComponentUpdates.AUTO &&
                    !ComponentsManager.hasManualQueuedPackage(context, id, comp)) {
                    clearRestore(id)
                    continue
                }
                if (!guarded && (comp !in wanted || ComponentUpdates.manual(
                        active, ls.optJSONObject("applied")?.optString(id).orEmpty(), placed(state), ls.optString("current")
                    ))) continue
                if (guarded && !active.auto) {
                    clearRestore(id)
                    continue
                }
                val attempted = runCatching {
                    if (work.optBoolean("guarded")) {
                        ComponentsManager.rollbackAutoSelection(context, id, comp, from, to, work.optLong("generation", -1L), p.version, expectedSelectionGeneration)
                    } else {
                        ComponentsManager.retryManagedRollback(context, id, comp, from, to, p.version, expectedSelectionGeneration)
                    }
                }.onFailure { Log.w(TAG, "retry rollback ${p.name} $key", it) }.getOrDefault(false)
                val after = ComponentsManager.activeChoices(context)[id]?.get(comp)
                if (after?.file == to || (to == ComponentUpdates.ORIGINAL && after == null)) {
                    clearRestore(id)
                } else if (after?.file != from || after?.protonVersion != p.version) {
                    clearRestore(id)
                } else {
                    if (to == ComponentUpdates.ORIGINAL) ls.obj("restore").put(id, from)
                    if (!attempted) {
                        // Keep pending work and the legacy restore record until the rollback is applied or superseded.
                    }
                }
            }
            if (pending.length() == 0) {
                ls.remove("restoreTargets")
                // The rejected-package check below promotes pendingNote only after the destination is verified.
            }
        }
        val auto = placed(state)
        val choices = ComponentsManager.activeChoices(context)
        val pendingTargets = lines.keys().asSequence().flatMap { key ->
            val pending = lines.optJSONObject(key)?.optJSONObject("restoreTargets") ?: return@flatMap emptySequence()
            pending.keys().asSequence().map { id -> key to id }
        }.toSet()
        val targets = wanted.flatMap { comp ->
            protons.mapNotNull { p -> lineOf(context, state, p, comp)?.let { line -> lines.optJSONObject(line.key)?.let { Target(comp, p, line, it) } } }
        }.filterNot { t -> (t.key to t.p.id) in pendingTargets || (t.comp != "fex" && ComponentUpdates.manual(choices.choiceOf(t.p, t.comp), t.ls.optJSONObject("applied")?.optString(t.p.id), auto, t.ls.optString("current"))) }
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
        val activeDxvkFiles = ComponentsManager.activeChoices(context).values.mapNotNull { it["dxvk"]?.file }.toSet()
        for (key in lines.keys().asSequence().toList()) {
            val ls = lines.optJSONObject(key) ?: continue
            val pending = ls.optString("pendingNote")
            val rejectedStillActive = key.startsWith("dxvk") && ls.strings("bad").any { bad ->
                val badLine = if (bad.startsWith("DD-dxvk-arm64ec-")) "dxvk-arm64ec" else "dxvk"
                badLine == key && bad in activeDxvkFiles
            }
            if (pending.isEmpty() || key in unfinished || rejectedStillActive ||
                (ls.optJSONObject("restore")?.length() ?: 0) > 0 ||
                (ls.optJSONObject("restoreTargets")?.length() ?: 0) > 0) continue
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
        val lines = state.optJSONObject("lines") ?: return
        for (key in lines.keys().asSequence().toList()) {
            val ls = lines.optJSONObject(key) ?: continue
            for (field in listOf("restore", "restoreTargets")) {
                val restore = ls.optJSONObject(field) ?: continue
                for (id in restore.keys().asSequence().toList()) if (id !in installed) restore.remove(id)
                if (restore.length() == 0) ls.remove(field)
            }
            if (ls.optJSONObject("restore") == null && ls.optJSONObject("restoreTargets") == null &&
                ls.optString("pendingNote").isNotEmpty()) {
                ls.put("note", ls.optString("pendingNote")).remove("pendingNote")
            }
        }
    }

    internal fun rollingBack(ls: JSONObject): Boolean =
        (ls.optJSONObject("restore")?.length() ?: 0) > 0 ||
            (ls.optJSONObject("restoreTargets")?.length() ?: 0) > 0 ||
            ls.optString("pendingNote").isNotEmpty()

    private fun judge(context: Context, state: JSONObject, protons: List<ComponentsManager.Proton>, notes: MutableList<String>) {
        val mark = state.optString("logMark")
        val runs = ComponentUpdates.launches(logLines(context), mark)
        if (runs.isEmpty()) return
        state.put("logMark", runs.maxOf { it.start })
        val byTool = protons.associateBy { it.dir.name }
        val fallbacks = ComponentsManager.trialFallbacks(context)
        val lines = state.obj("lines")
        val choices = ComponentsManager.activeChoices(context)
        val gpu = GpuInfo.detect()
        val adreno6xx = gpu.family == GpuInfo.Family.A6XX
        val fallbackFiles = listOfNotNull(
            ComponentsManager.forcedDxvk(gpu)?.file,
            ComponentsManager.autoDxvk(gpu)?.file,
        ).toSet()
        for (comp in ComponentsManager.COMPONENTS) {
            val onLine = HashMap<String, MutableList<ComponentUpdates.Launch>>()
            for (run in runs) {
                val p = byTool[run.tool] ?: continue
                if (usedFallback(context, fallbacks, comp, run)) continue
                if (ComponentsManager.gameComponents(context, run.app).containsKey(comp)) continue
                val choice = choices.choiceOf(p, comp)
                val isFallback = choice?.file?.let(fallbackFiles::contains) == true
                val forcedLine = forcedDxvkLine(choice, gpu).takeIf {
                    comp == "dxvk" && adreno6xx && ComponentsManager.supports(p, comp)
                }
                val previousFile = forcedLine?.let { line ->
                    lines.optJSONObject(line.key)?.optJSONObject("previousByProton")
                        ?.takeIf { it.has(p.id) }?.optString(p.id)
                }
                val hasFallbackPredecessor = previousFile?.let(fallbackFiles::contains) == true
                if (forcedLine != null && (choice?.at ?: 0L) > 0L && !hasFallbackPredecessor) {
                    val adoptedAt = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US).format(Date(choice!!.at * 1000L))
                    if (run.start < adoptedAt) continue
                }
                val fallbackLine = if (comp == "dxvk" && adreno6xx && ComponentsManager.supports(p, comp) && isFallback)
                    ComponentUpdates.line("dxvk", choice?.file?.startsWith("dxvk-gplasync-arm64ec-") == true) else null
                val line = forcedLine ?: fallbackLine ?: lineOf(context, state, p, comp) ?: continue
                val current = lines.optJSONObject(line.key)?.optString("current").orEmpty()
                val forcedChoiceChanged = forcedLine != null && choice?.file != current && !isFallback
                val automaticChoiceChanged = current.startsWith("DD-dxvk-") &&
                    (choice?.auto != true || (choice.file != current && !isFallback))
                if (comp == "dxvk" && adreno6xx && (forcedChoiceChanged || automaticChoiceChanged)) continue
                onLine.getOrPut(line.key) { ArrayList() } += run
            }
            for ((key, list) in onLine) {
                val ls = lines.obj(key)
                val previousByProton = ls.optJSONObject("previousByProton")
                val sinceByProton = ls.optJSONObject("sinceByProton")
                val scopedDxvkHistory = key.startsWith("dxvk") && adreno6xx
                val previousByInstallation = if (scopedDxvkHistory) protons.mapNotNull { p ->
                    val choice = choices.choiceOf(p, "dxvk")
                    val activeFallback = choice?.takeIf {
                        it.file in fallbackFiles && forcedDxvkLine(it, gpu)?.key == key
                    }?.file
                    val recorded = previousByProton?.takeIf { it.has(p.id) }?.optString(p.id)
                    val baseline = recorded ?: activeFallback ?: if (choice == null && ComponentsManager.supports(p, "dxvk")) {
                        ComponentUpdates.ORIGINAL
                    } else null
                    baseline?.let { p.dir.name to it }
                }.toMap() else emptyMap()
                val sinceByInstallation = if (scopedDxvkHistory) protons.mapNotNull { p ->
                    if (sinceByProton?.has(p.id) == true) p.dir.name to sinceByProton.optString(p.id) else null
                }.toMap() else emptyMap()
                val verdict = ComponentUpdates.judge(ComponentUpdates.Trial(
                    ls.optString("current"), ls.optString("previous"), ls.optString("since"),
                    ls.optJSONObject("booted").texts(), ls.optJSONObject("failed").ints(),
                    previousByInstallation, sinceByInstallation, scopeByInstallation = scopedDxvkHistory,
                ), list) { run ->
                    val proton = byTool[run.tool]
                    val choice = proton?.let { choices.choiceOf(it, comp) }
                    choice?.takeIf {
                        comp == "dxvk" && it.auto && it.file in fallbackFiles && forcedDxvkLine(it, gpu)?.key == key
                    }?.file
                }
                ls.put("booted", JSONObject(verdict.booted.entries.toList().takeLast(BOOTED_KEPT).associate { it.key to it.value } as Map<*, *>))
                ls.put("failed", JSONObject(verdict.failed as Map<*, *>))
                val current = ls.optString("current")
                val forcedNightlyManaged = comp == "dxvk" && adreno6xx &&
                    SessionPrefs.componentMode(context, "dxvk") == ComponentUpdates.AUTO &&
                    protons.any { p ->
                        val choice = choices.choiceOf(p, comp)
                        forcedDxvkLine(choice, gpu)?.key == key && choice?.file == current
                    }
                if (verdict.rollBack && (managed(context, comp) || forcedNightlyManaged) &&
                    !(key == FEX_WINDOWS && fexChosen(context, comp))) {
                    rollBack(context, state, protons, comp, key, notes, onlyAutoOwned = forcedNightlyManaged)
                }
            }
        }
    }

    private fun rollBack(
        context: Context, state: JSONObject, protons: List<ComponentsManager.Proton>, comp: String, key: String,
        notes: MutableList<String>, onlyAutoOwned: Boolean = false,
    ) {
        val ls = state.obj("lines").obj(key)
        val bad = ls.optString("current")
        val rejected = ls.strings("bad") + bad
        val choices = ComponentsManager.activeChoices(context)
        val onLine = protons.filter { p ->
            val forcedLine = if (comp == "dxvk" && onlyAutoOwned) forcedDxvkLine(choices[p.id]?.get(comp)) else null
            (forcedLine ?: lineOf(context, state, p, comp))?.key == key
        }
        val line = ComponentUpdates.LINES.first { it.key == key }
        val back = ls.optString("previous").takeIf { prev -> prev == ComponentUpdates.ORIGINAL || (prev !in rejected && ComponentsManager.isStored(context, prev) &&
            (!ComponentUpdates.needsArm64x(line, onLine.map { ComponentsManager.arm64x(context, it, comp) }) || ComponentsManager.packageArm64x(context, prev, comp))) }
            ?: ComponentUpdates.ORIGINAL
        val candidates = onLine.filter { choices.fileOf(it, comp) == bad }
        val previousByProton = ls.optJSONObject("previousByProton")
        if (onlyAutoOwned && candidates.any { p ->
                val choice = choices[p.id]?.get(comp)
                choice?.auto == true && choice.protonVersion == p.version && previousByProton?.has(p.id) != true
            }) {
            Log.i(TAG, "deferring DXVK rollback until every active trial predecessor is recorded")
            return
        }
        val targets = mutableListOf<ComponentsManager.Proton>()
        val restoredByProton = mutableMapOf<String, String>()
        val intendedByProton = mutableMapOf<String, String>()
        for (p in candidates) {
            val recordedPrevious = previousByProton?.takeIf { it.has(p.id) }?.optString(p.id)
            val targetBack = if (recordedPrevious == null) back else recordedPrevious.takeIf { previous ->
                previous == ComponentUpdates.ORIGINAL || (previous !in rejected && ComponentsManager.isStored(context, previous) &&
                    (!ComponentUpdates.needsArm64x(line, listOf(ComponentsManager.arm64x(context, p, comp))) ||
                        ComponentsManager.packageArm64x(context, previous, comp)))
            } ?: ComponentUpdates.ORIGINAL
            intendedByProton[p.id] = targetBack
        }
        // Commit the rejection and exact restore targets before changing any Proton files.
        val pending = ls.obj("restoreTargets")
        for (p in candidates) pending.put(p.id, JSONObject()
            .put("comp", comp).put("from", bad).put("to", intendedByProton.getValue(p.id))
            .put("version", p.version).put("generation", ComponentsManager.activeTrialGeneration(context, p.id))
            .put("selectionGeneration", ComponentsManager.activeSelectionGeneration(context, p.id, comp))
            .put("guarded", onlyAutoOwned))
        ls.put("bad", JSONArray(ls.strings("bad") + bad)).put("current", back).put("previous", ComponentUpdates.ORIGINAL)
            .put("since", latestStamp(context)).put("failed", JSONObject())
        val initialNote = context.getString(R.string.comp_auto_rolled_back, ComponentsManager.LABEL[comp],
            bad.removeSuffix(".wcp"), back.ifEmpty { context.getString(R.string.comp_tag_original) }.removeSuffix(".wcp"))
        ls.put("pendingNote", initialNote)
        if (!save(context, state)) {
            // Never let apply consume targets that were only staged in memory and not durably journaled.
            val persisted = load(context)
            for (field in state.keys().asSequence().toList()) state.remove(field)
            for (field in persisted.keys()) state.put(field, persisted.get(field))
            return
        }
        for (p in candidates) {
            val targetBack = intendedByProton.getValue(p.id)
            val attempt = runCatching {
                if (onlyAutoOwned) {
                    ComponentsManager.rollbackAutoSelection(context, p.id, comp, bad, targetBack,
                        pending.optJSONObject(p.id)?.optLong("generation", -1L) ?: -1L,
                        p.version, pending.optJSONObject(p.id)?.optLong("selectionGeneration", -1L) ?: -1L)
                } else {
                    if (targetBack == ComponentUpdates.ORIGINAL) ComponentsManager.restore(context, p.id, comp, ComponentsManager.safeName(p.version))
                    else ComponentsManager.swap(context, p.id, targetBack)
                    true
                }
            }.onFailure { Log.w(TAG, "roll back ${p.name} $key", it) }
            if (attempt.isFailure || attempt.getOrDefault(false)) {
                targets += p
                restoredByProton[p.id] = targetBack
            }
            val afterOne = ComponentsManager.activeChoices(context)[p.id]?.get(comp)
            if (afterOne?.file == targetBack || (targetBack == ComponentUpdates.ORIGINAL && afterOne == null)) {
                pending.remove(p.id)
                ls.optJSONObject("restore")?.remove(p.id)
                if ((ls.optJSONObject("restore")?.length() ?: 0) == 0) ls.remove("restore")
                save(context, state)
            }
        }
        val after = ComponentsManager.activeChoices(context)
        val pendingRestore = candidates.filter { after.fileOf(it, comp) == bad }
        val unfinished = targets.filter { after.fileOf(it, comp) == bad }
        for (p in targets - unfinished.toSet()) {
            val targetBack = restoredByProton[p.id] ?: back
            if (targetBack == ComponentUpdates.ORIGINAL) ls.optJSONObject("applied")?.remove(p.id)
            else if (after.fileOf(p, comp) == targetBack) ls.obj("applied").put(p.id, targetBack)
        }
        ls.put("bad", JSONArray(ls.strings("bad") + bad)).put("current", back).put("previous", ComponentUpdates.ORIGINAL)
            .put("since", latestStamp(context)).put("failed", JSONObject())
        if (back == ComponentUpdates.ORIGINAL) ls.obj("restore").let { restore -> unfinished.forEach { restore.put(it.id, bad) } }
        val label = ComponentsManager.LABEL[comp]
        val destinations = restoredByProton.values.toSet()
        val shown = (destinations.singleOrNull() ?: back).ifEmpty { context.getString(R.string.comp_tag_original) }.removeSuffix(".wcp")
        val note = if (destinations.size <= 1) {
            context.getString(R.string.comp_auto_rolled_back, label, bad.removeSuffix(".wcp"), shown)
        } else {
            val details = restoredByProton.entries.joinToString("; ") { (id, target) ->
                val name = protons.firstOrNull { it.id == id }?.name ?: id
                "$name: ${target.ifEmpty { context.getString(R.string.comp_tag_original) }.removeSuffix(".wcp")}"
            }
            "${context.getString(R.string.comp_auto_rolled_back, label, bad.removeSuffix(".wcp"), shown)} ($details)"
        }
        Log.w(TAG, note)
        if (unfinished.isNotEmpty() || pendingRestore.isNotEmpty()) {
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
        val selected = ComponentsManager.selectedPackages(context)
        val keep = lines.keys().asSequence().flatMap { k ->
            val ls = lines.optJSONObject(k) ?: return@flatMap emptySequence()
            val restoreTargets = ls.optJSONObject("restoreTargets")
            val pending = restoreTargets?.keys()?.asSequence()?.mapNotNull { id ->
                restoreTargets.optJSONObject(id)?.optString("to")?.takeIf {
                    it.isNotEmpty() && it != ComponentUpdates.ORIGINAL
                }
            } ?: emptySequence()
            val predecessors = ls.optJSONObject("previousByProton")?.let { values ->
                values.keys().asSequence().mapNotNull { id ->
                    values.optString(id).takeIf { it.isNotEmpty() && it != ComponentUpdates.ORIGINAL }
                }
            } ?: emptySequence()
            ComponentUpdates.keep(ls.optString("current"), ls.optString("previous"), selected).asSequence() + pending + predecessors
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
