#!/system/bin/sh
# Runs on the device as root: sampler.sh <out.csv> <seconds> [interval]
# One row per interval: hottest CPU and GPU zone, board (xo) and battery temperature, cluster clocks, GPU clock and
# busy share, whole-CPU load, and kgsl's thermal power level.
OUT=$1; DUR=$2; INT=${3:-2}
zones() { for z in /sys/class/thermal/thermal_zone*; do t=$(cat $z/type 2>/dev/null); case "$t" in $1) echo $z/temp;; esac; done; }
CPU=$(zones 'cpu-*|cpuss-*|cpu[0-9]*')
GPU=$(zones 'gpuss-*|gpu*')
XO=$(zones 'xo-therm' | head -1)
POL=$(ls -d /sys/devices/system/cpu/cpufreq/policy* | sort -V)
K=/sys/class/kgsl/kgsl-3d0
{ printf 't,cpu_temp,gpu_temp,xo_temp,batt_temp'; for p in $POL; do printf ',f_%s' ${p##*policy}; done; echo ',gpu_mhz,gpu_busy,cpu_util,gpu_thermal_lvl'; } > $OUT
prev_idle=0; prev_tot=0; end=$(( $(date +%s) + DUR ))
while [ $(date +%s) -lt $end ]; do
  cpu=$(cat $CPU 2>/dev/null | sort -n | tail -1)
  gpu=$(cat $GPU 2>/dev/null | sort -n | tail -1)
  xo=$(cat $XO 2>/dev/null)
  bt=$(cat /sys/class/power_supply/battery/temp 2>/dev/null)
  f=""; for p in $POL; do f="$f,$(cat $p/scaling_cur_freq)"; done
  gm=$(cat $K/clock_mhz 2>/dev/null); gb=$(cat $K/gpu_busy_percentage 2>/dev/null | tr -d ' %'); tl=$(cat $K/thermal_pwrlevel 2>/dev/null)
  set -- $(head -1 /proc/stat); idle=$(( $5 + $6 )); tot=0; shift; for v in "$@"; do tot=$((tot+v)); done
  di=$((idle-prev_idle)); dt=$((tot-prev_tot)); u=0; [ $dt -gt 0 ] && [ $prev_tot -gt 0 ] && u=$(( 100 - 100*di/dt ))
  prev_idle=$idle; prev_tot=$tot
  echo "$(date +%s),$cpu,$gpu,$xo,$bt$f,$gm,$gb,$u,$tl" >> $OUT
  sleep $INT
done
