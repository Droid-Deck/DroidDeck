# Steam webhelper idle CPU

Steam's browser process (`steamwebhelper` without `--type=`) used up to 3 % of a core on its main
thread whenever the Steam UI was up, in a game or not, because of one task, not because of the UI.

## The frame task

Valve's code in `steamwebhelper` posts a task to the CEF UI thread with
`cef_post_delayed_task(TID_UI, task, 1000 / max(refresh, 60))`. Each run:

- pumps SDL's events (`SDL_PumpEvents`, which also polls D-Bus with a zero timeout),
- drains, for every window, a `TSQueue` that Steam's IPC thread fills with `TSQueueBase_Push`,
- and posts itself again.

So it runs at 60 Hz or the panel's refresh rate forever, idle or not. Controller and touch input
reach the UI's JavaScript through CEF and the IPC thread, not through this task.

## The pacer (`tools/linuxfs/preload/webpump.c`)

In the browser process only, a constructor in `libddsession.so` points the executable's own import
slots for `cef_post_delayed_task` and `TSQueueBase_Push` at the pacer. Nothing else is interposed:
every Steam library, and every game that loads `steamclient.so`, has its own `TSQueueBase_Push`.
The pacer learns the frame task's call site, the one that posts 32 times in a row with a delay of
17 ms or less, and then:

- passes the task through while anything happened in the last second (an SDL event, seen through
  `SDL_AddEventWatch`, or a queue push);
- otherwise holds it and posts it after 250 ms. A queue push posts it at once. Data on SDL's X11
  connection posts it at the stock cadence, once per hold, since that data is sometimes a reply for
  another thread.

Animations still run at full rate: they are driven by CEF's compositor, not by this task. That
includes Steam's screensaver.

Environment, read once when the webhelper starts:

| Variable | Effect |
|---|---|
| `DD_WEBPUMP=0` | Off: the stock cadence |
| `DD_WEBPUMP_IDLE_MS=<ms>` | Idle interval instead of 250 |
| `DD_WEBPUMP_STATS=<path>` | Every 10 s, write how many runs were held and what released them |

Set them with `tools/droiddeckctl env set --persistent` and restart the session.

## Measurements

All webhelper processes together, % of one core, from `/proc/<pid>/task/*/stat` over 120 s windows
(2026-12-19, main at `ff0338b`). Each run starts a fresh session and lets it settle for 60 to 150 s.
The in-game window opens 45 s after launch (Stardew Valley on Thor and KPF, 367520 on the Duo).
Ranges cover two or three runs.

| Device | Screen | Main | Pacer |
|---|---|---|---|
| AYN Thor | game | 3.10 (browser 2.84) | 0.92 to 0.96 (browser 0.62 to 0.65) |
| Pocket FIT Elite | home | 0.38 to 0.52 | 0.28 to 0.38 |
| Pocket FIT Elite | game | 0.57 to 1.56 | 0.36 to 0.90 |
| Retroid Pocket Duo | home | 2.08 to 2.44 | 1.07 to 1.20 |
| Retroid Pocket Duo | game | browser 1.70 to 1.73 | browser 0.31 to 0.57 |

The browser process is the one the pacer changes. Its main thread wakes 9 times a second instead of
about 120.

For a few minutes after a launch, the renderer works through the UI's own bookkeeping. On the Duo,
consecutive minutes of the same game read 3.68, 2.12 and 0.68 % in all, so single windows there vary
by about 2 %.

The home screen on Thor is about 40 % with or without the pacer, while Steam's animated library
background (or its screensaver) plays at the panel's 120 Hz. That cost is the compositor drawing
the animation, not this task.

## The home screen's picture zoom

Big Picture zooms the focused game's picture for 50 s with keyframes that also move
`transform-origin`, which Chromium runs on the renderer's main thread. `droiddeck-steam-compat`
rewrites such a zoom into plain transforms along the same path, which run on the compositor, and
ends it while its picture is faded out (Chromium keeps drawing for a paused compositor
animation), restarting it at the time it would have reached. On the
Retroid Pocket Duo, screenshots of both held at 6, 16 and 24.5 s differ by at most 2 of 255.
The home screen's resting CPU is the same with and without it.
