#!/usr/bin/env python3
"""Compare TsvBench run JSONs, with CPU-side work per frame as a stable metric (workbench #40).

  compare.py <a.json> <b.json> [--scene hadash]
      Per scene: fps and the change in %; if the scene carries a "simpleperf" block (per-thread instruction
      and cycle counts recorded during the measured window), also instructions/frame and cycles/frame per
      thread for both runs and the change in %. Work per frame is a CPU-side metric that does not depend on
      vsync phase, wake-up latency or thermals, so it is more stable than fps for driver/framework changes.

  compare.py perframe <run.json> <simpleperf.txt> [--scene hadash]
      Parse `simpleperf stat --per-thread -o <file> -e instructions,cpu-cycles -p <pid> --duration N` text
      output and divide each thread's counters by the scene's frame count from the run JSON: per-thread
      instructions/frame and cycles/frame. Feed the output file of one measured window, one scene per run.

The run JSON may carry the counters itself under scenes[].simpleperf.threads as
{"RenderThread": {"instructions": N, "cpu-cycles": M}, ...} (then perframe is not needed).
"""
import json, re, sys

THREADS_OF_INTEREST = ('RenderThread', 'InProcGpuThread', 'CrRendererMain', 'hwui/ServerThread')


def scenes(run, want=None):
    return [s for s in run.get('scenes', [])
            if not s.get('error') and (want is None or s.get('scene') == want)]


def perframe_from_block(scene):
    """scenes[].simpleperf.threads -> {thread: {'instr/frame': x, 'cycles/frame': y}}"""
    sp = scene.get('simpleperf') or {}
    frames = scene.get('frames') or 0
    out = {}
    for th, c in (sp.get('threads') or {}).items():
        if not frames: break
        out[th] = {'instr/frame': (c.get('instructions') or 0) / frames,
                   'cycles/frame': (c.get('cpu-cycles') or 0) / frames}
    return out


def parse_simpleperf(path):
    """`simpleperf stat --per-thread` text -> {thread: {'instructions': n, 'cpu-cycles': m}}.
    Lines look like:  1,234,567  instructions:u  (12345 org.tsv.bench:RenderThread)"""
    counts = {}
    for line in open(path, errors='replace'):
        m = re.match(r'\s*([\d,]+)\s+([A-Za-z0-9_.:-]+)\s+\(([^)]*)\)\s*$', line)
        if not m: continue
        n = int(m.group(1).replace(',', ''))
        ev = m.group(2).split(':')[0]
        if ev not in ('instructions', 'cpu-cycles'): continue
        th = m.group(3).split(':')[-1].strip() or m.group(3).strip()
        counts.setdefault(th, {'instructions': 0, 'cpu-cycles': 0})[ev] += n
    return counts


def perframe_from_file(run, path, want):
    sc = scenes(run, want)
    if not sc: print(f"scene {want or '?'} not found in run", file=sys.stderr); return None, None
    sc = sc[0]
    frames = sc.get('frames') or 0
    if not frames: print(f"scene {sc.get('scene')} has no frame count", file=sys.stderr); return None, None
    out = {}
    for th, c in parse_simpleperf(path).items():
        out[th] = {'instr/frame': c['instructions'] / frames, 'cycles/frame': c['cpu-cycles'] / frames}
    return sc.get('scene'), out


def pct(a, b):
    return None if not a or not b else (b - a) / abs(a) * 100


def main(argv):
    if not argv or argv[0] in ('-h', '--help'): print(__doc__); return 0
    want = argv[argv.index('--scene') + 1] if '--scene' in argv else None
    if argv[0] == 'perframe':
        run = json.load(open(argv[1]))
        scene, pf = perframe_from_file(run, argv[2], want or (run.get('scenes') or [{}])[0].get('scene'))
        if pf is None: return 2
        print(f"{run.get('label')} scene={scene} frames={scenes(run, scene)[0].get('frames')}")
        for th in sorted(pf, key=lambda t: -(pf[t]['instr/frame'])):
            if th in THREADS_OF_INTEREST or pf[th]['instr/frame'] > 0:
                print(f"  {th:<20} instr/frame {pf[th]['instr/frame']:>14,.0f}  cycles/frame {pf[th]['cycles/frame']:>14,.0f}")
        return 0
    a, b = (json.load(open(p)) for p in argv[:2])
    print(f"a: {a.get('label')} ({a.get('time')})  b: {b.get('label')} ({b.get('time')})")
    sa, sb = {s.get('scene'): s for s in scenes(a)}, {s.get('scene'): s for s in scenes(b)}
    for name in sorted(set(sa) & set(sb)):
        if want and name != want: continue
        x, y = sa[name], sb[name]
        line = f"{name:<12} fps {x.get('fps')} -> {y.get('fps')} ({pct(x.get('fps'), y.get('fps')):+.1f} %)"
        print(line)
        pa, pb = perframe_from_block(x), perframe_from_block(y)
        for th in sorted(set(pa) | set(pb)):
            if th not in THREADS_OF_INTEREST and th not in pa and th not in pb: continue
            ia, ib = pa.get(th, {}).get('instr/frame'), pb.get(th, {}).get('instr/frame')
            ca, cb = pa.get(th, {}).get('cycles/frame'), pb.get(th, {}).get('cycles/frame')
            if ia is None and ib is None: continue
            print(f"  {th:<18} instr/frame {ia or 0:>12,.0f} -> {ib or 0:>12,.0f} ({pct(ia, ib) if ia and ib else float('nan'):+.1f} %)"
                  f"   cycles/frame {ca or 0:>12,.0f} -> {cb or 0:>12,.0f} ({pct(ca, cb) if ca and cb else float('nan'):+.1f} %)")
    return 0


if __name__ == '__main__':
    sys.exit(main(sys.argv[1:]))
