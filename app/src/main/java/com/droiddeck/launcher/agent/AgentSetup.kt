package com.droiddeck.launcher.agent

import android.content.Context
import android.os.Handler
import android.os.Looper
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import com.droiddeck.launcher.R
import com.droiddeck.launcher.core.WirelessAdbFix
import com.droiddeck.launcher.runtime.LinuxRuntime
import com.droiddeck.launcher.session.OrphanReaper
import com.droiddeck.launcher.session.QuestExperimental
import java.io.File
import java.util.concurrent.TimeUnit

/**
 * First-run setup for the agent, as steps with a check and an action each. The first three are
 * needed to talk to the agent; GitHub and the build tools are only needed to open pull requests
 * and to make Lab builds on the device.
 */
object AgentSetup {
    enum class Step(val required: Boolean) { CONNECTION(true), INSTALL(true), SIGN_IN(true), GITHUB(false), BUILD_TOOLS(false), PREPARE(false) }
    enum class Status { UNKNOWN, DONE, TODO, WORKING, FAILED }

    val status = mutableStateMapOf<Step, Status>()
    /** The last line of output from the step that is running or just failed. */
    val detail = mutableStateMapOf<Step, String>()
    var runtimeInstalled by mutableStateOf(true)
        private set
    /** Ids of the harness's [AgentHarness.providers] with a key saved; signed in without one means its free models. */
    var keys by mutableStateOf(emptySet<String>())
        private set
    /** The provider and custom server picked in the key field, kept while a save is checked. */
    var provider by mutableStateOf<String?>(null)
    var server by mutableStateOf("")
    /** The browser app's launch state, for a harness that has one. */
    var webappBusy by mutableStateOf(false)
        private set
    var webappError by mutableStateOf<String?>(null)
        private set
    /** The Hermes gateway process the Webapp uses; it outlives the short link-minting command. */
    @Volatile private var webappGateway: Process? = null

    /** Saves a pasted key for a harness that signs in with one, then checks the sign-in again. */
    fun saveKey(context: Context, provider: AgentHarness.Provider, key: String, endpoint: String? = null) = signInLocally(context) { harness, root ->
        harness.saveKey(root, provider, key, endpoint) { url, token -> fetch(context.applicationContext, url, token) }
    }

    fun removeKey(context: Context, provider: AgentHarness.Provider) = signInLocally(context) { harness, root -> harness.removeKey(root, provider) }

    /** A GET from the userland, which reaches the LAN servers the app's own cleartext policy does not. */
    private fun fetch(app: Context, url: String, token: String?): String {
        // The key goes in on stdin, so it is never in a command line.
        val process = AgentHost.guest(app, listOf("curl", "-fsSL", "--max-time", "20", "-H", "@-", url), connectAdb = false).start()
        process.outputStream.bufferedWriter().use { if (token != null) it.write("Authorization: Bearer $token\n") }
        val output = process.inputStream.bufferedReader().readText()
        check(process.waitFor(30, TimeUnit.SECONDS) && process.exitValue() == 0) { output.trim().lines().lastOrNull()?.takeIf { it.isNotEmpty() } ?: "Cannot reach $url" }
        return output
    }

    fun useFree(context: Context) = signInLocally(context) { harness, root -> harness.useFree(root) }

    /** Starts the harness's browser app; its last line of output is kept when it fails. */
    fun openWebapp(context: Context) {
        val app = context.applicationContext
        val command = AgentHost.harness.webapp ?: return
        if (webappBusy) return
        webappBusy = true
        webappError = null
        Thread({
            val result = runCatching {
                installHelpers(app)
                startWebappGateway(app)
                val child = AgentHost.guest(app, command, connectAdb = false).start()
                val pid = AgentProcesses.pidOf(child)
                OrphanReaper.keep(pid)
                try {
                    child.outputStream.close()
                    var last = ""
                    File(app.filesDir, "agent/webapp.log").apply { parentFile?.mkdirs() }.bufferedWriter().use { log ->
                        child.inputStream.bufferedReader().forEachLine { line ->
                            log.appendLine(line)
                            val text = line.trim()
                            if (text.isNotEmpty() && !noise(text)) last = text
                        }
                        val exit = child.waitFor()
                        log.appendLine("exit $exit")
                        check(exit == 0) { last.ifEmpty { "Hermes could not open the web app" } }
                    }
                } finally {
                    OrphanReaper.release(pid)
                }
            }
            main.post {
                webappBusy = false
                result.exceptionOrNull()?.let { webappError = it.message ?: "failed" }
            }
        }, "agent-webapp").start()
    }

