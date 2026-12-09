#!/usr/bin/env python3
"""Parity report: is one device/build (cand) as good as another (ref)?

  parity.py <ref-dir> <cand-dir> [--noise <aa-dir>] [--md out.md] [--csv out.csv] [--floor 3]

Reads every TsvBench run JSON under both directories (several rounds per side), and per metric prints the ref
mean, cand mean, cand/ref ratio, the spread per side, the noise band and a verdict:
  parity        the difference is inside the noise band
  cand better / cand worse   outside the band, and every paired round agrees on the sign
  inconclusive  outside the band, but paired rounds disagree on the sign (or one round only per side and the
                difference is within 2x the floor)
  info          context metrics without a better direction (e.g. GPU clock)
Noise band = max(floor, run-to-run spread of either side, spread of the optional A/A set). Spread = (max - min) / mean.
Rounds are paired by time order (round 1 ref with round 1 cand, ...).
The metric table (METRICS) holds the direction (higher or lower is better), the unit and an area, so a scorecard
can group by area. The output has no addresses, serials or network names: only metric values.
"""
import csv, glob, json, os, statistics, sys

# (key, unit, higher_is_better (None = context only, verdict 'info'), area, extractor(run) -> value or None)
def sc(run, name):
    for s in run.get('scenes', []):
        if s.get('scene') == name and not s.get('error'): return s
    return None
def g(o, path):
    for k in path.split('.'):
        if not isinstance(o, dict) or k not in o: return None
        o = o[k]
    return o if isinstance(o, (int, float)) and not isinstance(o, bool) else None
def scene_metric(scene, path):
    return lambda r: g(sc(r, scene), path) if sc(r, scene) else None

UI_SCENES = ['list', 'layers', 'canvas', 'anim', 'stopgo']
WEB_SCENES = ['web', 'hadash', 'webgl', 'webgl-heavy']
METRICS = []
for s in UI_SCENES + WEB_SCENES:
    area = 'ui' if s in UI_SCENES else 'web'
    METRICS += [
        (f'{s}.fps', 'fps', True, area, scene_metric(s, 'fps')),
        (f'{s}.gap_jank_pct', '%', False, area, scene_metric(s, 'gap_jank_pct')),
        (f'{s}.interval_p99', 'ms', False, area, scene_metric(s, 'frame_interval_ms.p99')),
        (f'{s}.cpu_p50', 'ms', False, area, scene_metric(s, 'cpu_ms.p50')),
        (f'{s}.gpu_mhz', 'MHz', None, 'gpu-clock', scene_metric(s, 'sys.gpu_mhz_mean')),   # context, no direction
    ]
for s in WEB_SCENES:
    METRICS += [(f'{s}.raf_fps', 'fps', True, 'web', scene_metric(s, 'extra.raf.fps')),
                (f'{s}.first_visible', 'ms', False, 'web', scene_metric(s, 'extra.load.first_visible_ms'))]
METRICS += [
    ('video.render_fps', 'fps', True, 'video', scene_metric('video', 'extra.render_fps')),
    ('compute.cpu1', 'Mops/s', True, 'cpu', scene_metric('compute', 'extra.cpu1_mops')),
    ('compute.cpuN', 'Mops/s', True, 'cpu', scene_metric('compute', 'extra.cpuN_mops')),
    ('compute.copy1', 'MB/s', True, 'dram', scene_metric('compute', 'extra.copy1_mbs')),
    ('compute.copyN', 'MB/s', True, 'dram', scene_metric('compute', 'extra.copyN_mbs')),
    ('compute.dram_latency', 'ns', False, 'dram', scene_metric('compute', 'extra.latency_ns')),
    ('speedometer.score', 'score', True, 'web', scene_metric('speedometer', 'extra.score')),
    ('touch.report_rate', 'Hz', True, 'touch', scene_metric('touch', 'extra.report_rate_hz')),
    ('touch.jitter', 'ms', False, 'touch', scene_metric('touch', 'extra.report_jitter_ms')),
    ('touch.input_to_draw_p50', 'ms', False, 'touch', scene_metric('touch', 'extra.input_to_draw_p50_ms')),
    ('touch.first_after_idle', 'ms', False, 'touch', scene_metric('touch', 'extra.first_touch_after_idle_ms')),
    ('wake.key_to_frame', 'ms', False, 'wake', scene_metric('wake', 'extra.key_to_frame_p50_ms')),
    ('wake.wake_to_frame', 'ms', False, 'wake', scene_metric('wake', 'extra.wake_to_frame_p50_ms')),
    ('audio.roundtrip_warm', 'ms', False, 'audio', scene_metric('audio', 'extra.roundtrip_warm_ms')),
    ('audio.cold_start_extra', 'ms', False, 'audio', scene_metric('audio', 'extra.cold_start_extra_ms')),
    ('audio.tone_snr', 'dB', True, 'audio', scene_metric('audio', 'extra.tone_snr_db')),
    ('mem.available_at_start', 'MB', True, 'memory', lambda r: g(r, 'env.start.mem_avail_mb')),
]

