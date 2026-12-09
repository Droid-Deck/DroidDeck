#!/usr/bin/env bash
# smoke.sh <dlls dir> <smoke.exe>: dd-directcontroller's i386 dinput8.dll under the runner's Wine (build.sh smoke).
#
# Each case: a fresh folder with our dinput8.dll and smoke.exe, Wine's builtin dinput8.dll next to them as
# dd-directcontroller-wine-dinput8.dll, ring files written the way DroidDeck's writers lay them out (an app ring,
# Steam virtual pads from the real description in tests/fixtures), a mode file. smoke.exe changes the mode file and
# removes a pad node while it runs; the DLL's log (stderr through __wine_dbg_output) must show the forwarding, the
# pad sources Wine's paths give, the start mode and both switches, and the source change. No pad device exists in
# Wine here, so the device wrapper itself is not exercised.
set -uo pipefail

DLLS="$(cd "${1:?dlls dir}" && pwd)"
EXE="$(cd "$(dirname "${2:?smoke.exe}")" && pwd)/$(basename "$2")"
HERE="$(cd "$(dirname "$0")" && pwd)"
FIXTURE="$HERE/../tests/fixtures/steam-x360-pad-header-and-description.bin"
: "${WINEPREFIX:=$HOME/.wine-ddc-dinput}"
export WINEPREFIX WINEDEBUG=-all
WINE="${WINE:-wine}"

if [ ! -f "$WINEPREFIX/system.reg" ]; then
  echo "== creating the Wine prefix"
  WINEDLLOVERRIDES="mscoree,mshtml=" timeout 600 "$WINE" wineboot -i >/dev/null 2>&1
  timeout 60 wineserver -w || true
fi
"$WINE" --version

BUILTIN=""
for root in /usr/lib /usr/lib32 /usr/lib64 /usr/local/lib /opt; do
  [ -d "$root" ] || continue
  while IFS= read -r d; do
    [ -f "$d/dinput8.dll" ] && BUILTIN="$d/dinput8.dll" && break
  done < <(find "$root" -maxdepth 5 -type d -name 'i386-windows' -path '*wine*' 2>/dev/null)
  [ -n "$BUILTIN" ] && break
done
[ -n "$BUILTIN" ] || { echo "::error::no i386 builtin dinput8.dll in this Wine"; exit 1; }
echo "Wine's i386 dinput8.dll: $BUILTIN"

