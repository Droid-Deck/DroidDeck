package com.droiddeck.launcher.session

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class UpscaleComponentNpuTest {
    @get:Rule val tmp = TemporaryFolder()

    private val runtime = listOf("libQnnHtp.so", "libQnnHtpPrepare.so", "libQnnSystem.so")

    private fun vendor(libs: List<String>, listed: List<String> = libs): Pair<File, File> {
        val dir = tmp.newFolder("lib64")
        libs.forEach { File(dir, it).writeText("") }
        val list = tmp.newFile("public.libraries.txt")
        list.writeText("# vendor libraries apps may load\n" + listed.joinToString("\n") { "$it 64" } + "\n")
        return dir to list
    }

    @Test fun thePhonesOwnRuntimeNamesItsHtpGeneration() {
        val (dir, list) = vendor(runtime + listOf("libQnnHtpV85Stub.so", "libcdsprpc.so"))
        assertEquals("v85", UpscaleComponent.systemNpuArch(dir, list))
    }

    @Test fun librariesTheVendorDoesNotOfferToAppsDoNotCount() {
        val libs = runtime + "libQnnHtpV85Stub.so"
        val (dir, list) = vendor(libs, listed = libs - "libQnnHtpPrepare.so")
        assertNull(UpscaleComponent.systemNpuArch(dir, list))
    }

    @Test fun twoStubGenerationsAreAmbiguous() {
        val (dir, list) = vendor(runtime + listOf("libQnnHtpV79Stub.so", "libQnnHtpV81Stub.so"))
        assertNull(UpscaleComponent.systemNpuArch(dir, list))
    }

    @Test fun noPublicLibraryListMeansNoSystemRuntime() {
        assertNull(UpscaleComponent.systemNpuArch(tmp.newFolder("empty"), File(tmp.root, "missing.txt")))
    }
}
