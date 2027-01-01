#!/usr/bin/env bash
# TsvBench runner.
#   run-tsvbench.sh <label> [--scenes list,web] [--duration 15] [--warmup 2]
#                   [--orientation portrait|landscape|any] [--overlay] [--no-install]
#                   [--guided] [--force-auto]
#                   [--mem-target MB] [--mem-step MB] [--mem-step-ms MS] [--mem-java MB]
#                   [--mem-min-avail MB] [--no-mem-touch] [--webviews N] [--web-mb MB]
#                   [--baseline S] [--hold S] [--release S] [--gl-iters N] [--web-css CSS]
#                   [--app flutter [--renderer impeller|skia] [--webview-mode hc|tlhc]
#                                  [--impeller-backend opengles|vulkan] [--engine-args "--flag ..."]]
#       install the APK, run all (or the given) scenes unattended, pull the JSON to
#       $OUTDIR/<label>.json and print a summary table. The brightness scene runs only when
#       named (--scenes brightness); --guided = a person follows the steps on screen,
#       --force-auto = switch adaptive brightness on for the test (needs WRITE_SETTINGS).
#       The memory-pressure scene also runs only when named (--scenes memory); the --mem-*,
#       --webviews, --web-mb, --baseline, --hold and --release options set its workload.
#       --gl-iters sets the shader loop count of the webgl scenes (default: webgl 8, webgl-heavy 24).
#       --hadash-scroll N / --hadash-glass 0|1 / --hadash-fixed 0|1 / --hadash-cards plain|layer|skip|both set the hadash scene (named only: --scenes hadash).
#       --web-anims N keeps only the first N CSS animations of the web scene running (all: about 222); --web-raf 0 drops
#       its requestAnimationFrame scroll loop (no rAF intervals; for traces of compositor-only animation).
#       --web-css CSS appends a style sheet to the page of the web/webgl scenes (A/B of page features).
#       --app flutter runs the TsvBench Flutter companion app instead (scenes flist, fcards,
#       flayers, fweb; renderer and WebView embedding per run), see flutter/README.md.
#   run-tsvbench.sh summary <file.json>
#   run-tsvbench.sh compare <a.json> <b.json>
#   run-tsvbench.sh soak <2h|45m> [label]   reliability soak: scene mix + idle in a loop, hourly table of
#                                  crashes, ANRs, GPU faults, oopses, LMK kills, Wi-Fi drops, stalls (tools/soak.sh)
#   run-tsvbench.sh parity <ref-dir> <cand-dir> [--noise <aa-dir>] [--md f] [--csv f]   per metric: ref vs cand
#                                  over several rounds, noise band and verdict (tools/parity.py)
#   run-tsvbench.sh launch [repeats] [label]   start times of the same APK: empty activity cold/warm, main cold
#   run-tsvbench.sh quiet-gate   readiness poll only: wait until frame production is idle (see SETTLE below)
#   run-tsvbench.sh arm --setprop PROP=VALUE ... -- <label> [opts]   fast A/B arm: set runtime properties that
#                                  are read at process start and restart ONLY the app (am force-stop, no stop;start),
#                                  so an arm costs seconds instead of ~2 min; original values are restored and the
#                                  app force-stopped on exit, also on Ctrl-C. Never use for props that also reach
#                                  SurfaceFlinger/RenderEngine (those need a framework restart).
#   run-tsvbench.sh precheck <a.json> <b.json>   warn when two runs had different conditions (animation scales,
#                                  brightness, display, refresh, orientation, WebView major, Kiosk Satellite)
#       --raw-frames: store every frame (vsync, total, cpu, gpu ms) per scene as frames_raw; `frames-csv <json> [scene]` prints it as CSV.
#       --compile FILTER|none: compile the app with this filter before the run (default speed; none = leave it).
#       Every run samples the system once per second from the host (CPU/GPU clocks, GPU busy where the
#       driver exposes it, cpuidle entries, temperatures, MemAvailable) into "sys" in the JSON and per scene;
#       --no-sampler switches that off, --require-same <other.json> runs precheck against an earlier run.
#       Named-only scenes touch (injected swipes unless --guided), wake (--wake-repeats N, default 5,
#       --wake-wait S screen-off time, default 30) and audio (grants RECORD_AUDIO, pulls the WAVs to
#       $OUTDIR/<label>-audio/), io (storage speed; drops the page cache before reads, root) and codecs
#       (codec list + decode test of test clips that ffmpeg on this host makes once and that are pushed once).
#       --codecs-parallel N (1 to 6): instead of that decode test, 1 to N hardware decoders at once for every clip, then one of every kind, every picture
#       compared with the software decoder's, and the speed of each.
#       --codecs-paced S: instead of the decode test, play every clip S seconds at its own rate in the hardware and in the
#       software decoder and count late pictures and stalls; --codecs-only NAME-PART and --codecs-decoder hw|sw narrow it;
#       --codecs-render ts|now|none: show each picture with its time stamp (default), at once, or not at all.
#       --codecs-input-size N: with --codecs-parallel, the max-input-size the hardware decoders get: -1 none, else N bytes (default: what the clip says)
#       sensors (light/proximity/accelerometer rate, latency, noise), net (Wi-Fi against tools/netserver.py on this
#       host: connect, down/upload, UDP jitter, DNS) and ble (LE scan for --duration s, e.g. 60). Do not run net or ble
#       on two units at the same time (shared air).
#   run-tsvbench.sh storage        eMMC/UFS wear estimates and spare-block state of the device (needs adb root
#                                  for the wear registers; every run also records them in the JSON)
# Env: ADB (default adb), ANDROID_SERIAL (device select),
#      APK (default: newest TsvBench*.apk, or TsvBenchFlutter*.apk with --app flutter, in the current
#      directory, else next to this script),
#      OUTDIR (default ./results), TIMEOUT (s, default auto),
#      SETTLE (quiet|sleep|none, default quiet): settle before each run. quiet = readiness poll instead of a
#      fixed sleep: wait until dumpsys SurfaceFlinger's total frame count is unchanged AND /proc/stat is below
#      QUIET_BUSY_PCT % busy (default 5) for QUIET_STABLE (default 3) consecutive 1 s samples, at most
#      QUIET_MAX_S s (default 180); on timeout fall back to a fixed SETTLE_SLEEP_S s sleep (default 25, the old
#      fixed settle) and say so. sleep = only the fixed sleep, none = no settle.
# Each run gets a unique run id; only the DONE line and JSON carrying this label AND run id
# are accepted, so lines and files from earlier runs can't be picked up.
set -euo pipefail
HERE="$(cd "$(dirname "$0")" && pwd)"
ADB="${ADB:-adb}"
PKG=org.tsv.bench
OUTDIR="${OUTDIR:-./results}"

py() { python3 -I - "$@"; }

# Shared Python helpers: field access with v1 (first release) compatibility.
read -r -d '' PYLIB <<'EOF' || true
import json, sys
def g(o, path):
    for k in path.split('.'):
        if not isinstance(o, dict) or k not in o: return None
        o = o[k]
    return o if isinstance(o, (int, float, str)) else None
def ver(s):
    return s.get('version', 1) if isinstance(s, dict) else 1
def m(s, key):
    """Metric by logical name. v1 files lack interval/cpu stats and their jank_pct meant
    'latency > 16.7 ms', so those come back as None ('-')."""
    v2 = ver(s) >= 2
    if key == 'fps': return g(s, 'fps')
    if key == 'jank': return g(s, 'jank_pct') if v2 else None
    if key == 'gapjank':
        if v2: return g(s, 'gap_jank_pct')
        fl, fr = g(s, 'frame_gaps_long'), g(s, 'frames')
        return 100.0 * fl / fr if fl is not None and fr else None
    if key == 'deadline': return g(s, 'over_deadline_pct')
    if key == 'miss': return g(s, 'frame_gaps_missed_vsyncs')
    if key == 'mainmiss': return g(s, 'choreographer.missed_vsyncs')
    if key == 'jdany': return g(s, 'jankdata.jank_any_pct')
    if key == 'jdapp': return g(s, 'jankdata.jank_app')
    if key == 'jdcomp': return g(s, 'jankdata.jank_composer')
    if key.startswith('wov'): return g(s, 'work_overrun_ms.' + key[3:]) if v2 else None
    if key.startswith('dlov'): return g(s, 'deadline_overrun_ms.' + key[4:]) if v2 else None
    if key.startswith('iv'): return g(s, 'frame_interval_ms.' + key[2:]) if v2 else None
    if key.startswith('cpu'): return g(s, 'cpu_ms.' + key[3:]) if v2 else None
    if key.startswith('gpu'): return g(s, 'gpu_ms.' + key[3:])
    if key.startswith('lat'): return g(s, ('latency_ms.' if v2 else 'total_ms.') + key[3:])
    return g(s, key)
def f(v, n=1):
    return '-' if v is None else (f'{v:.{n}f}' if isinstance(v, (int, float)) else str(v))
EOF