# rings <dir> app <name> | steam <K> <gamepad 0|1>
ring() {
  python3 -I - "$FIXTURE" "$@" <<'PY'
import struct, sys
fixture, d, kind = sys.argv[1], sys.argv[2], sys.argv[3]
RING = 64 + 4096 * 24
def header(gen):
    return struct.pack("<IIIIQQQI16sI", 0x46494252, 2, 24, 4096, 0, gen, 2, 0, b"\0" * 16, 0)
if kind == "app":
    open(f"{d}/{sys.argv[4]}", "wb").write(header(0) + b"\0" * (RING - 64 + 64))
else:
    k, gamepad = sys.argv[4], sys.argv[5] == "1"
    desc = bytearray(open(fixture, "rb").read()[64:64 + 1824])
    if not gamepad:
        desc[168 + 0x130 // 8] &= ~(1 << (0x130 % 8)) & 0xff
    open(f"{d}/.uinput-event{k}", "wb").write(header(1) + b"\0" * (RING - 64) + bytes(desc))
PY
}

dos() { echo "Z:$(echo "$1" | tr / '\\')"; }

fails=0
check() { # check <log> <label> <fixed string>
  if grep -qF -- "$3" "$1"; then echo "   ok   $2"; else echo "   FAIL $2 (no \"$3\")"; fails=$((fails + 1)); fi
}

run_case() { # run_case <name> <mode at start> <node to remove or -> <extra env...>
  local name="$1" mode="$2" node="$3" d rc; shift 3
  d="$(mktemp -d)"
  mkdir -p "$d/bin" "$d/dev/input"
  cp "$DLLS/i386/dinput8.dll" "$EXE" "$d/bin/"
  cp "$BUILTIN" "$d/bin/dd-directcontroller-wine-dinput8.dll"
  printf '%s' "$mode" > "$d/dev/dd-directcontroller.mode"
  CASE_DIR="$d/dev/input"
  "setup_$name"
  local rm="-"; [ "$node" != - ] && rm="$(dos "$CASE_DIR/$node")"
  echo
  echo "======== $name"
  env FAKE_EVDEV_DIR="$CASE_DIR" FAKE_EVDEV_MEMFD_PATHS="0=$CASE_DIR/ring0;1=$CASE_DIR/ring1;4=$CASE_DIR/mouse" \
    DD_DIRECTCONTROLLER_CONTROL="$d/dev/dd-directcontroller.mode" "$@" WINEDLLOVERRIDES="dinput8=n;mscoree,mshtml=" \
    timeout 120 "$WINE" "$d/bin/smoke.exe" "$(dos "$d/dev/dd-directcontroller.mode")" "$rm" 4000 >"$d/out.log" 2>"$d/err.log"
  rc=$?
  cat "$d/out.log"
  grep -F "dd-directcontroller-dinput: " "$d/err.log" | sed 's/^/   | /'
  [ "$rc" = 0 ] && echo "   ok   exit 0" || { echo "   FAIL exit $rc"; fails=$((fails + 1)); tail -20 "$d/err.log"; }
  LOG="$d/err.log"
  check "$LOG" "our dinput8.dll loaded" "dd-directcontroller-dinput: 1.0.0 dinput8.dll (i386) loaded into"
  check "$LOG" "forwarding to Wine's copy" "dinput8.dll: forwarding to Wine's DirectInput"
  check "$LOG" "switch to Wine's path" "mode: Wine's DirectInput (every call goes to Wine)"
  if grep -qF "internal error" "$LOG"; then echo "   FAIL internal error"; fails=$((fails + 1)); fi
  "expect_$name"
}

setup_app() { ring "$CASE_DIR" app ring0; ring "$CASE_DIR" app ring1; : > "$CASE_DIR/event0"; }
expect_app() {
  check "$LOG" "rule B: app ring 0 (ring 1 has no node)" "sources: pad 0 = app ring 0"
  check "$LOG" "starts direct" "start mode: direct"
  check "$LOG" "back to direct" "mode: direct (pads from their ring files)"
  check "$LOG" "node removed: no source" "sources: none (no Steam virtual pad, no connected app ring)"
  check "$LOG" "force-feedback enumeration" "EnumDevices with DIEDFL_FORCEFEEDBACK"
}

setup_steam() {
  ring "$CASE_DIR" app ring0; : > "$CASE_DIR/event0"
  ring "$CASE_DIR" steam 16 1; : > "$CASE_DIR/event16"
  ring "$CASE_DIR" steam 17 0; : > "$CASE_DIR/event17"
  ring "$CASE_DIR" steam 18 1
  : > "$CASE_DIR/.uinput-event18.uevent"
}
expect_steam() {
  check "$LOG" "rule A: the gamepad with a node" 'sources: pad 0 = Steam pad event16 "Microsoft X-Box 360 pad 0" 28de:11ff'
  check "$LOG" "Steam pad gone: rule B" "sources: pad 0 = app ring 0"
  check "$LOG" "measurement on" "measure on: GetDeviceState answers"
}

setup_wine() { ring "$CASE_DIR" app ring0; : > "$CASE_DIR/event0"; }
expect_wine() {
  check "$LOG" "starts in Wine mode" "start mode: Wine's DirectInput"
  check "$LOG" "force feedback switched off" "force feedback off (DD_DIRECTCONTROLLER_DINPUT_FF=0)"
  if grep -qF "EnumDevices with DIEDFL_FORCEFEEDBACK" "$LOG"; then echo "   FAIL force feedback enumeration with it off"; fails=$((fails + 1)); else echo "   ok   no own force-feedback enumeration"; fi
}

run_case app 1 event0
run_case steam 1 event16 DD_DIRECTCONTROLLER_MEASURE=1
run_case wine 0 - DD_DIRECTCONTROLLER_DINPUT_FF=0
timeout 60 wineserver -k 2>/dev/null || true

echo
if [ "$fails" -gt 0 ]; then echo "::error::dd-directcontroller dinput smoke: $fails check(s) failed"; exit 1; fi
echo "dd-directcontroller dinput smoke: all checks passed"
