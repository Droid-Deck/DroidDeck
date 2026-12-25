package com.droiddeck.launcher.files

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import java.io.File
import java.nio.file.Files
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class FileTasksTest {
    @get:Rule val tmp = TemporaryFolder()
    private val context: Context get() = ApplicationProvider.getApplicationContext()
    private lateinit var from: File
    private lateinit var to: File

    @Before fun folders() {
        from = tmp.newFolder("from")
        to = tmp.newFolder("to")
    }

    /** Runs [spec] to its end, giving each question to [answer]. */
    private fun run(spec: TaskSpec, answer: (TaskQuestion, Long) -> Unit = { q, _ -> error("asked $q") }): TaskView {
        val id = FileTasks.submit(context, spec)
        val end = System.nanoTime() + 20_000_000_000L
        var last: TaskQuestion? = null
        while (System.nanoTime() < end) {
            val view = FileTasks.view(id) ?: error("gone")
            if (view.state.over) return view
            val question = view.question
            if (question != null && question !== last) answer(question, id)
            last = question
            Thread.sleep(5)
        }
        error("task did not finish: " + FileTasks.view(id))
    }

    private fun file(dir: File, name: String, text: String = name) = File(dir, name).apply { parentFile!!.mkdirs(); writeText(text) }

    @Test fun movingTakesTheWholeTreeAndCanBeUndone() {
        file(from, "save/slot1/a.sav", "one")
        val done = run(TaskSpec.into(listOf(File(from, "save")), to, move = true))
        assertEquals(done.failures.toString(), TaskState.DONE, done.state)
        assertEquals("one", File(to, "save/slot1/a.sav").readText())
        assertFalse(File(from, "save").exists())
        assertEquals(TaskState.DONE, run(done.undo!!).state)
        assertEquals("one", File(from, "save/slot1/a.sav").readText())
    }

    @Test fun oneAnswerCanSettleEveryConflict() {
        for (name in listOf("a", "b", "c")) { file(from, name, "new $name"); file(to, name, "old $name") }
        var asked = 0
        run(TaskSpec.into(from.listFiles()!!.toList(), to, move = false)) { _, id -> asked++; FileTasks.resolve(id, ConflictChoice.KEEP_BOTH, true) }
        assertEquals(1, asked)
        assertEquals("old a", File(to, "a").readText())
        assertEquals("new a", File(to, "a (1)").readText())
        assertEquals(6, to.list()!!.size)
    }

    @Test fun skippingAMoveKeepsTheSource() {
        file(from, "a", "new")
        file(to, "a", "old")
        run(TaskSpec.into(listOf(File(from, "a")), to, move = true)) { _, id -> FileTasks.resolve(id, ConflictChoice.SKIP, false) }
        assertEquals("new", File(from, "a").readText())
        assertEquals("old", File(to, "a").readText())
    }

    @Test fun newerOnlyReplacesWhatIsOlder() {
        file(from, "a", "new").setLastModified(1_700_000_000_000)
        file(to, "a", "old").setLastModified(1_000_000_000_000)
        file(from, "b", "new").setLastModified(1_000_000_000_000)
        file(to, "b", "old").setLastModified(1_700_000_000_000)
        run(TaskSpec.into(listOf(File(from, "a"), File(from, "b")), to, move = false)) { _, id -> FileTasks.resolve(id, ConflictChoice.NEWER, true) }
        assertEquals("new", File(to, "a").readText())
        assertEquals("old", File(to, "b").readText())
    }

    @Test fun cancellingAtAConflictLeavesBothSidesWhole() {
        file(from, "a", "new")
        file(to, "a", "old")
        val end = run(TaskSpec.into(listOf(File(from, "a")), to, move = true)) { _, id -> FileTasks.cancel(id) }
        assertEquals(TaskState.CANCELLED, end.state)
        assertEquals("new", File(from, "a").readText())
        assertEquals("old", File(to, "a").readText())
        assertEquals(listOf("a"), to.list()!!.toList())
    }

    @Test fun aFolderCannotGoIntoItself() {
        file(from, "in/a")
        val end = run(TaskSpec.into(listOf(from), File(from, "in"), move = true))
        assertEquals(TaskState.FAILED, end.state)
        assertTrue(File(from, "in/a").isFile)
    }

    @Test fun copyingNextToItselfMakesASecondOne() {
        file(from, "a.tar.gz", "x")
        run(TaskSpec.into(listOf(File(from, "a.tar.gz")), from, move = false))
        assertEquals("x", File(from, "a (1).tar.gz").readText())
    }

    @Test fun namesCanTradePlaces() {
        file(from, "1", "one")
        file(from, "2", "two")
        val end = run(TaskSpec.Rename(listOf(File(from, "1") to File(from, "2"), File(from, "2") to File(from, "1"))))
        assertEquals(end.failures.toString(), TaskState.DONE, end.state)
        assertEquals("two", File(from, "1").readText())
        assertEquals("one", File(from, "2").readText())
    }

    @Test fun namesCanShiftAlong() {
        for (n in 0..3) file(from, "$n", "was $n")
        val end = run(TaskSpec.Rename((0..3).map { File(from, "$it") to File(from, "${it + 1}") }))
        assertEquals(end.failures.toString(), TaskState.DONE, end.state)
        assertEquals((1..4).map { "$it" }, from.list()!!.sorted())
        for (n in 0..3) assertEquals("was $n", File(from, "${n + 1}").readText())
        run(end.undo!!)
        assertEquals((0..3).map { "was $it" }, (0..3).map { File(from, "$it").readText() })
    }

    @Test fun cancellingARenamePutsEveryNameBack() {
        val count = 6
        for (n in 0 until count) file(from, "$n", "was $n")
        lateinit var task: FileTask
        // Its name is read once while the names are checked and once more when its turn comes.
        val third = object : File(from, "4") {
            var read = 0
            override fun getName(): String = super.getName().also { if (++read == 2) task.cancel() }
        }
        task = FileTask(context, 900_001, TaskSpec.Rename((0 until count).map { File(from, "$it") to if (it == 3) third else File(from, "${it + 1}") }), {}, {})
        task.run()
        assertEquals(2, third.read)
        assertEquals(TaskState.CANCELLED, task.view().state)
        assertEquals(emptyList<TaskFailure>(), task.view().failures)
        assertNull(task.view().undo)
        assertEquals(count, from.list()!!.size)
        for (n in 0 until count) assertEquals("was $n", File(from, "$n").readText())
    }

    @Test fun aFolderThatCannotComeBackIsReported() {
        val taken = file(from, "saves", "mine")
        val end = run(TaskSpec.Transfer(emptyList(), true, listOf(taken)))
        assertEquals(TaskState.FAILED, end.state)
        assertEquals(FileFault.EXISTS, end.failures.single().fault)
    }

    @Test fun stoppingAnImportCanStillUndoWhatCameIn() {
        val uris = listOf("one", "two").map { android.net.Uri.parse("content://com.example.files/$it") }
        lateinit var task: FileTask
        val resolver = org.robolectric.Shadows.shadowOf(context.contentResolver)
        resolver.registerInputStream(uris[0], "1".byteInputStream())
        resolver.registerInputStreamSupplier(uris[1]) { task.cancel(); "2".byteInputStream() }
        task = FileTask(context, 900_002, TaskSpec.Import(uris, to), {}, {})
        task.run()
        assertEquals(TaskState.CANCELLED, task.view().state)
        val kept = to.listFiles()!!.single()
        assertEquals("1", kept.readText())
        assertEquals(listOf(kept), (task.view().undo as TaskSpec.Trash).files)
    }

    @Test fun aCopyNeverReplacesWhatCameMeanwhile() {
        val source = file(from, "a.txt", "copy")
        val target = File(to, "a.txt")
        var placed = false
        val mover = FileTransfer(object : ArchiveHost {
            override fun checkpoint() { if (placed && !target.exists()) target.writeText("upload") }
            override fun onItem(name: String) = Unit
            override fun onBytes(count: Long) = Unit
            override fun place(target: File, size: Long, modified: Long) = target.also { placed = true }
            override fun skipped(path: String, why: FileFault) = Unit
        }, { path, error -> throw AssertionError(path, error) }, {})
        val copy = mover.copy(source, target)
        assertEquals("upload", target.readText())
        assertEquals("a (1).txt", copy?.name)
        assertEquals("copy", copy?.readText())
        assertEquals(listOf(source to copy), mover.landed)
    }

    @Test fun anUndoLeavesWhatTookTheNameSince() {
        for (move in listOf(false, true)) {
            val source = file(from, "a-$move", "mine")
            val done = run(TaskSpec.into(listOf(source), to, move))
            val copy = File(to, "a-$move")
            assertTrue(copy.delete())
            copy.writeText("something else")
            val end = run(done.undo!!)
            assertEquals(TaskState.FAILED, end.state)
            assertEquals(FileFault.CHANGED, end.failures.single().fault)
            assertEquals("something else", copy.readText())
            assertEquals(!move, source.exists())
        }
    }

    @Test fun undoingARenameLeavesWhatTookTheNameSince() {
        file(from, "old", "mine")
        val done = run(TaskSpec.Rename(listOf(File(from, "old") to File(from, "new"))))
        File(from, "new").apply { delete(); writeText("something else") }
        assertEquals(FileFault.CHANGED, run(done.undo!!).failures.single().fault)
        assertEquals("something else", File(from, "new").readText())
    }

    @Test fun aMoveKeepsTheOriginalWhenItsCopyWasReplaced() {
        for (replaced in listOf(false, true)) {
            val source = file(from, "$replaced", "mine").apply { setLastModified(1_700_000_000_000) }
            val copy = File(to, "$replaced")
            val failures = ArrayList<String>()
            val mover = FileTransfer(object : ArchiveHost {
                override fun checkpoint() = Unit
                override fun onItem(name: String) = Unit
                override fun onBytes(count: Long) = Unit
                override fun place(target: File, size: Long, modified: Long) = target
                override fun skipped(path: String, why: FileFault) = Unit
            }, { path, _ -> failures += path }, {}, { true })
            mover.copyToMove(source, copy)
            // The same size and date, but not the same file.
            if (replaced) {
                val other = file(to, "other", "his!").apply { setLastModified(copy.lastModified()) }
                Files.move(other.toPath(), copy.toPath(), java.nio.file.StandardCopyOption.REPLACE_EXISTING)
            }
            mover.settle()
            assertEquals(replaced, source.exists())
            assertEquals(if (replaced) listOf(source.path) else emptyList(), failures)
        }
    }

    @Test fun unpackingIntoAFolderCanBeUndoneWithoutWhatWasThere() {
        // Undo needs a place that has a trash.
        val to = File(context.filesDir, "unpacked").apply { mkdirs() }
        val archive = zip("save/new" to "n", "save/deep/a" to "a", "top" to "t")
        file(to, "save/old", "o")
        val done = run(TaskSpec.Extract(archive, to))
        assertEquals(done.failures.toString(), TaskState.DONE, done.state)
        val undone = run(done.undo!!)
        assertEquals(undone.failures.toString(), TaskState.DONE, undone.state)
        assertEquals(listOf("save"), to.list()!!.toList())
        assertEquals(listOf("old"), File(to, "save").list()!!.toList())
    }

    @Test fun stoppingAnUnpackCanStillUndoWhatCameOut() {
        val archive = zip("one" to "1", "two" to "2", "three" to "3")
        file(to, "two", "mine")
        val end = run(TaskSpec.Extract(archive, to)) { _, id -> FileTasks.cancel(id) }
        assertEquals(TaskState.CANCELLED, end.state)
        assertEquals(listOf(File(to, "one")), (end.undo as TaskSpec.Trash).files)
        assertEquals("mine", File(to, "two").readText())
    }

    @Test fun anImportNeverReplacesWhatCameWhileItOpened() {
        val uri = android.net.Uri.parse("content://com.example.files/late")
        org.robolectric.Shadows.shadowOf(context.contentResolver).registerInputStreamSupplier(uri) {
            to.listFiles()!!.ifEmpty { arrayOf(file(to, SharedFiles.describe(context, uri).name, "mine")) }
            "came in".byteInputStream()
        }
        val task = FileTask(context, 900_003, TaskSpec.Import(listOf(uri), to), {}, {})
        task.run()
        assertEquals(task.view().failures.toString(), TaskState.DONE, task.view().state)
        assertEquals(setOf("mine", "came in"), to.listFiles()!!.map { it.readText() }.toSet())
    }

    private fun zip(vararg entries: Pair<String, String>) = File(tmp.root, "made.zip").also { archive ->
        java.util.zip.ZipOutputStream(archive.outputStream()).use { out ->
            for ((name, text) in entries) { out.putNextEntry(java.util.zip.ZipEntry(name)); out.write(text.toByteArray()); out.closeEntry() }
        }
    }

    @Test fun aProtectedCopyIsWholeAndNeverReplacesAnything() {
        file(from, "save/deep/it's a", "one")
        file(from, "save/.b", "two")
        val holder = File(to, "hold")
        val item = File(holder, "item")
        assertEquals(0, script(ProtectedFiles.copy(File(from, "save"), item)))
        file(to, "save/theirs", "mine")
        assertTrue(script(ProtectedFiles.commit(item, File(to, "save"), held = true)) != 0)
        assertEquals(listOf("theirs"), File(to, "save").list()!!.toList())
        assertEquals(0, script(ProtectedFiles.commit(item, File(to, "save (1)"), held = true)))
        assertEquals("one", File(to, "save (1)/deep/it's a").readText())
        assertEquals("two", File(to, "save (1)/.b").readText())
        assertFalse(holder.exists())

        val single = file(from, "x", "new")
        file(to, "x", "mine")
        assertTrue(script(ProtectedFiles.commit(single, File(to, "x"))) != 0)
        assertEquals("mine", File(to, "x").readText())
        assertEquals(0, script(ProtectedFiles.commit(single, File(to, "y"))))
        assertEquals("new", File(to, "y").readText())
        assertFalse(single.exists())
    }

    /** From a file, because Windows takes the quotes out of an argument. */
    private fun script(text: String): Int = shell(from, file(tmp.root, "script", text).invariantSeparatorsPath)

    @Test fun onlyOneAppsFoldersAreRenamedInPlace() {
        val base = "/storage/emulated/0/Android"
        fun same(a: String, b: String) = ProtectedFiles.sameApp(File(a), File(b))
        // Java on Windows puts a drive in front of these.
        org.junit.Assume.assumeTrue(File(base).absolutePath == base)
        assertTrue(same("$base/data/com.a/files/x", "$base/data/com.a/x"))
        assertFalse(same("$base/data/com.a/x", "$base/data/com.b/x"))
        assertFalse(same("$base/data/com.a/x", "$base/obb/com.a/x"))
        assertFalse(same("$base/data/com.a/x", "/storage/1234-5678/Android/data/com.a/x"))
        assertFalse(same("$base/data/com.a/x", "/storage/emulated/0/Download/x"))
    }

    /** Starts the runner on a command that has a child, and gives back the runner and the child's process id. */
    private fun startRunner(dir: File, before: String = "", child: String = "sleep 60"): Pair<Process, String> {
        org.junit.Assume.assumeTrue("needs setsid", runCatching { ProcessBuilder("setsid", "true").start().waitFor() }.getOrNull() == 0)
        file(dir, "go", before + ProtectedFiles.RUNNER)
        file(dir, "run", "($child; echo late >late) &\necho \$! >child\nwait\n")
        file(dir, "keep")
        file(dir, "alive")
        val process = ProcessBuilder("sh", "go").directory(dir).start()
        until { File(dir, "child").exists() && File(dir, "child").readText().isNotBlank() }
        return process to File(dir, "child").readText().trim()
    }

    private fun until(done: () -> Boolean) {
        val end = System.nanoTime() + 15_000_000_000L
        while (!done()) {
            assertTrue("took too long", System.nanoTime() < end)
            Thread.sleep(20)
        }
    }

    private fun alive(process: String) = shell(from, "-c", "kill -0 $process") == 0

    @Test fun stoppingProtectedWorkEndsEveryProcessBeforeItIsDone() {
        val dir = tmp.newFolder("stopped")
        val (_, child) = startRunner(dir)
        assertTrue(alive(child))
        assertTrue(File(dir, "keep").delete())
        until { !File(dir, "alive").exists() }
        assertFalse(alive(child))
        assertTrue(File(dir, "done").readText().trim() != "0")
    }

    @Test fun protectedWorkEndsWhereNoSignalCanReachIt() {
        val dir = tmp.newFolder("unwritable")
        val (_, child) = startRunner(dir, "touch() { [ ! -e fixed ] && command touch \"\$@\"; }\n")
        assertTrue(alive(child))
        file(dir, "fixed")
        until { !alive(child) }
        assertTrue(File(dir, "keep").exists())
    }

    @Test fun protectedWorkIsNotOverWhileAProcessRefusesToStop() {
        val dir = tmp.newFolder("stubborn")
        val (_, child) = startRunner(dir, "touch() { [ ! -e fixed ] && command touch \"\$@\"; }\n", "trap '' TERM; while :; do sleep 0.2; done")
        file(dir, "fixed")
        until { !File(dir, "alive").exists() }
        assertFalse(alive(child))
        assertTrue(File(dir, "keep").exists())
    }

    @Test fun protectedWorkEndsWhenTheAppIsGone() {
        val dir = tmp.newFolder("abandoned")
        val (_, child) = startRunner(dir, "sleep() { command sleep 0.05; }\n")
        until { !File(dir, "alive").exists() }
        assertFalse(alive(child))
        assertTrue(File(dir, "keep").exists())
    }

    @Test fun whatAKilledAppLeftIsSweptUpUnlessItStillRuns() {
        val home = tmp.newFolder("left")
        file(home, "stage/in/a")
        file(home, "old/beat").setLastModified(1_700_000_000_000)
        file(home, "busy/beat")
        file(home, OpenedCopies.HOME + "/x/a")
        ProtectedFiles.sweep(home)
        assertEquals(setOf("busy", OpenedCopies.HOME), home.list()!!.toSet())
    }

    @Test fun cancellingWhileAProtectedCopyRunsLeavesTheOriginalAndNothingElse() {
        org.junit.Assume.assumeTrue("needs setsid", runCatching { ProcessBuilder("setsid", "true").start().waitFor() }.getOrNull() == 0)
        val kept = file(from, "save/a", "a")
        val home = tmp.newFolder("home")
        val halfway = File(tmp.root, "halfway")
        // Stuck in the middle of a file, with part of it written.
        val slow = "cp() { for d; do :; done; mkdir \"\$d\"; { echo half; : >'${halfway.path}'; sleep 60; echo rest; } >\"\$d/a\"; }\n"
        val shell = ProtectedFiles.Shell { script, cancelled ->
            ProtectedFiles.run(home, if ("cp -R" in script) slow + script else script, cancelled) { ProcessBuilder("sh", "go").directory(it).start() }
        }
        val started = System.nanoTime()
        val end = runCatching { ProtectedFiles.transfer(shell, { true }, tmp.newFolder(), File(from, "save"), File(to, "save"), true, { halfway.exists() }) }
        assertTrue(end.exceptionOrNull().toString(), end.exceptionOrNull() is java.util.concurrent.CancellationException)
        assertTrue("waited for the copy", System.nanoTime() - started < 30_000_000_000L)
        assertEquals("a", kept.readText())
        assertEquals(emptyList<String>(), to.list()!!.toList())
        assertEquals(emptyList<String>(), home.list()!!.toList())
    }

    @Test fun protectedWorkEndsWithItsRunner() {
        val dir = tmp.newFolder("orphan")
        val (runner, child) = startRunner(dir)
        runner.destroyForcibly().waitFor()
        until { !alive(child) && !File(dir, "alive").exists() }
        val beat = File(dir, "beat").lastModified()
        Thread.sleep(1200)
        assertEquals(beat, File(dir, "beat").lastModified())
        assertFalse(File(dir, "done").exists())
    }

    private fun shell(dir: File, vararg command: String): Int {
        val process = runCatching { ProcessBuilder("sh", *command).directory(dir).redirectErrorStream(true).start() }.getOrNull()
        org.junit.Assume.assumeTrue("no shell here", process != null)
        process!!.inputStream.readBytes()
        return process.waitFor()
    }

    @Test fun aNewProtectedFileNeverReplacesOne() {
        val there = file(from, "it's here", "mine")
        fun make(file: File) = shell(from, "-c", ProtectedFiles.newFile(file.invariantSeparatorsPath))
        assertEquals(0, make(File(from, "new")))
        assertEquals(0L, File(from, "new").length())
        assertTrue(make(there) != 0)
        assertEquals("mine", there.readText())
        val link = File(from, "link")
        org.junit.Assume.assumeTrue(runCatching { Files.createSymbolicLink(link.toPath(), File(from, "nowhere").toPath()) }.isSuccess)
        assertTrue(make(link) != 0)
        assertFalse(File(from, "nowhere").exists())
    }

    @Test fun protectedWorkRunsOnceAndNotAfterAStop() {
        for (stopped in listOf(true, false)) {
            val dir = tmp.newFolder("run-$stopped")
            file(dir, "go", ProtectedFiles.RUNNER)
            file(dir, "run", "echo ran >>log\nexit 3\n")
            org.junit.Assume.assumeTrue("needs setsid", stopped || runCatching { ProcessBuilder("setsid", "true").start().waitFor() }.getOrNull() == 0)
            file(dir, "alive")
            if (!stopped) file(dir, "keep")
            repeat(2) { shell(dir, "go") }
            assertFalse(File(dir, "alive").exists())
            assertEquals(if (stopped) null else "3", File(dir, "done").takeIf { it.exists() }?.readText()?.trim())
            assertEquals(!stopped, File(dir, "log").exists())
            if (!stopped) assertEquals("ran", File(dir, "log").readText().trim())
        }
    }

    @Test fun aNameThatCannotBeTakenLeavesTheOthersWhole() {
        for (n in 0..1) file(from, "$n", "was $n")
        file(from, "taken", "mine")
        val end = run(TaskSpec.Rename(listOf(File(from, "0") to File(from, "1"), File(from, "1") to File(from, "taken"))))
        assertEquals(TaskState.FAILED, end.state)
        assertEquals("mine", File(from, "taken").readText())
        assertEquals("was 0", File(from, "0").readText())
        assertEquals("was 1", File(from, "1").readText())
        assertEquals(3, from.list()!!.size)
    }

    @Test fun undoingAMergeTakesOnlyWhatCameIn() {
        file(from, "saves/new", "n")
        file(from, "saves/deep/a", "a")
        file(to, "saves/old", "o")
        val done = run(TaskSpec.into(listOf(File(from, "saves")), to, move = true))
        assertEquals(setOf("new", "deep", "old"), File(to, "saves").list()!!.toSet())
        assertFalse(File(from, "saves").exists())
        assertEquals(TaskState.DONE, run(done.undo!!).state)
        assertEquals(listOf("old"), File(to, "saves").list()!!.toList())
        assertEquals("n", File(from, "saves/new").readText())
        assertEquals("a", File(from, "saves/deep/a").readText())
    }

    @Test fun undoingAMergeBringsBackAnEmptyFolder() {
        File(from, "saves").mkdir()
        file(to, "saves/old", "o")
        val done = run(TaskSpec.into(listOf(File(from, "saves")), to, move = true))
        assertFalse(File(from, "saves").exists())
        assertEquals(TaskState.DONE, run(done.undo!!).state)
        assertTrue(File(from, "saves").isDirectory)
        assertEquals("o", File(to, "saves/old").readText())
    }

    @Test fun undoingACopyIntoAFolderKeepsWhatWasThere() {
        file(from, "saves/new", "n")
        file(to, "saves/old", "o")
        val done = run(TaskSpec.into(listOf(File(from, "saves")), to, move = false))
        assertEquals(listOf(File(to, "saves/new")), (done.undo as TaskSpec.Trash).files)
    }

    @Test fun twoFilesOfOneNameAreNotOne() {
        file(from, "a/x", "first")
        file(from, "b/x", "other")
        var asked = 0
        run(TaskSpec.into(listOf(File(from, "a/x"), File(from, "b/x")), to, move = true)) { _, id -> asked++; FileTasks.resolve(id, ConflictChoice.KEEP_BOTH, false) }
        assertEquals(1, asked)
        assertEquals("first", File(to, "x").readText())
        assertEquals("other", File(to, "x (1)").readText())
    }

    @Test fun aFolderNeverReplacesAFile() {
        file(from, "x", "new")
        file(from, "save/a", "a")
        file(to, "x", "old")
        file(to, "save", "a file")
        val asked = ArrayList<Boolean>()
        run(TaskSpec.into(listOf(File(from, "x"), File(from, "save")), to, move = true)) { question, id ->
            asked += (question as TaskQuestion.Conflict).replaceable
            FileTasks.resolve(id, if (question.replaceable) ConflictChoice.OVERWRITE else ConflictChoice.KEEP_BOTH, true)
        }
        assertEquals(listOf(true, false), asked)
        assertEquals("new", File(to, "x").readText())
        assertEquals("a file", File(to, "save").readText())
        assertEquals("a", File(to, "save (1)/a").readText())
    }

    @Test fun anEmptyArchiveStillMakesItsFolder() {
        val archive = File(tmp.root, "empty.zip")
        java.util.zip.ZipOutputStream(archive.outputStream()).close()
        val end = run(TaskSpec.Extract(archive, File(to, "empty")))
        assertEquals(end.failures.toString(), TaskState.DONE, end.state)
        assertTrue(File(to, "empty").isDirectory)
    }

    @Test fun trashOnlyGivesBackToItsOwnVolume() {
        val bin = File(from, FileTrash.FOLDER)
        val item = FileTrash.put(file(from, "a", "x"), listOf(bin), now = 5)
        val record = item.slot.listFiles()!!.single { it.isFile }
        record.writeText(org.json.JSONObject().put("path", File(to, "planted").path).put("at", 5).toString())
        val restored = FileTrash.restore(FileTrash.list(listOf(bin)).single())
        assertEquals(File(from, "a"), restored)
        assertFalse(File(to, "planted").exists())
    }

    @Test fun deletingALinkLeavesWhatItPointsTo() {
        val kept = file(to, "kept/a", "safe").parentFile!!
        val link = File(from, "link")
        org.junit.Assume.assumeTrue(runCatching { Files.createSymbolicLink(link.toPath(), kept.toPath()) }.isSuccess)
        run(TaskSpec.Delete(listOf(from)))
        assertFalse(from.exists())
        assertEquals("safe", File(kept, "a").readText())
    }

    @Test fun aLockedArchiveAsksAndThenOpens() {
        file(from, "a", "secret")
        val archive = File(tmp.root, "locked.zip")
        assertEquals(TaskState.DONE, run(TaskSpec.Compress(listOf(File(from, "a")), archive, PackFormat.ZIP, PackLevel.NORMAL, "pw")).state)
        val asked = ArrayList<Boolean>()
        val end = run(TaskSpec.Extract(archive, to)) { question, id ->
            asked += (question as TaskQuestion.Password).wrong
            FileTasks.password(id, if (asked.size == 1) "no" else "pw")
        }
        assertEquals(TaskState.DONE, end.state)
        assertEquals(listOf(false, true), asked)
        assertEquals("secret", File(to, "a").readText())
    }

    @Test fun trashGivesBackWhatItTook() {
        val bin = File(from, FileTrash.FOLDER)
        val item = FileTrash.put(file(from, "deep/a.txt", "x"), listOf(bin, File(to, FileTrash.FOLDER)), now = 5)
        assertFalse(File(from, "deep/a.txt").exists())
        assertEquals(item, FileTrash.list(listOf(bin)).single())
        file(from, "deep/a.txt", "newer")
        val restored = FileTrash.restore(item)
        assertEquals("a (1).txt", restored.name)
        assertEquals("x", restored.readText())
        assertTrue(FileTrash.list(listOf(bin)).isEmpty())
    }

    @Test fun trashEmptiesItselfAfterAMonth() {
        val bin = File(from, FileTrash.FOLDER)
        val day = 86_400_000L
        FileTrash.put(file(from, "old"), listOf(bin), now = day)
        FileTrash.put(file(from, "new"), listOf(bin), now = 20 * day)
        assertEquals(1, FileTrash.purgeOld(listOf(bin), now = 40 * day))
        assertEquals("new", FileTrash.list(listOf(bin)).single().file.name)
    }

    @Test fun nothingIsTrashedWhereNoBinCanTakeIt() {
        val lone = file(from, "a")
        val fault = runCatching { FileTrash.put(lone, listOf(File(to, FileTrash.FOLDER))) }.exceptionOrNull()
        assertEquals(FileFault.NO_TRASH, (fault as FileFaultException).fault)
        assertTrue(lone.isFile)
    }

    @Test fun failuresNameTheFile() {
        val end = run(TaskSpec.into(listOf(File(from, "absent")), to, move = false))
        assertEquals(TaskState.FAILED, end.state)
        assertEquals(FileFault.MISSING, end.failures.single().fault)
        assertNull(end.undo)
    }

    /** Undo needs a place that has a trash. */
    private fun place(name: String) = File(context.filesDir, name).apply { deleteRecursively(); mkdirs() }

    @Test fun anUndoLeavesAFolderThatSomethingCameInto() {
        val to = place("grown")
        file(from, "D/a", "a")
        file(from, "D/in/b", "b")
        val archive = zip("Z/a" to "a", "Z/in/b" to "b")
        for ((spec, name) in listOf(TaskSpec.into(listOf(File(from, "D")), to, false) to "D", TaskSpec.Extract(archive, to) to "Z")) {
            val undo = run(spec).undo!!
            val late = file(to, "$name/in/late", "mine")
            assertEquals(FileFault.CHANGED, run(undo).failures.single().fault)
            assertEquals("mine", late.readText())
            assertEquals("a", File(to, "$name/a").readText())
            assertTrue(late.delete())
            val end = run(undo)
            assertEquals(end.failures.toString(), TaskState.DONE, end.state)
            assertFalse(File(to, name).exists())
        }
    }

    @Test fun aFolderOnACardIsToldByWhatIsInIt() {
        fun card(dir: File) = object : File(dir.path) { override fun getAbsolutePath() = "/storage/1234-5678/x" }
        val dir = File(to, "x").apply { mkdir() }
        file(dir, "a", "a")
        val mark = FileMark.of(dir)!!.copy(id = "from before the card was read again").renamed(card(dir))
        assertTrue(mark.holds(card(dir)))
        assertTrue(dir.deleteRecursively())
        file(dir, "b", "b")
        assertFalse(mark.holds(card(dir)))
    }

    @Test fun aFileOnACardIsToldByWhatIsInIt() {
        fun card(dir: File) = object : File(dir.path) { override fun getAbsolutePath() = "/storage/1234-5678/x" }
        val dir = File(to, "x").apply { mkdir() }
        val inside = file(dir, "a", "mine").apply { setLastModified(1_700_000_000_000) }
        val folder = FileMark.whole(card(dir))!!
        val alone = FileMark.of(card(inside))!!
        assertTrue(folder.holds(card(dir)) && alone.holds(card(inside)))
        inside.writeText("his!")
        inside.setLastModified(1_700_000_000_000)
        assertFalse(folder.holds(card(dir)))
        assertFalse(alone.holds(card(inside)))
    }

    @Test fun aFolderThatCannotBeReadMatchesNothing() {
        val shut = object : File(to.path) {
            override fun getAbsolutePath() = "/storage/1234-5678/x"
            override fun listFiles(): Array<File>? = null
        }
        assertFalse(FileMark.whole(shut)!!.holds(to))
        assertFalse(FileMark.of(to)!!.renamed(shut).holds(to))
    }

    @Test fun aForgedListingCannotNameTheParent() {
        assertNull(ProtectedFiles.parse(from, "directory|4096|0|.."))
        assertNull(ProtectedFiles.parse(from, "directory|4096|0|./a/../../b"))
        assertEquals(File(from, "a..b"), ProtectedFiles.parse(from, "directory|4096|0|./a..b")!!.file)
    }

    @Test fun aFolderAndWhatIsInItCanBeRenamedTogether() {
        file(from, "a/a.txt", "x")
        file(from, "a/sub/s.txt", "s")
        val items = listOf("a" to "a 01", "a/a.txt" to "a/b.txt", "a/sub" to "a/top", "a/sub/s.txt" to "a/sub/t.txt")
        val done = run(TaskSpec.Rename(items.map { (old, new) -> File(from, old) to File(from, new) }))
        assertEquals(done.failures.toString(), TaskState.DONE, done.state)
        assertEquals("x", File(from, "a 01/b.txt").readText())
        assertEquals("s", File(from, "a 01/top/t.txt").readText())
        assertTrue(done.results.all { it.exists() })
        val back = run(done.undo!!)
        assertEquals(back.failures.toString(), TaskState.DONE, back.state)
        assertEquals(listOf("a"), from.list()!!.toList())
        assertEquals("x", File(from, "a/a.txt").readText())
        assertEquals("s", File(from, "a/sub/s.txt").readText())
    }

    @Test fun cancellingARenamePutsBackWhatIsInARenamedFolder() {
        file(from, "a/a.txt", "x")
        file(from, "z", "z")
        file(from, "w", "w")
        lateinit var task: FileTask
        val last = object : File(from, "y") {
            var read = 0
            override fun getName(): String = super.getName().also { if (++read == 2) task.cancel() }
        }
        task = FileTask(context, 900_011, TaskSpec.Rename(listOf(File(from, "a") to File(from, "b"), File(from, "z") to last, File(from, "w") to File(from, "v"), File(from, "a/a.txt") to File(from, "a/b.txt"))), {}, {})
        task.run()
        assertEquals(TaskState.CANCELLED, task.view().state)
        assertEquals(emptyList<TaskFailure>(), task.view().failures)
        assertEquals(setOf("a", "w", "z"), from.list()!!.toSet())
        assertEquals("x", File(from, "a/a.txt").readText())
    }

    private open class Mover(force: (File) -> Boolean = FileTransfer::onDisk) : ArchiveHost {
        val failures = ArrayList<String>()
        val mover = FileTransfer(this, { path, _ -> failures += path }, {}, force)
        override fun checkpoint() = Unit
        override fun onItem(name: String) = Unit
        override fun onBytes(count: Long) = Unit
        override fun place(target: File, size: Long, modified: Long) = target
        override fun skipped(path: String, why: FileFault) = Unit
    }

    /** Another file of the same size and date takes the name of [file]. */
    private fun swap(file: File, text: String = "his!") {
        val other = File(file.parentFile, "other").apply { writeText(text); setLastModified(file.lastModified()) }
        Files.move(other.toPath(), file.toPath(), java.nio.file.StandardCopyOption.REPLACE_EXISTING)
    }

    @Test fun aMoveKeepsTheOriginalOfACopyThatWasWrittenInPlace() {
        for (early in listOf(true, false)) for (old in listOf(true, false)) {
            val source = file(from, "$early $old", "mine")
            if (old) source.setLastModified(1_700_000_000_000)
            val copy = File(to, "$early $old")
            val date = source.lastModified()
            fun write() { copy.writeText("his!"); copy.setLastModified(date) }
            val host = Mover { if (it == copy && !early) write(); true }
            host.mover.copyToMove(source, copy)
            if (early) write()
            host.mover.settle()
            assertEquals("mine", source.readText())
            assertEquals(listOf(source.path), host.failures)
        }
    }

    @Test fun aMergeLeavesAFolderThatWasReplacedSinceItWasMarked() {
        file(from, "in/a", "mine")
        file(to, "in/b", "b")
        val folder = File(from, "in")
        org.junit.Assume.assumeTrue("needs inodes", FileMark.of(folder)!!.id != null)
        var swapped = false
        val late = object : File(folder.path) {
            override fun listFiles(): Array<File>? {
                if (!swapped) { swapped = true; assertTrue(folder.renameTo(File(from, "moved"))); file(from, "in/theirs", "theirs") }
                return super.listFiles()
            }
        }
        val host = Mover()
        assertNull(host.mover.move(late, File(to, "in"), FileMark.whole(folder)))
        assertEquals(listOf(folder.path), host.failures)
        assertEquals("theirs", File(from, "in/theirs").readText())
        assertEquals(listOf("b"), File(to, "in").list()!!.toList())
    }

    @Test fun aNameGivenToRecoverAFileCanBeUndone() {
        for (n in 0..3) file(from, "$n", "was $n")
        val end = run(TaskSpec.Rename((0..2).map { File(from, "$it") to File(from, "${it + 1}") }))
        assertEquals("was 0", File(from, "1").readText())
        assertEquals("was 1", File(from, "1 (1)").readText())
        val back = run(end.undo!!)
        assertEquals(back.failures.toString(), TaskState.DONE, back.state)
        assertEquals((0..3).map { "$it" }, from.list()!!.sorted())
        for (n in 0..3) assertEquals("was $n", File(from, "$n").readText())
    }

    @Test fun aRenameLeavesWhatTookThePlaceOfAParkedFile() {
        file(from, "1", "one")
        file(from, "2", "two")
        var swapped = false
        val late = object : File(from, "1") {
            override fun toPath(): java.nio.file.Path = super.toPath().also {
                val parked = from.listFiles()!!.filter { it.name.startsWith(".droiddeck-rename-") }
                if (!swapped && parked.size == 1 && File(from, "2").exists()) { swapped = true; parked.forEach { swap(it) } }
            }
        }
        val end = run(TaskSpec.Rename(listOf(File(from, "1") to File(from, "2"), File(from, "2") to late)))
        org.junit.Assume.assumeTrue("needs inodes", FileMark.of(from)!!.id != null)
        assertTrue(swapped)
        assertTrue(end.failures.toString(), end.failures.isNotEmpty() && end.failures.all { it.fault == FileFault.CHANGED })
        assertEquals("one", File(from, "2").readText())
        assertFalse(File(from, "1").exists())
        assertEquals("his!", from.listFiles()!!.single { it.name != "2" }.readText())
    }

    @Test fun aMoveKeepsAnOriginalThatIsNotTheOneItCopied() {
        val source = file(from, "a", "mine").apply { setLastModified(1_700_000_000_000) }
        val host = Mover()
        host.mover.copyToMove(source, File(to, "a"))
        swap(source)
        host.mover.settle()
        assertEquals("his!", source.readText())
        assertEquals(listOf(source.path), host.failures)
    }

    @Test fun aMoveKeepsAnotherOriginalWithTheSameContents() {
        val source = file(from, "a", "mine").apply { setLastModified(1_700_000_000_000) }
        org.junit.Assume.assumeTrue("needs inodes", FileMark.of(source)!!.id != null)
        val host = Mover()
        host.mover.copyToMove(source, File(to, "a"))
        swap(source, "mine")
        host.mover.settle()
        assertEquals("mine", source.readText())
        assertEquals(listOf(source.path), host.failures)
    }

    @Test fun aMoveKeepsTheOriginalUntilItsCopyIsOnTheDisk() {
        val source = file(from, "a", "mine")
        val host = Mover { false }
        host.mover.copyToMove(source, File(to, "a"))
        host.mover.settle()
        assertEquals("mine", source.readText())
        assertEquals(listOf(source.path), host.failures)
        assertTrue(host.mover.landed.isEmpty())
    }

    @Test fun aMoveKeepsTheOriginalUntilTheNamesOfItsCopyAreOnTheDisk() {
        val source = file(from, "a", "mine")
        val empty = File(from, "empty").apply { mkdir() }
        val host = Mover { !it.isDirectory }
        host.mover.copyToMove(source, File(to, "a"))
        host.mover.copyToMove(empty, File(to, "empty"))
        host.mover.settle()
        assertEquals("mine", source.readText())
        assertTrue(empty.isDirectory)
        assertEquals(listOf(source.path, empty.path), host.failures)
        val forced = ArrayList<String>()
        val other = Mover { forced += it.absoluteFile.relativeTo(to.absoluteFile).invariantSeparatorsPath; true }
        other.mover.copyToMove(source, File(to, "new/deep/a"))
        other.mover.settle()
        assertEquals(listOf("new/deep/a", "new/deep", "new", ""), forced)
        assertFalse(source.exists())
    }

    @Test fun anUndoLeavesWhatTookTheNameWhileItAsked() {
        for (name in listOf("a", "in/a")) {
            val done = run(TaskSpec.into(listOf(file(from, name, "mine").let { if (name == "a") it else it.parentFile!! }), to, move = true))
            file(from, name, "in the way")
            val end = run(done.undo!!) { _, id ->
                File(to, name).apply { delete(); writeText("something else") }
                FileTasks.resolve(id, ConflictChoice.KEEP_BOTH, false)
            }
            assertEquals(FileFault.CHANGED, end.failures.first().fault)
            assertEquals("something else", File(to, name).readText())
            assertEquals("in the way", File(from, name).readText())
        }
    }

    @Test fun undoingARenameLeavesWhatTookTheNameAfterTheFirstLook() {
        val new = file(from, "new", "mine")
        val back = object : File(from, "old") {
            var read = 0
            override fun getName(): String = super.getName().also { if (++read == 2) { new.delete(); new.writeText("something else") } }
        }
        val task = FileTask(context, 900_021, TaskSpec.Rename(listOf(new to back), mapOf(new to FileMark.of(new)!!)), {}, {})
        task.run()
        assertEquals(FileFault.CHANGED, task.view().failures.single().fault)
        assertEquals("something else", new.readText())
        assertFalse(File(from, "old").exists())
    }

    @Test fun aCopyReplacedTheMomentItIsNamedIsNotTakenForTheCopy() {
        val source = file(from, "a", "mine").apply { setLastModified(1_700_000_000_000) }
        val copy = File(to, "a")
        lateinit var other: Thread
        val host = object : Mover() {
            override fun made(file: File, asked: File, replaced: Boolean) {
                other = Thread { FileNames.naming { swap(copy) } }.apply { start() }
            }
        }
        host.mover.copyToMove(source, copy)
        other.join()
        host.mover.settle()
        assertEquals("mine", source.readText())
        assertEquals(listOf(source.path), host.failures)
    }

    @Test fun aFolderThatCannotBeRemovedIsReported() {
        val stuck = object : File(from, "stuck") { override fun delete() = false }.apply { mkdir() }
        val host = Mover()
        host.mover.copyToMove(stuck, File(to, "stuck"))
        host.mover.settle()
        assertEquals(listOf(stuck.path), host.failures)
        assertTrue(host.mover.merged.isEmpty())
    }

    @Test fun aLaterLinkOfTheSameNameWins() {
        org.junit.Assume.assumeTrue(runCatching { Files.createSymbolicLink(File(from, "try").toPath(), File("one").toPath()) }.isSuccess)
        val archive = File(tmp.root, "links.tar")
        org.apache.commons.compress.archivers.tar.TarArchiveOutputStream(archive.outputStream()).use { out ->
            for (end in listOf("one", "two")) {
                out.putArchiveEntry(org.apache.commons.compress.archivers.tar.TarArchiveEntry("alias", org.apache.commons.compress.archivers.tar.TarConstants.LF_SYMLINK).apply { linkName = end })
                out.closeArchiveEntry()
            }
        }
        val done = run(TaskSpec.Extract(archive, to))
        assertEquals(done.failures.toString(), TaskState.DONE, done.state)
        assertEquals("two", Files.readSymbolicLink(File(to, "alias").toPath()).toString())
        Files.delete(File(to, "alias").toPath())
        Files.createSymbolicLink(File(to, "alias").toPath(), File("mine").toPath())
        assertEquals(FileFault.EXISTS, run(TaskSpec.Extract(archive, to)).failures.first().fault)
        assertEquals("mine", Files.readSymbolicLink(File(to, "alias").toPath()).toString())
    }

    /** Runs the protected scripts in the shell of this computer. [after] sees each one once it has run. */
    private fun protectedMove(source: File, target: File, cancelled: () -> Boolean = { false }, guarded: (File) -> Boolean = { true }, hidden: (File) -> Boolean = { false }, was: FileMark? = null, after: (String) -> Unit = {}): ProtectedFiles.Transferred {
        val shell = ProtectedFiles.Shell { script, _ ->
            val process = runCatching { ProcessBuilder("sh", file(tmp.root, "script", script).invariantSeparatorsPath).redirectErrorStream(true).start() }.getOrNull()
            org.junit.Assume.assumeTrue("no shell here", process != null)
            val text = process!!.inputStream.bufferedReader().readText()
            if (process.waitFor() != 0) throw ProtectedFiles.failure(text)
            after(script)
            text
        }
        return ProtectedFiles.transfer(shell, guarded, tmp.newFolder(), source, target, true, cancelled, was, hidden)
    }

    @Test fun undoingAProtectedMoveLeavesWhatChangedAfterTheFirstLook() {
        for (inside in listOf(true, false)) {
            val moved = file(from, "$inside", "mine")
            var mark = FileMark.of(moved)!!
            if (inside) {
                val out = File(tmp.root, "mark")
                org.junit.Assume.assumeTrue("no shell here", runCatching { script("{ " + ProtectedFiles.marking(moved) + "\n} >'${out.invariantSeparatorsPath}'") }.getOrDefault(1) == 0)
                mark = FileMark(out.readText().trim(), -2, 0)
            }
            val guarded = { it: File -> inside || it.startsWith(to) }
            fun end(name: String) = runCatching { protectedMove(moved, File(to, name), guarded = guarded, was = mark) }
            moved.writeText("something else")
            assertEquals(FileFault.CHANGED, FileFault.of(end("$inside").exceptionOrNull()!!))
            assertEquals("something else", moved.readText())
            assertEquals(emptyList<String>(), to.list()!!.toList())
        }
    }

    @Test fun aProtectedMoveKeepsTheOriginalWhenItsCopyIsWrittenInPlace() {
        for (place in listOf("guarded", "outside", "private")) {
            val kept = file(from, place, "mine")
            val copy = File(to, place)
            org.junit.Assume.assumeTrue("needs change times", runCatching { Files.getAttribute(kept.toPath(), "unix:ctime") }.isSuccess)
            val end = runCatching {
                protectedMove(kept, copy, guarded = { place == "guarded" || it.startsWith(from) }, hidden = { place == "private" && it.startsWith(to) }) {
                    if (it == "sync") { val date = copy.lastModified(); Thread.sleep(20); copy.writeText("his!"); copy.setLastModified(date) }
                }
            }
            assertEquals(FileFault.CHANGED, FileFault.of(end.exceptionOrNull()!!))
            assertEquals("mine", kept.readText())
            assertEquals("his!", copy.readText())
        }
    }

    @Test fun aProtectedMoveKeepsAnOriginalThatWasAnotherWhileItWasRead() {
        for (place in listOf("guarded", "outside", "private", "from private")) for (folder in listOf(true, false)) {
            val name = "$place $folder"
            val kept = file(from, if (folder) "$name/deep/a" else name, "mine")
            val end = runCatching {
                protectedMove(File(from, name), File(to, name), guarded = { place == "guarded" || it.startsWith(if (place == "from private") to else from) },
                    hidden = { place == "private" && it.startsWith(to) || place == "from private" && it.startsWith(from) }) { script ->
                    if ("cp -R" in script) {
                        val item = File(Regex("(?m)^i='(.*)'$").find(script)!!.groupValues[1])
                        (if (folder) File(item, "deep/a") else item).writeText("his!")
                    }
                }
            }
            assertEquals(name, FileFault.CHANGED, FileFault.of(end.exceptionOrNull()!!))
            assertEquals("mine", kept.readText())
            assertEquals(name, emptyList<String>(), to.list()!!.toList())
        }
    }

    @Test fun cancellingTheLastLookAtABigMoveIsNotADoneOne() {
        val big = file(from, "big", "more than ten bytes")
        val mover = FileTransfer(object : ArchiveHost {
            override val cancelled get() = true
            override fun checkpoint() = Unit
            override fun onItem(name: String) = Unit
            override fun onBytes(count: Long) = Unit
            override fun place(target: File, size: Long, modified: Long) = target
            override fun skipped(path: String, why: FileFault) = Unit
        }, { path, error -> throw AssertionError(path, error) }, {}, { true }, batch = 10)
        mover.copyToMove(big, File(to, "big"))
        mover.settle()
        assertTrue(mover.interrupted)
        assertEquals("more than ten bytes", big.readText())
        assertEquals(0, mover.landed.size)
    }

    @Test fun aProtectedMoveIntoOrOutOfTheLinuxSideKeepsDates() {
        for (into in listOf(true, false)) {
            file(from, "$into/deep/a", "a").setLastModified(1_700_000_000_000)
            val linux = if (into) to else from
            val moved = protectedMove(File(from, "$into"), File(to, "$into"), guarded = { !it.startsWith(linux) }, hidden = { it.startsWith(linux) })
            assertNull(moved.left)
            assertEquals("a", File(to, "$into/deep/a").readText())
            assertEquals(1_700_000_000_000, File(to, "$into/deep/a").lastModified())
            assertFalse(File(from, "$into").exists())
        }
    }

    @Test fun aProtectedMoveTakesTheOriginalLast() {
        for (name in listOf("save", "item")) {
            file(from, "$name/deep/a", "a").setLastModified(1_700_000_000_000)
            val moved = protectedMove(File(from, name), File(to, name))
            assertEquals(1_700_000_000_000, File(to, "$name/deep/a").lastModified())
            assertNull(moved.left)
            assertEquals("a", File(to, "$name/deep/a").readText())
            assertFalse(File(from, name).exists())
        }
        assertEquals(setOf("save", "item"), to.list()!!.toSet())
    }

    @Test fun cancellingAProtectedMoveLeavesTheOriginalAndNothingElse() {
        val kept = file(from, "save/a", "a")
        var stop = false
        val end = runCatching { protectedMove(File(from, "save"), File(to, "save"), { stop }) { if ("cp -R" in it) stop = true } }
        assertTrue(end.exceptionOrNull().toString(), end.exceptionOrNull() is java.util.concurrent.CancellationException)
        assertEquals("a", kept.readText())
        assertEquals(emptyList<String>(), to.list()!!.toList())
    }

    @Test fun aProtectedMoveKeepsAnOriginalThatChangedMeanwhile() {
        val kept = file(from, "save/a", "a")
        val end = runCatching { protectedMove(File(from, "save"), File(to, "save")) { if ("set -C" in it) kept.writeText("newer") } }
        assertEquals(FileFault.CHANGED, FileFault.of(end.exceptionOrNull()!!))
        assertEquals("newer", kept.readText())
        assertEquals(emptyList<String>(), to.list()!!.toList())
    }

    @Test fun aProtectedMoveKeepsTheOriginalWhenItsCopyIsGoneAgain() {
        for (lost in listOf(true, false)) {
            val kept = file(from, "$lost/a", "a")
            val copy = File(to, "$lost/a")
            val end = runCatching { protectedMove(File(from, "$lost"), File(to, "$lost")) { if ("set -C" in it) { if (lost) copy.parentFile!!.deleteRecursively() else copy.writeText("theirs") } } }
            assertEquals(FileFault.CHANGED, FileFault.of(end.exceptionOrNull()!!))
            assertEquals("a", kept.readText())
            if (!lost) assertEquals("theirs", copy.readText())
        }
    }

    /** Larger than the two ends that a file on a card is usually told by. */
    private fun big(middle: Char) = ByteArray(300_000) { if (it == 150_000) middle.code.toByte() else 1 }

    @Test fun aMoveFromACardSeesAChangeInTheMiddleOfAFile() {
        val save = File(from, "save").apply { writeBytes(big('a')); setLastModified(1_700_000_000_000) }
        val card = object : File(save.path) { override fun getAbsolutePath() = "/storage/1234-5678/save" }
        fun change() { save.writeBytes(big('b')); save.setLastModified(1_700_000_000_000) }
        val before = FileMark.exact(card)
        assertEquals(before, FileMark.exact(card))
        change()
        assertTrue(before != FileMark.exact(card))
        save.writeBytes(big('a'))
        save.setLastModified(1_700_000_000_000)
        val end = runCatching { protectedMove(card, File(to, "save")) { if ("set -C" in it) change() } }
        assertEquals(FileFault.CHANGED, FileFault.of(end.exceptionOrNull()!!))
        assertTrue(big('b').contentEquals(save.readBytes()))
        assertEquals(emptyList<String>(), to.list()!!.toList())
    }

    @Test fun anOriginalIsNotTakenForTheSameAfterAnyWrite() {
        val save = file(from, "save/a", "old!").apply { setLastModified(1_700_000_000_000) }
        val before = FileMark.exact(File(from, "save"))
        assertEquals(before, FileMark.exact(File(from, "save")))
        Thread.sleep(20)
        save.writeText("new!")
        save.setLastModified(1_700_000_000_000)
        assertTrue(before != FileMark.exact(File(from, "save")))
    }

    @Test fun aProtectedMarkSeesAChangeWithinOneSecond() {
        val save = file(from, "save", "one")
        val out = File(tmp.root, "mark")
        fun mark(file: File) = script("{ " + ProtectedFiles.marking(file) + "\n} >'${out.invariantSeparatorsPath}'").let { assertEquals(0, it); out.readText() }
        val card = object : File(save.path) { override fun getAbsolutePath() = "/storage/1234-5678/x" }
        save.setLastModified(1_700_000_000_000)
        val marks = listOf(save, card).map(::mark)
        assertEquals(marks, listOf(save, card).map(::mark))
        save.writeText("two")
        save.setLastModified(1_700_000_000_000)
        assertEquals(listOf(true, true), marks.zip(listOf(save, card).map(::mark)) { old, new -> old != new })
    }

    @Test fun aProtectedFolderNeverTakesThePlaceOfOneThatJustCame() {
        file(from, "hold/item/a", "a")
        // Another one comes after the look and before the commit.
        val late = "mkdir() { [ \"\$1\" = -p ] || command mkdir \"\$1\"; command mkdir \"\$@\"; }\n"
        assertTrue(script(late + ProtectedFiles.commit(File(from, "hold/item"), File(to, "save"), held = true)) != 0)
        assertEquals(emptyList<String>(), File(to, "save").list()!!.toList())
        assertEquals("a", File(from, "hold/item/a").readText())
    }

    @Test fun theProtectedListingNamesWhatItCannotRead() {
        file(from, "open/a", "a")
        val shut = File(from, "open/shut").apply { mkdir() }
        val out = File(tmp.root, "listing")
        fun list() = script("{ " + ProtectedFiles.treeOf(from) + "\n} >'${out.invariantSeparatorsPath}'").let { ProtectedFiles.tree(from, out.readText()) }
        assertEquals(setOf("open", "a", "shut"), list().entries.map { it.name }.toSet())
        assertEquals(emptyList<File>(), list().unread)
        org.junit.Assume.assumeTrue("needs a folder this user cannot read", runCatching { Files.setPosixFilePermissions(shut.toPath(), emptySet()) }.isSuccess && shut.list() == null)
        try {
            assertEquals(listOf(shut), list().unread)
        } finally {
            Files.setPosixFilePermissions(shut.toPath(), java.nio.file.attribute.PosixFilePermission.values().toSet())
        }
    }
}
