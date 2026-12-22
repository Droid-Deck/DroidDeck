# Shared Android devices

The only shared state lives on each Android device. Each host needs Python 3.10+, its own authorized ADB transport and the same version of the tools. Hosts need no access to each other. Use `tools/droiddeckctl devices` to see physical devices, transports, hardware and reservation status without launching DroidDeck.

## Personal use on the device

In the standard DroidDeck app open Settings → Developer, enable developer tools and select Device reservations → Manage. Reserve for 15, 30, 60 or 120 minutes, or until released. Extend a timed hold by 30 minutes or release it early. Turning off **Allow agent reservations** revokes the current task and excludes this device until switched back on. The watermark can be hidden for five minutes without releasing the device.

During a task, tap its Android notification to open the panel, or expand it and choose **Take back now** to reserve indefinitely. The action only applies to that task. Notifications require Android permission and an updated host and app. **Request when finished** instead gives the current task until release or its existing deadline, then reserves the device for you ahead of the queue. Cancel a pending request to resume renewals. Agents seeing `handoffRequested` should finish and release promptly.

Updated tools check the standard app’s external files (`.dd-personal`) on every guarded operation, including when targeting another package. A new generation invalidates earlier leases even after release. Timed holds end on reboot. Indefinite holds, handoff requests and the exclusion switch survive reboot but clearing app data or uninstalling removes this policy. Use updated tools on every host. Takeover does not interrupt an in-flight command or close a game.

## One task per reservation

The countdown shows the task from `--purpose` and the optional `--pr` number, for example `#4114 · Library ratings`. Use a short, screenshot-safe task name. The display shortens labels over 48 characters. The full purpose and technical owner remain available through `droiddeckctl reservation`. Update the tools on each host, including those running older branches.

```sh
ctl=tools/droiddeckctl
claim=$("$ctl" reserve --any --purpose 'Check settings navigation' --agent Claude --session a7e1 --wait 300) || {
    echo "$claim" | jq .error >&2
    # Retain the response locally if the device disconnected during acquisition.
    if jq -e .lease >/dev/null <<<"$claim"; then
        recovery=$(mktemp) && printf '%s\n' "$claim" > "$recovery" && echo "Recovery file: $recovery" >&2
    fi
    exit 1
}
export ADB_SERIAL=$(jq -r .deviceSerial <<<"$claim")
export DD_LEASE=$(jq -r .lease <<<"$claim")
trap '"$ctl" release || {
    kept=$(mktemp) && printf %s "$claim" > "$kept" && echo "Not released. Lease kept in $kept" >&2
}' EXIT
"$ctl" install "$apk" || exit 1
"$ctl" app front || exit 1
"$ctl" hide --minutes 5 || exit 1
"$ctl" screenshot
```

PowerShell example for a specific device:

```powershell
$claim = python tools/droiddeckctl --serial Thor reserve --agent Codex --purpose 'Check dual screen' --wait 300 | ConvertFrom-Json
if (!$claim.ok) { throw $claim.error.message }
$env:ADB_SERIAL = $claim.deviceSerial
$env:DD_LEASE = $claim.lease
try {
    python tools/droiddeckctl install $apk
    if ($LASTEXITCODE) { throw 'Install failed' }
    python tools/droiddeckctl app front
} finally {
    python tools/droiddeckctl release
    if ($LASTEXITCODE -eq 0) { Remove-Item Env:DD_LEASE, Env:ADB_SERIAL }
}
```

Keep each lease in a separate task shell. Across individual tool calls, save the response privately outside the repository and reload both fields. Do not put it in a PR or global profile. If ADB reconnects on a new port, select the same hardware by model or serial and reuse the lease. A lease from another device will fail.

If acquisition returns `RESERVATION_UNCONFIRMED`, keep the returned `lease` and `deviceSerial`. On reconnect use them with `hold` to confirm and continue or `release` to give up the device. An owner mismatch means you must stop. Remove any recovery file after use.