summary() {
py "$1" <<EOF
$PYLIB
d = json.load(open(sys.argv[1]))
b = d.get('build', {})
print(f"label={d.get('label')}  run={d.get('run_id', '-')}  time={d.get('time')}  format v{d.get('version', 1)}")
print(f"{b.get('display')}  {f(d.get('refresh_hz'))} Hz  warmup={d.get('warmup_ms')} ms  duration={d.get('duration_ms')} ms  orientation={d.get('orientation')}  overlay={d.get('overlay', False)}")
if d.get('hwc'):
    h = d['hwc']
    print(f"drm_hwcomposer during the run: {h.get('frames')} frames, efficiency {f(h.get('efficiency'), 3)}, "
          f"GPU pixel share {f(h.get('gpu_pixel_share'), 3)}, failed test commits {h.get('failed_test_commits')}, "
          f"flattened {h.get('flattened')}")
if d.get('storage'):
    st = d['storage']; ln = f"storage ({st.get('source')}): {st.get('type')}"
    if st.get('data_total_mb'): ln += f", data {st['data_free_mb']/1024:.1f} of {st['data_total_mb']/1024:.1f} GB free"
    ln += (f", wear A {st.get('life_a_text')}, B {st.get('life_b_text')}, spare blocks {st.get('pre_eol_text')} -> {st.get('verdict')}"
           if st.get('readable') else ", wear: " + st.get('note', 'not readable'))
    print(ln)
if d.get('flutter'):
    fl = d['flutter']
    print(f"Flutter app: renderer={fl.get('renderer')}  impeller_backend={fl.get('impeller_backend')}"
          f"  used={fl.get('impeller_backend_used', '-')}  egl max samples={fl.get('egl_max_samples', '-')}"
          f"  (cpu = build + raster per frame; render_thread = raster incl. swap; no GPU timing)")
cols = [('scene', None, 0), ('fps', 'fps', 1), ('jank%', 'jank', 1), ('miss', 'miss', 0),
        ('iv p90', 'ivp90', 1), ('iv p99', 'ivp99', 1), ('cpu p50', 'cpup50', 1), ('cpu p90', 'cpup90', 1),
        ('gpu p50', 'gpup50', 1), ('gpu p90', 'gpup90', 1), ('lat p50*', 'latp50', 1)]
def is_bright(s):
    return isinstance((s.get('extra') or {}).get('verdict'), str)
def is_mem(s):
    return (s.get('extra') or {}).get('kind') == 'memory'
def is_compute(s):
    return (s.get('extra') or {}).get('kind') in ('compute', 'glbench', 'entry', 'speedometer', 'wake', 'audio', 'io', 'codecs', 'net', 'sensors', 'ble')
rows = []
for s in d.get('scenes', []):
    if is_bright(s) or is_compute(s): continue
    row = [s.get('scene') + (' (hold)' if is_mem(s) else '')] + [f(m(s, k), n) for _, k, n in cols[1:]]
    if 'render_fps' in (s.get('extra') or {}):  # video: frames shown, not UI-thread frames
        row[1] = f(s['extra']['render_fps']) + '*'
    rows.append(row)
if rows:
    hdr = [c[0] for c in cols]
    w = [max(len(str(r[i])) for r in rows + [hdr]) for i in range(len(hdr))]
    print('  '.join(h.rjust(w[i]) if i else h.ljust(w[i]) for i, h in enumerate(hdr)))
    for r in rows:
        print('  '.join(str(c).rjust(w[i]) if i else str(c).ljust(w[i]) for i, c in enumerate(r)))
    print("  jank% = frames seen as a hitch (gap >= 1.5 periods or past the frame deadline); miss = missed vsyncs;")
    print("  iv = interval between produced frames (ms); * lat = latency (vsync -> GPU done), NOT a jank measure.")
    print("  video fps* = decoded frames shown per second (the scene's own UI frames are not counted there).")
    if ver(d) < 2:
        print("  (v1 file: jank%, interval and cpu are not available; '-' shown)")
for s in d.get('scenes', []):
    jd = s.get('jankdata') or {}
    if jd.get('available') and jd.get('jank_any'):
        print(f"  SF jank {s.get('scene')}: {jd.get('jank_any')} of {jd.get('frames')} frames ({f(jd.get('jank_any_pct'))} %): app {jd.get('jank_app')}, composer {jd.get('jank_composer')}, other {jd.get('jank_other')}")
    e = s.get('extra') or {}
    if e.get('kind') == 'touch':
        print(f"  touch{' (injected: lower bound)' if e.get('injected') else ''}: report rate {f(e.get('report_rate_hz'))} Hz"
              f"  jitter {f(e.get('report_jitter_ms'), 2)} ms  input->draw p50 {f(e.get('input_to_draw_p50_ms'))} p90 {f(e.get('input_to_draw_p90_ms'))} ms"
              f"  first touch after {e.get('idle_ms', 0) // 1000} s idle {f(e.get('first_touch_after_idle_ms'))} ms")
    if e.get('kind') == 'drag':
        hist = e.get('raw_per_frame_hist') or {}
        print(f"  drag{' [unbuffered]' if e.get('unbuffered') else ''}: raw samples {e.get('raw_samples')}"
              f" (resampled events {e.get('resampled_events')})  rate {f(e.get('raw_rate_hz'))} Hz"
              f"  interval p50 {f(e.get('raw_interval_p50_ms'), 2)} p90 {f(e.get('raw_interval_p90_ms'), 2)} ms"
              f"  phase vs vsync p50 {f(e.get('raw_phase_vs_vsync_p50_ms'), 2)} ms"
              f"  per-frame hist {hist}  share_exactly_1 {f((e.get('share_exactly_1') or 0) * 100, 1)} %"
              f"  drawn disp CV {f(e.get('drawn_disp_cv'), 3)}  draw lag p90 {f(e.get('draw_lag_p90_px'), 1)} px")
    if e.get('kind') == 'io':
        sw, sr, rr, rw = (e.get(k) or {} for k in ('seq_write', 'seq_read', 'rand_read', 'rand_write'))
        r4, r8 = (e.get(k) or {} for k in ('rand_read_qd4', 'rand_read_qd8'))
        print(f"  io: seq write {f(sw.get('mb_s'))} MB/s  seq read {f(sr.get('mb_s'))} MB/s  rand read QD1 {f(rr.get('iops'), 0)} IOPS"
              f" (p99 {f(rr.get('p99_us'), 0)} us, cache hits {f((rr.get('hit_share') or 0) * 100, 0)} %)"
              + (f"  QD4 {f(r4.get('iops'), 0)}  QD8 {f(r8.get('iops'), 0)} IOPS" if r4 else '') + f"  rand write {f(rw.get('iops'), 0)} IOPS (p99 {f(rw.get('p99_us'), 0)} us)"
              f"  page cache dropped: {e.get('cache_dropped', '-')}{'  ERROR ' + e['error'] if e.get('error') else ''}")
    if e.get('kind') == 'codecs':
        cs = e.get('codecs') or []
        print(f"  codecs: {sum(1 for c in cs if not c.get('encoder'))} decoders ({sum(1 for c in cs if not c.get('encoder') and c.get('hardware'))} hardware),"
              f" {sum(1 for c in cs if c.get('encoder'))} encoders{'  ' + e['note'] if e.get('note') else ''}")
        for x in e.get('decode') or []:
            print(f"    {x.get('clip', '?'):<18} {str(x.get('decoder')):<34} {'hw' if x.get('hardware') else 'sw'}  "
                  + (('ERROR ' + x['error']) if x.get('error') else f"{f(x.get('fps'))} fps {'realtime' if x.get('realtime') else 'TOO SLOW'}"))
        for x in e.get('paced') or []:
            print(f"    {x.get('clip', '?'):<18} {str(x.get('decoder')):<34} {'hw' if x.get('hardware') else 'sw'}  "
                  + (('ERROR ' + x['error']) if x.get('error') else 'no decoder' if 'shown' not in x else
                     f"late {f(x.get('late_pct'), 2)} %  stalls {x['stalls']}  {f(x.get('fps_shown'))} fps shown  first picture {x.get('first_frame_ms')} ms"))
        for x in e.get('parallel') or []:
            print(f"    {x.get('clip', '?'):<24} " + (('ERROR ' + x['error']) if x.get('error') else f"{x['decoders']} at once  wrong {x['wrong_frames']}  missing {x['missing_frames']}"
                  f" of {x['pictures']}  fps {x['fps_each']}  start {x['start_ms']} ms  largest input {x['biggest_input']}  hint {x.get('input_hint', '-')}  input buffer {x.get('input_capacity', '-')}"
                  f"{'  ERRORS ' + str(x['errors']) if x['errors'] else ''}"))
    if e.get('kind') == 'net':
        w = e.get('wifi') or {}; u = e.get('udp') or {}; c = e.get('connect') or {}
        print(f"  net: RSSI {w.get('rssi_dbm', '-')} dBm  link {w.get('link_mbps', '-')} Mbit/s  {w.get('frequency_mhz', '-')} MHz"
              f"  connect p50 {f(c.get('p50_ms'))} ms  down {e.get('download_mb_s', '-')} MB/s  up {e.get('upload_mb_s', '-')} MB/s"
              f"  udp rtt p50 {f(u.get('rtt_p50_ms'))} p90 {f(u.get('rtt_p90_ms'))} ms jitter {f(u.get('jitter_ms'), 2)} ms lost {u.get('lost', '-')}/{u.get('sent', '-')}"
              f"  dns {[round(x['ms']) for x in e.get('dns', [])]} ms{'  ' + e['note'] if e.get('note') else ''}{'  ERROR ' + e['error'] if e.get('error') else ''}")
    if e.get('kind') == 'sensors':
        for x in e.get('recorded') or []:
            print(f"  sensor {x['type'].split('.')[-1]:<14} {x.get('reporting', ''):<10} events {x['events']:>5}  rate {f(x.get('rate_hz'))} Hz (asked {x.get('requested_rate_hz', '-')})"
                  f"  latency p50 {f(x.get('latency_p50_ms'))} p90 {f(x.get('latency_p90_ms'))} ms  mean {f(x.get('mean'), 2)} stdev {f(x.get('stdev'), 2)}"
                  + (f"  transitions {x['transitions']}" if 'transitions' in x else ''))
        print(f"  sensors listed: {len(e.get('list') or [])}")
    if e.get('kind') == 'ble':
        print(f"  ble: {e.get('devices', 0)} devices, {f(e.get('results_per_s'))} results/s, RSSI mean {f(e.get('rssi_mean_dbm'))} dBm"
              f" (p10 {e.get('rssi_p10_dbm', '-')}, p90 {e.get('rssi_p90_dbm', '-')}){'  location on: ' + str(e['location_enabled']) if 'location_enabled' in e else ''}"
              f"{'  ERROR ' + e['error'] if e.get('error') else ''}")
    if e.get('kind') == 'wake':
        print(f"  wake: {e.get('repeats', 0)}x  key->frame p50 {f(e.get('key_to_frame_p50_ms'), 0)} ms {e.get('key_to_frame_ms', [])}"
              f"  wake->frame p50 {f(e.get('wake_to_frame_p50_ms'), 0)} ms {e.get('wake_to_frame_ms', [])}")
    if e.get('kind') == 'audio':
        if e.get('mic_privacy_blocked') or e.get('mic_privacy_dialog'):
            print("  audio: the microphone is BLOCKED (privacy toggle or hardware mute switch); the system dialog was dismissed")
        print(f"  audio: muted {e.get('muted')}  other recordings {e.get('other_recordings_active')}  volume {e.get('media_volume')}/{e.get('media_volume_max')}"
              f"  tone {f(e.get('tone_dbfs'))} dBFS SNR {f(e.get('tone_snr_db'))} dB  round trip warm {f(e.get('roundtrip_warm_ms'), 0)} cold {f(e.get('roundtrip_cold_ms'), 0)} ms"
              f"  (cold extra {f(e.get('cold_start_extra_ms'), 0)} ms){'  ERROR ' + e['error'] if e.get('error') else ''}")
        for x in e.get('sources') or []:
            print(f"    {x['source']:<20} {x['channels']}ch " + ("does not open" if not x.get('opened') else
                  f"{'ALL ZERO' if x.get('all_zero') else f(x.get('rms_dbfs')) + ' dBFS rms'}  peak {f(x.get('peak_dbfs'))}"
                  f"  aec/ns/agc {int(bool(x.get('aec_attached')))}{int(bool(x.get('ns_attached')))}{int(bool(x.get('agc_attached')))}"))
for s in d.get('scenes', []):
    y = s.get('sys')
    if y and y.get('samples'):
        print(f"  sys {s.get('scene')}: cpu {f(y.get('cpu_mhz_mean'), 0)} MHz  gpu {f(y.get('gpu_mhz_mean'), 0)} MHz"
              f"  gpu busy {f(y.get('gpu_busy_pct'))}%  max temp {f(y.get('max_temp_c'))} C"
              f"  min avail {f(y.get('mem_avail_min_mb'), 0)} MB  idle entries/s {y.get('idle_entries_per_s', '-')}")
e = (d.get('env') or {}).get('start')
if e:
    print(f"  env: WebView {e.get('webview_version', '-')}  GL {e.get('gl_renderer', '-')} / {e.get('gl_version', '-')}"
          f"  anim {e.get('window_animation_scale')}/{e.get('transition_animation_scale')}/{e.get('animator_duration_scale')}"
          f"  brightness {e.get('brightness')}{' auto' if e.get('brightness_auto') else ''}"
          f"  KS {'on' if (d.get('env') or {}).get('ks_running') else 'off'}")
for s in d.get('scenes', []):
    mo = s.get('motion')
    if mo:
        fl = f", white/black share varies {mo['flash_pct']} points over {mo['frames']} frames" if 'flash_pct' in mo else ''
        print(f"  motion {s.get('scene')}: {mo['changed_pct']} % of the screen changed in 0.5 s, {mo['colours']} colours{fl} -> {mo['verdict']}"
              + ('' if mo['verdict'] == 'OK' else '   <-- fps of this scene are not trustworthy'))
for s in d.get('scenes', []):
    e = s.get('extra') or {}
    if 'raf' in e:
        r = e['raf']
        print(f"  web rAF: fps {f(r.get('fps'))}  p50 {f(r.get('p50'))}  p90 {f(r.get('p90'))}  p99 {f(r.get('p99'))}"
              f"  >16.7 {f(r.get('over16_pct'))}%  >25 {f(r.get('over25_pct'))}%  >33 {f(r.get('over33_pct'))}%")
    if 'load' in e:
        ld = e['load']
        print(f"  {s.get('scene')} load: WebView create {f(ld.get('webview_create_ms'), 0)} ms"
              f"{' (first in process)' if ld.get('first_webview_in_process') else ''}"
              f"  first visible {f(ld.get('first_visible_ms'), 0)} ms  page finished {f(ld.get('page_finished_ms'), 0)} ms")
    if 'page' in e and (e['page'] or {}).get('kind') == 'hadash':
        p = e['page']
        print(f"  hadash: scroll {p.get('scroll')} px/s  glass {p.get('glass')}  cards {p.get('cards')} ({p.get('cards_hidden')} skipped)  nodes {p.get('dom_nodes')}"
              f"  updates {p.get('updates')} avg {p.get('update_ms_avg')} ms max {p.get('update_ms_max')} ms"
              f"  long tasks {p.get('long_tasks')} ({p.get('long_task_ms')} ms)")
    elif 'page' in e and (e['page'] or {}).get('kind') == 'web':
        p = e['page']
        print(f"  web page: running animations {p.get('animations')}  rAF loop {p.get('raf')}")
    elif 'page' in e:
        p = e['page']
        print(f"  webgl: iters {p.get('gl_iters')}  GL frames {p.get('gl_frames')}  context lost {p.get('context_lost')}"
              f"  restored {p.get('context_restored')}  errors {p.get('gl_errors')}")
    if 'fling' in e:
        fl = e['fling']
        print(f"  webfling: {fl.get('flings')} flings at {fl.get('velocity_px_s')} px/s, {fl.get('copies')} screen copies:"
              f" blank rows {f(fl.get('blank_rows_pct'), 2)} %  copies > 2 % blank {f(fl.get('copies_over2_pct'))} %"
              f"  worst copy {f(fl.get('worst_copy_pct'))} %  scrolled {fl.get('scroll_travel_px')} px"
              f" (max {fl.get('max_scroll_speed_px_s')} px/s)")
    if 'rendered' in e:
        print(f"  video: {f(e.get('render_fps'))} fps shown, rendered={e.get('rendered')} late-drop={e.get('dropped_late')}"
              f" comp-drop={e.get('dropped_compositor')} long-gaps={e.get('render_long_intervals')}"
              f" src={e.get('source', '-')} enc={e.get('encoder')} dec={e.get('decoder')}")
    if e.get('kind') == 'speedometer':
        mt = e.get('metrics') or {}
        suites = '  '.join(f"{k} {f(v)}" for k, v in mt.items() if k not in ('Score', 'Geomean', 'Total'))
        print(f"  speedometer: score {f(e.get('score'), 2)} +- {f(e.get('delta'), 2)} ({e.get('iterations')} iterations,"
              f" {'valid' if e.get('valid') else 'NOT valid'}, copy {e.get('version', '?')})"
              f"{'  ERROR ' + str(e['error']) if e.get('error') else ''}")
        if suites: print(f"    suite means (ms): {suites}")
        if e.get('scores'): print(f"    per iteration: {' '.join(str(x) for x in e['scores'])}")
    elif e.get('kind') == 'entry':
        fl = e.get('flings') or []
        print("  entry: " + "  ".join(f"fling {i + 1}: {x.get('frames')} frames, cpu p50 {f(x.get('cpu_p50_ms'))} max {f(x.get('cpu_max_ms'))} ms, {x.get('cpu_over_period')} over a period, {x.get('long_gaps')} long gaps" for i, x in enumerate(fl)))
    elif e.get('kind') == 'glbench':
        gv = lambda k: (e.get(k) or {}).get('value')
        gs = lambda k: (e.get(k) or {}).get('spread_pct')
        print(f"  glbench: draws {f(gv('draws_kps'))} kdraws/s  fill {f(gv('fill_mpix_s'))} Mpix/s  upload {f(gv('upload_mb_s'))} MB/s"
              f"  fbo switch {f(gv('fbo_switch_kps'))} k/s  (round spread {f(max([gs(k) or 0 for k in ('draws_kps', 'fill_mpix_s', 'upload_mb_s', 'fbo_switch_kps')]))} %)"
              f"{'  ERROR ' + e['error'] if e.get('error') else ''}")
    elif e.get('kind') == 'compute':
        print(f"  compute: cpu 1T {f(e.get('cpu1_mops'))} Mops/s  cpu {e.get('threads')}T {f(e.get('cpuN_mops'))} Mops/s"
              f"  copy 1T {f(e.get('copy1_mbs'), 0)} MB/s  copy {e.get('threads')}T {f(e.get('copyN_mbs'), 0)} MB/s"
              f"  DRAM latency {f(e.get('latency_ns'))} ns{'  ERROR ' + e['error'] if e.get('error') else ''}")
    if 'surface_a_fps' in e:
        print(f"  layers: SurfaceView A {f(e.get('surface_a_fps'))} fps")
    if is_mem(s):
        a, mi, rd = e.get('allocated') or {}, e.get('mem_info') or {}, e.get('renderer') or {}
        cf = e.get('config') or {}
        print(f"  memory: alloc {f(a.get('total_mb'), 0)} MB (bitmaps {f(a.get('bitmap_mb'), 0)}/{cf.get('mem_target_mb')}"
              f", java {f(a.get('java_mb'), 0)}, web {f(a.get('web_canvas_mb'), 0)} in {e.get('webviews_loaded')}/{cf.get('webviews')} WebViews)"
              f" stop={a.get('stop_reason')} | avail {f(mi.get('avail_baseline_mb'), 0)} -> min {f(mi.get('avail_min_mb'), 0)}"
              f" -> {f(mi.get('avail_release_end_mb'), 0)} MB{' lowMemory' if mi.get('low_memory_seen') else ''}"
              f" | trims {len(e.get('trim_events') or [])} renderer {'GONE' if rd.get('gone') else 'ok'}")
        for p in e.get('phases', []):
            print(f"    {p.get('name', ''):<8} {f((p.get('duration_ms') or 0) / 1000):>6} s  fps {f(g(p, 'frames.fps')):>5}"
                  f"  jank {f(g(p, 'frames.jank_pct')):>5}%  miss {f(g(p, 'frames.missed_vsyncs'), 0):>4}"
                  f"  avail min {f(p.get('avail_min_mb'), 0):>5} MB  pss {f(None if p.get('pss_kb') is None else p['pss_kb'] / 1024, 0):>4} MB")
    if is_bright(s):
        sn, sy = e.get('sensor') or {}, e.get('system') or {}
        pct = lambda v: '-' if v is None else f"{round(100 * v)}%"
        print(f"  brightness: {e['verdict']} ({e.get('mode')}, tested {e.get('verdict_scope')}, adaptive {'on' if sy.get('auto_mode_during') == 'auto' else 'off'}"
              f"{', enabled by test' if sy.get('auto_enabled_by_test') else ''})"
              f"  sensor {sn.get('name', 'NONE')} {sn.get('reporting_mode', '')} [{e.get('sensor_state')}]")
        print(f"    lux med {f(g(e, 'lux.median'))} [{f(g(e, 'lux.min'))}-{f(g(e, 'lux.max'))}]"
              f" readings {g(e, 'lux.events_total')} ({f(g(e, 'lux.rate_hz'), 2)}/s) noise {f(g(e, 'lux.noise_pct'))}%"
              f" max gap {f(g(e, 'lux.max_gap_ms'), 0)} ms | brightness {pct(g(e, 'brightness.start'))}->{pct(g(e, 'brightness.end'))}"
              f" changes {g(e, 'brightness.changes')} reversals {g(e, 'brightness.reversals')}"
              f" (steady light {g(e, 'brightness.reversals_lux_stable')}) src {g(e, 'brightness.source')}")
        for st in e.get('steps', []):
            print(f"    {st.get('result', '-'):<4} {st.get('id', ''):<9} lux {f(st.get('lux_before'))}->{f(st.get('lux_reached'))}"
                  f"  bright {pct(st.get('brightness_before'))}->{pct(st.get('brightness_reached'))}"
                  f"  resp {f(None if st.get('response_ms') is None else st['response_ms'] / 1000)} s  {st.get('note', '')}")
        for fd in e.get('findings', []):
            if fd.get('level') in ('FAIL', 'WARN'):
                print(f"    {fd['level']}: {fd.get('text')}")
        print(f"    {e.get('summary', '')}")
    if s.get('error'):
        print(f"  {s.get('scene')}: ERROR {s['error']}")
        for a in e.get('attempts', []):
            print(f"    attempt {a.get('path')} ({a.get('codec')}): step '{a.get('step')}' {a.get('ms')} ms"
                  f" samples={a.get('samples')} {a.get('error') or ''}")
EOF
}

