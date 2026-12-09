#!/usr/bin/env bash
# TsvBench reliability soak: loops a fixed scene mix plus an idle phase for a set time and reports, per hour,
# whether the device stayed healthy. Started as `run-tsvbench.sh soak <time> [label]` or directly.
#   soak.sh <time: 2h | 45m> [label]
# Each round: the runner with SOAK_SCENES (default web,hadash,list,anim,video,compute; SOAK_DUR s each, default 20),
# then SOAK_IDLE s (default 300) with the screen on and nothing running, then a gateway ping.
# Per hour: scene completions, frame stalls (a frame interval > 500 ms), app crashes, ANRs, GPU faults, kernel oops,
# low-memory kills, Wi-Fi disconnects, ping loss, lowest MemAvailable, highest temperature.
# A reboot (boot_id changes), a run that times out or the device dropping off adb is a FAIL with its time.
# Patterns per driver/OS: tools/soak-patterns.conf. Stop early: touch <outdir>/STOP (finishes the round).
# Output: $OUTDIR/<label>/ (rounds.jsonl, events/, runs/, report.txt); OUTDIR default ./results.
set -uo pipefail
HERE="$(cd "$(dirname "$0")" && pwd)"
ADB="${ADB:-adb}"
T="${1:?time, e.g. 2h or 45m}"; LABEL="${2:-soak-$(date +%Y%m%d-%H%M)}"
case "$T" in *h) SECS=$(( ${T%h} * 3600 ));; *m) SECS=$(( ${T%m} * 60 ));; *) SECS=$(( T * 3600 ));; esac
SCENES="${SOAK_SCENES:-web,hadash,list,anim,video,compute}"; DUR="${SOAK_DUR:-20}"; IDLE="${SOAK_IDLE:-300}"
O="${OUTDIR:-./results}/$LABEL"; mkdir -p "$O/runs" "$O/events"; : > "$O/rounds.jsonl"
# Work from a snapshot of the tools: bash reads a script while it runs, so editing the runner or this script during
# a long soak would break the rounds after the edit. The copy re-starts itself once, from the snapshot.
if [ -z "${SOAK_SNAPSHOT:-}" ]; then
  mkdir -p "$O/.tools" && cp "$HERE"/run-tsvbench.sh "$HERE"/soak.sh "$HERE"/soak-patterns.conf "$HERE"/netserver.py \
    "$HERE"/parity.py "$O/.tools/" && SOAK_SNAPSHOT=1 OUTDIR="${OUTDIR:-./results}" exec bash "$O/.tools/soak.sh" "$T" "$LABEL"
fi
RUNNER="$HERE/run-tsvbench.sh"
PAT="$HERE/soak-patterns.conf"
S() { "$ADB" shell "$@" 2>/dev/null | tr -d '\r'; }
say() { echo "$(date +%H:%M:%S) $*" | tee -a "$O/report.txt"; }