def load(d):
    runs = []
    for p in sorted(glob.glob(os.path.join(d, '**', '*.json'), recursive=True)):
        try: r = json.load(open(p))
        except Exception: continue
        if isinstance(r, dict) and r.get('tool') == 'TsvBench' and r.get('scenes'): runs.append(r)
    return sorted(runs, key=lambda r: r.get('time_ms', 0))

def values(runs, fn):
    out = []
    for r in runs:
        try: v = fn(r)
        except Exception: v = None
        if v is not None: out.append(float(v))
    return out

def spread(xs):
    if len(xs) < 2: return None
    m = statistics.mean(xs)
    return abs(max(xs) - min(xs)) / abs(m) * 100 if m else None

def main(a):
    if len(a) < 2 or a[0] in ('-h', '--help'): print(__doc__); return 0
    ref_d, cand_d = a[0], a[1]
    opt = {a[i]: a[i + 1] for i in range(2, len(a) - 1, 2)}
    floor = float(opt.get('--floor', 3))
    ref, cand = load(ref_d), load(cand_d)
    aa = load(opt['--noise']) if '--noise' in opt else []
    if not ref or not cand:
        print(f"no TsvBench runs found (ref {len(ref)}, cand {len(cand)})", file=sys.stderr); return 2
    rows = []
    for key, unit, hib, area, fn in METRICS:
        rv, cv = values(ref, fn), values(cand, fn)
        if not rv or not cv: continue
        rm, cm = statistics.mean(rv), statistics.mean(cv)
        if rm == 0: continue
        diff = (cm - rm) / abs(rm) * 100
        better = diff if hib in (True, None) else -diff   # > 0: cand better (None: cand higher)
        sp = [x for x in (spread(rv), spread(cv), spread(values(aa, fn)) if aa else None) if x is not None]
        noise = max([floor] + sp)
        pairs = list(zip(rv, cv))
        signs = {(c - r > 0) == hib for r, c in pairs if c != r}
        if hib is None: verdict = 'info'
        elif abs(better) <= noise: verdict = 'parity'
        elif len(signs) > 1: verdict = 'inconclusive'
        elif min(len(rv), len(cv)) < 2 and abs(better) <= 2 * floor: verdict = 'inconclusive'
        else: verdict = 'cand better' if better > 0 else 'cand worse'
        rows.append({'area': area, 'metric': key, 'unit': unit, 'better': '-' if hib is None else 'higher' if hib else 'lower',
                     'ref_mean': round(rm, 2), 'cand_mean': round(cm, 2), 'ratio': round(cm / rm, 3),
                     'cand_better_pct': round(better, 1), 'ref_spread_pct': round(spread(rv), 1) if spread(rv) is not None else None,
                     'cand_spread_pct': round(spread(cv), 1) if spread(cv) is not None else None,
                     'noise_pct': round(noise, 1), 'rounds': f'{len(rv)}/{len(cv)}', 'verdict': verdict})
    rows.sort(key=lambda r: (r['area'], r['metric']))
    hdr = ['area', 'metric', 'unit', 'better', 'ref_mean', 'cand_mean', 'ratio', 'cand_better_pct', 'noise_pct', 'rounds', 'verdict']
    w = {h: max(len(h), *(len(str(r[h])) for r in rows)) for h in hdr} if rows else {}
    print(f"ref {len(ref)} runs ({ref_d}), cand {len(cand)} runs ({cand_d}){', A/A ' + str(len(aa)) if aa else ''}, floor {floor} %")
    print('  '.join(h.ljust(w[h]) for h in hdr))
    for r in rows: print('  '.join(str(r[h]).ljust(w[h]) for h in hdr))
    tally = {}
    for r in rows: tally[r['verdict']] = tally.get(r['verdict'], 0) + 1
    print('verdicts: ' + ', '.join(f'{k} {v}' for k, v in sorted(tally.items())))
    if '--csv' in opt:
        with open(opt['--csv'], 'w', newline='') as f:
            wr = csv.DictWriter(f, fieldnames=list(rows[0].keys()) if rows else hdr); wr.writeheader(); wr.writerows(rows)
    if '--md' in opt:
        with open(opt['--md'], 'w') as f:
            f.write(f"Parity: ref {len(ref)} runs, cand {len(cand)} runs, noise floor {floor} %. "
                    "cand better % > 0 means cand is better in the metric's own direction.\n\n")
            f.write('| ' + ' | '.join(hdr) + ' |\n|' + '---|' * len(hdr) + '\n')
            for r in rows: f.write('| ' + ' | '.join(str(r[h]) for h in hdr) + ' |\n')
    return 0

if __name__ == '__main__':
    sys.exit(main(sys.argv[1:]))