    /** Ends the Webapp gateway and waits for it; its reader thread then reports the end of the setup step. */
    fun stopWebappGateway() {
        val running = webappGateway ?: return
        webappGateway = null
        Thread({
            runCatching { running.destroy() }
            if (!runCatching { running.waitFor(5, TimeUnit.SECONDS) }.getOrDefault(false)) {
                runCatching { running.destroyForcibly() }
                runCatching { running.waitFor() }
            }
        }, "agent-webapp-gateway-stop").start()
    }

    /**
     * Keeps a gateway proot alive for the Webapp. The link command starts and exits, and a gateway
     * it started would die with that proot, leaving the page unable to fetch its socket ticket.
     */
    private fun startWebappGateway(app: Context) {
        val running = webappGateway
        if (running?.isAlive == true) return
        AgentHostService.setupStarted(app)
        val child = runCatching {
            AgentHost.guest(app, listOf("/bin/sh", "-c",
                "/root/.local/bin/hermes config set webapp.enabled true >/dev/null && exec /root/.local/bin/hermes gateway run"),
                connectAdb = false).start()
        }.getOrElse {
            AgentHostService.setupEnded(app)
            throw it
        }
        val pid = AgentProcesses.pidOf(child)
        OrphanReaper.keep(pid)
        webappGateway = child
        Thread({
            val read = runCatching {
                child.outputStream.close()
                File(app.filesDir, "agent/webapp-gateway.log").apply { parentFile?.mkdirs() }.bufferedWriter().use { log ->
                    child.inputStream.bufferedReader().forEachLine { log.appendLine(it) }
                }
            }
            read.onFailure { android.util.Log.w("AgentSetup", "could not read the Webapp gateway's output", it) }
            if (read.isFailure && child.isAlive) runCatching {
                child.destroy()
                if (!child.waitFor(5, TimeUnit.SECONDS)) child.destroyForcibly().waitFor()
            }.onFailure { android.util.Log.w("AgentSetup", "could not stop the Webapp gateway", it) }
            if (child.isAlive) runCatching { child.waitFor() }
            OrphanReaper.release(pid)
            if (webappGateway === child) webappGateway = null
            main.post { AgentHostService.setupEnded(app) }
        }, "agent-webapp-gateway").start()
    }

    private val signInLock = Any()

    private fun signInLocally(context: Context, write: (AgentHarness, File) -> Unit) {
        val app = context.applicationContext
        val harness = AgentHost.harness
        set(Step.SIGN_IN, Status.WORKING)
        Thread({
            // Each write reads the files the one before it left, including across a save's model request.
            val result = synchronized(signInLock) { runCatching { write(harness, LinuxRuntime.rootDir(app)) } }
            main.post {
                // A failure stays on the row with the key field open, since the next check would clear it.
                val error = result.exceptionOrNull()
                if (error != null) {
                    status[Step.SIGN_IN] = Status.FAILED
                    detail[Step.SIGN_IN] = error.message ?: "failed"
                } else {
                    status[Step.SIGN_IN] = Status.UNKNOWN
                    detail.remove(Step.SIGN_IN)
                    check(app)
                }
            }
        }, "agent-sign-in").start()
    }

    val ready: Boolean get() = Step.entries.filter { it.required }.all { status[it] == Status.DONE }

    /** A step's action is running; its result belongs to the harness it started for. */
    val busy: Boolean get() = status.values.any { it == Status.WORKING }

    /** Set once the required steps have all passed, so the chat opens without waiting for the checks. */
    fun completed(context: Context) = AgentHost.prefs(context).getBoolean(completedKey(AgentHost.harness), false)

    private fun completedKey(harness: AgentHarness) = "setup_completed_${harness.id}"

    private val main = Handler(Looper.getMainLooper())
    /** Advanced by every Allow, so a connection check started before it cannot overwrite what it found. */
    private var connectionGeneration = 0
    private const val REPO = "https://github.com/Droid-Deck/DroidDeck.git"
    private const val CHECKOUT = "/root/DroidDeck"
    private val HELPERS = listOf("android-open", "dd-gh-login", "droiddeckctl", "droiddeck-scenario")
    /** DroidDeck's own skills (tools/agent/skills), given to every harness. */
    private const val SKILLS = "agent/skills"
    internal const val CTL = "/root/.local/share/droiddeck/ctl"
    private const val PROBE_TIMEOUT_S = 60L

