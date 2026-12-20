package com.droiddeck.launcher.session

import android.content.Context
import com.droiddeck.launcher.agent.AgentGuest
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

// Steam renders the quick access menu only while it is open. While the app holds it, the menu is kept open with its
// browser view placed outside the Big Picture window, composition capped at "notification" so gamescope keeps the game
// focused, and gamepad focus on the main UI. The hold is a lease the app renews, so Steam recovers if the app goes away.
object SteamQam {
    /** [mainPath] is Steam's main menu page, shown beside the quick access menu in the split layout. */
    data class Target(val port: Int, val path: String, val mainPath: String? = null)

    const val MAIN_MENU = 1
    const val QUICK_ACCESS = 2

    /** Height in CSS pixels both menus are laid out at in the split layout, so they show at one scale. */
    const val SPLIT_CSS_HEIGHT = 480

    /** Steam's own width for the main menu; quick access takes the rest of the panel. */
    const val MAIN_CSS_WIDTH = 240

    /** Holds the parked main menu in place and spreads its item rows (not dividers) over the full height, at most 80 px each. */
    private const val MAIN_PARKED_CSS =
        ".BasicUI > .Panel { transform: none !important; width: 100% !important; height: 100% !important; margin: 0 !important; } " +
            ".BasicUI > .Panel > :has(> .Focusable) { flex: 1 1 0 !important; height: auto !important; max-height: 80px; } " +
            ".BasicUI > .Panel > :has(> .Focusable) > .Panel { height: 100% !important; }"
    const val LEASE_MS = 5_000
    private const val TAG = "SteamQam"
    private const val EVAL_MS = 6_000L

    private val owners = java.util.concurrent.atomic.AtomicLong(0)

    /** A new panel's lease owner: later panels get larger numbers, also across app restarts. */
    fun newOwner(): Long = owners.updateAndGet { maxOf(it + 1, System.currentTimeMillis()) }

    /**
     * Takes or renews the lease for [owner], or releases it. A live lease held by a newer panel is never taken back by an
     * older one, so a late request from a panel being torn down cannot end its replacement's lease or change its layout.
     */
    internal fun leaseScript(on: Boolean, owner: Long, aspect: Float = 0f, split: Boolean = false): String =
        if (on) "if (!(g.__ddQamUntil > Date.now()) || !(g.__ddQamOwner > $owner)) { g.__ddQamOwner = $owner; g.__ddQamUntil = Date.now() + $LEASE_MS;" +
            (if (aspect > 0f) " g.__ddQamAspect = $aspect;" else "") + " g.__ddQamSplit = $split; }"
        else "if (g.__ddQamOwner === $owner) g.__ddQamUntil = 0;"

