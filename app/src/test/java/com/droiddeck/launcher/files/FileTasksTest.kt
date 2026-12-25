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
        val count = 1500
        for (n in 0 until count) file(from, "$n", "was $n")
        val task = FileTask(context, 900_001, TaskSpec.Rename((0 until count).map { File(from, "$it") to File(from, "${it + 1}") }), {}, {})
        val runner = Thread(task::run).apply { start() }
        while (task.view().doneItems < 5 && runner.isAlive) Thread.yield()
        task.cancel()
        runner.join()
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
        assertEquals(TaskSpec.Trash(listOf(kept)), task.view().undo)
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
        for (stopped in listOf(false, true)) {
            val dir = tmp.newFolder("run-$stopped")
            file(dir, "go", ProtectedFiles.RUNNER)
            file(dir, "run", "echo ran >>log\nexit 3\n")
            if (stopped) file(dir, "stop")
            repeat(2) { shell(dir, "go") }
            assertEquals(if (stopped) "1" else "3", File(dir, "done").readText().trim())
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
}