compare() {
py "$1" "$2" <<EOF
$PYLIB
a, b = (json.load(open(p)) for p in sys.argv[1:3])
import os
NOISE = float(os.environ.get('COMPARE_NOISE_PCT', '3'))
# (label, key, lower_is_better)
metrics = [('fps', 'fps', False), ('jank %', 'jank', True), ('gap jank %', 'gapjank', True),
    ('deadline-late %', 'deadline', True), ('SF jank %', 'jdany', True), ('SF jank app', 'jdapp', True), ('SF jank composer', 'jdcomp', True), ('missed vsyncs', 'miss', True),
    ('main-thr missed', 'mainmiss', True),
    ('interval p50', 'ivp50', True), ('interval p90', 'ivp90', True), ('interval p99', 'ivp99', True),
    ('cpu p50', 'cpup50', True), ('cpu p90', 'cpup90', True),
    ('work overrun p50', 'wovp50', True), ('work overrun p90', 'wovp90', True), ('work overrun p99', 'wovp99', True),
    ('dl overrun p50', 'dlovp50', True), ('dl overrun p99', 'dlovp99', True),
    ('gpu p50', 'gpup50', True), ('gpu p90', 'gpup90', True),
    ('latency p50 *', 'latp50', True), ('latency p99 *', 'latp99', True),
    ('rAF fps', 'extra.raf.fps', False), ('rAF p50', 'extra.raf.p50', True), ('rAF p90', 'extra.raf.p90', True),
    ('rAF p99', 'extra.raf.p99', True), ('rAF >25 %', 'extra.raf.over25_pct', True),
    ('rAF >33 %', 'extra.raf.over33_pct', True),
    ('SV A fps', 'extra.surface_a_fps', False),
    ('web create ms', 'extra.load.webview_create_ms', True), ('page visible ms', 'extra.load.first_visible_ms', True),
    ('page finished ms', 'extra.load.page_finished_ms', True),
    ('gl draws kps', 'extra.draws_kps.value', False), ('gl fill Mpix/s', 'extra.fill_mpix_s.value', False),
    ('gl upload MB/s', 'extra.upload_mb_s.value', False), ('gl fbo switch kps', 'extra.fbo_switch_kps.value', False),
    ('cpu 1T Mops/s', 'extra.cpu1_mops', False), ('cpu all Mops/s', 'extra.cpuN_mops', False),
    ('copy 1T MB/s', 'extra.copy1_mbs', False), ('copy all MB/s', 'extra.copyN_mbs', False),
    ('DRAM latency ns', 'extra.latency_ns', True),
    ('video fps', 'extra.render_fps', False), ('video late-drop', 'extra.dropped_late', True),
    ('video comp-drop', 'extra.dropped_compositor', True), ('video long gaps', 'extra.render_long_intervals', True),
    ('lux median', 'extra.lux.median', None), ('lux readings', 'extra.lux.events_total', None),
    ('lux noise %', 'extra.lux.noise_pct', True), ('lux max gap ms', 'extra.lux.max_gap_ms', True),
    ('bright changes', 'extra.brightness.changes', None), ('bright revers.', 'extra.brightness.reversals_lux_stable', True),
    ('mem alloc MB', 'extra.allocated.total_mb', None), ('mem bitmap MB', 'extra.allocated.bitmap_mb', None),
    ('mem avail base', 'extra.mem_info.avail_baseline_mb', None), ('mem avail min', 'extra.mem_info.avail_min_mb', False),
    ('mem avail end', 'extra.mem_info.avail_release_end_mb', False)]
for side, d in (('A', a), ('B', b)):
    print(f"{side} = {d.get('label')}  ({d.get('build', {}).get('display')}, format v{d.get('version', 1)})")
print("* latency = intended vsync -> GPU done, includes pipelining; NOT a jank measure. '-' = not in that file.")
print(f"overrun = signed ms over the budget (work: UI thread + sync minus one refresh period, without command issue because that includes waiting for a free buffer; dl: total minus the frame deadline, API 31+): negative = headroom. '~' = change inside the noise band ({NOISE:g} %, env COMPARE_NOISE_PCT); better/worse only outside it.")
sa = {s.get('scene'): s for s in a.get('scenes', [])}
sb = {s.get('scene'): s for s in b.get('scenes', [])}
order = [s for s in sa] + [s for s in sb if s not in sa]
for sc in order:
    x, y = sa.get(sc, {}), sb.get(sc, {})
    print(f"\n[{sc}]")
    print(f"  {'metric':<17}{'A':>9}{'B':>9}{'B-A':>9}{'%':>8}")
    for name, key, lower in metrics:
        va, vb = m(x, key), m(y, key)
        if va is None and vb is None: continue
        if va is not None and vb is not None:
            dd = vb - va
            pct = f'{100*dd/va:+.0f}%' if va else ''
            # a verdict only above the noise band (COMPARE_NOISE_PCT, default 3 % relative and 0.2 absolute, 1 point for % metrics); "~" = inside it
            rel = abs(dd) / max(abs(va), abs(vb), 1e-9)
            mark = '' if abs(dd) < 1e-9 or lower is None else ('  ~' if rel < NOISE / 100 or abs(dd) < (1.0 if '%' in name else 0.2) else ('  better' if (dd < 0) == lower else '  worse'))
            print(f"  {name:<17}{f(va):>9}{f(vb):>9}{dd:>+9.1f}{pct:>8}{mark}")
        else:
            print(f"  {name:<17}{f(va):>9}{f(vb):>9}")
    for side, s in (('A', x), ('B', y)):
        ex = s.get('extra') or {}
        if ex.get('kind') == 'memory':
            ph = {p.get('name'): p for p in ex.get('phases', [])}
            print(f"  {side} memory: stop={(ex.get('allocated') or {}).get('stop_reason')}"
                  f" renderer={'GONE' if (ex.get('renderer') or {}).get('gone') else 'ok'} "
                  + "  ".join(f"{n} jank {f(g(ph.get(n, {}), 'frames.jank_pct'))}%" for n in ('baseline', 'ramp', 'hold', 'release')))
        if (s.get('extra') or {}).get('verdict'): print(f"  {side} brightness verdict: {s['extra']['verdict']}")
        if s.get('error'): print(f"  {side} error: {s['error']}")
EOF
}

# Storage health from sysfs, read through adb (wear registers need adb root on most builds).
# Prints key=value lines; decoded by STORAGE_PY.
storage_raw() {
  "$ADB" shell 'd=/sys/block/mmcblk0/device
    if [ -e $d/life_time ] || [ -e $d/pre_eol_info ]; then
      echo type=emmc; for k in life_time pre_eol_info name manfid date fwrev; do
        v=$(cat $d/$k 2>/dev/null) && echo "$k=$v" || echo "$k=DENIED"; done
    else
      for h in /sys/devices/platform/soc/*/health_descriptor /sys/bus/platform/drivers/ufshcd/*/health_descriptor; do
        [ -d "$h" ] || continue; echo type=ufs
        for k in life_time_estimation_a life_time_estimation_b eol_info; do
          v=$(cat $h/$k 2>/dev/null) && echo "$k=$v" || echo "$k=DENIED"; done; break; done
    fi
    df -k /data 2>/dev/null | tail -1 | awk "{print \"data_df=\" \$2 \" \" \$4}"' 2>/dev/null | tr -d '\r'
}
# storage_to_app <json>: hand the values to the app, which cannot read the registers itself, so its
# main screen shows them (base64 avoids quoting through adb shell)
storage_to_app() {
  local b; b="$(printf '%s' "$1" | base64 -w0)"
  # sent twice: right after an install or a force-stop the first intent can miss the starting app
  "$ADB" shell am start -n "$PKG/.MainActivity" --es storage_b64 "$b" >/dev/null 2>&1 || true
  sleep 2; "$ADB" shell am start -n "$PKG/.MainActivity" --es storage_b64 "$b" >/dev/null 2>&1 || true
}
read -r -d '' STORAGE_PY <<'EOF' || true
import json, sys
def num(v):
    try: return int(v, 16) if v.lower().startswith('0x') else int(v)
    except Exception: return None
def life_text(v):
    if v is None: return None
    if v == 0: return 'not reported'
    if 1 <= v <= 10: return f'{(v-1)*10}-{v*10} % used'
    return 'beyond rated life' if v == 11 else 'reserved value'
def eol_text(v):
    if v is None: return None
    return {0: 'not reported', 1: 'normal', 2: 'warning (80 % of spare blocks used)',
            3: 'urgent (90 % of spare blocks used)'}.get(v, 'reserved value')