    /**
     * [aspect] is the panel's width over height: the menu is laid out at that shape so every tab shows at one scale. With
     * [split], Steam's main menu is kept rendered at its own width beside the quick access menu, which gets the rest.
     */
    internal fun script(on: Boolean, aspect: Float = 0f, owner: Long = 0, split: Boolean = false): String = """(() => {
        const g = globalThis, QAM = 2, MAIN = 1;
        const W = SteamUIStore.WindowStore.SteamUIWindows[0];
        const m = W.MenuStore, c = W.m_CompositionStateStore;
        const nav = W.m_FocusNavContext;
        const popup = g_PopupManager.GetExistingPopup("SP BPM_uid0");
        const held = () => g.__ddQamUntil > Date.now();
        const split = () => held() && g.__ddQamSplit === true;
        // Steam's views carry no names: the main menu's is the one Steam focuses while the main menu is open. Until Steam
        // has shown it, the main menu is opened once with its view parked like the quick access menu's.
        const probing = () => g.__ddMainProbe > Date.now();
        const ours = () => held() && !g.__ddQamTop && (m.m_eOpenSideMenu === QAM || (probing() && m.m_eOpenSideMenu === MAIN));
        const width = (h) => g.__ddQamAspect > 0 ? Math.round(h * g.__ddQamAspect) : 0;
        const parkX = () => popup.m_popup.innerWidth + 64;
        const mainSize = () => [$MAIN_CSS_WIDTH, $SPLIT_CSS_HEIGHT];
        const qamSplitSize = () => [Math.max(Math.round($SPLIT_CSS_HEIGHT * (g.__ddQamAspect > 0 ? g.__ddQamAspect : 1)) - $MAIN_CSS_WIDTH, 320), $SPLIT_CSS_HEIGHT];
        const size = (w, h) => split() ? qamSplitSize() : [width(h) || w, h];
        const mainView = () => views().find(v => v.__ddMain);
        // Only the quick access view is parked: the one Steam focuses while quick access is open. Before Steam has
        // focused it, any view but the main menu's and the header's web page (Store and other pages) may be it.
        const headerView = () => W.m_HeaderStore?.m_currentBrowserAndBackstack?.m_browserView;
        const isQam = (v) => !v.__ddMain && v !== headerView() &&
            (!!v.__ddQamView || !views().some(o => o.__ddQamView) || (probing() && m.m_eOpenSideMenu === MAIN));
        const mainParked = () => split() && (m.m_eOpenSideMenu !== MAIN || probing());
        const mainDoc = () => {
            for (const s of SteamUIStore.m_GamepadNavigationManager?.m_rgGamepadInputSources || []) {
                try { const d = s.m_targetWindow?.document; if (d?.title?.startsWith("MainMenu")) return d; } catch (e) {}
            }
            return null;
        };
        // Steam slides the main menu out whenever it is not the open side menu; parked, it stays in place and fills its view.
        const mainStyle = (on) => {
            const d = mainDoc();
            let s = d?.getElementById("dd-main-split");
            if (!on) { s?.remove(); return; }
            if (!d?.head) return;
            if (!s) { s = d.createElement("style"); s.id = "dd-main-split"; d.head.appendChild(s); }
            if (s.textContent !== "$MAIN_PARKED_CSS") s.textContent = "$MAIN_PARKED_CSS";
        };
        if (!c.__ddQam) {
            c.__ddQam = c.ComputeOverallMinimumRequestedComposition;
            m.__ddQam = m.OnMenuDeactivated;
            m.OnMenuDeactivated = function (d) { if (d === QAM && held() && !g.__ddQamTop) return; return m.__ddQam.call(this, d); };
        }
        if (c.__ddQamV !== 2) {
            c.__ddQamV = 2;
            // Only the menu's own overlay request is lowered: a dialog over the game still needs Steam to take input.
            c.ComputeOverallMinimumRequestedComposition = function (...a) {
                const v = c.__ddQam.apply(this, a);
                if (v !== 2 || !ours()) return v;
                m.IsSideMenuVisible = () => false;
                m.IsSideMenuInteractable = () => false;
                let without;
                try { without = c.__ddQam.apply(this, a); } finally { delete m.IsSideMenuVisible; delete m.IsSideMenuInteractable; }
                return without >= 2 ? v : 1;
            };
        }
        // Steam frosts its Store page while a side menu is open; a parked menu is not over it.
        const inst = m.m_Instance;
        if (inst?.SetStoreBrowserGlass && !inst.__ddQamGlass) {
            inst.__ddQamGlass = inst.SetStoreBrowserGlass;
            inst.SetStoreBrowserGlass = function (e) { return inst.__ddQamGlass.call(this, ours() ? 0 : e); };
        }
        const glass = () => {
            const on = !ours() && m.m_eOpenSideMenu !== 0;
            if (g.__ddQamGlassOn === on) return;
            g.__ddQamGlassOn = on;
            inst?.SetStoreBrowserGlass?.(m.m_eOpenSideMenu);
        };
        const views = () => popup?.m_rgChildBrowserViews || [];
        const backdrop = (hide) => {
            const doc = popup?.m_popup?.document;
            if (!doc) return;
            let cache = g.__ddQamBackdrop;
            if (!cache || cache.doc !== doc) {
                cache?.observer?.disconnect();
                cache?.doc?.defaultView?.removeEventListener("resize", cache.resize);
                cache = g.__ddQamBackdrop = { doc, dirty: true, elements: new Set(), known: new WeakSet(), observer: null, resize: null };
                cache.observer = new MutationObserver((records) => {
                    cache.dirty = true;
                    for (const r of records) for (const n of r.addedNodes) {
                        if (n.nodeType !== 1) continue;
                        const pending = [n];
                        while (pending.length) {
                            const e = pending.pop();
                            if (cache.known.has(e)) {
                                e.dataset.ddQam = "1";
                                e.style.setProperty("visibility", "hidden", "important");
                                cache.elements.add(e);
                            }
                            pending.push(...(e.children || []));
                        }
                    }
                });
                cache.observer.observe(doc.documentElement, { subtree: true, childList: true, attributes: true, attributeFilter: ["class", "style"] });
                cache.resize = () => { cache.dirty = true; };
                doc.defaultView?.addEventListener("resize", cache.resize);
            }
            if (!hide) {
                for (const e of doc.querySelectorAll("div")) {
                    if (e.dataset.ddQam) { e.style.removeProperty("visibility"); delete e.dataset.ddQam; }
                }
                cache.elements.clear();
                cache.observer.disconnect();
                doc.defaultView?.removeEventListener("resize", cache.resize);
                delete g.__ddQamBackdrop;
                return;
            }
            if (!cache.dirty) return;
            cache.dirty = false;
            for (const e of cache.elements) if (!e.isConnected) { if (e.dataset.ddQam) { e.style.removeProperty("visibility"); delete e.dataset.ddQam; } cache.elements.delete(e); }
            for (const e of doc.querySelectorAll("div")) {
                if (e.dataset.ddQam) { cache.known.add(e); cache.elements.add(e); continue; }
                const s = getComputedStyle(e), r = e.getBoundingClientRect(), v = doc.defaultView;
                if (s.backdropFilter && s.backdropFilter !== "none" && r.width >= v.innerWidth - 2 && r.height >= v.innerHeight - 2) {
                    e.dataset.ddQam = "1";
                    e.style.setProperty("visibility", "hidden", "important");
                    cache.known.add(e);
                    cache.elements.add(e);
                }
            }
        };
        const keep = () => {
            for (const v of views()) {
                if (!v.__ddQam) v.__ddQam = v.SetBounds;
                if (v.__ddQamW === 4) continue;
                v.__ddQamW = 4;
                v.__ddQamVis = v.__ddQamVis || v.SetVisible;
                v.__ddQamFocus = v.__ddQamFocus || v.SetFocus;
                v.SetBounds = function (x, y, w, h, ...r) {
                    if (v.__ddMain && mainParked()) {
                        if (w > 0) v.__ddMainAsked = [x, y, w, h];
                        [w, h] = mainSize();
                        v.__ddMainOn = true; v.__ddMainW = w; v.__ddMainH = h;
                        return v.__ddQam.call(this, parkX(), 0, w, h, ...r);
                    }
                    if (v.__ddMain && w > 0) mainStyle(false);
                    v.__ddAsked = [x, y, w, h];
                    if (w > 0 && ours() && isQam(v)) { x = parkX(); [w, h] = size(w, h); }
                    v.__ddAt = x;
                    v.__ddW = w;
                    v.__ddH = h;
                    return v.__ddQam.call(this, x, y, w, h, ...r);
                };
                v.SetVisible = function (on, ...r) {
                    return v.__ddQamVis.call(this, on || (!!v.__ddMain && mainParked()), ...r);
                };
                v.SetFocus = function (on, ...r) {
                    if (on && m.m_eOpenSideMenu === MAIN && v !== headerView()) {
                        for (const o of views()) if (o !== v) delete o.__ddMain;
                        v.__ddMain = true;
                        delete v.__ddQamView;
                    }
                    if (on && m.m_eOpenSideMenu === QAM && !v.__ddMain && v !== headerView()) {
                        for (const o of views()) if (o !== v) delete o.__ddQamView;
                        v.__ddQamView = true;
                    }
                    return v.__ddQamFocus.call(this, on, ...r);
                };
            }
            if (g.__ddMainProbe && !probing()) { g.__ddMainProbe = 0; g.__ddMainProbed = true; }
            if (probing() && mainView()) { g.__ddMainProbe = 0; g.__ddMainProbed = true; }
            const mv = mainView();
            if (mv && !probing()) {
                if (mainParked()) {
                    const [w, h] = mainSize();
                    if (!mv.__ddMainOn || mv.__ddMainW !== w || mv.__ddMainH !== h) {
                        mv.__ddQam.call(mv, parkX(), 0, w, h);
                        mv.__ddQamVis.call(mv, true);
                        mv.__ddMainOn = true; mv.__ddMainW = w; mv.__ddMainH = h;
                    }
                } else if (mv.__ddMainOn) {
                    mv.__ddMainOn = false;
                    if (m.m_eOpenSideMenu !== MAIN) { mv.__ddQamVis.call(mv, false); mv.__ddQam.call(mv, 0, 0, 0, 0); }
                    else if (mv.__ddMainAsked) mv.__ddQam.call(mv, ...mv.__ddMainAsked);
                }
            }
            mainStyle(!!mv && mainParked() && !probing());
            glass();
            if (!held()) {
                const parked = !g.__ddQamTop;
                g.__ddQamTop = false;
                g.__ddQamPress = undefined;
                if (!g.__ddQamOn) return;
                g.__ddQamOn = false;
                backdrop(false);
                if (parked && m.m_eOpenSideMenu === QAM) m.CloseSideMenus();
                c.EnsureCorrectComposition?.();
                return;
            }
            // Steam sends the pad to an open side menu, so a dialog over the game would get no input: step aside until it closes.
            const dialog = nav?.m_rgGamepadNavigationTrees?.some(t => t.m_ID?.startsWith("ModalDialogOverlay") && t.m_Root?.m_element?.isConnected);
            if (dialog && !g.__ddQamTop) {
                g.__ddQamPress = W.m_flLastQuickAccessPressMS || 0;
                if (m.m_eOpenSideMenu === QAM) m.CloseSideMenus();
                if (g.__ddQamOn) { g.__ddQamOn = false; backdrop(false); c.EnsureCorrectComposition?.(); }
                return;
            }
            // The Quick Access button shows the menu on the top screen as usual; closing it there parks it again.
            const press = W.m_flLastQuickAccessPressMS || 0;
            if (g.__ddQamPress === undefined) g.__ddQamPress = press;
            if (press !== g.__ddQamPress) {
                g.__ddQamPress = press;
                g.__ddQamTop = !g.__ddQamTop;
                if (!g.__ddQamTop) { if (m.m_eOpenSideMenu === QAM) m.CloseSideMenus(); return; }
                backdrop(false);
                if (m.m_eOpenSideMenu !== QAM) m.OpenQuickAccessMenu(g.__ddQamTab ?? undefined);
                for (const v of views()) if (v.__ddAsked?.[2] > 0) { v.__ddAt = v.__ddAsked[0]; v.__ddW = v.__ddAsked[2]; v.__ddQam.call(v, ...v.__ddAsked); }
                c.EnsureCorrectComposition?.();
                return;
            }
            if (g.__ddQamTop) {
                if (m.m_eOpenSideMenu === QAM) {
                    if (m.m_eQuickAccessTab != null) g.__ddQamTab = m.m_eQuickAccessTab;
                    return;
                }
                g.__ddQamTop = false;
            }
            // Each Split activation gets a fresh probe budget, and a spent one refills after a backoff, so a Steam that was
            // still loading does not leave the main menu undiscovered for good.
            if (split() !== !!g.__ddQamSplitOn) { g.__ddQamSplitOn = split(); if (split()) g.__ddMainProbes = 0; }
            if (split() && !mv) {
                if (probing()) return;
                if ((g.__ddMainProbes || 0) >= 3 && Date.now() - (g.__ddMainProbeLast || 0) > 30000) g.__ddMainProbes = 0;
                if ((g.__ddMainProbes || 0) < 3 && m.m_eOpenSideMenu !== MAIN) {
                    g.__ddMainProbes = (g.__ddMainProbes || 0) + 1;
                    g.__ddMainProbeLast = Date.now();
                    g.__ddMainProbe = Date.now() + 1500;
                    m.OpenMainMenu();
                    c.EnsureCorrectComposition?.();
                    return;
                }
            }
            if (g.__ddMainProbed) {
                g.__ddMainProbed = false;
                if (m.m_eOpenSideMenu === MAIN) m.OpenQuickAccessMenu(g.__ddQamTab ?? undefined);
            }
            const decky = !!g.DeckyPluginLoader?.tabsHook?.qamBrowserViewPatch;
            // Decky hooks the menu after Steam starts; the menu has to unmount for its tab to appear, so reopen on the next tick.
            if (m.m_eOpenSideMenu === QAM && decky && !g.__ddQamDecky) { g.__ddQamDecky = true; m.CloseSideMenus(); return; }
            if (m.m_eOpenSideMenu === 0) {
                m.OpenQuickAccessMenu(g.__ddQamTab ?? undefined);
                g.__ddQamDecky = decky;
                c.EnsureCorrectComposition?.();
            }
            if (m.m_eOpenSideMenu !== QAM) return;
            if (m.m_eQuickAccessTab != null) g.__ddQamTab = m.m_eQuickAccessTab;
            if (!g.__ddQamOn) { g.__ddQamOn = true; c.EnsureCorrectComposition?.(); }
            for (const v of views()) {
                if (v.__ddMain) continue;
                if (!isQam(v)) {
                    // A view parked before the quick access view was known goes back where Steam asked for it.
                    const a = v.__ddAsked;
                    if (a?.[2] > 0 && v.__ddAt >= popup.m_popup.innerWidth) { v.__ddQam.call(v, ...a); v.__ddAt = a[0]; v.__ddW = a[2]; v.__ddH = a[3]; }
                    continue;
                }
                if (!v.__ddAsked) {
                    const b = v.GetBounds?.();
                    if (b && b.width > 0) { v.__ddAsked = [b.x, b.y, b.width, b.height]; v.__ddAt = b.x; v.__ddW = b.width; v.__ddH = b.height; }
                }
                const a = v.__ddAsked;
                const [w, h] = a?.[2] > 0 ? size(a[2], a[3]) : [0, 0];
                if (a?.[2] > 0 && (v.__ddAt < popup.m_popup.innerWidth || v.__ddW !== w || v.__ddH !== h)) v.SetBounds(...a);
            }
            const main = nav?.m_rgGamepadNavigationTrees?.find(t => t.m_ID === "GamepadUI_Full_Root");
            if (main && /^(QuickAccess|MainMenu)/.test(nav.m_LastActiveNavTree?.m_ID ?? "")) nav.SetActiveNavTree(main);
            backdrop(true);
        };
        ${leaseScript(on, owner, aspect, split)}
        keep();
        if (held() && !g.__ddQamTimer) {
            g.__ddQamTimer = setInterval(() => {
                keep();
                if (!held() && !g.__ddQamOn) { clearInterval(g.__ddQamTimer); g.__ddQamTimer = 0; }
            }, 250);
        }
        return JSON.stringify([m.m_eOpenSideMenu, g.__ddQamTop ? 1 : 0]);
    })()"""

