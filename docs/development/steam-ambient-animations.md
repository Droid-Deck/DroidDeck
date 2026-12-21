# Steam's ambient animations

Every focus move in Big Picture restarts two decorative animations: a 25 s zoom of the background art, played
twice, and a 24 s pulse of the focused tile's outline. Chromium lays out and paints both on the main thread for
every panel refresh, so one button press kept a 120 Hz device drawing the whole screen for 50 seconds.

`droiddeck-steam-compat` installs a script in Steam's shared page (`AMBIENT_JS`). It listens for
`animationstart` in each Steam window, pauses the animations below and advances them from a 50 ms timer. They
look the same, last as long and end the same way. There is no timer when nothing qualifies.

An animation is stepped only when all of these hold:

- it is finite and lasts 10 s or more in all;
- its keyframes change only colours, outline, opacity, transform origin or a plain `scale()`;
- the scaling moves the element's edges by 10 px/s or less on average, half a pixel per step.

Spinners, scrolling titles, progress bars, transitions and short effects therefore run at the full rate. The
rules use no Steam class or animation names. If Steam's popup manager is missing, nothing is installed and Steam
animates as usual.

With "Lighter Steam UI" on, these animations are already removed, so there is nothing to step.
`DD_STEAM_UI_AMBIENT=0` turns the pacing off.

## Measurements

Pocket FIT Elite at 120 Hz, Steam offline, vendor-pinned CPU clocks released, 20 s windows starting 3 s after a
focus move on the home screen.

| | Before (3 windows) | After (2 windows) |
|---|---|---|
| System CPU, % of one core | 191 to 209 | 111 to 113 |
| GPU busy | 63 to 68% | 26 to 29% |
| USB input power | 6.0 to 7.2 W | 3.6 W |

The same screen uses about 50% of a core once the animations have ended.