def decode(raw):
    kv = dict(l.split('=', 1) for l in raw.splitlines() if '=' in l)
    o = {'source': 'adb', 'type': kv.get('type', 'unknown')}
    denied = [k for k, v in kv.items() if v == 'DENIED']
    if kv.get('type') == 'emmc':
        p = kv.get('life_time', '').split()
        a, b = (num(p[0]), num(p[1])) if len(p) >= 2 else (None, None)
        e = num(kv.get('pre_eol_info', ''))
        for k in ('name', 'manfid', 'date', 'fwrev'):
            if kv.get(k) and kv[k] != 'DENIED': o[k] = kv[k]
    else:
        a, b, e = (num(kv.get('life_time_estimation_a', '')), num(kv.get('life_time_estimation_b', '')),
                   num(kv.get('eol_info', '')))
    o['readable'] = a is not None or b is not None or e is not None
    if o['readable']:
        o.update({'life_a': a, 'life_a_text': life_text(a), 'life_b': b, 'life_b_text': life_text(b),
                  'pre_eol': e, 'pre_eol_text': eol_text(e)})
        worst = max(a or 0, b or 0)
        o['verdict'] = ('FAIL' if (e or 0) >= 3 or worst >= 10 else 'WARN' if e == 2 or worst >= 8
                        else 'UNKNOWN' if worst == 0 and not e else 'OK')
    elif denied:
        o['note'] = 'wear registers not readable: run adb root first'
    if kv.get('data_df'):
        t, fr = kv['data_df'].split()[:2]
        o['data_total_mb'], o['data_free_mb'] = int(t) // 1024, int(fr) // 1024
    return o
def line(o):
    s = f"storage ({o.get('source')}): {o.get('type')}"
    if o.get('data_total_mb'): s += f", data {o['data_free_mb']/1024:.1f} of {o['data_total_mb']/1024:.1f} GB free"
    if o.get('readable'):
        s += (f", wear A {o.get('life_a_text')}, B {o.get('life_b_text')}, spare blocks {o.get('pre_eol_text')}"
              f" -> {o.get('verdict')}")
    else:
        s += ', wear: ' + o.get('note', 'not readable')
    if o.get('name'): s += f"  [{o['name']} fw {o.get('fwrev', '-')} date {o.get('date', '-')}]"
    return s
EOF

# System sampler: one line per second, "tsvbench-sys" tag first so it can be killed by name.
# Paths: mainline msm (devfreq 1c00000.gpu) and the 3.18 kgsl driver of Android 8.1 builds
# (devfreq 1c00000.qcom,kgsl-3d0, gpubusy, cpubw); interconnect/DDR votes are not sampled (debugfs).
read -r -d '' SYS_SH <<'EOF' || true
# Fork-free: only shell builtins (read, arithmetic, globbing) plus one date per sample; the sampler itself must
# not cost CPU time on the unit while a scene is measured.
c=; for f in /sys/devices/system/cpu/cpu[0-9]*/cpufreq/scaling_cur_freq; do read v < $f 2>/dev/null && c="$c$v,"; done
i=; for s in /sys/devices/system/cpu/cpu0/cpuidle/state*; do n=${s##*state}; u=0; for f in /sys/devices/system/cpu/cpu[0-9]*/cpuidle/state$n/usage; do read v < $f 2>/dev/null && u=$((u+v)); done; i="$i$u,"; done
g=; for f in /sys/class/devfreq/*.gpu/cur_freq /sys/class/devfreq/*kgsl-3d0/cur_freq; do [ -r $f ] && { read g < $f; break; }; done
gb=; [ -r /sys/class/kgsl/kgsl-3d0/gpubusy ] && { read a1 a2 < /sys/class/kgsl/kgsl-3d0/gpubusy; gb="$a1,$a2"; }
d=; [ -r /sys/class/devfreq/soc:qcom,cpubw/cur_freq ] && read d < /sys/class/devfreq/soc:qcom,cpubw/cur_freq
m=; pf=; po=; pi=; while read k v r; do case $k in MemAvailable:) m=$v;; esac; done < /proc/meminfo
while read k v; do case $k in pgmajfault) pf=$v;; pswpin) pi=$v;; pswpout) po=$v;; esac; done < /proc/vmstat
ps=; for r in cpu memory io; do [ -r /proc/pressure/$r ] && { read w a1 a2 a3 a4 < /proc/pressure/$r; ps="$ps$r:${a4#total=},"; }; done
z=; for zz in /sys/class/thermal/thermal_zone*; do read ty < $zz/type; read tv < $zz/temp 2>/dev/null; z="$z$ty:$tv,"; done
echo tsvbench-sys t=$(date +%s%3N) cpu=$c idle=$i gpu=$g gbusy=$gb ddr=$d mem=$m tz=$z psi=$ps vm=$pf,$pi,$po
EOF
read -r -d '' SYS_PY <<'EOF' || true
import json, sys
def temp_c(name, v):
    # millidegrees on mainline; 3.18 tsens zones report decidegrees, other old zones whole degrees
    if abs(v) >= 1000: return v / 1000
    if name.startswith('tsens') and abs(v) >= 100: return v / 10
    return float(v)
def parse(path):
    out = []
    for ln in open(path, errors='replace'):
        if not ln.startswith('tsvbench-sys '): continue
        kv = dict(p.split('=', 1) for p in ln.split()[1:] if '=' in p)
        try: smp = {'t': int(kv['t'])}
        except Exception: continue
        ints = lambda k: [int(x) for x in kv.get(k, '').split(',') if x.strip().lstrip('-').isdigit()]
        smp['cpu_khz'] = ints('cpu'); smp['idle_usage'] = ints('idle')
        if kv.get('gpu', '').isdigit(): smp['gpu_hz'] = int(kv['gpu'])
        gb = ints('gbusy')
        if len(gb) == 2 and gb[1] > 0: smp['gpu_busy_pct'] = round(100 * gb[0] / gb[1], 1)
        if kv.get('ddr', '').isdigit(): smp['ddr_vote'] = int(kv['ddr'])
        if kv.get('mem', '').isdigit(): smp['mem_avail_kb'] = int(kv['mem'])
        for q in kv.get('psi', '').split(','):
            n, _, v = q.partition(':')
            if n and v.isdigit(): smp['psi_' + n + '_us'] = int(v)
        vm = kv.get('vm', '').split(',')
        if len(vm) == 3 and all(x.isdigit() for x in vm): smp['vm_majfault'], smp['vm_swapin'], smp['vm_swapout'] = map(int, vm)
        tz = {}
        for p in kv.get('tz', '').split(','):
            n, _, v = p.rpartition(':')
            if n and v.lstrip('-').isdigit(): tz[n] = round(temp_c(n, int(v)), 1)
        smp['temp_c'] = tz
        out.append(smp)
    return out
def agg(ss, dt_s):
    a = {'samples': len(ss)}
    if not ss: return a
    mean = lambda xs: round(sum(xs) / len(xs), 1) if xs else None
    a['cpu_mhz_mean'] = mean([sum(s['cpu_khz']) / len(s['cpu_khz']) / 1000 for s in ss if s['cpu_khz']])
    a['gpu_mhz_mean'] = mean([s['gpu_hz'] / 1e6 for s in ss if 'gpu_hz' in s])
    a['gpu_busy_pct'] = mean([s['gpu_busy_pct'] for s in ss if 'gpu_busy_pct' in s])
    hot = [v for s in ss for n, v in s['temp_c'].items() if any(k in n for k in ('cpu', 'gpu', 'tsens'))]
    a['max_temp_c'] = max(hot) if hot else None
    mem = [s['mem_avail_kb'] for s in ss if 'mem_avail_kb' in s]
    a['mem_avail_min_mb'] = min(mem) // 1024 if mem else None
    for k in ('psi_cpu_us', 'psi_memory_us', 'psi_io_us'):
        if k in ss[0] and k in ss[-1]: a[k[:-3] + '_stall_ms'] = round((ss[-1][k] - ss[0][k]) / 1000, 1)
    for k in ('vm_majfault', 'vm_swapin', 'vm_swapout'):
        if k in ss[0] and k in ss[-1]: a[k + '_delta'] = ss[-1][k] - ss[0][k]
    i0, i1 = ss[0]['idle_usage'], ss[-1]['idle_usage']
    if len(i0) == len(i1) and i0 and dt_s > 0:
        a['idle_entries_per_s'] = [round((b - c) / dt_s) for c, b in zip(i0, i1)]
    return a
def merge(jpath, spath, ks):
    d = json.load(open(jpath)); ss = parse(spath)
    d['sys'] = ss
    if ks in ('0', '1'): d.setdefault('env', {})['ks_running'] = ks == '1'
    for sc in d.get('scenes', []):
        t0, t1 = sc.get('t_start_ms'), sc.get('t_end_ms')
        if not t0 or not t1: continue
        w = [s for s in ss if t0 <= s['t'] <= t1]
        sc['sys'] = agg(w, (w[-1]['t'] - w[0]['t']) / 1000 if len(w) > 1 else 0)
    json.dump(d, open(jpath, 'w'), indent=1)
EOF

# launch [repeats=10] [label]: start times of the same APK, so two Android releases compare fairly.
#   empty-cold  EmptyActivity after force-stop and a dropped page cache (root; else force-stop only)
#   empty-warm  EmptyActivity again while its process is alive (activity finished with BACK)
#   main-cold   TsvBench's main screen after force-stop
# am start -W TotalTime (WaitTime when TotalTime is missing); median and p90. JSON to $OUTDIR/<label>.json.
# entry [repeats=5] [label]: cold start of the app process, then flings injected like a person (scene `entry`);
# per repeat one JSON, then first fling against the later ones over all repeats.
entry_test() {
  local n="${1:-5}" label="${2:-entry-$(date +%Y%m%d-%H%M%S)}" i
  mkdir -p "$OUTDIR"
  for ((i = 1; i <= n; i++)); do
    "$ADB" shell am force-stop "$PKG"; sleep 2
    "$0" "$label-$i" --scenes entry --warmup 0 --duration 7 --no-install --compile none >/dev/null 2>&1 || echo "repeat $i failed" >&2
  done
  py "$OUTDIR" "$label" "$n" <<'ENTRYPY'
import json, sys, os, statistics as st
d, label, n = sys.argv[1], sys.argv[2], int(sys.argv[3])
first, later = [], []
for i in range(1, n + 1):
    p = os.path.join(d, f"{label}-{i}.json")
    if not os.path.exists(p): continue
    for s in json.load(open(p)).get('scenes', []):
        fl = ((s.get('extra') or {}).get('flings') or [])
        if fl: first.append(fl[0]); later += fl[1:]
def agg(xs, k): return [x[k] for x in xs if x.get(k) is not None]
def med(xs): return round(st.median(xs), 2) if xs else None
print(f"entry {label}: {len(first)} cold starts")
for name, xs in (('first fling', first), ('later flings', later)):
    print(f"  {name:<13} frames/1.5s {med(agg(xs,'frames'))}  cpu p50 {med(agg(xs,'cpu_p50_ms'))}  cpu p90 {med(agg(xs,'cpu_p90_ms'))}"
          f"  cpu max {med(agg(xs,'cpu_max_ms'))} ms  over a period {med(agg(xs,'cpu_over_period'))}  long gaps {med(agg(xs,'long_gaps'))}  missed vsyncs {med(agg(xs,'missed_vsyncs'))}   (medians)")
ENTRYPY
}

launch_test() {
  local n="${1:-10}" label="${2:-launch-$(date +%Y%m%d-%H%M%S)}" kind i t root raw=""
  "$ADB" get-state >/dev/null
  root=$([ "$("$ADB" shell id -u | tr -d '\r')" = 0 ] && echo 1 || echo 0)
  am_t() { "$ADB" shell am start -W "$@" 2>/dev/null | tr -d '\r' | awk '/TotalTime/{t=$2} /WaitTime/{w=$2} END{print (t!=""?t:w)}'; }
  "$ADB" shell input keyevent KEYCODE_WAKEUP >/dev/null 2>&1 || true
  for kind in empty-cold empty-warm main-cold; do
    for ((i = 1; i <= n; i++)); do
      case $kind in
        empty-cold) "$ADB" shell am force-stop "$PKG"; [ "$root" = 1 ] && "$ADB" shell 'sync; echo 3 > /proc/sys/vm/drop_caches'
                    sleep 1; t=$(am_t -n "$PKG/.EmptyActivity");;
        empty-warm) [ "$i" = 1 ] && { am_t -n "$PKG/.EmptyActivity" >/dev/null; }
                    "$ADB" shell input keyevent KEYCODE_BACK; sleep 1; t=$(am_t -n "$PKG/.EmptyActivity");;
        main-cold)  "$ADB" shell am force-stop "$PKG"; sleep 1; t=$(am_t -n "$PKG/.MainActivity");;
      esac
      raw="$raw $kind=$t"; sleep 0.5
    done
    "$ADB" shell input keyevent KEYCODE_HOME >/dev/null 2>&1 || true
  done
  "$ADB" shell am force-stop "$PKG"
  mkdir -p "$OUTDIR"
  py "$OUTDIR/$label.json" "$label" "$root" "$raw" "$("$ADB" shell getprop ro.build.version.sdk | tr -d '\r')" <<'EOF'
import json, sys, time
path, label, root, raw, sdk = sys.argv[1:6]
v = {}
for x in raw.split():
    k, _, t = x.partition('=')
    if t.isdigit(): v.setdefault(k, []).append(int(t))
res = {}
for k, xs in v.items():
    s = sorted(xs); res[k] = {'n': len(s), 'p50_ms': s[len(s) // 2], 'p90_ms': s[min(len(s) - 1, int(len(s) * 0.9))], 'runs_ms': xs}
json.dump({'tool': 'TsvBench-launch', 'label': label, 'time_ms': int(time.time() * 1000), 'sdk': int(sdk) if sdk.isdigit() else None,
           'page_cache_dropped': root == '1', 'launch': res}, open(path, 'w'), indent=1)
print(f"launch {label} (sdk {sdk}, page cache {'dropped' if root == '1' else 'NOT dropped (no root)'})")
for k in ('empty-cold', 'empty-warm', 'main-cold'):
    if k in res: print(f"  {k:<11} p50 {res[k]['p50_ms']:>5} ms  p90 {res[k]['p90_ms']:>5} ms  ({res[k]['n']} runs)")
print(f"saved {path}")
EOF
}

# precheck <a.json> <b.json>: are the two runs comparable? Warns when the conditions differ.
precheck() {
py "$1" "$2" <<'EOF'
import json, sys
a, b = (json.load(open(p)) for p in sys.argv[1:3])
def env(d): return (d.get('env') or {}).get('start') or {}
ea, eb = env(a), env(b)
if not ea or not eb:
    print("precheck: one of the runs has no env block (TsvBench before 3.12): conditions NOT checked"); sys.exit(1)
keys = ['window_animation_scale', 'transition_animation_scale', 'animator_duration_scale', 'brightness',
        'brightness_auto', 'refresh_hz', 'display', 'density_dpi']
bad = [(k, ea.get(k), eb.get(k)) for k in keys if ea.get(k) != eb.get(k)]
if a.get('orientation') != b.get('orientation'): bad.append(('orientation', a.get('orientation'), b.get('orientation')))
wv = lambda e: (e.get('webview_version') or '').split('.')[0]
if wv(ea) != wv(eb): bad.append(('webview major', wv(ea), wv(eb)))
ka, kb = (a.get('env') or {}).get('ks_running'), (b.get('env') or {}).get('ks_running')
if ka is not None and kb is not None and ka != kb: bad.append(('kiosk satellite running', ka, kb))
ra, rb = (a.get('env') or {}).get('runner'), (b.get('env') or {}).get('runner')
if ra is not None and rb is not None:
    for k in sorted(set(ra) | set(rb)):
        if k == 'boot_id': continue
        if ra.get(k) != rb.get(k): bad.append((k, ra.get(k), rb.get(k)))
    if ra.get('boot_id') and ra.get('boot_id') == rb.get('boot_id'): print("precheck: both runs in the same boot")
    else: print("precheck: runs in different boots (boot-to-boot variation applies)")
elif ra is None or rb is None:
    print("precheck: a run has no runner conditions (TsvBench before 3.15): kernel, governors, properties, driver NOT checked")
if bad:
    print("!!! precheck: conditions DIFFER between the runs; read the comparison with that in mind:")
    for k, x, y in bad: print(f"!!!   {k}: {x}  vs  {y}")
    sys.exit(1)
print("precheck: same conditions (animation scales, brightness, display, refresh, orientation, WebView major, KS, kernel, governors, GPU devfreq, properties, driver hash, compile filter)")
EOF
}

# quiet_gate: readiness poll before measuring (workbench #40). Instead of a fixed settle sleep, wait until
# frame production is idle: the dumpsys SurfaceFlinger total frame count unchanged AND /proc/stat busy below
# QUIET_BUSY_PCT % for QUIET_STABLE consecutive 1 s samples, at most QUIET_MAX_S s. If the frame counter is not
# exposed by the build, the CPU-quiet check alone decides. On timeout, fall back to the legacy fixed settle
# (SETTLE_SLEEP_S s, the old 'sleep 25') and say so. SETTLE=none skips, SETTLE=sleep is only the fixed sleep.
quiet_gate() {
  case "${SETTLE:-quiet}" in
    none) return 0;;
    sleep) echo "settle: fixed sleep ${SETTLE_SLEEP_S:-25}s (SETTLE=sleep)"; sleep "${SETTLE_SLEEP_S:-25}"; return 0;;
  esac
  local r
  r="$("$ADB" shell '
    max='${QUIET_MAX_S:-180}' bp='${QUIET_BUSY_PCT:-5}' need='${QUIET_STABLE:-3}'
    frames() { dumpsys SurfaceFlinger 2>/dev/null | sed -n "s/.*[Tt]otal frames: *\([0-9][0-9]*\).*/\1/p" | head -1; }
    read _ u ni sy id io irq sirq _ < /proc/stat
    f0=$(frames); c=0; t=0
    while [ "$t" -lt "$max" ]; do
      sleep 1; t=$((t+1))
      read _ u2 ni2 sy2 id2 io2 irq2 sirq2 _ < /proc/stat
      b=$(( (u2-u)+(ni2-ni)+(sy2-sy)+(irq2-irq)+(sirq2-sirq) )); a=$(( b+(id2-id)+(io2-io) ))
      f1=$(frames)
      if [ $((b*100)) -lt $((a*bp)) ] && { [ -z "$f0" ] || [ "$f0" = "$f1" ]; }; then c=$((c+1)); else c=0; fi
      u=$u2; ni=$ni2; sy=$sy2; id=$id2; io=$io2; irq=$irq2; sirq=$sirq2; f0=$f1
      [ "$c" -ge "$need" ] && { echo "quiet_after=${t}s"; exit 0; }
    done
    echo "not_quiet_after=${t}s"' 2>/dev/null | tr -d '\r')"
  case "$r" in
    quiet_after=*) echo "settle: $r (readiness poll)";;
    *) echo "settle: readiness poll gave up ($r); falling back to fixed sleep ${SETTLE_SLEEP_S:-25}s"
       sleep "${SETTLE_SLEEP_S:-25}";;
  esac
}
arm_restore() { :; }
ARM_ORIG=()

