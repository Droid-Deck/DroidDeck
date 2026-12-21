# Electron startup failures in the native KDE desktop

Some Android kernels prevent Chromium from initializing its Linux process
sandbox inside DroidDeck's native desktop. An Electron app can then exit with
`No usable sandbox!` before creating a window. On first setup, new native KDE
desktops with KDialog automatically prepare a per-launcher prompt. There is
no prompt on a successful launch. No application gets an automatic unsandboxed
retry on a new desktop.

Existing desktops retain their settings. To use the same prompts there, or
to forget all previous approvals, run this command in a KDE terminal.

```sh
droiddeck-electron-compat ask
```

Open the app from its usual KDE menu icon. Ask mode preserves D-Bus activation.
Applications started directly over D-Bus keep their existing behavior. When
the desktop uses the menu command, DroidDeck tries its original command first.
The helper only considers a retry if the command reports a recognized
Chromium sandbox initialization error and exits unsuccessfully within 12 seconds.
In ask mode, a failing launch as guest root first gets another chance under
`droiddeck-user` with sandboxing intact, when available. If the same failure
condition still holds, a dialog offers the following choices.

- **Cancel launch** is selected by default. Closing the dialog cancels too.
- **Retry without sandbox once** applies to this launch only.
- **Allow retries until this launcher file changes** remembers approval for
  the executable when launched without arguments. File, URL and other arguments
  always require a fresh decision. The helper checks the launcher path and file
  metadata immediately before handing the original path to the guest loader.
  This detects ordinary updates, but cannot guard against concurrent changes
  after the check or updates inside a bundle behind an unchanged wrapper.

The existing `droiddeck-electron-compat enable` command opts into automatic
retries for all matching applications without a prompt. Both modes retry
with `--no-sandbox` at most once. For games launched through `droiddeck-gpu`,
attempts use the same Gamescope session. The retry uses the writable native
home path for backends that access their profile through raw system calls.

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