    /** [open] is Steam's open side menu; [top] is true while the menu is shown on the top screen. */
    data class Hold(val open: Int, val top: Boolean)

    fun hold(context: Context, aspect: Float, owner: Long, split: Boolean = false): Hold? =
        eval(context, script(true, aspect, owner, split))?.let(::parseHold)

    internal fun parseHold(text: String): Hold? = runCatching {
        val a = JSONArray(text)
        Hold(a.getInt(0), a.getInt(1) == 1)
    }.getOrNull()

    fun release(context: Context, relayPort: Int, owner: Long) {
        eval(context, script(false, owner = owner))
        stopRelay(context, relayPort)
    }

    fun stopRelay(context: Context, relayPort: Int) {
        if (relayPort > 0) helper(context, "stop", relayPort.toString())
    }

    /** Starts the guest relay to Steam's DevTools and finds the menu's page; the relay is stopped again when there is none. */
    fun target(context: Context): Target? = runCatching {
        val devtools = File(AgentGuest.dir(context), "cdp-port").readText().trim().toInt()
        val (relay, secret) = parseRelay(helper(context, "start", devtools.toString())) ?: return null
        val found = runCatching {
            parseTarget(relay, get(relay, "/$secret/json"))?.let { t -> t.copy(path = "/$secret${t.path}", mainPath = t.mainPath?.let { "/$secret$it" }) }
        }
        if (found.getOrNull() == null) helper(context, "stop", relay.toString())
        found.getOrThrow()
    }.onFailure { android.util.Log.e(TAG, "no quick access target: $it") }.getOrNull()

