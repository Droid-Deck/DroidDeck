package com.droiddeck.launcher

import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class SessionActivityProtonSeedTest {
    private fun body(file: String, signature: String): String {
        val code = File("src/main/java/com/droiddeck/launcher/$file").readText()
        val start = code.indexOf(signature)
        assertTrue("$signature is missing from $file", start >= 0)
        var depth = 0
        var opened = false
        for (i in code.indexOf('{', start) until code.length) {
            when (code[i]) {
                '{' -> { depth++; opened = true }
                '}' -> if (--depth == 0 && opened) return code.substring(start, i + 1)
            }
        }
        return code.substring(start)
    }

    @Test fun theSessionInstallsTheProtonItsStartCheckWaitsFor() {
        val needed = File("src/main/java/com/droiddeck/launcher/runtime/DesktopCatalog.kt").readText()
        assertTrue(Regex("""fun protonSeedNeeded[^=]*=\s*if \(useOwnProtonSeed\(context\)\) ownProtonMissing\(context\)""").containsMatchIn(needed))
        assertTrue(needed.contains("ownSourceVisible(context) || !ownProtonMissing(context)"))

        val install = body("SessionActivity.kt", "private fun installProton(")
        val route = install.indexOf("useOwnProtonSeed(this)) return installOwnProton()")
        assertTrue("installProton must install DroidDeck-Proton when ownProtonFirst is on", route >= 0)
        assertTrue("the Valve Proton seed must only be fetched after the ownProtonFirst route",
            route < install.indexOf("STEAM_SEED_URL"))

        val own = body("SessionActivity.kt", "private fun installOwnProton(")
        assertTrue(own.contains("DesktopCatalog.ownProtonMissing(this)) return null"))
        assertTrue(own.contains("val tool = ownProtonTool()"))
        val tool = body("SessionActivity.kt", "private fun ownProtonTool(")
        assertTrue(tool.contains("extras.tools.first { it.id == extras.OWN }"))
        assertTrue(own.contains("extras.install(this, tool, cancellation, startingSession = true)"))
    }

    @Test fun theStartupLabelDoesNotCallDroidDeckProtonValveProton() {
        val start = body("SessionActivity.kt", "private fun installThenStart(")
        val install = body("SessionActivity.kt", "private fun installProton(")
        assertTrue(start.contains("first == PROTON_LINES") && start.contains("R.string.pextra_installing, ownProtonTool().name"))
        assertTrue(install.indexOf("return installOwnProton()") in 0 until install.indexOf("PROTON_LINES.downloading"))
    }

    @Test fun startupInstallKeepsTheForegroundNotificationUntilItFinishes() {
        val own = body("SessionActivity.kt", "private fun installOwnProton(")
        val hold = own.indexOf("installService.holdForPackage(")
        assertTrue(hold >= 0 && hold < own.indexOf("extras.install("))
        assertTrue(own.contains("installService.packageProgress(label, percent)"))
        assertTrue(Regex("""finally\s*\{\s*release\(\)""").containsMatchIn(own))
    }

    @Test fun stoppingStartupCancelsMetadataAndChecksumRequests() {
        val file = "session/ProtonExtras.kt"
        val install = body(file, "private fun installNow(")
        assertTrue(install.contains("findLatestAsset(context, tool, cancelled)"))
        val verification = body(file, "internal fun verifyArchive(")
        assertTrue(verification.contains("GitHubArtifacts.readBuiltInChecksum("))
        assertTrue(verification.contains("asset.tag, checksum, cancelled"))
        val discovery = body(file, "internal fun findLatestAsset(")
        for (lookup in listOf("firstBuiltInMatch", "refreshReleases")) {
            val call = discovery.substringAfter("GitHubArtifacts.$lookup(", "").substringBefore(") {").substringBefore("\n            )")
            assertTrue("$lookup must receive cancellation", call.contains("cancelled = cancelled"))
        }
    }

    @Test fun optionalSyncPacksDoNotBlockTheStartupInstall() {
        val file = "session/ProtonExtras.kt"
        val entry = body(file, "fun install(context:")
        val placement = body(file, "private fun finishPlacement(")
        assertTrue(entry.contains("installNow(context, tool, cancelled, startingSession, retryDirectory, onProgress)"))
        val guard = placement.indexOf("if (!startingSession && EsyncPacks.enabled(context))")
        assertTrue(guard >= 0 && guard < placement.indexOf("EsyncPacks.fetchInBackground(context, LinuxRuntime.rootDir(context))"))
        val service = File("src/main/java/com/droiddeck/launcher/session/SessionService.kt").readText()
        assertTrue(service.contains("EsyncPacks.fetchInBackground(this, root)"))
    }

    @Test fun stoppingDuringVerificationDoesNotExtractTheArchive() {
        val install = body("session/ProtonExtras.kt", "private fun installNow(")
        val verification = install.indexOf("if (verified == null)")
        val cancel = install.indexOf("if (cancelled?.asBoolean == true) return context.getString(R.string.pextra_interrupted)", verification)
        val extraction = install.indexOf("process.start()")
        assertTrue(verification >= 0 && cancel > verification && extraction > cancel)
    }

    @Test fun aCancelledPendingRegistrationStaysRetryable() {
        val placement = body("session/ProtonExtras.kt", "private fun finishPlacement(")
        assertTrue(placement.contains("cancelled: BooleanSupplier? = null"))
        assertTrue(placement.indexOf("prepareRegistration(") in 0 until placement.indexOf("commitRegistration("))
        val preparation = body("session/ProtonExtras.kt", "private fun prepareRegistration(")
        val waited = preparation.indexOf("val status = register.waitFor()")
        assertTrue(waited >= 0)
        assertTrue(preparation.contains("reconcilePendingRegistration(context)"))
        assertTrue(preparation.indexOf("if (cancelled?.asBoolean == true)", waited) > waited)
    }

    @Test fun aPendingPublicationTakesPrecedenceOverTheStartupInstalledCheck() {
        val file = "session/ProtonExtras.kt"
        val entry = body(file, "fun install(context:")
        assertTrue(entry.contains("installed(context, tool) != null && pendingPlacement(context, tool) == null"))
        val install = body(file, "private fun installNow(")
        assertTrue(install.indexOf("pendingPlacement(context, tool)") in 0 until install.indexOf("findLatestAsset("))
        assertTrue(install.substringBefore("findLatestAsset(").contains("allowCommittedAdoption = true"))
    }
}