    fun check(context: Context) {
        val app = context.applicationContext
        runtimeInstalled = LinuxRuntime.isInstalled(app)
        if (!runtimeInstalled) return
        AgentHost.refresh(app)
        val harness = AgentHost.harness
        keys = harness.keys(LinuxRuntime.rootDir(app))
        val probes = mutableListOf<Pair<Step, List<String>>>()
        val generation = connectionGeneration
        for (step in Step.entries) if (status[step] != Status.WORKING) {
            when (step) {
                Step.INSTALL -> set(step, if (harness.files.all { AgentHost.guestFileExists(app, it) }) Status.DONE else Status.TODO)
                Step.BUILD_TOOLS -> set(step, if (buildToolsInstalled(app)) Status.DONE else Status.TODO)
                Step.PREPARE -> set(step, if (prepared(app)) Status.DONE else Status.TODO)
                // The install brings the userland's adb; until then the app's own pairing is all there is to check.
                Step.CONNECTION -> if (!AgentHost.guestFileExists(app, "/usr/bin/adb")) {
                    detail.remove(step)
                    Thread({
                        val live = com.droiddeck.launcher.core.WirelessAdbFix.liveConnectAddress(app) != null
                        main.post {
                            if (generation == connectionGeneration && status[step] != Status.WORKING) status[step] = if (live) Status.DONE else Status.TODO
                        }
                    }, "agent-connection").start()
                } else probes += step to listOf("sh", "-c",
                    "for i in 1 2 3; do adb connect \"\$ADB_SERIAL\" >/dev/null 2>&1; " +
                        "state=\$(adb -s \"\$ADB_SERIAL\" get-state 2>&1); echo \"\$state\"; [ \"\$state\" = device ] && exit 0; sleep 1; done; exit 1")
                Step.SIGN_IN -> if (AgentHost.guestFileExists(app, harness.binary)) probes += step to harness.signedIn else set(step, Status.TODO)
                Step.GITHUB -> probes += step to listOf("gh", "auth", "status")
            }
        }
        Thread({ for ((step, command) in probes) probe(app, harness, step, command, generation) }, "agent-checks").start()
    }

    /** The last failed refresh ends the script: the installs after it would run from stale indexes and could report success. */
    internal fun installScript(harnessInstall: String) = "set -e; export DEBIAN_FRONTEND=noninteractive; " +
        "apt() { apt-get -o Acquire::Retries=5 -o Acquire::http::Timeout=30 \"\$@\"; }; " +
        "dpkg --configure -a || echo 'Some packages are not configured yet; repairing dependencies'; " +
        "for i in 1 2 3; do apt -o APT::Update::Error-Mode=any update -q && break; " +
        "[ \$i = 3 ] && { echo 'Some package sources could not be refreshed'; exit 1; }; " +
        "echo 'Some package sources could not be refreshed; retrying'; sleep 3; done; " +
        "apt -f install -y --fix-missing; " +
        "apt install -y --no-install-recommends git gh adb curl ca-certificates python3; $harnessInstall"

    fun runsAsRoot(step: Step) = step == Step.INSTALL

    /** Runs [step]'s action. [CONNECTION] is the app's own pairing flow, so the caller opens it. */
    fun run(context: Context, step: Step) = run(context, step, null)

    /** The [Step.CONNECTION] action on a Quest, which has no pairing screen; see [WirelessAdbFix.trustOnDevice]. */
    fun trustOnDevice(context: Context) {
        val app = context.applicationContext
        connectionGeneration++
        status[Step.CONNECTION] = Status.WORKING
        detail[Step.CONNECTION] = app.getString(R.string.agent_connection_quest_waiting)
        Thread({
            val ok = runCatching { WirelessAdbFix.trustOnDevice(app) }.isSuccess
            main.post {
                status[Step.CONNECTION] = if (ok) Status.DONE else Status.FAILED
                if (ok) detail.remove(Step.CONNECTION) else detail[Step.CONNECTION] = app.getString(R.string.agent_connection_quest_failed)
                if (ok) check(app)
            }
        }, "agent-quest-trust").start()
    }

