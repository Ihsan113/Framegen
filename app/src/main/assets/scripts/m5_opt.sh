#!/system/bin/sh
# M5 FrameGen v2.0 — Root Optimizer murni untuk Frame Generation (POCO M5 / MT6789 / Mali-G57 MC2)

V2=/proc/gpufreqv2
V1=/proc/gpufreq

pick_gpu_sweet_spot() {
  # Ambil OPP index agak tinggi (bukan paling mentok agar tetap adem di Mali-G57 MC2)
  t=$(sed -n 's/^[^0-9]*\[ *\([0-9][0-9]*\)\][^0-9]*[Ff]req[a-z]*[ :=]*\([0-9][0-9]*\).*/\1 \2/p' "$V2/gpu_working_opp_table" 2>/dev/null)
  [ -z "$t" ] && return 1
  # Gunakan idx 2 jika ada (sweet spot stabil ~850-950MHz di Helio G99), fallback idx 0
  if echo "$t" | grep -q '^2 '; then
    echo "2"
  else
    echo "$t" | head -n 1 | awk '{print $1}'
  fi
}

case "$1" in
  boost)
    tid="$2"
    if [ -n "$tid" ]; then
      # Pin thread render OpenGL ke 2x Cortex-A76 BIG core (cpu6 + cpu7 = mask c0)
      command -v taskset >/dev/null 2>&1 && taskset -p c0 "$tid" >/dev/null 2>&1 || true
      # Naikkan prioritas CPU agar frame pacing swapBuffers presisi
      renice -n -10 -p "$tid" >/dev/null 2>&1 || true
    fi
    echo "ok boosted $tid"
    ;;

  gpu_on)
    hz="$2"
    [ -z "$hz" ] && hz="60"
    if [ -w "$V2/fix_target_opp_index" ]; then
      idx=$(pick_gpu_sweet_spot)
      [ -n "$idx" ] && echo "$idx" > "$V2/fix_target_opp_index" 2>/dev/null || true
    fi
    if [ "$hz" = "90" ]; then
      settings put system min_refresh_rate 90.0 2>/dev/null || true
      settings put system peak_refresh_rate 90.0 2>/dev/null || true
    else
      settings put system min_refresh_rate 60.0 2>/dev/null || true
      settings put system peak_refresh_rate 60.0 2>/dev/null || true
    fi
    echo "ok gpu_on ${hz}Hz"
    ;;

  gpu_off)
    [ -w "$V2/fix_target_opp_index" ] && echo "-1" > "$V2/fix_target_opp_index" 2>/dev/null || true
    [ -w "$V1/gpufreq_opp_freq" ] && echo "0" > "$V1/gpufreq_opp_freq" 2>/dev/null || true
    settings put system min_refresh_rate 60.0 2>/dev/null || true
    settings put system peak_refresh_rate 90.0 2>/dev/null || true
    echo "ok gpu_off"
    ;;

  temps)
    batt=""
    if [ -r /sys/class/power_supply/battery/temp ]; then
      bt=$(cat /sys/class/power_supply/battery/temp 2>/dev/null)
      batt=$(awk -v v="$bt" 'BEGIN{printf "%.1f", v/10.0}')
    fi
    cpu=""
    for z in /sys/class/thermal/thermal_zone*; do
      [ -r "$z/type" ] && [ -r "$z/temp" ] || continue
      tn=$(cat "$z/type" 2>/dev/null | tr 'A-Z' 'a-z')
      case "$tn" in
        *cpu*|*soc*|*mtk*|*big*|*little*|*ap*)
          tv=$(cat "$z/temp" 2>/dev/null)
          [ -n "$tv" ] && [ "$tv" -gt 1000 ] 2>/dev/null && {
            cpu=$(awk -v v="$tv" 'BEGIN{printf "%.1f", v/1000.0}')
            break
          }
        ;;
      esac
    done
    echo "temp_cpu=${cpu:-0}"
    echo "temp_batt=${batt:-0}"
    ;;

  *)
    echo "usage: m5_opt.sh {boost <tid>|gpu_on <hz>|gpu_off|temps}"
    exit 1
    ;;
esac
