#!/usr/bin/env python3
"""Sequential A/B test with a bootstrap 95% interval and a fixed stop rule (workbench #40).

  sequential.py <dirA> <dirB> [--metric hadash.fps] [--max-rounds 10] [--threshold 0.5] [--boot 2000] [--seed 1]

Reads every TsvBench run JSON under both directories, pairs the runs by time order (round 1 of A with round 1
of B, ...; run ABBA so order effects cancel), and after each pair computes the bootstrap 95% confidence
interval of the paired relative difference d = (B - A) / A * 100 % for the metric (dotted path, e.g.
hadash.fps, web.extra.raf.fps).

Stop rule (fixed before the test, same discipline as a pass line):
  WIN          the whole 95% CI lies above +threshold %  -> B is better
  NULL         the whole 95% CI lies within +/- threshold % -> no effect
  INCONCLUSIVE after --max-rounds pairs without either of the above (budget spent)
The interval is only evaluated from 3 pairs on (fewer pairs give a meaningless CI). The bootstrap resamples
pairs with replacement (--boot draws, fixed --seed, so the verdict is reproducible).
Exit code: 0 WIN, 3 NULL, 4 INCONCLUSIVE, 2 no data.
"""
import glob, json, os, random, statistics, sys


def g(o, path):
    for k in path.split('.'):
        if not isinstance(o, dict) or k not in o: return None
        o = o[k]
    return o if isinstance(o, (int, float)) and not isinstance(o, bool) else None


def load(d):
    runs = []
    for p in sorted(glob.glob(os.path.join(d, '**', '*.json'), recursive=True)):
        try: r = json.load(open(p))
        except Exception: continue
        if isinstance(r, dict) and r.get('tool') == 'TsvBench' and r.get('scenes'): runs.append(r)
    return sorted(runs, key=lambda r: r.get('time_ms', 0))


def metric(runs, path):
    scene, _, rest = path.partition('.')
    out = []
    for r in runs:
        for s in r.get('scenes', []):
            if s.get('scene') == scene and not s.get('error'):
                v = g(s, rest)
                if v is not None: out.append(float(v))
    return out


def boot_ci(pairs, boot, seed):
    """95% CI of the mean paired relative difference (percent), resampling pairs with replacement."""
    rng = random.Random(seed)
    ds = [(b - a) / abs(a) * 100 for a, b in pairs if a]
    means = []
    for _ in range(boot):
        means.append(statistics.mean(rng.choice(ds) for _ in ds))
    means.sort()
    return means[int(0.025 * boot)], means[int(0.975 * boot) - 1], statistics.mean(ds)


def main(a):
    if len(a) < 2 or a[0] in ('-h', '--help'): print(__doc__); return 0
    opt = {a[i]: a[i + 1] for i in range(2, len(a) - 1, 2)}
    path = opt.get('--metric', 'hadash.fps')
    maxr = int(opt.get('--max-rounds', 10))
    thr = float(opt.get('--threshold', 0.5))
    boot = int(opt.get('--boot', 2000))
    seed = int(opt.get('--seed', 1))
    ra, rb = load(a[0]), load(a[1])
    va, vb = metric(ra, path), metric(rb, path)
    n = min(len(va), len(vb), maxr)
    if n < 2: print(f"no paired runs for {path} (A {len(va)}, B {len(vb)})", file=sys.stderr); return 2
    print(f"sequential {path}: A {len(va)} runs, B {len(vb)} runs, max {maxr} pairs, threshold +/-{thr} %, boot {boot} seed {seed}")
    print(f"stop rule: WIN if the whole 95% CI is above +{thr:.2f} %, NULL if within +/-{thr:.2f} %, else INCONCLUSIVE after {maxr} pairs")
    verdict = None
    for k in range(2, n + 1):   # index 2 = 3 pairs: the first k with a meaningful CI
        pairs = list(zip(va[:k], vb[:k]))
        lo, hi, mean = boot_ci(pairs, boot, seed)
        print(f"  pairs {k:2d}: mean {mean:+.2f} %  95% CI [{lo:+.2f}, {hi:+.2f}] %")
        if k >= 3:
            if lo > thr: verdict = ('WIN', k); break
            if -thr <= lo and hi <= thr: verdict = ('NULL', k); break
    if verdict is None: verdict = ('INCONCLUSIVE', n)
    v, k = verdict
    print(f"verdict: {v} after {k} pairs ({path}, threshold +/-{thr} %)")
    return {'WIN': 0, 'NULL': 3}.get(v, 4)


if __name__ == '__main__':
    sys.exit(main(sys.argv[1:]))
