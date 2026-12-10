# Heat A/B

Measures what a session costs in heat on a rooted device: hottest CPU and GPU zone, board and battery temperature,
cluster clocks, GPU clock and load, sampled from the device itself so the measurement adds no app of its own.
Use it to compare two builds, two settings, or Power on and off, with everything else held equal.

```sh
export ANDROID_SERIAL=192.168.0.8:5555
tools/thermal_ab/thermal_ab.py cool --below 45
# launch the game, load the same save and scene, wait 20 s
tools/thermal_ab/thermal_ab.py sample power-off --seconds 180 &
sleep 100; tools/thermal_ab/thermal_ab.py fps droiddeck_wayland_game
```

Rules that made the numbers repeatable:

- Kill every other app first (picture-in-picture windows too) and leave the device on the same charger state.
- Start each run from the same temperature (`cool`), cold-launch, and wait the same settle time.
- Keep the game's own graphics settings identical, and compare at the same frame rate: a run that draws more frames
  makes more heat for that reason alone.
- Note any clock limits already in place (`cat /sys/devices/system/cpu/cpufreq/policy*/scaling_max_freq`); a limit
  left by another tool skews every run the same way and hides differences.
