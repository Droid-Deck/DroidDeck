package com.droiddeck.launcher.files

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class FileListingTest {
    private fun entry(name: String, folder: Boolean = false, size: Long = 0, modified: Long = 0) = FileEntry(File("/d/$name"), name, folder, size, modified)
    private fun names(options: ListOptions, vararg all: FileEntry, sizes: Map<String, Long> = emptyMap()) = FileListing.arrange(all.toList(), options, sizes).map { it.name }

    @Test fun numbersSortByValue() =
        assertEquals(listOf("Disc 1", "disc 2", "Disc 10"), names(ListOptions(), entry("Disc 10"), entry("disc 2"), entry("Disc 1")))

    @Test fun foldersLeadUnlessToldOtherwise() {
        val all = arrayOf(entry("b", folder = true), entry("a"))
        assertEquals(listOf("b", "a"), names(ListOptions(), *all))
        assertEquals(listOf("b", "a"), names(ListOptions(descending = true), *all))
        assertEquals(listOf("a", "b"), names(ListOptions(foldersFirst = false), *all))
    }

    @Test fun measuredFoldersSortBySize() {
        val all = arrayOf(entry("small", folder = true), entry("big", folder = true))
        assertEquals(listOf("big", "small"), names(ListOptions(SortBy.SIZE, descending = true), *all, sizes = mapOf(all[0].key to 1L, all[1].key to 9L)))
    }

    @Test fun hiddenFilesCanStayOut() = assertEquals(listOf("a"), names(ListOptions(showHidden = false), entry(".a"), entry("a")))

    @Test fun sortingIsAConsistentOrder() {
        val names = listOf("a1", "a01", "A1", "a", "1a", "01a", "a10b2", "a10b10", "a9")
        for (a in names) for (b in names) {
            assertEquals("$a $b", Integer.signum(FileListing.compareNatural(a, b)), -Integer.signum(FileListing.compareNatural(b, a)))
            for (c in names) if (FileListing.compareNatural(a, b) < 0 && FileListing.compareNatural(b, c) < 0) assertTrue("$a $b $c", FileListing.compareNatural(a, c) < 0)
        }
    }

    @Test fun searchTakesWordsAndWildcards() {
        assertTrue(FileSearch.matches("Stardew Valley.exe", "valley star"))
        assertTrue(FileSearch.matches("save01.dat", "save??.dat"))
        assertFalse(FileSearch.matches("save1.dat", "save??.dat"))
        assertTrue(FileSearch.matches("a+b (1).zip", "*(1).zip"))
        assertFalse(FileSearch.matches("notes.txt.bak", "*.txt"))
        assertTrue(FileSearch.matches("ÉTÉ 2.PNG", "été*.png"))
        assertTrue(FileSearch.matches("aXbXc", "a*b*c"))
        assertTrue(FileSearch.matches("a", "a**"))
    }

    @Test(timeout = 2_000) fun manyStarsStayFast() {
        assertFalse(FileSearch.matches("a".repeat(250), "*a".repeat(40) + "*b"))
    }

    @Test fun sameNamesFromDifferentFoldersKeepTheirPaths() {
        val root = File("/d/games")
        fun names(vararg paths: String) = Archives.named(paths.map { File(root, it) }).map { it.second }
        assertEquals(listOf("a.dat", "b.dat"), names("x/a.dat", "y/b.dat"))
        assertEquals(listOf("x/save.dat", "y/deep/SAVE.dat"), names("x/save.dat", "y/deep/SAVE.dat"))
        assertEquals(listOf("x"), names("x", "x/save.dat"))
    }

    @Test fun manyNamesAtOnce() {
        val old = listOf("IMG_1.png" to false, "IMG_2.png" to false, "Folder.v1" to true)
        assertEquals(listOf("Trip 01.png", "Trip 02.png", "Trip 03"), BatchNames.pattern(old, "Trip ##", 1))
        assertEquals(listOf("9-IMG_1.png", "10-IMG_2.png", "11-Folder.v1"), BatchNames.pattern(old, "#-*", 9))
        assertEquals(listOf("Pic_1.png", "Pic_2.png", "Folder.v1"), BatchNames.replace(old, "img", "Pic"))
        assertTrue(BatchNames.clash(listOf("a", "A")))
    }

    @Test fun namesKeepTheirWholeEnding() {
        assertEquals("a" to ".tar.gz", FileNames.split("a.tar.gz"))
        assertEquals(".bashrc" to "", FileNames.split(".bashrc"))
        assertEquals("a (2).txt", FileNames.free(File("/d/a (1).txt")) { it.name in setOf("a.txt", "a (1).txt") }.name)
        assertEquals("evil", FileNames.clean("../../evil"))
        val long = "mods." + "a".repeat(120)
        for (end in listOf(".zip", ".tar.gz", ".7z.001")) {
            val name = FileNames.clean(long + end)
            assertTrue(name, name.startsWith("mods.a") && name.endsWith("a$end") && name.length == 120)
            assertEquals(ArchiveFormat.of("x$end"), ArchiveFormat.of(name))
        }
        assertEquals(120, FileNames.clean(long).length)
        for (name in listOf("a".repeat(251) + ".zip", "\u00e9".repeat(125) + "a.zip", "a".repeat(248) + ".7z.001", "a." + "b".repeat(253))) {
            val next = FileNames.free(File(name)) { it.name == name }.name
            assertTrue(next, next != name && next.toByteArray().size <= 255 && " (1)" in next)
        }
        assertTrue(FileNames.clean("\uD83D\uDE00".repeat(70) + ".zip").let { it.toByteArray().size <= 200 && it.endsWith("\uDE00.zip") })
        assertNull(FileNames.problem("a:b", File("/data/x")))
        assertNotNull(FileNames.problem("a:b", File("/storage/emulated/0")))
        assertNotNull(FileNames.problem("..", null))
    }

    @Test fun trailsLeadThroughTheArchive() {
        val archive = Place.Archive(File("/storage/1234-ABCD/mods.zip"), "a/b")
        val trail = generateSequence<Place>(archive) { Place.parent(it, File("/storage/1234-ABCD")) }.take(3).map { it.key.substringAfterLast("mods.zip") }.toList()
        assertEquals(listOf("!/a/b", "!/a", "!/"), trail)
        val folder = Place.Folder(File("/storage/1234-ABCD/odd!/name"))
        val inOdd = Place.Archive(File("/storage/1234-ABCD/odd!/mods.zip"), "a/b")
        for (place in listOf(archive, folder, inOdd, Place.Trash)) assertEquals(place, Place.parse(place.saved))
    }

    @Test fun otherAppsDataIsGuardedButNotOurs() {
        assertTrue(ProtectedFiles.isGuarded("/storage/emulated/0/Android/data", "me"))
        assertTrue(ProtectedFiles.isGuarded("/storage/emulated/0/Android/data/other/files", "me"))
        assertFalse(ProtectedFiles.isGuarded("/storage/emulated/0/Android/data/me/files", "me"))
        assertFalse(ProtectedFiles.isGuarded("/storage/emulated/0/Android/media", "me"))
        assertEquals("'it'\\''s'", ProtectedFiles.quote("it's"))
    }

    @Test fun onlyWebAddressesOpenFromShortcuts() {
        val file = File.createTempFile("link", ".url")
        try {
            file.writeText("[InternetShortcut]\r\nURL=file:///etc/passwd\r\n")
            assertNull(FileOpen.link(file))
        } finally {
            file.delete()
        }
    }

    @Test fun hexRowsLineUp() {
        val file = File.createTempFile("hex", ".bin")
        try {
            file.writeBytes("Hello, world 1234".toByteArray())
            val rows = HexBlock.read(file, 0).lines()
            assertEquals(2, rows.size)
            assertTrue(rows[0].startsWith("00000000  48 65 6c 6c"))
            assertTrue(rows[0].endsWith("  Hello, world 123"))
            assertEquals(rows[0].indexOf("Hello"), rows[1].lastIndexOf("4"))
        } finally {
            file.delete()
        }
    }

    @Test fun aSearchAsksForWhatItCannotReadAndNamesTheRest() {
        val root = java.nio.file.Files.createTempDirectory("search").toFile()
        try {
            File(root, "open").mkdir()
            File(root, "open/save.dat").writeText("x")
            fun shut(name: String) = object : File(root, name) { override fun listFiles(): Array<File>? = null }.apply { mkdir() }
            val guarded = shut("guarded")
            val closed = shut("closed")
            val top = object : File(root.path) { override fun listFiles(): Array<File> = arrayOf(File(root, "open"), guarded, closed) }
            val found = ArrayList<String>()
            val unread = kotlinx.coroutines.runBlocking {
                FileSearch.walk(top, "save", hidden = false, guarded = { folder, _ ->
                    if (folder != guarded) null
                    else ProtectedFiles.Tree(listOf("a/save.1", ".x/save.2", "other").map { File(folder, it).let { file -> FileEntry(file, file.name, false, 1, 1) } }, listOf(File(folder, "deep")))
                }) { batch -> found += batch.map { it.name } }
            }
            assertEquals(listOf("save.dat", "save.1"), found)
            assertEquals(setOf<File>(closed, File(guarded, "deep")), unread.toSet())
        } finally {
            root.deleteRecursively()
        }
    }

    @Test fun aSearchStopsInTheMiddleOfAHugeFolder() {
        val root = java.nio.file.Files.createTempDirectory("huge").toFile()
        try {
            val one = File(root, "save").apply { writeText("x") }
            val top = object : File(root.path) { override fun listFiles(): Array<File> = Array(3000) { one } }
            var found = 0
            kotlinx.coroutines.runBlocking { FileSearch.walk(top, "save", hidden = false, guarded = { _, _ -> null }) { found += it.size } }
            assertEquals(2000, found)
        } finally {
            root.deleteRecursively()
        }
    }

    @Test fun aLinkIsOnlyReadFromAnOrdinaryFile() {
        assertNull(FileOpen.link(java.nio.file.Files.createTempDirectory("link").toFile().apply { deleteOnExit() }))
    }

    @Test fun aSearchReachesAFolderThisAppCannotEvenSee() {
        val top = File("/nowhere/at/all")
        val found = ArrayList<String>()
        fun look(tree: ProtectedFiles.Tree?) = kotlinx.coroutines.runBlocking { FileSearch.walk(top, "save", hidden = false, guarded = { _, _ -> tree }) { batch -> found += batch.map { it.name } } }
        assertEquals(emptyList<File>(), look(ProtectedFiles.Tree(listOf(FileEntry(File(top, "save"), "save", false, 1, 1)), emptyList())))
        assertEquals(listOf("save"), found)
        assertEquals(listOf(top), look(null))
    }
}
