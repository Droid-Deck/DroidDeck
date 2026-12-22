package com.droiddeck.launcher.session

import com.droiddeck.launcher.ui.MainMenuLayout
import com.droiddeck.launcher.ui.QamFit
import com.droiddeck.launcher.ui.QamLayout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class SteamQamTest {
    @Test fun findsTheQuickAccessPageAndKeepsOnlyItsPath() {
        val json = """[
            {"title":"SP BPM_uid0","webSocketDebuggerUrl":"ws://127.0.0.1:8080/devtools/page/AAA"},
            {"title":"QuickAccess_uid2","webSocketDebuggerUrl":"ws://127.0.0.1:8080/devtools/page/0F3A-b9"}
        ]"""
        assertEquals(SteamQam.Target(4321, "/devtools/page/0F3A-b9"), SteamQam.parseTarget(4321, json))
    }

    @Test fun readsTheTargetListByContentLengthWithoutWaitingForClose() {
        val stream = object : java.io.InputStream() {
            val bytes = "HTTP/1.1 200 OK\r\nContent-Type: application/json\r\nContent-Length: 4\r\n\r\n[{}]".toByteArray()
            var at = 0
            override fun read(): Int = if (at < bytes.size) bytes[at++].toInt() and 0xff else error("read past the response")
        }
        assertEquals("[{}]", SteamQam.httpBody(stream))
    }

    @Test fun ignoresMissingOrForeignDebuggerUrls() {
        assertNull(SteamQam.parseTarget(1, """[{"title":"SP BPM_uid0","webSocketDebuggerUrl":"ws://127.0.0.1:1/devtools/page/A"}]"""))
        assertNull(SteamQam.parseTarget(1, """[{"title":"QuickAccess_uid2"}]"""))
        assertNull(SteamQam.parseTarget(1, """[{"title":"QuickAccess_uid2","webSocketDebuggerUrl":"ws://x/devtools/page/A?b=1"}]"""))
    }

    @Test fun holdingIsALeaseAndReleasingEndsIt() {
        assertTrue(SteamQam.script(true, owner = 7).contains(SteamQam.leaseScript(true, 7)))
        assertTrue(SteamQam.script(false, owner = 7).contains(SteamQam.leaseScript(false, 7)))
        assertTrue(SteamQam.newOwner() < SteamQam.newOwner())
    }

    /** Runs the lease steps in Node, in order, and returns which owner holds a live lease afterwards (0 for none). */
    private fun leaseAfter(vararg steps: Pair<Boolean, Long>): Long? = runLease(steps.toList(), "g.__ddQamUntil > Date.now() ? g.__ddQamOwner : 0")?.toLongOrNull()

    /** Runs lease steps (on, owner, aspect) in Node and returns [result], a JS expression over `g`. */
    private fun runLease(steps: List<Any>, result: String): String? {
        val node = runCatching { ProcessBuilder("node", "--version").start().waitFor() == 0 }.getOrDefault(false)
        org.junit.Assume.assumeTrue("node is not installed", node)
        val program = "const g = {};\n" + steps.joinToString("\n") { step ->
            when (step) {
                is Triple<*, *, *> -> SteamQam.leaseScript(step.first as Boolean, step.second as Long, step.third as Float)
                is SplitStep -> SteamQam.leaseScript(true, step.owner, 0.5f, step.split)
                is Pair<*, *> -> if (step.second == EXPIRE) "g.__ddQamUntil = Date.now() - 1;" else SteamQam.leaseScript(step.first as Boolean, step.second as Long)
                else -> error("unknown step $step")
            }
        } +
            "\nprocess.stdout.write(String($result));"
        val p = ProcessBuilder("node", "-e", program).redirectErrorStream(true).start()
        val out = p.inputStream.bufferedReader().readText().trim()
        assertEquals(out, 0, p.waitFor())
        return out
    }

    @Test fun aLateRequestFromAnOldPanelLeavesItsReplacementsLease() {
        // The replacement takes the lease, then the old panel's in-flight hold lands, then its release.
        assertEquals(2L, leaseAfter(true to 2L, true to 1L, false to 1L))
        // The old panel's release alone does not end the replacement's lease either.
        assertEquals(2L, leaseAfter(true to 1L, true to 2L, false to 1L))
        // A panel releases its own lease.
        assertEquals(0L, leaseAfter(true to 2L, false to 2L))
        // With no live lease, any panel can take it: after a release, or once a newer panel's lease has run out.
        assertEquals(1L, leaseAfter(true to 2L, false to 2L, true to 1L))
        assertEquals(1L, leaseAfter(true to 2L, false to EXPIRE, true to 1L))
        // A rejected hold from an older panel leaves the newer panel's layout alone.
        assertEquals("1.5", runLease(listOf(Triple(true, 2L, 1.5f), Triple(true, 1L, 0.75f)), "g.__ddQamAspect"))
        assertEquals("0.75", runLease(listOf(Triple(true, 2L, 1.5f), Triple(false, 2L, 0f), Triple(true, 1L, 0.75f)), "g.__ddQamAspect"))
    }

    @Test fun readsWhetherTheMenuIsShownOnTheTopScreen() {
        assertEquals(SteamQam.Hold(2, false), SteamQam.parseHold("[2,0]"))
        assertEquals(SteamQam.Hold(2, true), SteamQam.parseHold("[2,1]"))
        assertNull(SteamQam.parseHold("2"))
    }

    @Test fun theQuickAccessButtonTogglesTheTopScreenAndTheWideLayoutFollows() {
        val script = SteamQam.script(true)
        assertTrue(script.contains("const ours = () => held() && !g.__ddQamTop && (m.m_eOpenSideMenu === QAM || (probing() && m.m_eOpenSideMenu === MAIN));"))
        assertTrue(script.contains("if (press !== g.__ddQamPress) {"))
        assertTrue(QamLayout.contentScript(true).contains("max-width: none !important"))
        assertFalse(QamLayout.contentScript(false).contains("max-width: none"))
        // The empty in-game button-hint footer is hidden only while the menu is parked, in every layout.
        assertTrue(QamLayout.contentScript(false, parked = true).contains("#Footer { display: none !important; }"))
        assertFalse(QamLayout.contentScript(false).contains("#Footer"))
    }

    @Test fun contentBoundsAreCachedUntilTheDomOrViewportChanges() {
        val script = QamLayout.contentScript(true)
        assertTrue(script.contains("g.__ddQamBounds"))
        assertTrue(script.contains("new MutationObserver"))
        assertTrue(script.contains("attributeFilter: ['class', 'style']"))
        assertTrue(script.contains("document.getAnimations().some(a => a.playState === 'running')"))
        assertTrue(script.contains("if (!c.dirty && c.w === w && c.h === h && c.d === d && c.css === css)"))
        assertTrue(script.contains("c.css === css"))
        assertTrue(script.contains("c.css = css; c.right = right; c.dirty = animating;"))
        assertTrue(script.contains("addEventListener('resize', c.resize)"))
    }

    @Test fun theMenuIsLaidOutAtThePanelsShapeOnlyWhileHeld() {
        assertTrue(SteamQam.script(true, 1.5f, owner = 3).contains("g.__ddQamOwner = 3; g.__ddQamUntil = Date.now() + ${SteamQam.LEASE_MS}; g.__ddQamAspect = 1.5; g.__ddQamSplit = false; }"))
        assertFalse(SteamQam.script(true).contains("g.__ddQamAspect ="))
        assertFalse(SteamQam.script(false, 1.5f).contains("g.__ddQamAspect ="))
    }

    @Test fun aSteamDialogOverTheGameGetsTheInput() {
        val script = SteamQam.script(true)
        assertTrue(script.contains("t.m_ID?.startsWith(\"ModalDialogOverlay\") && t.m_Root?.m_element?.isConnected"))
        assertTrue(script.contains("if (dialog && !g.__ddQamTop) {"))
        assertTrue(script.indexOf("if (dialog && !g.__ddQamTop)") < script.indexOf("g.__ddQamDecky = decky;"))
    }

    @Test fun theRelayAnswersWithItsPortAndSecret() {
        assertEquals(41234 to "0123456789abcdef0123456789abcdef", SteamQam.parseRelay("41234 0123456789abcdef0123456789abcdef\n"))
        assertNull(SteamQam.parseRelay("41234"))
        assertNull(SteamQam.parseRelay("41234 not-a-secret"))
        assertNull(SteamQam.parseRelay(null))
    }

    @Test fun whileHeldTheMenuStaysOffTheTopScreenAndOutOfTheGamesWay() {
        val script = SteamQam.script(true)
        assertTrue(script.contains("return without >= 2 ? v : 1;"))
        assertTrue(script.contains("if (w > 0 && ours() && isQam(v)) { x = parkX(); [w, h] = size(w, h); }"))
        assertTrue(script.contains("/^(QuickAccess|MainMenu)/.test(nav.m_LastActiveNavTree?.m_ID ?? \"\")"))
        assertTrue(script.contains("if (m.m_eOpenSideMenu === QAM) m.CloseSideMenus();"))
    }

    @Test fun theMenuFillsTheHeightAndCentresAndTouchesMapBack() {
        val (scale, left) = QamLayout.fit(1280f, 832f, 400f, 640f)
        assertEquals(1.3f, scale, 0.001f)
        assertEquals((1280f - 520f) / 2f, left, 0.001f)
        val (x, y) = QamLayout.toCss(left + 130f, 260f, scale, left)
        assertEquals(100f, x, 0.001f)
        assertEquals(200f, y, 0.001f)
    }

    @Test fun aNarrowMenuCanSitLeftOrRight() {
        assertEquals(0f, QamLayout.fit(1280f, 832f, 400f, 640f, -1).second, 0.001f)
        assertEquals(1280f - 520f, QamLayout.fit(1280f, 832f, 400f, 640f, 1).second, 0.001f)
        assertEquals(0f, QamLayout.fit(1280f, 832f, 1280f, 640f, 1).second, 0.001f)
    }

    @Test fun theLayoutButtonCyclesFullLeftCenterRightSplit() {
        assertEquals(listOf(QamFit.LEFT, QamFit.CENTER, QamFit.RIGHT, QamFit.SPLIT, QamFit.FULL), QamFit.entries.map { it.next })
        assertEquals(QamFit.SPLIT, QamFit.from("split"))
        assertEquals(QamFit.FULL, QamFit.from(null))
        assertEquals(QamFit.RIGHT, QamFit.from("right"))
        assertEquals(QamFit.FULL, QamFit.from("sideways"))
    }

    @Test fun aWideMenuFitsTheWidth() {
        val (scale, left) = QamLayout.fit(1280f, 832f, 1280f, 640f)
        assertEquals(1f, scale, 0.001f)
        assertEquals(0f, left, 0.001f)
    }

    @Test fun findsTheMainMenuPageBesideQuickAccess() {
        val json = """[
            {"title":"MainMenu_uid2","webSocketDebuggerUrl":"ws://127.0.0.1:8080/devtools/page/M41N"},
            {"title":"QuickAccess_uid2","webSocketDebuggerUrl":"ws://127.0.0.1:8080/devtools/page/0F3A-b9"}
        ]"""
        assertEquals(SteamQam.Target(4321, "/devtools/page/0F3A-b9", "/devtools/page/M41N"), SteamQam.parseTarget(4321, json))
        assertNull(SteamQam.parseTarget(1, """[{"title":"MainMenu_uid2","webSocketDebuggerUrl":"ws://127.0.0.1:1/devtools/page/A"}]"""))
    }

    @Test fun theSplitLayoutIsPartOfTheLease() {
        assertEquals("true", runLease(listOf(SplitStep(1L, true)), "g.__ddQamSplit"))
        // A rejected hold from an older panel leaves the newer panel's split choice alone.
        assertEquals("true", runLease(listOf(SplitStep(2L, true), SplitStep(1L, false)), "g.__ddQamSplit"))
        assertTrue(SteamQam.script(true, 0.5f, owner = 3, split = true).contains("g.__ddQamSplit = true; }"))
    }

    @Test fun onlyTheQuickAccessViewIsParked() {
        val script = SteamQam.script(true, 1.3f, owner = 3)
        // Store and other web pages live in the header's view, which keeps the bounds Steam gives it.
        assertTrue(script.contains("const isQam = (v) => !v.__ddMain && v !== headerView() &&"))
        assertTrue(script.contains("if (on && m.m_eOpenSideMenu === QAM && !v.__ddMain && v !== headerView()) {"))
        assertTrue(script.contains("if (!isQam(v)) {"))
        // A parked menu leaves the Store page unfrosted.
        assertTrue(script.contains("inst.__ddQamGlass.call(this, ours() ? 0 : e)"))
    }

    @Test fun mainMenuDiscoveryRecoversAfterFailedProbes() {
        val script = SteamQam.script(true, 1.3f, owner = 3, split = true)
        assertTrue(script.contains("if (split() !== !!g.__ddQamSplitOn) { g.__ddQamSplitOn = split(); if (split()) g.__ddMainProbes = 0; }"))
        assertTrue(script.contains("if ((g.__ddMainProbes || 0) >= 3 && Date.now() - (g.__ddMainProbeLast || 0) > 30000) g.__ddMainProbes = 0;"))
    }

    @Test fun theMainMenuStaysInPlaceOnlyWhileParked() {
        val script = SteamQam.script(true, 0.5f, owner = 3, split = true)
        assertTrue(script.contains("transform: none !important"))
        assertTrue(script.contains("mainStyle(!!mv && mainParked() && !probing());"))
        // Steam sizing the main menu for the top screen drops the parked style at once.
        assertTrue(script.contains("if (v.__ddMain && w > 0) mainStyle(false);"))
    }

    @Test fun backdropScanningIsCachedUntilTheDomOrViewportChanges() {
        val script = SteamQam.script(true)
        assertTrue(script.contains("g.__ddQamBackdrop"))
        assertTrue(script.contains("new MutationObserver((records) => {"))
        assertTrue(script.contains("known: new WeakSet()"))
        assertTrue(script.contains("if (cache.known.has(e)) {"))
        assertTrue(script.contains("e.style.setProperty(\"visibility\", \"hidden\", \"important\");"))
        assertTrue(script.contains("cache.known.add(e)"))
        assertTrue(script.contains("if (!cache.dirty) return;"))
        assertTrue(script.contains("if (!hide) {\n                for (const e of doc.querySelectorAll(\"div\")) {"))
        assertTrue(script.contains("if (e.dataset.ddQam) { e.style.removeProperty(\"visibility\"); delete e.dataset.ddQam; }"))
        assertTrue(script.contains("if (!e.isConnected) { if (e.dataset.ddQam) { e.style.removeProperty(\"visibility\"); delete e.dataset.ddQam; } cache.elements.delete(e); }"))
        assertTrue(script.contains("cache.observer.disconnect()"))
        assertTrue(script.contains("delete g.__ddQamBackdrop"))
        assertTrue(script.contains("attributeFilter: [\"class\", \"style\"]"))
        assertTrue(script.contains("addEventListener(\"resize\", cache.resize)"))
        val observer = Regex("cache\\.observer = new MutationObserver\\((\\(records\\) => \\{.*?\\n                \\})\\);", RegexOption.DOT_MATCHES_ALL)
            .find(script)?.groupValues?.get(1) ?: error("backdrop mutation callback not found")
        val resize = Regex("cache\\.resize = (\\(\\) => \\{.*?\\});")
            .find(script)?.groupValues?.get(1) ?: error("backdrop resize callback not found")
        val harness = """
            const cache = { dirty: false };
            let rescans = 0;
            const rescan = () => { if (cache.dirty) { cache.dirty = false; rescans++; } };
            const mutation = ${observer};
            mutation([]);
            rescan();
            if (rescans !== 1) throw Error("DOM mutation did not trigger a rescan");
            const onResize = ${resize};
            onResize();
            rescan();
            if (rescans !== 2) throw Error("resize did not trigger a rescan");
        """.trimIndent()
        val node = runCatching { ProcessBuilder("node", "--version").start().waitFor() == 0 }.getOrDefault(false)
        org.junit.Assume.assumeTrue("node is not installed", node)
        val p = ProcessBuilder("node", "-e", harness).redirectErrorStream(true).start()
        val out = p.inputStream.bufferedReader().readText()
        assertEquals(out, 0, p.waitFor())
    }

    @Test fun theScriptsParse() {
        val node = runCatching { ProcessBuilder("node", "--version").start().waitFor() == 0 }.getOrDefault(false)
        org.junit.Assume.assumeTrue("node is not installed", node)
        val scripts = listOf(SteamQam.script(true, 0.5f, 3, split = true), SteamQam.script(false, owner = 3),
            QamLayout.contentScript(true), MainMenuLayout.CONTENT_SCRIPT)
        val program = scripts.joinToString(";") { "new Function(" + org.json.JSONObject.quote(it) + ")" }
        // Passed on stdin: Windows argument quoting would mangle the quotes in the scripts.
        val p = ProcessBuilder("node").redirectErrorStream(true).start()
        p.outputStream.use { it.write(program.toByteArray()) }
        val out = p.inputStream.bufferedReader().readText()
        assertEquals(out, 0, p.waitFor())
    }

    private data class SplitStep(val owner: Long, val split: Boolean)

    private companion object {
        /** A lease step that lets the current lease run out. */
        const val EXPIRE = -1L
    }
}
