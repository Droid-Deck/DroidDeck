# Electron startup failures in the native KDE desktop

Some Android kernels prevent Chromium from initializing its Linux process
sandbox inside DroidDeck's native desktop. An Electron app can then exit with
`No usable sandbox!` before it creates a window. If this is the failure you
see, you can enable a fallback for testing from a terminal in KDE. It is off
by default and applies to the current desktop user.

```sh
droiddeck-electron-compat enable
```

Open the app from its usual KDE menu icon. DroidDeck tries its original command
first. If it exits unsuccessfully within 12 seconds and reports a recognized
Chromium sandbox initialization error, DroidDeck retries it once with
`--no-sandbox`. For games launched through `droiddeck-gpu`, both attempts
use the same Gamescope session. The retry uses the writable native home path
for backends that access their profile through raw system calls.

**A successful retry runs that application's Chromium processes without their
process sandbox.** Untrusted content has fewer barriers protecting files the
desktop user can access, including local projects. Electron recommends this
switch for testing only. [Electron's process sandbox documentation](https://www.electronjs.org/docs/latest/tutorial/sandbox#disabling-chromiums-sandbox-testing-only)

The helper recognizes native Electron and Chromium menu entries by their
installed runtime or distribution package. It updates menu entries when apps
are installed and preserves their names, icons and file or URL arguments.
Explicit sandbox flags take precedence. Direct terminal launches, shell
commands and Flatpak launchers keep their existing behavior.

To turn the fallback off, run the following command in KDE.

```sh
droiddeck-electron-compat disable
```

DroidDeck removes the menu overrides it generated and restores commands in
customized entries. Quit and reopen any app that already ran without its sandbox
to apply the change to that app.
