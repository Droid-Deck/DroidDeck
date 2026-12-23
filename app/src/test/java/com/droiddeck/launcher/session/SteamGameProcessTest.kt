package com.droiddeck.launcher.session

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class SteamGameProcessTest {
    @get:Rule val tmp = TemporaryFolder()

    private fun cmdline(vararg args: String) = args.joinToString("\u0000", postfix = "\u0000").toByteArray()

    @Test fun theSessionsOwnSearchesAreNotAGame() {
        assertFalse(SteamGameProcess.matches(cmdline("pgrep", "-a", "-f", "SteamLaunch AppId=[0-9]"), "976310"))
        assertFalse(SteamGameProcess.matches(cmdline("pgrep", "-f", "reaper SteamLaunch"), "976310"))
        assertFalse(SteamGameProcess.matches(cmdline("pgrep", "-f", "reaper SteamLaunch AppId=976310( |$)"), "976310"))
        assertFalse(SteamGameProcess.matches(cmdline("sh", "-c", "pgrep -f 'proton waitforexitandrun'"), "976310"))
        assertFalse(SteamGameProcess.matches(cmdline("/usr/bin/steam", "steam://rungameid/976310"), "976310"))
        assertFalse(SteamGameProcess.matches(cmdline("reaper", "SteamLaunch", "AppId=976310"), ""))
        assertFalse(SteamGameProcess.matches(cmdline("reaper", "SteamLaunch", "AppId=976310"), "abc"))
    }

    @Test fun steamsReaperAndProtonAreAGame() {
        assertTrue(SteamGameProcess.matches(cmdline("/root/.local/share/Steam/steamrtarm64/reaper", "SteamLaunch", "AppId=976310", "--",
            "/root/.local/share/Steam/compatibilitytools.d/droiddeck-proton-arm64/proton", "waitforexitandrun", "MK11.exe"), "976310"))
        assertFalse(SteamGameProcess.matches(cmdline("/root/.local/share/Steam/steamrtarm64/reaper", "SteamLaunch", "AppId=976310", "--",
            "/root/.local/share/Steam/compatibilitytools.d/droiddeck-proton-arm64/proton", "waitforexitandrun", "MK11.exe"), "123"))
        assertFalse(SteamGameProcess.matches(cmdline("python3", "/proton", "waitforexitandrun", "game.exe"), "976310"))
    }

    @Test fun steamsInstallScriptStepIsNotTheGame() {
        val wrapper = arrayOf("/root/.local/share/Steam/linuxarm64/steam-launch-wrapper", "--oom-score-adjust", "900", "--")
        val reaper = "/root/.local/share/Steam/steamrtarm64/reaper"
        val proton = "/root/.local/share/Steam/compatibilitytools.d/DroidDeck-Proton 11-12.8/droiddeck-proton-wrap"
        val evaluator = arrayOf(reaper, "SteamLaunch", "AppId=351710", "Install=1", "--",
            proton, "run", "/root/.local/share/Steam/legacycompat/iscriptevaluator.exe", "legacycompat\\evaluatorscript_351710.vdf")
        val game = arrayOf(reaper, "SteamLaunch", "AppId=351710", "--",
            proton, "waitforexitandrun", "/root/.local/share/Steam/steamapps/common/Neptunia Rebirth2/NeptuniaReBirth2.exe")

        assertFalse(SteamGameProcess.matches(cmdline(*evaluator), "351710"))
        assertFalse(SteamGameProcess.matches(cmdline(*wrapper, *evaluator), "351710"))
        assertTrue(SteamGameProcess.matches(cmdline(*game), "351710"))
        assertTrue(SteamGameProcess.matches(cmdline(*wrapper, *game), "351710"))
        assertTrue(SteamGameProcess.matches(cmdline(reaper, "SteamLaunch", "AppId=351710", "--", "game", "Install=1"), "351710"))
    }

    @Test fun shortcutCGameIdsMatchTheir32BitSteamAppId() {
        val cgameId = ((976310L shl 32) or 0x02000000L).toString()

        assertTrue(
            SteamGameProcess.matches(
                cmdline("reaper", "SteamLaunch", "AppId=976310", "--", "proton", "waitforexitandrun", "game.exe"),
                cgameId,
            )
        )

        assertTrue(
            SteamGameProcess.matches(
                cmdline("steam", "-applaunch", "976310"),
                cgameId,
            )
        )

        assertFalse(
            SteamGameProcess.matches(
                cmdline("reaper", "SteamLaunch", "AppId=123", "--", "proton", "waitforexitandrun", "game.exe"),
                cgameId,
            )
        )
    }

    @Test fun runningLooksAtEveryProcess() {
        val proc = tmp.newFolder("proc")
        fun process(pid: String, vararg args: String) = File(proc, pid).apply { mkdirs() }.resolve("cmdline").writeBytes(cmdline(*args))
        process("100", "pgrep", "-a", "-f", "SteamLaunch AppId=[0-9]")
        process("self", "reaper", "SteamLaunch", "AppId=1")
        assertFalse(SteamGameProcess.running("976310", proc))
        assertFalse(SteamGameProcess.running("1", proc))
        process("101", "reaper", "SteamLaunch", "AppId=1")
        assertTrue(SteamGameProcess.running("1", proc))
        process("200", "reaper", "SteamLaunch", "AppId=976310", "--", "proton", "waitforexitandrun", "MK11.exe")
        assertTrue(SteamGameProcess.running("976310", proc))
        assertFalse(SteamGameProcess.running("123", proc))
        process("300", "reaper", "SteamLaunch", "AppId=351710", "Install=1", "--", "proton", "run", "iscriptevaluator.exe")
        assertFalse(SteamGameProcess.running("351710", proc))
        process("301", "reaper", "SteamLaunch", "AppId=351710", "--", "proton", "waitforexitandrun", "game.exe")
        assertTrue(SteamGameProcess.running("351710", proc))
    }

    @Test fun aKnownGameProcessIsCheckedBeforeEveryOtherProcess() {
        val proc = tmp.newFolder("proc")
        fun process(pid: String, vararg args: String) = File(proc, pid).apply { mkdirs() }.resolve("cmdline").writeBytes(cmdline(*args))
        process("100", "reaper", "SteamLaunch", "AppId=1")
        process("200", "reaper", "SteamLaunch", "AppId=1")
        assertEquals("200", SteamGameProcess.runningPid("1", "200", proc))
        File(proc, "200/cmdline").writeBytes(cmdline("bash"))
        assertEquals("100", SteamGameProcess.runningPid("1", "200", proc))
        assertEquals("100", SteamGameProcess.runningPid("1", "999", proc))
        File(proc, "100").deleteRecursively()
        assertNull(SteamGameProcess.runningPid("1", "100", proc))
        assertNull(SteamGameProcess.runningPid("2", null, proc))
    }

    @Test fun onlyTheRunningCurrentGameCountsAsAlreadyRunning() {
        val proc = tmp.newFolder("proc-relaunch")
        File(proc, "200").apply { mkdirs() }.resolve("cmdline")
            .writeBytes(cmdline("reaper", "SteamLaunch", "AppId=584400", "--", "proton", "waitforexitandrun", "SonicMania.exe"))
        assertTrue(SteamGameProcess.alreadyRunning("584400", "584400", proc))
        assertFalse(SteamGameProcess.alreadyRunning("584400", "311340", proc))
        assertFalse(SteamGameProcess.alreadyRunning("311340", "311340", proc))
        assertFalse(SteamGameProcess.alreadyRunning("584400", null, proc))
        val shortcutId = ((584400uL shl 32) or 0x02000000uL).toString()
        assertTrue(SteamGameProcess.alreadyRunning(shortcutId, "584400", proc))
        assertTrue(SteamGameProcess.alreadyRunning("584400", shortcutId, proc))
    }

    @Test fun aGameIsPlayingButItsInstallScriptsAreNot() {
        val reaper = "/root/.local/share/Steam/steamrtarm64/reaper"
        assertTrue(SteamGameProcess.playing(cmdline(reaper, "SteamLaunch", "AppId=424840", "--", "proton", "waitforexitandrun", "game.exe")))
        assertFalse(SteamGameProcess.playing(cmdline(reaper, "SteamLaunch", "AppId=424840", "Install=1", "--", "proton", "run", "setup.exe")))
        assertFalse(SteamGameProcess.playing(cmdline("proton", "waitforexitandrun", "setup.exe")))
        assertFalse(SteamGameProcess.playing(cmdline("pgrep", "-f", "SteamLaunch AppId=[0-9]")))
    }

    @Test fun anyLauncherCommandLineCountsAsRunning() {
        fun args(vararg values: String) = cmdline(*values)
        assertTrue(SteamGameProcess.matches(args("proton", "waitforexitandrun", "game.exe")))
        assertTrue(SteamGameProcess.matches(args("reaper", "SteamLaunch", "AppId=1")))
        assertFalse(SteamGameProcess.matches(args("reaper", "SteamLaunch")))
        assertFalse(SteamGameProcess.matches(args("reaper", "SteamLaunch", "Install=1", "AppId=1")))
        assertFalse(SteamGameProcess.matches(args("sh", "-c", "proton waitforexitandrun")))
        val buffer = args("x", "waitforexitandrun")
        assertFalse(SteamGameProcess.matches(buffer, buffer.size - 3))
    }

    @Test fun theLastMatchIsRecheckedAndForgottenWhenItExits() {
        val proc = tmp.newFolder("proc")
        fun process(pid: Int, vararg values: String) =
            File(proc, "$pid").apply { mkdirs(); File(this, "cmdline").writeBytes(cmdline(*values)) }
        process(10, "steam")
        val game = process(20, "reaper", "SteamLaunch", "AppId=5")
        assertTrue(SteamGameProcess.running(proc))
        assertTrue(SteamGameProcess.running(proc))
        game.deleteRecursively()
        assertFalse(SteamGameProcess.running(proc))
        process(30, "proton", "waitforexitandrun")
        assertTrue(SteamGameProcess.running(proc))
    }
}