    /** Opens the page where a provider's key is made, as the sign-in of a harness that takes pasted keys. */
    fun openKeyPage(context: Context, page: String) = run(context, Step.SIGN_IN, listOf("/root/.local/bin/android-open", page))

    private fun run(context: Context, step: Step, override: List<String>?) {
        val app = context.applicationContext
        val harness = AgentHost.harness
        val command = override ?: when (step) {
            Step.CONNECTION -> return
            Step.INSTALL -> {
                listOf("sh", "-c", installScript(harness.install))
            }
            Step.SIGN_IN -> harness.signIn
            Step.GITHUB -> listOf("dd-gh-login")
            Step.BUILD_TOOLS -> listOf("sh", "-c", "set -e; [ -d $CHECKOUT/.git ] || git clone --filter=blob:none $REPO $CHECKOUT; " +
                "cd $CHECKOUT; [ -x tools/agent/setup ] || { echo 'This DroidDeck version has no tools/agent/setup yet'; exit 1; }; tools/agent/setup")
            Step.PREPARE -> listOf("sh", "-c", "cd $CHECKOUT && DD_LAB_DETACHED=1 dd-lab-build --prepare")
        }
        set(step, Status.WORKING)
        detail.remove(step)
        AgentHostService.setupStarted(app)
        Thread({
            val result = runCatching {
                installHelpers(app)
                runCatching { harness.prepare(LinuxRuntime.rootDir(app)) }
                val child = AgentHost.guest(app, command, fakeRoot = runsAsRoot(step)).start()
                val pid = AgentProcesses.pidOf(child)
                OrphanReaper.keep(pid)
                try {
                    child.outputStream.close()
                    logFile(app, step).apply { parentFile?.mkdirs() }.bufferedWriter().use { log ->
                        child.inputStream.bufferedReader().forEachLine { line ->
                            log.appendLine(line)
                            val text = line.trim()
                            if (text.isNotEmpty() && !noise(text)) main.post {
                                detail[step] = text.take(160)
                                if (step == Step.GITHUB && text.startsWith("GitHub device code:")) AgentHostService.update(app)
                            }
                        }
                        child.waitFor().also { log.appendLine("exit $it") }
                    }
                } finally {
                    OrphanReaper.release(pid)
                }
            }
            main.post {
                AgentHostService.setupEnded(app)
                if (result.getOrNull() == 0) {
                    detail.remove(step)
                    status[step] = Status.UNKNOWN
                    check(app)
                } else {
                    status[step] = Status.FAILED
                    if (result.isFailure) detail[step] = result.exceptionOrNull()?.message ?: "failed"
                }
            }
        }, "agent-setup-${step.name.lowercase()}").start()
    }

    /** The whole output of a step's last run; the card shows only its last line. */
    fun logFile(app: Context, step: Step) = File(app.filesDir, "agent/setup-${step.name.lowercase()}.log")

    /**
     * An install set up before setup wrote the Gradle init script gets the step again, but only
     * once the checkout's setup writes it: the step runs that script, and an older one never would.
     */
    fun buildToolsInstalled(app: Context) = AgentHost.guestFileExists(app, "/root/aapt2/aapt2") && AgentHost.guestFileExists(app, "$CHECKOUT/.git") &&
        (AgentHost.guestFileExists(app, GRADLE_INIT) || !setupWritesGradleInit(app))

    private const val GRADLE_INIT = "/root/.gradle/init.d/droiddeck-device.gradle"

    private fun setupWritesGradleInit(app: Context) = runCatching {
        File(LinuxRuntime.rootDir(app), "$CHECKOUT/tools/agent/setup".removePrefix("/")).readText().contains(GRADLE_INIT.substringAfterLast('/'))
    }.getOrDefault(false)

    /** dd-lab-build compiled this install's commit, so a Lab build compiles only what changed. */
    private fun prepared(app: Context) = runCatching {
        File(LinuxRuntime.rootDir(app), "root/.cache/dd-lab-build-base").readText().trim()
            .startsWith(com.droiddeck.launcher.lab.LabOverlay.apkCommit.take(7))
    }.getOrDefault(false)

    /** Drops what the checks found, which belonged to the previous harness. */
    fun forget() {
        status.clear()
        detail.clear()
    }

