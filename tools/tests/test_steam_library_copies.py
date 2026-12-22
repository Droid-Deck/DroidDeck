from pathlib import Path
import runpy
import shutil
import subprocess
import tempfile
import unittest

BIN = Path(__file__).resolve().parents[1] / "linuxfs/overlay/usr/local/bin"
LIVE = runpy.run_path(str(BIN / "droiddeck-steam-compat"))

# The parts of MobX that Steam's page exposes: a store value, and computed values that watch it or each other.
MOBX = """
const timers = [];
global.setTimeout = f => timers.push(f);
const tick = () => { for (const f of timers.splice(0)) f(); };
const check = (name, actual, expected) => { if (actual !== expected) throw new Error(name + ": " + actual); };
class Value {
  constructor() { this.observers_ = new Set(); }
  changed() { for (const o of this.observers_) o.stale?.(); }
}
class Computed extends Value {
  constructor(sources, keepAlive = true) {
    super();
    Object.assign(this, { sources, keepAlive_: keepAlive, dependenciesState_: 0, isComputing_: false, value_: "games" });
    for (const s of sources) s.observers_.add(this);
  }
  stale() { this.dependenciesState_ = 2; this.changed(); }
  suspend_() {
    if (this.keepAlive_) return;
    for (const s of this.sources) s.observers_.delete(this);
    this.dependenciesState_ = -1;
    this.value_ = undefined;
  }
}
const apps = new Value();
let onUpdate = () => {};
class Collections {
  updates = 0;
  OnAppOverviewChange(added, removed) { this.updates++; onUpdate(); return added.length + removed.length; }
}
global.collectionStore = new Collections();
global.appStore = {
  [Symbol("mobx administration")]: { values_: new Map([["m_mapApps", apps], ["m_bIsInitialized", {}]]) },
};
Object.defineProperty(appStore, "UpdateAppOverview",
  { value: n => { apps.changed(); return collectionStore.OnAppOverviewChange(Array(n), []); } });
"""

LISTS_DO_NOT_PILE_UP = """
check("install", eval(process.argv[2]), "installed");
check("reinstall", eval(process.argv[2]), "present");
onUpdate = () => { const list = new Computed([apps]); new Computed([list]); };
for (let i = 0; i < 50; i++) { check("result", appStore.UpdateAppOverview(i), i); tick(); }
check("updates", collectionStore.updates, 50);
check("lists left", apps.observers_.size, 1);
"""

LISTS_IN_USE_ARE_KEPT = """
eval(process.argv[2]);
const shown = new Computed([apps]);
shown.observers_.add({ stale() {} });
const chained = new Computed([apps]), reader = new Computed([chained]);
reader.observers_.add({ stale() {} });
const plain = new Computed([apps], false);
const old = new Computed([apps]);
appStore.UpdateAppOverview(1);
const fresh = new Computed([apps]);
tick();
for (const [name, one] of Object.entries({ shown, chained, reader, plain, fresh })) check(name, one.value_, "games");
check("old", old.value_, undefined);
check("still keepAlive", old.keepAlive_, true);
"""

ONE_RELEASE_FOR_A_BURST = """
eval(process.argv[2]);
for (let i = 0; i < 5; i++) appStore.UpdateAppOverview(i);
check("timers", timers.length, 1);
tick();
appStore.UpdateAppOverview(5);
check("timers after", timers.length, 1);
"""

ANOTHER_MOBX_IS_LEFT_ALONE = """
const key = Object.getOwnPropertySymbols(appStore)[0];
for (const other of [undefined, {}, { values_: new Map([["m_mapApps", { observers_: new Set([{ a: 1 }]) }]]) }]) {
  delete window.__droiddeckLibraryCopies;
  appStore[key] = other;
  check("install", eval(process.argv[2]), "installed");
  check("result", appStore.UpdateAppOverview(7), 7);
  check("released", window.__droiddeckLibraryCopies.release(), 0);
}
"""


@unittest.skipUnless(shutil.which("node"), "node is not installed")
class LibraryCopiesTest(unittest.TestCase):
    def run_node(self, harness):
        with tempfile.TemporaryDirectory() as directory:
            script = Path(directory, "harness.js")
            script.write_text("global.window = {};\n" + harness)
            result = subprocess.run(["node", str(script), LIVE["LIBRARY_COPIES_JS"]], capture_output=True, text=True, timeout=20)
        self.assertEqual(result.returncode, 0, result.stderr)

    def test_replaced_lists_do_not_pile_up(self):
        self.run_node(MOBX + LISTS_DO_NOT_PILE_UP)

    def test_lists_in_use_and_current_lists_are_kept(self):
        self.run_node(MOBX + LISTS_IN_USE_ARE_KEPT)

    def test_a_burst_of_updates_releases_once(self):
        self.run_node(MOBX + ONE_RELEASE_FOR_A_BURST)

    def test_a_page_with_other_mobx_internals_is_left_alone(self):
        self.run_node(MOBX + ANOTHER_MOBX_IS_LEFT_ALONE)

    def test_a_locked_collection_store_is_left_alone(self):
        self.run_node(MOBX + """
Object.defineProperty(collectionStore, "OnAppOverviewChange", { value: () => 0 });
check("install", eval(process.argv[2]), "unavailable");
""")

    def test_a_page_without_the_stores_is_left_alone(self):
        self.run_node("if (eval(process.argv[2]) !== 'unavailable') throw new Error('installed without the stores');")


if __name__ == "__main__":
    unittest.main()
