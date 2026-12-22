# Steam's controller thread at rest

Steam's `CSteamController` thread checks each pad with a zero-timeout `poll`, checks its hotplug descriptors,
then sleeps 2 ms. It repeats this 500 times a second for the whole session, in games as well as in menus.

`libfakeinput.so` provides those pads, so it can tell when they are at rest. In the Steam client only, it
replaces the 2 ms sleep with one wait on the descriptors the thread has just checked. A controller report ends
the wait at once. Without one, the wait ends after 16 ms and the thread runs its other work.

The wait is used only when all of these hold. Otherwise the thread gets the sleep it asked for.

- Every emulated pad the thread reads was checked in this turn, by zero-timeout polls of one descriptor each.
- The sleep is `usleep` or `nanosleep`, for 5 ms or less.
- No pad has sent reports less than 50 ms apart in the last 2 seconds. A pad at rest sends one every 100 ms, so
  input, a held button and streaming motion all bring back the 2 ms loop.
- No haptics went out in the last 2 seconds. They have no descriptor to wake the thread, so the first pulse
  after a rest can go out up to 16 ms later than before.
- The low-latency controller setting is off.

The detection uses only the calls the thread makes, not Steam's version, symbols or addresses. If a Steam update
changes the loop, the conditions stop matching and Steam sleeps as it does today.

`FAKE_EVDEV_IDLE_POLL_MS=<ms>` in the session environment changes the 16 ms limit; 0 turns the wait off.

## Measurements

Pocket FIT Elite, Steam offline, 60-second windows with the vendor's pinned CPU clocks released. Percentages are
of one core.

| Stardew Valley title screen | Before | After |
|---|---|---|
| Polling thread, turns per second | 500 | 70 |
| Polling thread, CPU | 1.5 to 1.6% | 0.5% |
| Steam process, CPU | 3.5 to 3.8% | 2.6% |
| Steam process, wakeups per second | 764 | 335 |

Reports sent after a gap of 50 ms or more reached Steam in 0.14 ms (median) and 2.0 ms at most, over 199 reports. Power
readings varied more between runs than this saving, so no power figure is claimed.