case "${1:-}" in
  ""|-h|--help) sed -n '2,48p' "$0"; exit 0;;
  quiet-gate) quiet_gate; exit $?;;
  arm) shift
       ARM_SET=()
       while [ $# -gt 0 ] && [ "$1" != "--" ]; do
         case "$1" in
           --setprop) [ "$2" = "${2#*=}" ] && { echo "arm: --setprop wants PROP=VALUE" >&2; exit 2; }
                       ARM_SET+=("$2"); shift 2;;
           *) echo "arm: unknown option $1 (usage: arm --setprop PROP=VALUE ... -- <label> [runner options])" >&2; exit 2;;
         esac
       done
       [ $# -gt 0 ] && shift   # the --
       arm_restore() {
         local kv p v
         for kv in ${ARM_ORIG[@]+"${ARM_ORIG[@]}"}; do
           p="${kv%%=*}"; v="${kv#*=}"
           "$ADB" shell setprop "$p" "$v" >/dev/null 2>&1 || true
           echo "arm: restored $p to '$v'"
         done
         "$ADB" shell am force-stop "$PKG" >/dev/null 2>&1 || true
       }
       for kv in ${ARM_SET[@]+"${ARM_SET[@]}"}; do
         p="${kv%%=*}"; v="${kv#*=}"
         o="$("$ADB" shell getprop "$p" 2>/dev/null | tr -d '\r')"
         "$ADB" shell setprop "$p" "$v" >/dev/null
         ARM_ORIG+=("$p=$o")
         echo "arm: $p='$v' (was '$o'); fast arm: am force-stop only, framework keeps running (SurfaceFlinger/RenderEngine keep their old property values)"
       done
       "$ADB" shell am force-stop "$PKG" >/dev/null
       ;;
  summary) summary "$2"; exit 0;;
  compare) compare "$2" "$3"; exit 0;;
  precheck) precheck "$2" "$3"; exit $?;;
  frames-csv) py "$2" "${3:-}" <<'EOF'
import json, sys
d = json.load(open(sys.argv[1])); want = sys.argv[2]
print('scene,' + 't_ms,total_ms,cpu_ms,gpu_ms')
for s in d.get('scenes', []):
    fr = s.get('frames_raw')
    if not fr or (want and s.get('scene') != want): continue
    for r in fr['rows']: print(s.get('scene') + ',' + ','.join('' if v is None else str(v) for v in r))
EOF
    exit $?;;
  launch) shift; launch_test "$@"; exit $?;;
  entry) shift; entry_test "$@"; exit $?;;
  soak) shift; exec "$HERE/soak.sh" "$@";;
  parity) shift; exec python3 -I "$HERE/parity.py" "$@";;
  storage) "$ADB" get-state >/dev/null
           SJ="$(storage_raw | python3 -I -c "$STORAGE_PY
o = decode(sys.stdin.read()); print(json.dumps(o, indent=1))")"
           python3 -I -c "$STORAGE_PY
print(line(json.loads(sys.argv[1])))" "$SJ"; echo "$SJ"
           python3 -I -c "import json,sys; sys.exit(0 if json.loads(sys.argv[1]).get('readable') else 1)" "$SJ" \
             && storage_to_app "$SJ" && echo "sent to the app (main screen, Storage health card)"
           exit 0;;
esac

LABEL="$1"; shift
[[ "$LABEL" =~ ^[A-Za-z0-9._-]+$ ]] || { echo "label must be [A-Za-z0-9._-]+" >&2; exit 2; }
COMPILE=speed; APP=""; AMARGS=(); INSTALL=1; SCENES=""; DUR=15; WARM=2; GUIDED=0; MOTION=0; SPIT=10
MEM_BASE=10; MEM_HOLD=30; MEM_REL=10; SAMPLER=1; REQSAME=""; WAKE_N=5; WAKE_WAIT=30
while [ $# -gt 0 ]; do
  case "$1" in
    --scenes) SCENES="$2"; AMARGS+=(--es scenes "$2"); shift 2;;
    --duration) DUR="$2"; AMARGS+=(--ei duration "$2"); shift 2;;
    --warmup) WARM="$2"; AMARGS+=(--ei warmup "$2"); shift 2;;
    --orientation) AMARGS+=(--es orientation "$2"); shift 2;;
    --overlay) AMARGS+=(--ez overlay true); shift;;
    --guided) GUIDED=1; AMARGS+=(--ez guided true); shift;;
    --force-auto) AMARGS+=(--ez force_auto true); shift;;
    --mem-target) AMARGS+=(--ei mem_target_mb "$2"); shift 2;;
    --mem-step) AMARGS+=(--ei mem_step_mb "$2"); shift 2;;
    --mem-step-ms) AMARGS+=(--ei mem_step_ms "$2"); shift 2;;
    --mem-java) AMARGS+=(--ei mem_java_mb "$2"); shift 2;;
    --mem-min-avail) AMARGS+=(--ei mem_min_avail_mb "$2"); shift 2;;
    --no-mem-touch) AMARGS+=(--ei mem_touch 0); shift;;
    --webviews) AMARGS+=(--ei webviews "$2"); shift 2;;
    --web-mb) AMARGS+=(--ei web_mb "$2"); shift 2;;
    --gl-iters) AMARGS+=(--ei gl_iters "$2"); shift 2;;
    --hadash-scroll) AMARGS+=(--ei hadash_scroll "$2"); shift 2;;
    --hadash-glass) AMARGS+=(--ei hadash_glass "$2"); shift 2;;
    --hadash-fixed) AMARGS+=(--ei hadash_fixed "$2"); shift 2;;
    --hadash-cards) AMARGS+=(--es hadash_cards "$2"); shift 2;;
    --codecs-parallel) AMARGS+=(--ei codecs_parallel "$2"); shift 2;;
    --codecs-paced) AMARGS+=(--ei codecs_paced "$2"); CPACED="$2"; shift 2;;
    --codecs-only) AMARGS+=(--es codecs_only "$2"); shift 2;;
    --codecs-decoder) AMARGS+=(--es codecs_decoder "$2"); shift 2;;
    --codecs-render) AMARGS+=(--es codecs_render "$2"); shift 2;;
    --codecs-input-size) AMARGS+=(--ei codecs_input_size "$2"); shift 2;;
    --web-anims) AMARGS+=(--ei web_anims "$2"); shift 2;;
    --web-raf) AMARGS+=(--ei web_raf "$2"); shift 2;;
    --web-css) [ -n "$2" ] && AMARGS+=(--es web_css_b64 "$(printf '%s' "$2" | base64 -w0)"); shift 2;;
    --drag-rate) DRAG_RATE="$2"; shift 2;;
    --drag-jitter) DRAG_JITTER="$2"; shift 2;;
    --drag-phase) DRAG_PHASE="$2"; shift 2;;
    --drag-unbuffered) AMARGS+=(--ez drag_unbuffered true); shift;;
    --baseline) MEM_BASE="$2"; AMARGS+=(--ei baseline_s "$2"); shift 2;;
    --hold) MEM_HOLD="$2"; AMARGS+=(--ei hold_s "$2"); shift 2;;
    --release) MEM_REL="$2"; AMARGS+=(--ei release_s "$2"); shift 2;;
    --no-install) INSTALL=0; shift;;
    --no-sampler) SAMPLER=0; shift;;
    --wake-repeats) WAKE_N="$2"; shift 2;;
    --wake-wait) WAKE_WAIT="$2"; shift 2;;
    --require-same) REQSAME="$2"; shift 2;;
    --compile) COMPILE="$2"; shift 2;;
    --raw-frames) AMARGS+=(--ez raw_frames true); shift;;
    --motion-check) MOTION=1; AMARGS+=(--ei tail_ms 6000); shift;;
    --sp-iterations) AMARGS+=(--ei sp_iterations "$2"); SPIT="$2"; shift 2;;
    --app) [ "$2" = flutter ] || { echo "unknown app $2" >&2; exit 2; }; APP=flutter; PKG=org.tsv.bench.flutter; shift 2;;
    --renderer) AMARGS+=(--es renderer "$2"); shift 2;;
    --webview-mode) AMARGS+=(--es webview_mode "$2"); shift 2;;
    --impeller-backend) AMARGS+=(--es impeller_backend "$2"); shift 2;;
    --engine-args) AMARGS+=(--es engine_args "'$2'"); shift 2;;
    *) echo "unknown option $1" >&2; exit 2;;
  esac
