# Rules

# Comments 

- Comments should be rare, factual, and explain only non-obvious external constraints or business invariants. ( MOST IMPORTANT RULE ) 

- Prefer `//` for comments in source files. Do not introduce `/* ... */`, `/** ... */`, or language-specific block documentation comments when an equivalent `//` comment is valid.

- When editing existing code, convert standalone block comments and documentation comments to consecutive `//` lines, preserving their meaning only when the information is useful.

- Do not convert inline block comments mechanically. A block comment embedded between tokens, inside an expression, or inside a macro may be required for valid syntax; keep it if replacing it with `//` would change parsing or behavior.

- Keep comments rare, short, factual, and in English. Explain only non-obvious behavior, external constraints, compatibility requirements, or invariants that cannot be understood clearly from the code.

- Do not narrate the code, repeat a function or variable name in prose, state the obvious, or add speculative, conversational, promotional, or AI-generated commentary.

- Remove empty comments, comment-only blank lines, decorative separator bars, and redundant section banners. Do not replace them with other decorative formatting.

- Preserve legally required copyright and license notices, attribution/provenance notices, required tool directives, test markers, and comments consumed by scripts or generators. Verify their purpose before changing them.

- Do not add a comment merely to describe a simple implementation. Prefer clearer code or naming when that is sufficient.

- Keep comment-only cleanup separate from functional changes where practical. Do not alter executable code, formatting unrelated to the comment, or behavior during a comment-style pass.

- Before finishing, inspect the diff for malformed comments, accidental code changes, duplicated explanations, trailing whitespace, and empty or decorative comment lines. Run `git diff --check` when a local checkout is available.

# Building and testing

- For an install-and-look iteration, use `tools/quick_deploy.sh` (build without lint, sign, install, about 30 s). Run `tools/build_local.sh` once to prepare the runtime and again only before a PR. It is not a per-change step.
- `tools/build_local.sh` reuses the components a main CI run prepared when every recipe identity matches the local tree (it prints `components: … reusing`). It builds them locally when no usable CI artifact matches (after you change their inputs, or when the lookup fails) or with `DROIDDECK_CI_COMPONENTS=0`.
- Helper scripts (`tools/linuxfs/overlay`, `tools/linuxfs/desktop`) are staged on every Gradle build, so editing them needs no `build_local.sh`. After preloads or other runtime components change, the fast loop warns and reuses the old binaries; run `tools/build_local.sh` when those matter. "Missing or changed runtime input" means the prepared files themselves changed: run `tools/build_local.sh` once. Do not revert scripts or copy `app/build` between checkouts; `tools/seed_worktree.sh` seeds a new worktree from the main checkout.
- Every build defaults to the NDK in `tools/ci/toolchains.env`, as CI does. CI runs `testReleaseUnitTest` in the `Unit tests` workflow, beside Build APK; when a test fails only in CI, run the release variant locally.
- Run the tests that cover what you changed, including unchanged tests of code you edited: `./gradlew -PskipRust=true :app:testDebugUnitTest --tests '<class>'` and `python3 -m unittest discover -s tools/tests -p 'test_<area>*.py'`. The full Python suite takes about 9 minutes, and some preload tests fail on any host without zram/ntsync. Leave full runs to CI.
- For UI screenshots without a device, run `./gradlew -PskipRust=true :app:testDebugUnitTest --tests '*PreviewRenderTest'` and read `app/build/preview-renders/{handheld,portrait,tall}/`. Add cases per `docs/compose-previews.md`. Check portrait and the 21:9 tall size, not just landscape.
- After changing `SettingsIndex`, regenerate the doc: `UPDATE_SETTINGS_MAP=1 ./gradlew -PskipRust=true :app:testDebugUnitTest --tests '*SettingsMapTest*'`.
- Compile errors in code you didn't touch, after switching branches, are usually stale incremental state. Rebuild once before you change anything.

# Worktrees and shared machines

- After `git worktree add`, run `git submodule update --init --recursive`. Without it, `buildVkBridgeServer` fails on missing `external/MaliBridge`. Do not commit the `tools/syncthing/syncthing-android` pointer the build dirties.
- Other agents may be building on the same machine. Never run `./gradlew --stop` or kill Gradle/Kotlin daemons you did not start. If you need isolation, use `GRADLE_USER_HOME=<own dir> GRADLE_RO_DEP_CACHE=$HOME/.gradle/caches`.

# Driving the app and device

- When a device reports `handoffRequested`, finish the current operation and release promptly. Do not start another test. After a takeover, stop issuing commands and reserve another compatible device.
- The reservation label is visible on screen. Set `--purpose` to a short, screenshot-safe task like `Library ratings` and pass `--pr 4114` separately when known. Keep host and agent names out of the task.