    internal fun parseRelay(text: String?): Pair<Int, String>? {
        val parts = text?.trim()?.split(' ') ?: return null
        val port = parts.getOrNull(0)?.toIntOrNull() ?: return null
        val secret = parts.getOrNull(1)?.takeIf { it.matches(Regex("[0-9a-f]{16,64}")) } ?: return null
        return port to secret
    }

    private fun helper(context: Context, vararg args: String): String? = runCatching {
        val request = JSONObject().put("kind", "exec").put("argv", JSONArray(listOf("droiddeck-qam-relay") + args)).put("timeout", 5.0)
        val answer = AgentGuest.call(context, request, 8_000, trusted = true)
        if (answer.optInt("exitCode", -1) == 0) answer.optJSONObject("stdout")?.optString("text") ?: answer.optString("stdout") else null
    }.getOrNull()

    private fun get(port: Int, path: String): String = java.net.Socket().use { s ->
        s.connect(java.net.InetSocketAddress("127.0.0.1", port), 2_000)
        s.soTimeout = 3_000
        s.getOutputStream().apply {
            write("GET $path HTTP/1.1\r\nHost: 127.0.0.1:$port\r\nAccept: */*\r\nConnection: close\r\n\r\n".toByteArray())
            flush()
        }
        httpBody(s.getInputStream())
    }