done
if [ -z "${APK:-}" ]; then
  if [ "$APP" = flutter ]; then
    APK="$(ls -t ./TsvBenchFlutter*.apk "$HERE"/TsvBenchFlutter*.apk 2>/dev/null | head -1 || true)"
  else
    APK="$(ls -t ./TsvBench*.apk "$HERE"/TsvBench*.apk 2>/dev/null | grep -v TsvBenchFlutter | head -1 || true)"
  fi
fi
NSC=6; [ "$APP" = flutter ] && NSC=4; [ -n "$SCENES" ] && NSC=$(awk -F, '{print NF}' <<<"$SCENES")
# Video adds up to ~25 s of clip generation/decoder start.
# The guided brightness test takes about 1 min regardless of --duration.
# The memory scene: settle + baseline + ramp (at most 120 s) + hold + release.
MEM=0; [[ ",$SCENES," == *",memory,"* ]] && MEM=1
SPM=0; [[ ",$SCENES," == *",speedometer,"* ]] && SPM=1   # Speedometer: up to ~3 min per iteration
WAKE=0; [[ ",$SCENES," == *",wake,"* ]] && WAKE=1 && AMARGS+=(--ei wake_ms $(( (WAKE_N * (WAKE_WAIT + 12) + 10) * 1000 )))
TOUCH=0; [[ ",$SCENES," == *",touch,"* ]] && TOUCH=1     # swipe phase + 10 s idle + up to 20 s for the tap
DRAG=0;  [[ ",$SCENES," == *",drag,"* ]] && DRAG=1      # robot drag for --duration s
AUDIO=0; [[ ",$SCENES," == *",audio,"* ]] && AUDIO=1     # about 40 s plus a permission dialog
IO=0; [[ ",$SCENES," == *",io,"* ]] && IO=1              # write + 3 steps of up to 20 s + cache drops
CODECS=0; [[ ",$SCENES," == *",codecs,"* ]] && CODECS=1  # 8 s per clip and decoder
NET=0; [[ ",$SCENES," == *",net,"* ]] && NET=1           # 3 x (10 s down + 10 s up) + udp 4 s + connects
BLE=0; [[ ",$SCENES," == *",ble,"* ]] && BLE=1
TIMEOUT="${TIMEOUT:-$(( NSC * (DUR + WARM + 15) + 90 + GUIDED * 120 + MEM * (MEM_BASE + 120 + MEM_HOLD + MEM_REL + 30) + SPM * (SPIT * 180 + 120) + WAKE * WAKE_N * (WAKE_WAIT + 12) + TOUCH * 40 + DRAG * 30 + AUDIO * 90 + IO * 150 + CODECS * 600 + ${CPACED:-0} * 40 + NET * 90 ))}"
RUNID="$(date +%Y%m%d%H%M%S)-$$-$RANDOM"

mkdir -p "$OUTDIR"
OUT="$OUTDIR/$LABEL.json"
LOG="$OUTDIR/$LABEL.logcat.txt"
TMP="$(mktemp "$OUTDIR/.$LABEL.XXXXXX.json")"

"$ADB" get-state >/dev/null
if [ "$INSTALL" = 1 ]; then
  [ -n "$APK" ] && [ -f "$APK" ] || { echo "APK not found: ${APK:-none} (set APK=/path/to/TsvBench.apk or use --no-install)" >&2; exit 1; }
  "$ADB" install -r "$APK"
fi
# Pin the app's compiler filter (background dexopt may otherwise move it from speed to speed-profile or back between
# runs); the filter in force is recorded in env.runner.dexopt. --compile none leaves it as it is.
if [ "$COMPILE" != none ]; then
  "$ADB" shell "pm compile -m $COMPILE -f $PKG" >/dev/null 2>&1 || echo "pm compile -m $COMPILE failed (filter not pinned)" >&2
fi
# Files pushed under adb root belong to root and carry a generic SELinux label, so the app gets EACCES on them
# (Android 11+: app storage has the app's own user and MLS categories). Hand them over: owner from the app's
# files dir, label media_rw_data_file with the app's categories (taken from its private data dir). No-op without root.
app_own() {
  "$ADB" shell "[ \$(id -u) = 0 ] || exit 0
    u=\$(stat -c %u /data/data/$PKG 2>/dev/null); [ -n \"\$u\" ] && chown -R \$u:ext_data_rw /sdcard/Android/data/$PKG/files
    c=\$(ls -Zd /data/data/$PKG 2>/dev/null | sed -n 's/^[^ ]*:s0\\(:[^ ]*\\) .*/\\1/p')
    [ -n \"\$c\" ] && chcon -R u:object_r:media_rw_data_file:s0\$c $1" >/dev/null 2>&1 || true
}
# Speedometer (BSD-2-Clause, github.com/WebKit/Speedometer) is not in the APK: a pinned copy is built once on
# this host (git, ~150 MB, cache in ~/.cache/tsvbench) and pushed into the app's own files dir (~100 MB).
SP_COMMIT="${SP_COMMIT:-693a8c6a91731e5d7fddc80c95b565365672cf7d}"
if [ "$SPM" = 1 ]; then
  SPC="${XDG_CACHE_HOME:-$HOME/.cache}/tsvbench/speedometer-$SP_COMMIT-p2"
  if [ ! -f "$SPC.tar" ]; then
    echo "fetching Speedometer $SP_COMMIT (once)"
    rm -rf "$SPC"; mkdir -p "$SPC"
    git -C "$SPC" init -q && git -C "$SPC" fetch -q --depth 1 https://github.com/WebKit/Speedometer.git "$SP_COMMIT" \
      && git -C "$SPC" checkout -q FETCH_HEAD || { echo "could not fetch Speedometer $SP_COMMIT" >&2; exit 1; }
    printf 'Speedometer %s (%s, tsvbench package 2)\n' "$(git -C "$SPC" log -1 --format='%h %cs')" "github.com/WebKit/Speedometer" > "$SPC/VERSION.txt"
    # suites-experimental: only its top-level modules (the configurator imports suites.mjs), not the 47 MB of suites
    tar -C "$SPC" -cf "$SPC.tar.part" index.html LICENSE VERSION.txt resources suites \
      $(cd "$SPC" && find suites-experimental -maxdepth 1 -type f) && mv "$SPC.tar.part" "$SPC.tar"
    rm -rf "$SPC"
  fi
  SPD="/sdcard/Android/data/$PKG/files/speedometer"
  if [ "$("$ADB" shell "cat $SPD/VERSION.txt 2>/dev/null" | tr -d '\r')" != "$(tar -xOf "$SPC.tar" VERSION.txt)" ]; then
    echo "pushing Speedometer to the device (once per version)"
    "$ADB" push "$SPC.tar" /data/local/tmp/tsvbench-sp.tar >/dev/null
    "$ADB" shell "rm -rf $SPD; mkdir -p $SPD && tar -xf /data/local/tmp/tsvbench-sp.tar -C $SPD; rm -f /data/local/tmp/tsvbench-sp.tar" \
      || { echo "could not unpack Speedometer on the device" >&2; exit 1; }
  fi
  app_own "$SPD"
fi
# codecs: royalty-free test patterns (ffmpeg testsrc2), generated once on this host and pushed once per set.
CLIPS_VER=3
if [ "$CODECS" = 1 ]; then
  CC="${XDG_CACHE_HOME:-$HOME/.cache}/tsvbench/clips-v$CLIPS_VER"
  if [ ! -f "$CC/VERSION.txt" ]; then
    command -v ffmpeg >/dev/null || { echo "codecs scene: ffmpeg is needed on this host to make the test clips" >&2; exit 1; }
    echo "generating codec test clips (once)"; mkdir -p "$CC"
    mk() { ffmpeg -loglevel error -y -f lavfi -i "testsrc2=size=$2:rate=$3" -t 4 -pix_fmt yuv420p "${@:4}" "$CC/$1"; }
    mk avc-720p30.mp4 1280x720 30 -c:v libx264 -profile:v high -b:v 4M
    mk avc-1080p30.mp4 1920x1080 30 -c:v libx264 -profile:v high -b:v 8M
    mk avc-1080p60.mp4 1920x1080 60 -c:v libx264 -profile:v high -b:v 12M
    # every picture a key frame of noise, close to the largest an H.264 1080p picture may be (about 1.5 MB)
    ffmpeg -loglevel error -y -f lavfi -i "testsrc2=size=1920x1080:rate=30,noise=alls=60:allf=t:all_seed=1" -t 1.4 -pix_fmt yuv420p \
      -c:v libx264 -profile:v high -g 1 -b:v 300M -minrate 300M -maxrate 300M -bufsize 10M "$CC/avc-1080p-bigframes.mp4"
    mk hevc-1080p30.mp4 1920x1080 30 -c:v libx265 -tag:v hvc1 -b:v 5M -x265-params log-level=error
    mk vp8-720p30.webm 1280x720 30 -c:v libvpx -b:v 4M
    mk vp9-720p30.webm 1280x720 30 -c:v libvpx-vp9 -b:v 3M -row-mt 1
    mk vp9-1080p30.webm 1920x1080 30 -c:v libvpx-vp9 -b:v 5M -row-mt 1
    mk avc-720p60.mp4 1280x720 60 -c:v libx264 -profile:v high -b:v 6M
    mk hevc-720p30.mp4 1280x720 30 -c:v libx265 -tag:v hvc1 -b:v 2500k -x265-params log-level=error
    mk hevc-720p60.mp4 1280x720 60 -c:v libx265 -tag:v hvc1 -b:v 4M -x265-params log-level=error
    mk hevc-1080p60.mp4 1920x1080 60 -c:v libx265 -tag:v hvc1 -b:v 8M -x265-params log-level=error
    mk vp9-720p60.webm 1280x720 60 -c:v libvpx-vp9 -b:v 4500k -row-mt 1
    mk vp9-1080p60.webm 1920x1080 60 -c:v libvpx-vp9 -b:v 8M -row-mt 1
    echo "tsvbench clips v$CLIPS_VER (ffmpeg testsrc2, 4 s each)" > "$CC/VERSION.txt"
  fi
  CD="/sdcard/Android/data/$PKG/files/clips"
  if [ "$("$ADB" shell "cat $CD/VERSION.txt 2>/dev/null" | tr -d '\r')" != "$(cat "$CC/VERSION.txt")" ]; then
    "$ADB" shell "rm -rf $CD; mkdir -p $CD" && "$ADB" push "$CC"/*.mp4 "$CC"/*.webm "$CD/" >/dev/null \
      && "$ADB" push "$CC/VERSION.txt" "$CD/" >/dev/null || { echo "could not push the clips" >&2; exit 1; }
  fi
  app_own "$CD"
fi
NSPID=""
if [ "$NET" = 1 ]; then
  # peer for the net scene on this host: the address the device reaches us on (route lookup, nothing is stored)
  DEVIP="$("$ADB" shell ip route get 8.8.8.8 2>/dev/null | tr -d '\r' | sed -n 's/.* src \([0-9.]*\).*/\1/p' | head -1)"
  HOSTIP="$([ -n "$DEVIP" ] && ip route get "$DEVIP" 2>/dev/null | sed -n 's/.* src \([0-9.]*\).*/\1/p' | head -1)"
  NETPORT=$(( 20000 + RANDOM % 20000 ))
  # LineageOS can deny network access per app (policy REJECT_ALL, e.g. with restricted networking mode): say so
  APPUID="$("$ADB" shell dumpsys package "$PKG" 2>/dev/null | tr -d '\r' | sed -n 's/.*userId=\([0-9]*\).*/\1/p' | head -1)"
  if [ -n "$APPUID" ] && "$ADB" shell dumpsys netpolicy 2>/dev/null | tr -d '\r' | grep -q "UID=$APPUID policy=.*REJECT_ALL"; then
    echo "!!! net scene: network access is DENIED for $PKG on this device (per-app network policy REJECT_ALL;"
    echo "!!! LineageOS: App info > Mobile data & Wi-Fi > Network access). The scene can only report Wi-Fi info and DNS."
  fi
  # Android 17+: the app needs the local-network permission to reach this host
  "$ADB" shell pm grant "$PKG" android.permission.ACCESS_LOCAL_NETWORK >/dev/null 2>&1 || true
  if [ -n "$HOSTIP" ]; then
    python3 -I "$HERE/netserver.py" "$NETPORT" >/dev/null 2>&1 & NSPID=$!
    AMARGS+=(--es net_host "$HOSTIP" --ei net_port "$NETPORT"); sleep 1
  else
    echo "net scene: could not find this host's address on the device's network: Wi-Fi info and DNS only" >&2
  fi
fi
if [ "$BLE" = 1 ]; then
  if [ "$("$ADB" shell getprop ro.build.version.sdk | tr -d '\r')" -ge 31 ]; then
    "$ADB" shell pm grant "$PKG" android.permission.BLUETOOTH_SCAN 2>/dev/null || true
  else
    "$ADB" shell pm grant "$PKG" android.permission.ACCESS_FINE_LOCATION 2>/dev/null || true
  fi
fi
"$ADB" shell am force-stop "$PKG"
quiet_gate   # readiness poll instead of a fixed settle (SETTLE, default quiet; fixed-sleep fallback inside)
[ "$AUDIO" = 1 ] && { "$ADB" shell pm grant "$PKG" android.permission.RECORD_AUDIO 2>/dev/null || echo "could not grant RECORD_AUDIO: answer the dialog on the device"; }
SINCE="$("$ADB" shell "date '+%m-%d %H:%M:%S.000'" | tr -d '\r')"
LOGTAGS=(TsvBench:I); [ "$APP" = flutter ] && LOGTAGS+=(flutter:I)
"$ADB" logcat -v brief -T "$SINCE" -s "${LOGTAGS[@]}" > "$LOG" 2>&1 &
LCPID=$!
screen_restore() {
  [ -n "${STAYON:-}" ] || return 0
  "$ADB" shell dumpsys power 2>/dev/null | grep -q 'mWakefulness=Awake' || echo "WARNING: the screen was off at the end of the run; do not trust these numbers" >&2
  case "$STAYON" in null) "$ADB" shell settings delete global stay_on_while_plugged_in;; *) "$ADB" shell settings put global stay_on_while_plugged_in "$STAYON";; esac >/dev/null 2>&1 || true
}
trap 'kill $LCPID 2>/dev/null || true; arm_restore; screen_restore; rm -f "$TMP"' EXIT
# drm_hwcomposer resets its "since last dumpsys request" statistics on every dump: dump once now so
# the dump after the run covers exactly this run (no-op on devices without drm_hwcomposer)
"$ADB" shell dumpsys SurfaceFlinger >/dev/null 2>&1 || true
SYSF="$OUTDIR/.$LABEL.sys.txt"; : > "$SYSF"; SMPID=""
if [ "$SAMPLER" = 1 ]; then
  # 1 Hz system sampler on the device (read-only sysfs/procfs, missing nodes are skipped); ends on its own
  # after the run timeout even if this script dies. Lines are decoded by SYS_PY below.
  "$ADB" shell "end=\$((\$(date +%s) + $TIMEOUT + 60)); while [ \$(date +%s) -lt \$end ]; do $SYS_SH; sleep 1; done" \
    > "$SYSF" 2>/dev/null &
  SMPID=$!
  trap 'kill $LCPID $SMPID 2>/dev/null || true; arm_restore; screen_restore; rm -f "$TMP"' EXIT