- Shared hardware spans multiple hosts. Before using hardware, read [device reservations](docs/device-reservations.md). Build first, then run `tools/droiddeckctl devices` and `reserve --any --purpose "..." --agent <name> --session <short-id> --wait 300`. Prefer the least specialized compatible device. Use capability filters or `--serial` when required. Installed builds and local agent lists do not establish ownership.
- Export the returned `deviceSerial` as `ADB_SERIAL` and `lease` as `DD_LEASE` in your task only. Use `droiddeckctl install` and `droiddeckctl adb` for changes. Never bypass a reservation with raw adb. Share the lease only with workers on the same task. Respect personal holds and active games, work on other tasks while waiting, and retry without asking the user to schedule devices.
- Use `hold --minutes 30` for manual steps or longer measurements. Clean up and `release` immediately after validation, including on failure. After losing a lease, stop driving the device and acquire again.

- Do it yourself with `tools/droiddeckctl` (see `docs/agent-control.md`) instead of asking the user: `cdp eval` for Steam's UI (`SteamClient.Apps.TerminateApp('<appid>', false)` quits a game, including on a Remote Play host), `input`, `quit`, `displays`, `screenshot --display <id|bottom>`.
- With several devices connected, pick one with `--serial <serial or model>` (`--serial Retroid`); `droiddeckctl devices` lists them.
- Change settings with `droiddeckctl settings set "<label>" <value>` (it opens the page or drawer page that holds the setting and runs the app's own code), not by tapping through pages or `prefs set`. `drawer open|close|page <page>` drives the in-game menu; `steam status|online|offline` covers Steam offline mode, sign-in and cloud sync.
- Wait on state, not `sleep`: `ui wait <tag>`, `wait frames --count N`, `wait screen-change`, `--wait-change` on `input`/`android`. Reach the bottom screen with `ui click`/`ui tap` or `android tap|key --display bottom`, and DroidDeck itself with `app front|restart`.
- A stream has started only when the session state reads `Streaming`. `SteamClient.Apps.StreamGame` alone can leave Steam on its menu, so open the game page and press Stream.
- Test controller navigation with `tools/droiddeckctl input gamepad ...`, a real uinput pad. `adb shell input keyevent DPAD_*` does not arrive as a joystick event and hides d-pad/stick bugs.
- A release-signed build installs over a release-signed install with `adb install -r`. Don't back up, uninstall or clear data to update. Scope `pm` and permission resets to `com.droiddeck.launcher`, never the whole device.

# CI

- Every PR with visual changes must embed screenshots or video of the changed UI directly in the PR description, including relevant displays and modes. Use `tools/droiddeckctl hide --minutes 5` before capture and verify the result. Show the indicator when it is itself the subject. Check for personal data before uploading.

- Before pushing a PR, run `tools/pre_pr.sh`. It checks authorship and the merge onto `main`, then, when app sources change, compiles and runs lint as CI does. It picks tests by name: `<File>*Test` for changed Kotlin files, and `tools/tests` modules that mention a changed path. Add any other tests that cover your change, and leave the full suites to CI.
- CI builds the PR merged onto `main`. Before pushing, merge or rebase onto `origin/main` and compile: most "works locally" Kotlin failures come from that merge.
- Before a PR that touches strings or resources, run `./gradlew :app:lintVitalRelease`. The fast loop skips lint, and lint catches `ExtraTranslation` and missing-locale errors.
- Commit messages and PR bodies must not carry `Co-Authored-By` or other bot trailers. `tools/release/check_authorship.py` fails the build on them.
- `gh run view --log-failed` truncates the unit-test log, so the failing test may not show. Read the whole job log with `gh api repos/Droid-Deck/DroidDeck/actions/jobs/<job-id>/logs`, or `gh run download <run> -n unit-test-results` from the `Unit tests` workflow run. Don't call a failure a runner problem until you have read it.
- Only these are known flakes worth a `gh run rerun <run> --failed`: `ProtonMenuAutoTest` "Proton work did not finish", Robolectric `HTTP response code: 429` from Maven, `Gradle Test Executor N finished with non-zero exit value 2`, apt mirror and GitHub API rate-limit errors. Treat any other failure as real.
- A workflow step that names a script your branch lacks means the branch predates a CI change. Rebase onto `main`.

# Agents running on the device (DroidDeck's in-app agent)

These apply only where `dd-lab-build` exists. Agents on a dev host use `tools/quick_deploy.sh` instead.

- `dd-lab-build` builds only committed work. Check `git status` and `gh api user` for the identity before committing; if `git config user.name` is empty, use the `gh` login's name and noreply email for this repo, never a guess.
- Do not commit or start a build in the same step: a build started next to a failed commit fails too. Commit first, check it, then build.
- Uncommitted changes in the tree may not be yours. Read `git diff` before committing them and tell the user what they do.
- If `dd-lab-build` says "could not read DroidDeck's state", loopback adb is down and `$ADB_SERIAL` is stale. Run `adb devices`; the port changes whenever wireless debugging is toggled. Ask the user to turn it on rather than retrying.
- A build that "did not start" can be adb, not the app. Read `~/.cache/dd-lab-build.json` and `.log` for the real reason; they can be stale from an earlier build, so compare their times with `date`.
- Run `dd-lab-build` with `run_in_background` and read its output file. A foreground `sleep` is blocked; wait with Monitor and an until-loop.
- The build restarts DroidDeck and ends your process. A turn that ends this way is not a failure.
