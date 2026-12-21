package com.droiddeck.launcher.runtime

import android.app.Application
import android.content.Context
import android.content.ContextWrapper
import com.droiddeck.launcher.BuildConfig
import com.droiddeck.launcher.core.AddonPack
import org.apache.commons.compress.archivers.tar.TarArchiveEntry
import org.apache.commons.compress.archivers.tar.TarArchiveOutputStream
import org.apache.commons.compress.compressors.zstandard.ZstdCompressorOutputStream
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.file.Files
import java.nio.file.LinkOption
import java.security.MessageDigest

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], application = Application::class)
class RuntimeExtractSafetyTest {
    @get:Rule val tmp = TemporaryFolder()

    private fun writeZstTar(dest: File, populate: TarArchiveOutputStream.() -> Unit): ByteArray {
        val tarBytes = ByteArrayOutputStream().also { out ->
            TarArchiveOutputStream(out).use { tar ->
                tar.setLongFileMode(TarArchiveOutputStream.LONGFILE_POSIX)
                tar.populate()
            }
        }.toByteArray()
        val zstBytes = ByteArrayOutputStream().also { out ->
            ZstdCompressorOutputStream(out).use { zstd -> zstd.write(tarBytes) }
        }.toByteArray()
        dest.writeBytes(zstBytes)
        return zstBytes
    }

    private fun TarArchiveOutputStream.addFile(name: String, content: String, mode: Int = 0x1A4) {
        val bytes = content.toByteArray()
        val entry = TarArchiveEntry(name).apply {
            size = bytes.size.toLong()
            this.mode = mode
        }
        putArchiveEntry(entry)
        write(bytes)
        closeArchiveEntry()
    }

    private fun TarArchiveOutputStream.addSymlink(name: String, target: String) {
        putArchiveEntry(TarArchiveEntry(name, TarArchiveEntry.LF_SYMLINK).apply { linkName = target })
        closeArchiveEntry()
    }

    @Test fun liveRootfsExtractSkipsEntriesThroughSymlinkPointingOutsideRoot() {
        val context = RuntimeEnvironment.getApplication()
        val outside = tmp.newFolder("outside")
        val outsideExisting = File(outside, "existing.txt").apply { writeText("keep") }
        val root = tmp.newFolder("linuxfs")
        File(root, "var").mkdirs()
        Files.createSymbolicLink(File(root, "var/run").toPath(), outside.toPath())

        val archive = File(tmp.root, "live.tar.zst")
        writeZstTar(archive) {
            addFile("var/run/pwned.txt", "bad")
            addFile("var/run/existing.txt", "overwritten")
            addSymlink("var/run/evil-link", "target")
            addFile("usr/bin/ok", "good", 0x1ED)
        }

        assertTrue(LinuxRuntimeInstaller.extract(context, archive, root, null))
        assertEquals("good", File(root, "usr/bin/ok").readText())
        assertTrue(File(root, "usr/bin/ok").canExecute())
        assertFalse(Files.exists(File(outside, "pwned.txt").toPath(), LinkOption.NOFOLLOW_LINKS))
        assertFalse(Files.exists(File(outside, "evil-link").toPath(), LinkOption.NOFOLLOW_LINKS))
        assertEquals("keep", outsideExisting.readText())
    }

    @Test fun freshStagingExtractHandlesLeadingSlashBlocksTraversalAndSymlinkEscape() {
        val context = RuntimeEnvironment.getApplication()
        val outside = tmp.newFolder("outside-staging")
        val outsideExisting = File(outside, "existing.txt").apply { writeText("keep") }
        val staging = tmp.newFolder("linuxfs.new")

        val archive = File(tmp.root, "staging.tar.zst")
        writeZstTar(archive) {
            addFile("../escape.txt", "blocked")
            addFile("/../escape2.txt", "blocked")
            addFile("/usr/bin/tool", "ok", 0x1ED)
            addSymlink("dir/a", "../../outside-staging")
            addSymlink("dir/a/evil", "target")
            addSymlink("dir/a/existing.txt", "hijacked")
        }

        assertTrue(LinuxRuntimeInstaller.extract(context, archive, staging, staging, true, null))
        assertEquals("ok", File(staging, "usr/bin/tool").readText())
        assertTrue(File(staging, "usr/bin/tool").canExecute())
        assertFalse(File(tmp.root, "escape.txt").exists())
        assertFalse(File(tmp.root, "escape2.txt").exists())
        assertFalse(Files.exists(File(outside, "evil").toPath(), LinkOption.NOFOLLOW_LINKS))
        assertFalse(Files.isSymbolicLink(outsideExisting.toPath()))
        assertEquals("keep", outsideExisting.readText())
    }