fi
# The screen must be on for the whole run: a screen that sleeps gives numbers of a device that draws nothing.
# (The wake scene switches it off and on itself.)
STAYON=""
if [ "$WAKE" = 0 ]; then
  STAYON="$("$ADB" shell settings get global stay_on_while_plugged_in | tr -d '\r')"
  "$ADB" shell "svc power stayon true; input keyevent KEYCODE_WAKEUP; wm dismiss-keyguard" >/dev/null 2>&1 || true
  sleep 1
  "$ADB" shell dumpsys power | grep -q 'mWakefulness=Awake' || { echo "the screen does not stay on: not measuring" >&2; exit 1; }
fi
"$ADB" shell am start -W -n "$PKG/.MainActivity" --ez autorun true --es label "$LABEL" \
  --es runid "$RUNID" "${AMARGS[@]}" >/dev/null

MOTF="$OUTDIR/.$LABEL.motion.txt"; : > "$MOTF"; MPIDS=(); MSEEN=","
# --motion-check: in the tail after each animated scene's measured window (tail_ms 6 s, not counted), MOTION_FRAMES raw screencaps (default 8, as fast as adb
# delivers them, ~0.2-0.3 s apart). Frames 1 and 2 give the share of changed pixels and the number of colours
# (status and navigation bars excluded): a frozen or blank scene can still report 60 fps. Every frame also gives
# its share of near-white and of pure-black pixels: a scene whose white or black share jumps by more than 15
# points between frames flickers (e.g. a driver drawing some frames with missing content). Captures are deleted.
motion_capture() {  # scene
  local sc="$1" k fs=() t0=$SECONDS
  sleep $(( WARM + DUR ))   # the scene keeps running for tail_ms after the measured window (see MOTION below)
  for k in $(seq "${MOTION_FRAMES:-8}"); do
    # a frame taken after the tail shows the change to the next scene (all black or white), not the scene
    [ "$k" -gt 2 ] && [ $(( SECONDS - t0 )) -ge $(( WARM + DUR + 4 )) ] && break
    fs+=("$OUTDIR/.$LABEL.$sc.m$k.raw"); "$ADB" exec-out screencap > "${fs[-1]}" 2>/dev/null
    [ "$k" = 1 ] && sleep 0.5
  done
  python3 -I - "$sc" "${fs[@]}" >> "$MOTF" 2>/dev/null <<'PYEOF' || true
import struct, sys
sc, files = sys.argv[1], sys.argv[2:]
fr = [open(f, 'rb').read() for f in files]
a = fr[0]; w, h = struct.unpack('<II', a[:8]); hdr = len(a) - w * h * 4
if hdr not in (12, 16): sys.exit(0)
fr = [f for f in fr if len(f) == len(a)]
if len(fr) < 2: sys.exit(0)
b = fr[1]; y0, y1 = int(h * 0.03), int(h * 0.94); changed = n = 0; cols = set()
for y in range(y0, y1, 2):
    row = hdr + y * w * 4
    for x in range(0, w, 2):
        i = row + x * 4; n += 1
        if max(abs(a[i] - b[i]), abs(a[i + 1] - b[i + 1]), abs(a[i + 2] - b[i + 2])) > 8: changed += 1
        if (x % 16 == 0) and (y % 16 == 0): cols.add(a[i:i + 3])
whites, blacks = [], []
for f in fr:
    wn = bn = m = 0
    for y in range(y0, y1, 4):
        row = hdr + y * w * 4
        for x in range(0, w, 4):
            i = row + x * 4; m += 1; r, g, bl = f[i], f[i + 1], f[i + 2]
            if r > 245 and g > 245 and bl > 245: wn += 1
            elif r < 6 and g < 6 and bl < 6: bn += 1
    whites.append(100 * wn / m); blacks.append(100 * bn / m)
flash = max(max(whites) - min(whites), max(blacks) - min(blacks))
print(sc, round(100 * changed / n, 2), len(cols), round(flash, 1), len(fr))
PYEOF
  rm -f "${fs[@]}"
}
# Scene drivers: the runner plays the user for touch (unattended) and wake. Both wait for the app's markers.
wait_log() {  # pattern timeout_s
  local k; for ((k = 0; k < $2 * 5; k++)); do grep -qF "$1" "$LOG" 2>/dev/null && return 0; sleep 0.2; done; return 1
}
entry_driver() {  # flings after the cold start, 1.8 s apart, like a person swiping a fresh app
  local wh w h k
  wh="$("$ADB" shell wm size | tr -d '\r' | awk -F'[ x]' '/size/{w=$(NF-1); h=$NF} END{print w, h}')"; read -r w h <<<"$wh"
  wait_log "START label=$LABEL run=$RUNID scene=entry" 60 || return 0
  sleep "${ENTRY_FIRST_S:-1.5}"
  for k in 1 2 3; do
    if [ $((k % 2)) = 1 ]; then "$ADB" shell input swipe $((w / 2)) $((h * 3 / 4)) $((w / 2)) $((h / 4)) 150 >/dev/null 2>&1 || true
    else "$ADB" shell input swipe $((w / 2)) $((h / 4)) $((w / 2)) $((h * 3 / 4)) 150 >/dev/null 2>&1 || true; fi
    sleep 1.8
  done
}
drag_driver() {  # uinput robot drags the drag scene (perf-backlog 62); needs the robot + IDC on the device
  local wh w h
  wh="$("$ADB" shell wm size | tr -d '\r' | awk -F'[ x]' '/size/{w=$(NF-1); h=$NF} END{print w, h}')"; read -r w h <<<"$wh"
  wait_log "DRAG phase=measure" 60 || return 0
  "$ADB" push "$HERE/robot" /data/local/tmp/robot >/dev/null 2>&1 || { echo "robot push failed" >&2; return 0; }
  "$ADB" shell chmod 755 /data/local/tmp/robot
  printf 'touch.deviceType = touchScreen\ndevice.internal = 1\n' > "$OUTDIR/.drag.idc"
  "$ADB" shell 'mount -o remount,rw /vendor 2>/dev/null; mkdir -p /vendor/usr/idc' >/dev/null 2>&1 || true
  if "$ADB" push "$OUTDIR/.drag.idc" /vendor/usr/idc/tsvbench-robot.idc >/dev/null 2>&1; then :; else
    "$ADB" shell 'mount -o remount,rw /system 2>/dev/null; mkdir -p /system/usr/idc' >/dev/null 2>&1 || true
    "$ADB" push "$OUTDIR/.drag.idc" /system/usr/idc/tsvbench-robot.idc >/dev/null 2>&1 || echo "idc push failed" >&2
  fi
  sleep 2   # let EventHub pick up the robot device with its IDC
  "$ADB" shell "/data/local/tmp/robot $DUR ${DRAG_RATE:-60} ${DRAG_JITTER:-0} ${DRAG_PHASE:-0} $w $h" 2>&1 | tail -1
}
touch_driver() {  # injected swipes over the middle of the screen, then one tap after the idle phase
  local wh w h end
  wh="$("$ADB" shell wm size | tr -d '\r' | awk -F'[ x]' '/size/{w=$(NF-1); h=$NF} END{print w, h}')"; read -r w h <<<"$wh"
  wait_log "TOUCH phase=swipe" 60 || return 0
  end=$(( $(date +%s) + DUR ))
  while [ "$(date +%s)" -lt "$end" ]; do
    "$ADB" shell input swipe $((w / 5)) $((h / 3)) $((w * 4 / 5)) $((h * 2 / 3)) 400 >/dev/null 2>&1 || true
    "$ADB" shell input swipe $((w * 4 / 5)) $((h * 2 / 3)) $((w / 5)) $((h / 3)) 400 >/dev/null 2>&1 || true
  done
  wait_log "TOUCH phase=tap-now" 40 && "$ADB" shell input tap $((w / 2)) $((h / 2)) >/dev/null 2>&1 || true
}
MICF="$OUTDIR/.$LABEL.mic.txt"; : > "$MICF"
mic_driver() {  # recent Android shows a "microphone blocked" dialog over the app when the mic privacy toggle or a
  # hardware mute switch is on; it keeps the run from going on, so dismiss it and note that it appeared
  while ! grep -qF "RESULT label=$LABEL run=$RUNID scene=audio" "$LOG" 2>/dev/null; do
    if "$ADB" shell dumpsys activity top 2>/dev/null | grep -q "ACTIVITY com.android.systemui/.sensorprivacy.SensorUseStartedActivity"; then
      echo privacy-dialog >> "$MICF"; "$ADB" shell input keyevent KEYCODE_BACK >/dev/null 2>&1 || true
      return 0   # once: a second BACK would cancel the scene itself
    fi
    sleep 1
  done
}
IOF="$OUTDIR/.$LABEL.io.txt"; : > "$IOF"
io_driver() {  # drop the page cache at each of the app's markers (root only); records whether it worked
  local k=0 n
  while [ $k -lt 4 ]; do
    n=$(grep -c "IO drop-caches" "$LOG" 2>/dev/null || true)
    if [ "${n:-0}" -gt $k ]; then
      k=$((k + 1))
      "$ADB" shell 'sync; echo 3 > /proc/sys/vm/drop_caches' >/dev/null 2>&1 && echo dropped >> "$IOF" || echo failed >> "$IOF"
    fi
    grep -qF "RESULT label=$LABEL run=$RUNID scene=io" "$LOG" 2>/dev/null && break
    sleep 0.3
  done
}
WAKEF="$OUTDIR/.$LABEL.wake.txt"; : > "$WAKEF"
wake_driver() {  # screen off, wait, power key; the device clock time just before the key goes to $WAKEF
  local k j n0
  wait_log "WAKE ready" 60 || return 0
  for ((k = 1; k <= WAKE_N; k++)); do
    "$ADB" shell input keyevent 26 >/dev/null 2>&1 || true; sleep "$WAKE_WAIT"
    n0=$(grep -c "WAKE frame" "$LOG" 2>/dev/null || true)
    "$ADB" shell 'date +%s%3N; input keyevent 26' 2>/dev/null | tr -d '\r' | head -1 >> "$WAKEF" || true
    for ((j = 0; j < 50; j++)); do [ "$(grep -c "WAKE frame" "$LOG" 2>/dev/null || true)" -gt "${n0:-0}" ] && break; sleep 0.2; done
    sleep 2
  done
}
echo "running $LABEL (run $RUNID, timeout ${TIMEOUT}s), log: $LOG"
DSEEN=","
DEV=""; STARTED=0
for ((i = 0; i < TIMEOUT; i++)); do
  if [ "$STARTED" = 0 ] && grep -qF "AUTORUN label=$LABEL run=$RUNID " "$LOG" 2>/dev/null; then STARTED=1; fi
  for sc in $(grep -F "START label=$LABEL run=$RUNID scene=" "$LOG" 2>/dev/null | sed 's/.* scene=\([a-z-]*\).*/\1/' | tr -d '\r'); do
    case "$DSEEN" in *",$sc,"*) continue;; esac; DSEEN="$DSEEN$sc,"
    case "$sc" in touch) [ "$GUIDED" = 0 ] && { touch_driver & MPIDS+=($!); };; wake) wake_driver & MPIDS+=($!);;
                  entry) entry_driver & MPIDS+=($!);; io) io_driver & MPIDS+=($!);; audio) mic_driver & MPIDS+=($!);;
                  drag) [ "$GUIDED" = 0 ] && { drag_driver & MPIDS+=($!); };; esac
  done
  if [ "$MOTION" = 1 ]; then
    for sc in $(grep -F "START label=$LABEL run=$RUNID scene=" "$LOG" 2>/dev/null | sed 's/.* scene=\([a-z-]*\).*/\1/' | tr -d '\r'); do
      case "$MSEEN" in *",$sc,"*) continue;; esac; MSEEN="$MSEEN$sc,"
      case "$sc" in tiles|brightness|compute|glbench|memory|speedometer|touch|drag|wake|audio|io|codecs|sensors|net|ble) continue;; esac
      motion_capture "$sc" & MPIDS+=($!)
    done
  fi
  if [ "$STARTED" = 0 ] && [ "$i" -ge 30 ]; then
    echo "app did not start run $RUNID within 30 s (see $LOG)" >&2; exit 1
  fi
  LINE="$(grep -F "DONE label=$LABEL run=$RUNID file=" "$LOG" 2>/dev/null | tail -1 || true)"
  if [ -n "$LINE" ]; then
    DEV="$(sed 's/.*DONE label=[^ ]* run=[^ ]* file=//' <<<"$LINE" | tr -d '\r')"
    break
  fi
  LAST="$({ grep -F "RESULT label=$LABEL run=$RUNID " "$LOG" 2>/dev/null || true; } | tail -1 \
    | sed 's/.* scene=\([a-z-]*\).*/\1/')"
  if [ -n "$LAST" ] && [ "$LAST" != "${SHOWN:-}" ]; then printf '  done: %s' "$LAST"; SHOWN=$LAST; fi
  sleep 1