"$ADB" get-state >/dev/null || { echo "no device" >&2; exit 1; }
KLOG=$([ -n "$(S dmesg | head -1)" ] && echo readable || echo "NOT readable (adb root): GPU faults, oopses and kernel LMK kills are not counted")
BOOT0=$(S cat /proc/sys/kernel/random/boot_id)
STAY0=$(S settings get global stay_on_while_plugged_in)
restore() { [ -n "$STAY0" ] && S settings put global stay_on_while_plugged_in "$STAY0" >/dev/null; }
trap restore EXIT
S settings put global stay_on_while_plugged_in 7 >/dev/null; S input keyevent KEYCODE_WAKEUP
# Line counts at the start: only lines added later count. Device time for logcat -T.
count_src() {  # source -> the matching text from the device
  case "$1" in
    dmesg)  S dmesg;;
    crash)  S logcat -d -b crash -T "$SINCE";;
    events) S logcat -d -b events -T "$SINCE";;
    main)   S logcat -d -b main,system -T "$SINCE";;
  esac
}
# scan -> "kind@source=count ...". logcat sources count only lines since the previous scan (the buffers roll
# over within an hour); dmesg counts the whole boot, the report takes the difference to the previous round.
scan() {
  local src kind re out="" next; declare -A n=()
  next="$(S date '+%m-%d %H:%M:%S.000')"
  for src in dmesg crash events main; do
    local txt; txt="$(count_src "$src")"
    while read -r kind s re; do
      [ -z "$kind" ] || [ "${kind:0:1}" = "#" ] || [ "$s" != "$src" ] && continue
      local m; m="$(grep -iE -- "$re" <<<"$txt" || true)"
      n[$kind@$src]=$(( ${n[$kind@$src]:-0} + $(grep -c . <<<"$m" || true) ))
      if [ -n "$m" ]; then
        if [ "$src" = dmesg ]; then printf '%s\n' "$m" > "$O/events/$kind-dmesg.txt"
        else printf '%s\n' "$m" >> "$O/events/$kind-$src.txt"; fi
      fi
    done < "$PAT"
  done
  SINCE="$next"
  for kind in "${!n[@]}"; do out="$out $kind=${n[$kind]}"; done; echo "$out"
}
SINCE="$(S date '+%m-%d %H:%M:%S.000')"
BASE="$(scan)"   # dmesg holds the whole boot: what is there now is the baseline
for f in "$O"/events/*-dmesg.txt; do [ -e "$f" ] && mv "$f" "${f%.txt}.start.txt"; done
say "soak $LABEL: $T on $(S getprop ro.build.display.id) (sdk $(S getprop ro.build.version.sdk)), scenes $SCENES x ${DUR}s + idle ${IDLE}s, kernel log $KLOG, boot_id ${BOOT0:0:8}"
say "already in the logs at the start:${BASE:- nothing}"

START=$(date +%s); r=0; FAIL=""
while [ $(( $(date +%s) - START )) -lt "$SECS" ] && [ ! -e "$O/STOP" ]; do
  r=$((r + 1)); t0=$(date +%s)
  OUTDIR="$O/runs" "$RUNNER" "$LABEL-r$r" --scenes "$SCENES" --duration "$DUR" --warmup 2 --no-install \
    > "$O/runs/r$r.txt" 2>&1; rc=$?
  if ! "$ADB" get-state >/dev/null 2>&1; then FAIL="device left adb in round $r at $(date +%H:%M:%S)"; say "FAIL: $FAIL"; break; fi
  boot=$(S cat /proc/sys/kernel/random/boot_id)
  if [ "$boot" != "$BOOT0" ]; then FAIL="reboot during round $r (seen at $(date +%H:%M:%S), uptime $(S cut -d. -f1 /proc/uptime) s)"; say "FAIL: $FAIL"; break; fi
  [ "$rc" = 0 ] || say "round $r: runner exit $rc (timeout or crash), see runs/r$r.txt"
  S input keyevent KEYCODE_HOME; sleep "$IDLE"
  gw=$(S ip route get 8.8.8.8 | sed -n 's/.* via \([0-9.]*\) .*/\1/p' | head -1)  # route lookup only, nothing is sent there
  loss=$([ -n "$gw" ] && S ping -c 20 -i 0.5 -W 2 "$gw" | sed -n 's/.* \([0-9.]*\)% packet loss.*/\1/p')
  ev="$(scan)"
  python3 -I - "$O/runs/$LABEL-r$r.json" "$r" "$t0" "$rc" "${loss:-}" "$BASE" "$ev" "$SCENES" "$(S cat /proc/meminfo | awk '/MemAvailable/{print $2}')" >> "$O/rounds.jsonl" <<'EOF'