    /** Reads one response, by its Content-Length when it has one: DevTools does not always close the connection. */
    internal fun httpBody(input: java.io.InputStream): String {
        val head = StringBuilder()
        while (!head.endsWith("\r\n\r\n")) {
            val b = input.read()
            check(b >= 0 && head.length < 16_384) { "devtools answered ${head.take(80)}" }
            head.append(b.toChar())
        }
        check(head.startsWith("HTTP/1.1 200")) { "devtools answered ${head.take(80)}" }
        val length = Regex("(?im)^content-length:\\s*(\\d+)").find(head)?.groupValues?.get(1)?.toInt()
        val body = if (length == null) input.readBytes() else ByteArray(length).also { buf ->
            var read = 0
            while (read < length) {
                val n = input.read(buf, read, length - read)
                check(n > 0) { "devtools closed after $read of $length bytes" }
                read += n
            }
        }
        return body.toString(Charsets.UTF_8)
    }

    internal fun parseTarget(port: Int, json: String): Target? {
        val list = JSONArray(json)
        fun page(prefix: String): String? {
            for (i in 0 until list.length()) {
                val t = list.optJSONObject(i) ?: continue
                if (!t.optString("title").startsWith(prefix)) continue
                val ws = t.optString("webSocketDebuggerUrl")
                Regex("^ws://[^/]+(/devtools/page/[A-Za-z0-9-]+)$").find(ws)?.groupValues?.get(1)?.let { return it }
            }
            return null
        }
        return page("QuickAccess")?.let { Target(port, it, page("MainMenu")) }
    }

    private fun eval(context: Context, expression: String): String? = runCatching {
        val answer = AgentGuest.steamEval(context, expression, EVAL_MS)
        if (answer.optBoolean("ok")) answer.opt("value")?.takeIf { it != JSONObject.NULL }?.toString() else null
    }.getOrNull()
}