- Use `--dual-screen`, `--gpu Adreno`, `--soc QCS8550`, `--root` (su present, verify permission separately), `--min-free 2048` (MiB) and optional `--pr 123`. Fewer screens and unrooted devices are preferred before free space. An explicit `--serial` precedes the command. `--any` ignores inherited ADB targets.
- `--wait` is in seconds. Named targets queue in arrival order, abandoned positions expire after 45 seconds. Flexible requests poll for any match without holding queue positions. Run waits in the background while continuing other work.
- `reservation` reports owner, purpose, branch, start and expiry (Unix seconds), heartbeat age, remaining seconds and waiting sessions. `reserve --human --purpose "Personal use" --minutes 60` holds a device for its user. No priority override. Check unowned active game workers before explicitly adopting with `--serial MODEL reserve --adopt --purpose ...`. Adoption never takes a live lease.
- Guarded commands extend coverage to at least 15 minutes and renew every minute while running. For longer pauses use `hold --minutes 60` before waiting. Durations are 1–240 minutes. There is no detached process to leave the device locked. An abandoned lease expires on device uptime or reboot. Expiry never stops an app.
- `adb shell ...` through droiddeckctl checks ownership. Direct ADB, old scripts, manual input and already-running commands cannot be fenced by this cooperative protocol. Use it on trusted development devices. Check for existing human activity before interrupting a game. Read-only fleet inspection, display enumeration, screenshots and thermal sampling need no lease. Even app state queries can launch the app, so reserve first.
- `hide --minutes 5` hides the watermark temporarily without changing the stored setting or ownership. Allow the overlay to refresh and check the capture. Older builds lack the countdown. App updates preserve ownership independently of the UI.

## One online device

Steam runs a game on one signed-in device per account. A second one gets the "playing on another device" prompt, and accepting it ends the first device's game. Test devices that share an account stay offline, and the one that needs to be online claims it:

```sh
"$ctl" steam online --wait 600 || exit 1   # claim it, waiting for the current online device to finish
"$ctl" start steam --reuse --wait || exit 1
"$ctl" launch 4474710 --wait || exit 1     # returns when the game has focus
# ... run the test here ...
"$ctl" steam offline                       # when the test is over: sign out, then give the claim up
```

- The claim is part of your reservation, so reserve the device first. `devices` and `reservation` show it as `online`, with its owner, purpose and start.
- While another device holds the claim, `steam online`, `start steam`, launching a Steam game and resuming a suspended Steam session stop with `ONLINE_ELSEWHERE` on a device that would sign in. Offline devices, games set to start without Steam and desktop sessions are not affected. An app without developer commands enabled cannot report that it is offline, so it stops too. `launch --game` needs an app build whose `library` reports `withoutSteam` to tell those games apart, otherwise it stops too. Offline mode `auto` signs in whenever there is a network, so use `steam offline` on devices that do not need Steam's servers.
- `steam auto` claims too when Steam is running. `start steam` and `launch` only check for a claim and never make one, so a device that is online without a claim is not protected.
- On the online device `steam offline` waits until Steam's log says it signed out. `release` does the same first, and leaves the device in offline mode. If Steam does not confirm within 30 seconds, both fail with `TIMEOUT` and you keep the reservation and the claim: retry, or `stop` the session and release again. Keep the lease until `release` succeeds. Whoever adopts a device that is still online takes the claim over with it, and has to sign it out the same way. If the lease expires instead, other devices defer until that device's session ends, shown as `leaseEnded`.
- Two devices that claim at the same moment both step back. `--wait` retries at random intervals. A claim interrupted halfway expires after a minute.
- The claim covers every device connected to the host, whichever account it uses. If a connected device does not answer, `steam online` stops with `ONLINE_UNCHECKED` and names it, because it could be the online one. After checking it yourself, `--ignore-unreachable` goes ahead. Transports that ADB lists as offline are only named in `warnings`, because they are often old entries of a device it still reaches.
- Steam's own interface, direct ADB, tools from before this change and other apps that sign in to the same Steam account are not checked. Sign those apps out, or treat their device as the online one. Never accept the "playing on another device" prompt.

The lease and bounded queue are in `/data/local/tmp/droiddeck-reservations/state`. Android flock protects a revision check and atomic rename. The build watermark consumes a separate best-effort display copy in app external files. It never grants access. Device uptime and boot ID decide expiry independently of host clocks.