import json, sys
p, r, t0, rc, loss, base, ev, scenes, mem = sys.argv[1:10]
kv = lambda s: {k: int(v) for k, v in (x.split('=') for x in s.split())}
o = {'round': int(r), 't0': int(t0), 'runner_exit': int(rc), 'ping_loss_pct': float(loss) if loss else None,
     'counts': kv(ev), 'base': kv(base), 'scenes_planned': len(scenes.split(',')),
     'mem_avail_idle_mb': int(mem) // 1024 if mem.isdigit() else None}
try:
    d = json.load(open(p))
    sc = d.get('scenes', [])
    o['scenes_ok'] = sum(1 for s in sc if not s.get('error'))
    o['stalls'] = sum(1 for s in sc if ((s.get('frame_interval_ms') or {}).get('max') or 0) > 500)   # compute has no frames
    mins = [s['sys']['mem_avail_min_mb'] for s in sc if (s.get('sys') or {}).get('mem_avail_min_mb') is not None]
    temps = [s['sys']['max_temp_c'] for s in sc if (s.get('sys') or {}).get('max_temp_c') is not None]
    o['mem_avail_min_mb'] = min(mins) if mins else None
    o['max_temp_c'] = max(temps) if temps else None
except Exception as e:
    o['scenes_ok'] = 0
    o['eval_error'] = '%s: %s' % (type(e).__name__, e)   # shows up in the report instead of a silent 0
print(json.dumps(o))
EOF
  say "round $r: $(tail -1 "$O/rounds.jsonl" | python3 -I -c 'import json,sys; o=json.load(sys.stdin); print("scenes %s/%s, stalls %s, ping loss %s%%, events %s" % (o["scenes_ok"], o["scenes_planned"], o.get("stalls", "-"), o["ping_loss_pct"], o["counts"]))')"
done

python3 -I - "$O/rounds.jsonl" "$START" "${FAIL}" <<'EOF' | tee -a "$O/report.txt"
import json, sys
rows = [json.loads(l) for l in open(sys.argv[1]) if l.strip()]
start, fail = int(sys.argv[2]), sys.argv[3]
kinds = ['app_crash', 'anr', 'gpu_fault', 'kernel_oops', 'lmk_kill', 'wifi_down']
print(f"{'hour':>4} {'rounds':>6} {'scenes':>9} {'stalls':>6} " + ' '.join(f'{k:>11}' for k in kinds)
      + f" {'ping loss':>9} {'min avail':>9} {'max temp':>8}")
prev = dict(rows[0]['base']) if rows else {}; hours = {}
for o in rows:  # dmesg counts cover the boot: per round = growth since the round before (clamped: the ring rolls)
    ev = {k: 0 for k in kinds}
    for key, v in o['counts'].items():
        kind, src = key.split('@')
        if src == 'dmesg': v, prev[key] = max(0, v - prev.get(key, 0)), v
        ev[kind] = ev.get(kind, 0) + v
    o['events'] = ev
    hours.setdefault((o['t0'] - start) // 3600, []).append(o)
bad = 0
for h, rs in sorted(hours.items()):
    ok = sum(o.get('scenes_ok', 0) for o in rs); pl = sum(o['scenes_planned'] for o in rs)
    ev = {k: sum(o['events'][k] for o in rs) for k in kinds}
    losses = [o['ping_loss_pct'] for o in rs if o['ping_loss_pct'] is not None]
    mem = [m for o in rs for m in (o.get('mem_avail_min_mb'), o.get('mem_avail_idle_mb')) if m is not None]
    tmp = [o['max_temp_c'] for o in rs if o.get('max_temp_c') is not None]
    bad += (pl - ok) + sum(ev[k] for k in ('app_crash', 'anr', 'gpu_fault', 'kernel_oops')) + sum(o['runner_exit'] != 0 for o in rs)
    print(f"{h + 1:>4} {len(rs):>6} {ok:>4}/{pl:<4} {sum(o.get('stalls', 0) for o in rs):>6} "
          + ' '.join(f'{ev[k]:>11}' for k in kinds)
          + f" {(max(losses) if losses else '-'):>8}% {(min(mem) if mem else '-'):>7}MB {(max(tmp) if tmp else '-'):>7}C")
errs = sorted({o['eval_error'] for o in rows if o.get('eval_error')})
for e in errs: print(f"note: a round could not be scored ({e}); its scenes count as failed")
verdict = 'FAIL: ' + fail if fail else ('PASS' if bad == 0 else f'ISSUES ({bad} failed scenes, runner errors, crashes, ANRs, GPU faults or oopses)')
print(f"verdict: {verdict}")
EOF