    private fun probe(app: Context, harness: AgentHarness, step: Step, command: List<String>, generation: Int) {
        var output = ""
        val ok = runCatching {
            val child = AgentHost.guest(app, command, connectAdb = step == Step.CONNECTION).start()
            child.outputStream.close()
            val reader = Thread({ output = child.inputStream.bufferedReader().readText() }, "agent-check-output").apply { isDaemon = true; start() }
            val exited = child.waitFor(PROBE_TIMEOUT_S, TimeUnit.SECONDS)
            if (!exited) {
                AgentProcesses.killTree(AgentProcesses.pidOf(child))
                child.destroyForcibly()
            }
            reader.join(2_000)
            exited && child.exitValue() == 0
        }.onFailure { output = it.message.orEmpty() }.getOrDefault(false)
        main.post {
            if (AgentHost.harness != harness) return@post
            // A running or newer Allow owns the row, including the instructions it shows while it waits.
            if (step == Step.CONNECTION && (generation != connectionGeneration || status[step] == Status.WORKING)) return@post
            if (status[step] != Status.WORKING) status[step] = if (ok) Status.DONE else Status.TODO
            val last = output.lines().lastOrNull { it.isNotBlank() && !noise(it.trim()) }?.trim()?.take(160)
            when {
                ok -> detail.remove(step)
                step == Step.CONNECTION -> detail[step] = app.getString(
                    if (QuestExperimental.isSupported()) R.string.agent_connection_quest_off else R.string.agent_connection_off)
                step.required && last != null -> detail[step] = last
            }
            if (ready) AgentHost.prefs(app).edit().putBoolean(completedKey(harness), true).apply()
        }
    }

    /** proot warns about its bindings on every start; that says nothing about the step. */
    private fun noise(line: String) = line.startsWith("proot warning")

    private fun set(step: Step, value: Status) {
        if (Looper.myLooper() == Looper.getMainLooper()) status[step] = value else main.post { status[step] = value }
    }

    /** Written before every step, so the helpers a step relies on are there and match this DroidDeck version. */
    internal fun installHelpers(app: Context) {
        val root = LinuxRuntime.rootDir(app)
        val failed = mutableListOf<String>()
        fun attempt(what: String, block: () -> Unit) = runCatching(block).onFailure {
            android.util.Log.w("AgentSetup", "could not install $what", it)
            failed += what
        }
        val bin = File(root, "root/.local/bin").apply { mkdirs() }
        for (name in HELPERS) attempt(name) { copyAsset(app, "agent/$name", File(bin, name)) }
        val ctl = File(root, CTL.removePrefix("/")).apply { mkdirs() }
        for (name in app.assets.list("agent/ctl").orEmpty()) attempt("ctl/$name") { copyAsset(app, "agent/ctl/$name", File(ctl, name)) }
        val skills = app.assets.list(SKILLS).orEmpty().associateWith { app.assets.list("$SKILLS/$it").orEmpty().toList() }
        failed += installSkills(root, skills) { app.assets.open("$SKILLS/$it") }
        attempt("AGENTS.md") {
            val rules = app.assets.open("agent/ctl/AGENTS.md").use { it.readBytes().decodeToString() }
            failed += installInstructions(root, rules)
        }
        unpinAdbSerial(File(root, "root/.bashrc"))
        main.post { problems.clear(); problems.addAll(failed.distinct()) }
    }

    /** What [installHelpers] could not install last time, shown in the Agent tab; empty when all is in place. */
    val problems = mutableStateListOf<String>()

    /**
     * Writes each of DroidDeck's [skills] (name to its files) into every harness's skills folder, so
     * Claude Code, Codex and any later harness load the same ones, as of this DroidDeck version.
     * Skills the user added there are left alone. Returns the skills that could not be written.
     */
    internal fun installSkills(root: File, skills: Map<String, List<String>>, open: (String) -> java.io.InputStream): List<String> {
        val failed = mutableListOf<String>()
        for (harness in AgentHarness.all) for ((name, files) in skills) runCatching {
            val dir = File(root, "${harness.skills}/$name")
            // A folder of that name without DroidDeck's mark is the user's own skill: keep it.
            if (dir.exists() && !File(dir, SKILL_MARK).exists()) return@runCatching
            dir.mkdirs()
            // Marked before copying, so a copy that fails part way is retried next turn, not taken for the user's.
            File(dir, SKILL_MARK).writeText("Installed by DroidDeck and replaced on every turn. Delete this file to keep your own edits.\n")
            for (file in files) open("$name/$file").use { replaceFile(it, File(dir, file), executable = false) }
        }.onFailure {
            android.util.Log.w("AgentSetup", "could not install skill $name for ${harness.name}", it)
            failed += "skill $name"
        }
        return failed
    }