done
echo
[ -n "$DEV" ] || { echo "timed out waiting for 'DONE label=$LABEL run=$RUNID' (see $LOG)" >&2; exit 1; }
[ "$DEV" != "null" ] || { echo "app could not write results (see $LOG)" >&2; exit 1; }

if ! "$ADB" pull "$DEV" "$TMP" >/dev/null 2>&1; then
  "$ADB" exec-out cat "$DEV" > "$TMP" || true
fi
if ! python3 -I -c '
import json, sys
d = json.load(open(sys.argv[1]))
sys.exit(0 if d.get("label") == sys.argv[2] and d.get("run_id") == sys.argv[3] else 3)' "$TMP" "$LABEL" "$RUNID"; then
  echo "pulled file is missing, unreadable or from another run: $DEV (try: adb root, then rerun)" >&2; exit 1
fi
[ -n "$NSPID" ] && { kill "$NSPID" 2>/dev/null || true; }
if [ -n "$SMPID" ]; then
  kill "$SMPID" 2>/dev/null || true; wait "$SMPID" 2>/dev/null || true
  "$ADB" shell "pkill -f 'tsvbench-sys' 2>/dev/null" >/dev/null 2>&1 || true
  KS="$("$ADB" shell 'pidof me.jxl.kiosk_satellite >/dev/null && echo 1 || echo 0' 2>/dev/null | tr -d '\r')"
  python3 -I -c "$SYS_PY
merge(sys.argv[1], sys.argv[2], sys.argv[3])" "$TMP" "$SYSF" "$KS" || echo "system samples could not be merged" >&2
fi
rm -f "$SYSF"
if [ "$WAKE" = 1 ]; then
  for p in "${MPIDS[@]}"; do wait "$p" 2>/dev/null || true; done
  WAKELOG="$("$ADB" logcat -d -v epoch -b system,main 2>/dev/null | grep -F "Waking up from" | tr -d '\r' || true)"
  python3 -I - "$TMP" "$WAKEF" "$WAKELOG" <<'PYEOF' || echo "wake times could not be merged" >&2
import json, re, sys
d = json.load(open(sys.argv[1]))
keys = [int(x) for x in open(sys.argv[2]).read().split() if x.isdigit()]
wakes = sorted(int(float(m.group(1)) * 1000) for m in re.finditer(r'^\s*([0-9]+\.[0-9]+)', sys.argv[3], re.M))
for s in d.get('scenes', []):
    e = s.get('extra') or {}
    if e.get('kind') != 'wake': continue
    frames = e.get('frame_times_ms', [])
    kf, wf = [], []
    for k in keys:
        f = next((x for x in frames if x >= k), None)
        w = next((x for x in wakes if x >= k - 50), None)
        if f is None: continue
        kf.append(f - k)
        if w is not None and w <= f: wf.append(f - w)
    med = lambda xs: sorted(xs)[len(xs) // 2] if xs else None
    e.update({'key_times_ms': keys, 'key_to_frame_ms': kf, 'wake_to_frame_ms': wf,
              'key_to_frame_p50_ms': med(kf), 'wake_to_frame_p50_ms': med(wf), 'repeats': len(keys)})
json.dump(d, open(sys.argv[1], 'w'), indent=1)
PYEOF
fi
rm -f "$WAKEF"
if [ "$IO" = 1 ]; then
  python3 -I - "$TMP" "$IOF" <<'PYEOF' || true
import json, sys
d = json.load(open(sys.argv[1])); r = open(sys.argv[2]).read().split()
for s in d.get('scenes', []):
    if (s.get('extra') or {}).get('kind') == 'io':
        s['extra']['cache_dropped'] = bool(r) and all(x == 'dropped' for x in r)
json.dump(d, open(sys.argv[1], 'w'), indent=1)
PYEOF
fi
rm -f "$IOF"
if [ "$AUDIO" = 1 ]; then
  MICBLOCK="$("$ADB" shell dumpsys sensor_privacy 2>/dev/null | tr -d '\r' | awk '/sensor=1/{m=1} m && /state_type=1/{print "1"; exit}')"
  python3 -I - "$TMP" "$MICF" "${MICBLOCK:-0}" <<'PYEOF' || true
import json, sys
d = json.load(open(sys.argv[1])); dlg = 'privacy-dialog' in open(sys.argv[2]).read()
for s in d.get('scenes', []):
    if (s.get('extra') or {}).get('kind') == 'audio':
        s['extra']['mic_privacy_dialog'] = dlg
        s['extra']['mic_privacy_blocked'] = sys.argv[3] == '1'
json.dump(d, open(sys.argv[1], 'w'), indent=1)
PYEOF
  for w in $(python3 -I -c 'import json,sys
for s in json.load(open(sys.argv[1])).get("scenes", []):
    for x in ((s.get("extra") or {}).get("sources") or []):
        if x.get("wav"): print(x["wav"])' "$TMP"); do
    mkdir -p "$OUTDIR/$LABEL-audio"; "$ADB" pull "$w" "$OUTDIR/$LABEL-audio/" >/dev/null 2>&1 || true
  done
fi
rm -f "$MICF"   # read above for mic_privacy_dialog: remove only after the audio merge
if [ "$MOTION" = 1 ]; then
  for p in "${MPIDS[@]}"; do wait "$p" 2>/dev/null || true; done
  python3 -I - "$TMP" "$MOTF" <<'PYEOF' || true
import json, sys
d = json.load(open(sys.argv[1])); m = {}
for ln in open(sys.argv[2]):
    p = ln.split()
    if len(p) >= 3: m[p[0]] = {'changed_pct': float(p[1]), 'colours': int(p[2])}
    if len(p) >= 5: m[p[0]].update({'flash_pct': float(p[3]), 'frames': int(p[4])})
for s in d.get('scenes', []):
    if s.get('scene') in m:
        x = m[s['scene']]
        x['verdict'] = ('BLANK' if x['colours'] <= 3 else 'FROZEN' if x['changed_pct'] < 0.2
                        else 'FLASH' if x.get('flash_pct', 0) > 15 else 'OK')
        s['motion'] = x
json.dump(d, open(sys.argv[1], 'w'), indent=1)
PYEOF
  rm -f "$MOTF"
fi
if [ "$APP" = flutter ]; then
  # record what the engine actually did: the backend it picked (Vulkan is tried first and may fall back
  # to OpenGL ES) and the device's EGL sample cap: Impeller asks for a 4x MSAA window and only falls back
  # to one sample (silently in release builds) when the driver offers no multisampled EGLConfig, which a
  # ROM can force with Mesa's MESA_EGL_MAX_SAMPLES (debug./vendor.mesa.egl.max.samples)
  EGLMAX="$("$ADB" shell 'v=$(getprop debug.mesa.egl.max.samples); [ -n "$v" ] || v=$(getprop vendor.mesa.egl.max.samples); echo $v' | tr -d '\r')"
  python3 -I - "$TMP" "$LOG" "$EGLMAX" <<'PYEOF' || true
import json, re, sys
d = json.load(open(sys.argv[1])); log = open(sys.argv[2], errors='replace').read()
fl = d.setdefault('flutter', {})
b = re.findall(r'Using the Impeller rendering backend \(([A-Za-z]+)\)', log)
fl['impeller_backend_used'] = b[-1] if b else ('skia' if 'Impeller opt-out' in log or fl.get('renderer') == 'skia' else None)
fl['egl_max_samples'] = sys.argv[3] if len(sys.argv) > 3 and sys.argv[3] else 'unset' 
json.dump(d, open(sys.argv[1], 'w'), indent=1)
PYEOF
fi
HWCDUMP="$("$ADB" shell dumpsys SurfaceFlinger 2>/dev/null | tr -d '\r' | sed -n '/-- drm_hwcomposer --/,$p' \
  | grep -m1 -A9 'Statistics since last dumpsys request' || true)"
if [ -n "$HWCDUMP" ]; then
  python3 -I - "$TMP" "$HWCDUMP" <<'PYEOF' || true
import json, re, sys
d = json.load(open(sys.argv[1])); t = sys.argv[2]
def num(pat, cast=int):
    m = re.search(pat, t)
    return cast(m.group(1)) if m else None
h = {'frames': num(r'Total frames count: (\d+)'),
     'failed_test_commits': num(r'Failed to test commit frames: (\d+)'),
     'failed_commits': num(r'Failed to commit frames: (\d+)'),
     'flattened': num(r'Flattened frames: (\d+)'),
     'efficiency': num(r'Composition efficiency: ([0-9.]+)', float)}
m = re.search(r'TOTAL: (\d+) / GPU: (\d+)', t)
if m and int(m.group(1)):
    h['gpu_pixel_share'] = round(int(m.group(2)) / int(m.group(1)), 3)
d['hwc'] = h
json.dump(d, open(sys.argv[1], 'w'), indent=1)
PYEOF
fi
# storage health through adb: replaces the app's view when the wear registers are readable here
STRAW="$(storage_raw || true)"
if [ -n "$STRAW" ]; then
  python3 -I -c "$STORAGE_PY
d = json.load(open(sys.argv[1])); o = decode(sys.argv[2])
if o.get('readable') or not (d.get('storage') or {}).get('readable'):
    app = d.get('storage') or {}
    for k in ('data_total_mb', 'data_free_mb'):
        if k not in o and k in app: o[k] = app[k]
    d['storage'] = o
json.dump(d, open(sys.argv[1], 'w'), indent=1)" "$TMP" "$STRAW" || true
  SJ="$(python3 -I -c "import json,sys; s=json.load(open(sys.argv[1])).get('storage') or {}
print(json.dumps(s) if s.get('readable') and s.get('source') == 'adb' else '')" "$TMP" 2>/dev/null || true)"
  [ -n "$SJ" ] && storage_to_app "$SJ"
fi
# Run conditions the app cannot read (runner side, adb): kernel, boot id, governors, GPU devfreq, Mesa/HWUI
# properties, driver hash and the app's compile filter. Written to env.runner; precheck compares them.
COND_SH='echo kernel=$(uname -r); echo boot_id=$(cat /proc/sys/kernel/random/boot_id 2>/dev/null)
for p in /sys/devices/system/cpu/cpufreq/policy*; do [ -d $p ] && echo "gov.$(basename $p)=$(cat $p/scaling_governor 2>/dev/null) min=$(cat $p/scaling_min_freq 2>/dev/null) max=$(cat $p/scaling_max_freq 2>/dev/null) rl=$(cat $p/schedutil/rate_limit_us 2>/dev/null)"; done
for g in /sys/class/devfreq/*gpu*; do [ -d $g ] && echo "gpu=$(cat $g/governor 2>/dev/null) min=$(cat $g/min_freq 2>/dev/null) max=$(cat $g/max_freq 2>/dev/null)"; done
getprop | grep -E "^\[(vendor\.mesa\.|debug\.hwui\.|debug\.renderengine\.|debug\.sf\.|persist\.sys\.(usap|dalvik))" | tr -d "[]" | sed "s/: /=/;s/^/prop./"
for f in /vendor/lib64/libgallium_dri.so /vendor/lib64/egl/libGLES_mesa.so; do [ -f $f ] && echo "sha.$(basename $f)=$(sha256sum $f | cut -c1-16)"; done
echo "dexopt=$(dumpsys package dexopt 2>/dev/null | grep -A3 "\[org.tsv.bench\]" | grep -o "status=[a-z-]*" | head -1)"
echo "app=$(dumpsys package org.tsv.bench 2>/dev/null | grep -m1 versionName= | cut -d= -f2)"'
"$ADB" shell "$COND_SH" 2>/dev/null | tr -d '\r' > "$OUTDIR/.$LABEL.cond.txt" || true
python3 -I - "$TMP" "$OUTDIR/.$LABEL.cond.txt" <<'PYEOF' || echo "run conditions could not be merged" >&2
import json, sys
d = json.load(open(sys.argv[1])); r = {}
for ln in open(sys.argv[2]):
    k, _, v = ln.rstrip('\n').partition('=')
    if k: r[k] = v
if r: d.setdefault('env', {})['runner'] = r
json.dump(d, open(sys.argv[1], 'w'), indent=1)
PYEOF
rm -f "$OUTDIR/.$LABEL.cond.txt"
mv "$TMP" "$OUT"
echo "saved $OUT"
summary "$OUT"
[ -n "$REQSAME" ] && precheck "$REQSAME" "$OUT"
exit 0
