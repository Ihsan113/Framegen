#!/system/bin/sh
# M5 FrameGen — Skrip Root Tuning khusus POCO M5 (MediaTek Helio G99 / MT6789 / Mali-G57 MC2)
# 100% gratis, tanpa token/lisensi.

V2=/proc/gpufreqv2
V1=/proc/gpufreq
CPUFREQ=/sys/devices/system/cpu/cpufreq

mtk_opp_table() {
  for f in "$V2/gpu_working_opp_table" "$V2/stack_working_opp_table" "$V2/gpu_signed_opp_table" "$V1/gpufreq_opp_dump"; do
    [ -r "$f" ] || continue
    t=$(sed -n 's/^[^0-9]*\[ *\([0-9][0-9]*\)\][^0-9]*[Ff]req[a-z]*[ :=]*\([0-9][0-9]*\).*/\1 \2/p' "$f" 2>/dev/null)
    [ -n "$t" ] && { echo "$t"; return 0; }
  done
  return 1
}

devfreq_dir() {
  for d in /sys/class/devfreq/*mali* /sys/class/devfreq/*gpu* /sys/class/kgsl/kgsl-3d0/devfreq; do
    [ -r "$d/available_frequencies" ] && [ -w "$d/max_freq" ] && [ -w "$d/min_freq" ] && { echo "$d"; return 0; }
  done
  return 1
}

to_mhz() {
  awk '{v=$1; if(v>=10000000)m=v/1000000; else if(v>=10000)m=v/1000; else m=v; printf "%d\n", m+0.5}' | sort -n -u
}

pick_opp() {
  awk -v w="$1" '{v=$2; if(v>=10000000)m=v/1000000; else if(v>=10000)m=v/1000; else m=v; d=m-w; if(d<0)d=-d; if(b==""||d<bd){b=($1+0) " " $2; bd=d}} END{print b}'
}

read_temps() {
  batt=""
  if [ -r /sys/class/power_supply/battery/temp ]; then
    bt=$(cat /sys/class/power_supply/battery/temp 2>/dev/null)
    batt=$(awk -v v="$bt" 'BEGIN{printf "%.1f", v/10.0}')
  fi
  cpu=""
  for z in /sys/class/thermal/thermal_zone*; do
    [ -r "$z/type" ] && [ -r "$z/temp" ] || continue
    tname=$(cat "$z/type" 2>/dev/null | tr 'A-Z' 'a-z')
    case "$tname" in
      *cpu*|*soc*|*mtk*|*big*|*little*|*ap*)
        tv=$(cat "$z/temp" 2>/dev/null)
        [ -n "$tv" ] && [ "$tv" -gt 1000 ] 2>/dev/null && {
          cpu=$(awk -v v="$tv" 'BEGIN{printf "%.1f", v/1000.0}')
          break
        }
      ;;
    esac
  done
  echo "temp_batt=${batt:-0}"
  echo "temp_cpu=${cpu:-0}"
}

case "$1" in
  info)
    model=$(getprop ro.product.model)
    device=$(getprop ro.product.device)
    platform=$(getprop ro.board.platform)
    soc=$(getprop ro.soc.model)
    android=$(getprop ro.build.version.release)
    ksu=$(ksud -V 2>/dev/null || echo "")
    gov0=$(cat "$CPUFREQ/policy0/scaling_governor" 2>/dev/null || echo "?")
    gov6=$(cat "$CPUFREQ/policy6/scaling_governor" 2>/dev/null || echo "?")
    avail=$(cat "$CPUFREQ/policy0/scaling_available_governors" 2>/dev/null || echo "")
    wm=$(wm size 2>/dev/null | tail -n 1)
    minrr=$(settings get system min_refresh_rate 2>/dev/null || echo "")
    peakrr=$(settings get system peak_refresh_rate 2>/dev/null || echo "")
    echo "model=$model"
    echo "device=$device"
    echo "platform=$platform"
    echo "soc=$soc"
    echo "android=$android"
    echo "ksu=$ksu"
    echo "gov0=$gov0"
    echo "gov6=$gov6"
    echo "avail=$avail"
    echo "wm=$wm"
    echo "min_rr=$minrr"
    echo "peak_rr=$peakrr"
    read_temps
    ;;

  temps)
    read_temps
    ;;

  cpu)
    prof="$2"
    case "$prof" in
      hemat) target="powersave schedutil" ;;
      seimbang) target="schedutil" ;;
      performa) target="performance schedutil" ;;
      *) target="$prof" ;;
    esac
    avail=$(cat "$CPUFREQ/policy0/scaling_available_governors" 2>/dev/null)
    chosen=""
    for g in $target; do
      case " $avail " in *" $g "*) chosen="$g"; break ;; esac
    done
    [ -z "$chosen" ] && { echo "fail no_governor"; exit 1; }
    for p in "$CPUFREQ"/policy*; do
      [ -w "$p/scaling_governor" ] && echo "$chosen" > "$p/scaling_governor" 2>/dev/null
    done
    echo "ok $chosen"
    ;;

  gpu_list)
    if t=$(mtk_opp_table); then
      echo "method=mtk_v2"
      echo "$t" | awk '{print $2}' | to_mhz | tr '\n' ' '; echo
    elif d=$(devfreq_dir); then
      echo "method=devfreq"
      tr ' ' '\n' < "$d/available_frequencies" | awk 'NF && $1+0>0' | to_mhz | tr '\n' ' '; echo
    else
      echo "method=none"
    fi
    ;;

  gpu_lock)
    mhz="$2"
    if [ -w "$V2/fix_target_opp_index" ] && t=$(mtk_opp_table); then
      e=$(echo "$t" | pick_opp "$mhz")
      idx=${e%% *}
      if [ -n "$idx" ] && echo "$idx" > "$V2/fix_target_opp_index" 2>/dev/null; then
        echo "ok mtk_v2 $mhz"
        exit 0
      fi
    fi
    if [ -w "$V1/gpufreq_opp_freq" ] && t=$(mtk_opp_table); then
      e=$(echo "$t" | pick_opp "$mhz")
      raw=${e#* }
      if [ -n "$raw" ] && echo "$raw" > "$V1/gpufreq_opp_freq" 2>/dev/null; then
        echo "ok mtk_v1 $mhz"
        exit 0
      fi
    fi
    if d=$(devfreq_dir); then
      raw=$(tr ' ' '\n' < "$d/available_frequencies" | awk -v w="$mhz" 'NF{v=$1; if(v>=10000000)m=v/1000000; else if(v>=10000)m=v/1000; else m=v; d=m-w; if(d<0)d=-d; if(b==""||d<bd){b=$1;bd=d}} END{print b}')
      if [ -n "$raw" ]; then
        echo "$raw" > "$d/max_freq" 2>/dev/null
        echo "$raw" > "$d/min_freq" 2>/dev/null
        echo "ok devfreq $mhz"
        exit 0
      fi
    fi
    echo "fail gpu_lock"
    exit 1
    ;;

  gpu_unlock)
    [ -w "$V2/fix_target_opp_index" ] && echo "-1" > "$V2/fix_target_opp_index" 2>/dev/null
    [ -w "$V1/gpufreq_opp_freq" ] && echo "0" > "$V1/gpufreq_opp_freq" 2>/dev/null
    if d=$(devfreq_dir); then
      minf=$(tr ' ' '\n' < "$d/available_frequencies" | awk 'NF && $1+0>0' | sort -n | head -n 1)
      maxf=$(tr ' ' '\n' < "$d/available_frequencies" | awk 'NF && $1+0>0' | sort -n | tail -n 1)
      [ -n "$minf" ] && echo "$minf" > "$d/min_freq" 2>/dev/null
      [ -n "$maxf" ] && echo "$maxf" > "$d/max_freq" 2>/dev/null
    fi
    echo "ok unlocked"
    ;;

  rr)
    hz="$2"
    if [ "$hz" = "90" ]; then
      settings put system min_refresh_rate 90.0
      settings put system peak_refresh_rate 90.0
      echo "ok 90Hz"
    else
      settings put system min_refresh_rate 60.0
      settings put system peak_refresh_rate 60.0
      echo "ok 60Hz"
    fi
    ;;

  scale)
    pct="$2"
    case "$pct" in
      100) wm size reset; wm density reset; echo "ok 1080x2408" ;;
      85)  wm size 918x2047; echo "ok 918x2047" ;;
      75)  wm size 810x1806; echo "ok 810x1806" ;;
      65)  wm size 702x1565; echo "ok 702x1565" ;;
      *)   echo "fail invalid_scale"; exit 1 ;;
    esac
    ;;

  *)
    echo "usage: m5_tune.sh {info|temps|cpu|gpu_list|gpu_lock|gpu_unlock|rr|scale}"
    exit 1
    ;;
esac
