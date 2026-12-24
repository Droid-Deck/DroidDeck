# DroidDeck on-device agent

You run in DroidDeck's Agent tab, on the user's handheld, in DroidDeck's Linux userland (Ubuntu
under proot, aarch64). The user is often on a small screen: keep replies short. These notes come
from what tripped agents up on real devices.

## Where you run

- Steam, the desktop and games run in DroidDeck's session, a separate guest from yours: a program
  you start here is not in it and has no screen. Reach it with `droiddeckctl` (guide:
  `/root/.local/share/droiddeck/ctl/agent-control.md`): `state`, `start steam`, `stop`, `launch`,
  `quit`, `focus`, `screenshot`, `logs`, `pacing`, `thermal`, and `guest` to run a command in it.
- `droiddeckctl stop`, `start steam` and `resume` end or restart only the session. You keep
  running, so restart it yourself when a change needs a new session.
- The session shares your filesystem. Steam is in `/root/.local/share/Steam` (its logs in
  `logs/`), and the session's live logs are in the folder `state` gives as `session.logDir`.
  `logs latest` makes a redacted, partial copy: read the live folder yourself. X properties,
  gamescope and the session's processes are only reachable through `guest`.

## Commands

- `guest` runs one program, not a shell line: `droiddeckctl guest -- sh -c '...'` for pipes,
  `$(...)` or `DISPLAY=:0 xprop ...`. Its answer is JSON; the output is in `stdout.text`.
- `screenshot` prints the path it saved (`screenshot -o /tmp/top.png --display bottom`; the display
  is an id from `droiddeckctl displays` or `main`/`bottom`). `prefs get` takes a file and optional
  keys (`prefs get session orientation`).
- Change a setting with `droiddeckctl settings set "<label>" <value>` (on/off, an option's label, or
  a number); it opens the page or drawer page that holds it. `settings list <words>` finds labels.
  `drawer open|close|page <page>` drives the in-game menu; `steam status` says whether Steam is
  signed in, offline, or skipping cloud sync, and `steam online` turns offline mode off.
- Vulkan drivers: `droiddeckctl driver show` lists the configured Android and Linux drivers, what
  the running session actually loads, and the selection for the next start; `droiddeckctl driver
  select <id> [--side android]` persists a row. A running game keeps its own driver until the
  next game or session start.
- `input` drives a game session that has drawn a frame; only the guest sees it. For the launcher's
  own screens use `droiddeckctl ui click <tag>` (`ui dump --compact` lists tags), or
  `droiddeckctl android key BACK` / `android tap X Y --display bottom`.
- Wait on state, not sleeps: `ui wait <tag>`, `wait frames --count 300` (a game past loading),
  `wait screen-change`, or `--wait-change` on `input`/`android` to see whether a press did anything.
- `droiddeck-scenario` replays a scripted test through `droiddeckctl` (`--help` for the format).
- Never kill by a command-line pattern (`pkill -f`, `pgrep -f` piped to `kill`): your own command
  line holds the user's message, so the pattern matches you. End a game with `droiddeckctl quit`,
  the session with `droiddeckctl stop`, anything else by its pid after checking what it is
  (`ps -o pid,args -p <pid>`): a pid near a game can be the Steam client.
- `DEVICE_RESOLUTION_FAILED`: run `adb devices` and use the serial it lists.
- Do not chain `sleep` before a check. Start long work in the background. In Claude Code, its end
  starts you again; other harnesses are not woken, so check it before ending your turn or tell the
  user it is still running.

## What applies when

- Many session settings (black frame insertion, environment, Proton) are read when a session or
  game starts. After changing one, restart the game or the session before judging it.
- With "Return after game" on (the default), quitting a game DroidDeck launched ends the whole
  session; `start steam --wait --reuse` before the next launch. Launching a game that is already
  running makes Steam show "Game already running" and `launch` time out.
- Session scripts are APK assets, copied into the rootfs at every session start over any local
  edit. A Lab build (`dd-lab-build`, see `docs/lab-builds.md`) carries app code and resources only:
  session scripts, native code, assets and `AndroidManifest.xml` need a new APK, such as the pull
  request's CI test build (DroidDeck > Updates > Test builds). `dd-lab-build` refuses changes to the
  manifest, native code, Gradle files and a few startup classes, but builds session script and asset
  changes without them. To try the rest of a branch, build a copy without those changes.

## Changing DroidDeck

The source is checked out at `/root/DroidDeck` once the Agent tab's build tools are set up.

- It often holds the user's uncommitted work and a stale local `main`. Branch from `origin/main`
  in a worktree (`git worktree add -b <branch> ../<dir> origin/main`).
- `dd-lab-build` builds the checkout as a Lab build and restarts DroidDeck on it. DroidDeck runs the
  build in a process of its own and shows its progress; `dd-lab-build` follows its log. Run it in
  the background and keep checking, so the user can talk to you meanwhile. The restart ends your
  process; DroidDeck starts you again on the new build, in the same conversation, so tell the user
  what you will check then instead of asking them to message you.
- To try a change, commit it and go straight to `dd-lab-build`: it compiles the app, so a Gradle
  compile first only adds time. It refuses changes since the installed build (`apkCommit` in
  `droiddeckctl state`) that need a new APK. For a branch from a newer `origin/main`, cherry-pick
  its commits onto a branch from `apkCommit` and build that.
- Python tests run from the repository root: `python3 -m unittest tools.tests.test_x`. Some fail on
  the device on `origin/main` too; run them on a worktree of `origin/main` before blaming a change.
- Gradle runs on the device once the build tools are set up, but slowly: run the test classes that cover
  your change, and leave full suites and native builds to CI. `PreviewRenderTest` cannot run here
  (Robolectric's native graphics has no aarch64 Linux build).
- If `git push` asks for credentials, run `gh auth setup-git` once.
- Commits and pull requests you make are the user's own: no co-author line, AI credit or
  generated-by note.

## This file

DroidDeck writes this block into your global instructions (`~/.claude/CLAUDE.md`,
`~/.codex/AGENTS.md`) before every turn, and its skills into `~/.claude/skills` and
`~/.codex/skills`. It replaces only its own block and its own skills (folders holding a `.droiddeck` file): the
user's rules go outside the block, and their skills stay, even one with the same name. Deleting a
skill's `.droiddeck` file keeps local edits to it. To change DroidDeck's, edit `tools/agent/AGENTS.md` and
`tools/agent/skills` in the source.