    /** Marks a skill folder as DroidDeck's, so it may be replaced; one without it belongs to the user. */
    internal const val SKILL_MARK = ".droiddeck"

    /**
     * Where [file] really is when it is a symlink, as the guest sees it: an absolute target is a
     * userland path, so it is looked up under [root]. A dotfiles link keeps working that way.
     */
    internal fun guestTarget(root: File, file: File): File {
        var current = file
        repeat(8) {
            val path = current.toPath()
            if (!java.nio.file.Files.isSymbolicLink(path)) return current
            val target = java.nio.file.Files.readSymbolicLink(path).toString()
            current = if (target.startsWith("/")) File(root, target.removePrefix("/")) else File(current.parentFile, target)
        }
        return current
    }

    internal const val BLOCK_BEGIN = "<!-- BEGIN DroidDeck: replaced on every turn. Write your own rules outside this block. -->"
    internal const val BLOCK_END = "<!-- END DroidDeck -->"

    /**
     * Puts DroidDeck's [rules] in a marked block of every harness's global instructions file,
     * keeping whatever the user wrote around it. Returns the files that could not be written.
     */
    internal fun installInstructions(root: File, rules: String): List<String> {
        val failed = mutableListOf<String>()
        for (harness in AgentHarness.all) runCatching {
            val file = guestTarget(root, File(root, harness.instructions)).apply { parentFile?.mkdirs() }
            val existing = if (file.exists()) file.readText() else null
            val merged = withBlock(existing, rules)
            if (merged != existing) replaceFile(merged.byteInputStream(), file, executable = false)
        }.onFailure {
            android.util.Log.w("AgentSetup", "could not write ${harness.instructions}", it)
            failed += harness.instructions.substringAfterLast("root/")
        }
        return failed
    }

    /** [existing] with DroidDeck's block set to [rules]: replaced in place, or put first when there is none yet. */
    internal fun withBlock(existing: String?, rules: String): String {
        val block = "$BLOCK_BEGIN\n${rules.trim()}\n$BLOCK_END\n"
        if (existing.isNullOrBlank()) return block
        val start = existing.indexOf(BLOCK_BEGIN)
        val end = existing.indexOf(BLOCK_END, start.coerceAtLeast(0))
        if (start < 0 || end < 0) return "$block\n$existing"
        val after = existing.substring(end + BLOCK_END.length).removePrefix("\n")
        return existing.substring(0, start) + block + after
    }

    /** Older tools/agent/setup pinned the adb port in .bashrc, which overrides the live port DroidDeck passes. */
    internal fun unpinAdbSerial(bashrc: File) {
        val text = runCatching { bashrc.readText() }.getOrNull() ?: return
        val fixed = text.replace("ADB_SERIAL=127.0.0.1:5555 ", "ADB_SERIAL=\"\${ADB_SERIAL:-127.0.0.1:5555}\" ")
        if (fixed != text) runCatching { bashrc.writeText(fixed) }
    }

    /**
     * Written beside [target] and renamed over it, so a symlink left there by a hand-made setup is
     * replaced rather than followed: its absolute target is a userland path the app cannot reach,
     * and the failed write stopped every helper after it, the droiddeckctl guide included.
     */
    private fun copyAsset(app: Context, asset: String, target: File) {
        app.assets.open(asset).use { replaceFile(it, target) }
    }

    /** Replaces [target], or the symlink at it, with [input]. */
    internal fun replaceFile(input: java.io.InputStream, target: File, executable: Boolean = true) {
        // A unique name, since an agent turn and a setup step can install at the same time.
        val staged = File.createTempFile(".${target.name}.", ".part", target.parentFile)
        staged.outputStream().use { input.copyTo(it) }
        if (executable) staged.setExecutable(true, false)
        if (!staged.renameTo(target)) {
            staged.delete()
            throw java.io.IOException("could not replace $target")
        }
    }
}