    @Test fun installReusesVerifiedCachedArchiveWithoutRedownloading() {
        val files = tmp.newFolder("files")
        val cache = tmp.newFolder("cache")
        val context = object : ContextWrapper(RuntimeEnvironment.getApplication()) {
            override fun getFilesDir(): File = files
            override fun getCacheDir(): File = cache
            override fun getApplicationContext(): Context = this
        }
        for ((pack, pin, required) in listOf(
            Triple(AddonPack.PROOT, BuildConfig.PACK_PROOT_SHA256, listOf("libproot.so", "libproot-loader.so")),
            Triple(AddonPack.DIRECTAUDIO, BuildConfig.PACK_DIRECTAUDIO_SHA256,
                listOf("linux-wine11/version.txt", "linux-wine11-systhread/version.txt")),
        )) {
            val version = pin.ifEmpty { "0".repeat(64) }
            val directory = File(files, "addons/${pack.name}/$version")
            required.forEach { rel -> File(directory, rel).apply { parentFile!!.mkdirs(); writeText("pack") } }
            File(directory, AddonPack.COMPLETE).writeText(version)
        }

        val dummy = File(tmp.root, "runtime-src.tar.zst")
        val payload = writeZstTar(dummy) {
            addFile("usr/bin/gamescope", "#!/bin/sh\n", 0x1ED)
            addFile("usr/local/bin/droiddeck-session", "#!/bin/sh\n", 0x1ED)
        }
        val digest = MessageDigest.getInstance("SHA-256").digest(payload).joinToString("") { "%02x".format(it) }
        val release = LinuxRuntimeInstaller.Release("cached-v1", "http://127.0.0.1:1/unreachable.tar.zst", digest, payload.size.toLong())
        val cachedArchive = File(cache, LinuxRuntimeInstaller.archiveName(release))
        cachedArchive.writeBytes(payload)

        val steps = mutableListOf<LinuxRuntimeInstaller.Step>()
        val listener = object : LinuxRuntimeInstaller.ProgressListener {
            override fun onProgress(stage: String, percent: Int) {}
            override fun onProgress(step: LinuxRuntimeInstaller.Step, stage: String, percent: Int) {
                steps += step
            }
        }

        val ok = LinuxRuntimeInstaller.install(context, release, listener)
        assertTrue("expected install to succeed from verified cached archive, error=${LinuxRuntimeInstaller.installError()}", ok)
        assertTrue("expected VERIFYING step when checking cached archive", LinuxRuntimeInstaller.Step.VERIFYING in steps)
        assertEquals("cached-v1", LinuxRuntimeInstaller.installedVersion(context))
        assertFalse(cachedArchive.exists())
    }

    @Test fun installSkipsVerifyingPartialArchiveWhoseLengthDiffersFromReleaseSize() {
        val files = tmp.newFolder("files-partial")
        val cache = tmp.newFolder("cache-partial")
        val context = object : ContextWrapper(RuntimeEnvironment.getApplication()) {
            override fun getFilesDir(): File = files
            override fun getCacheDir(): File = cache
            override fun getApplicationContext(): Context = this
        }
        for ((pack, pin, required) in listOf(
            Triple(AddonPack.PROOT, BuildConfig.PACK_PROOT_SHA256, listOf("libproot.so", "libproot-loader.so")),
            Triple(AddonPack.DIRECTAUDIO, BuildConfig.PACK_DIRECTAUDIO_SHA256,
                listOf("linux-wine11/version.txt", "linux-wine11-systhread/version.txt")),
        )) {
            val version = pin.ifEmpty { "0".repeat(64) }
            val directory = File(files, "addons/${pack.name}/$version")
            required.forEach { rel -> File(directory, rel).apply { parentFile!!.mkdirs(); writeText("pack") } }
            File(directory, AddonPack.COMPLETE).writeText(version)
        }

        val release = LinuxRuntimeInstaller.Release("partial-v1", "http://127.0.0.1:1/unreachable.tar.zst", "a".repeat(64), 10_000L)
        val partialArchive = File(cache, LinuxRuntimeInstaller.archiveName(release))
        partialArchive.writeBytes(ByteArray(128) { 1 })

        val steps = mutableListOf<LinuxRuntimeInstaller.Step>()
        val listener = object : LinuxRuntimeInstaller.ProgressListener {
            override fun onProgress(stage: String, percent: Int) {}
            override fun onProgress(step: LinuxRuntimeInstaller.Step, stage: String, percent: Int) {
                steps += step
            }
        }

        assertFalse(LinuxRuntimeInstaller.install(context, release, listener))
        assertFalse("partial archive should skip VERIFYING before download", LinuxRuntimeInstaller.Step.VERIFYING in steps)
    }
}
