#!/usr/bin/env python3
# Copyright 2026 zw3rk pte. ltd.
# Copyright 2026 Moritz Angermann <moritz@zw3rk.com>
#
# Licensed under the Apache License, Version 2.0 (the "License");
# you may not use this file except in compliance with the License.
# You may obtain a copy of the License at
#
#     http://www.apache.org/licenses/LICENSE-2.0
#
# Unless required by applicable law or agreed to in writing, software
# distributed under the License is distributed on an "AS IS" BASIS,
# WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
# See the License for the specific language governing permissions and
# limitations under the License.
"""Compare two JMH JSON result files, or wrap a result file into a labelled baseline.

Pure: standard library only, no network, reads only the files named on the command line.

  bench-nightly-compare.py compare BASELINE CURRENT [--threshold 0.25] [--max-drift 2.0]
                           [--no-normalize] [--require-baseline] [--allow-flavor-mismatch]
                           [--strict-missing]
  bench-nightly-compare.py wrap RESULTS.json OUT.json --runner LABEL [--machine TEXT]

A file is either a raw JMH `-rf json` array or a baseline wrapper
{"runner":..., "machine":..., "generated":..., "jvm":..., "results": [<JMH array>]}.

MACHINE DRIFT. Shared runners (and a busy laptop) change speed between runs as a whole: two runs of
identical code were 1.4x apart on every benchmark (measured, see lode/runbooks/turbo-sync-e2e.md).
So the baseline is first scaled by the DRIFT, the median of current/baseline over all benchmarks
(needs at least 5 in common; otherwise 1.0), and the rule above is applied to the scaled baseline.
A regression in one benchmark stands out from the median; the median itself is reported, and the
run fails when the drift reaches --max-drift (default 2.0: the whole run twice as slow is a
regression, or the wrong machine). --no-normalize compares the raw scores.

Exit status: 0 no large regression (or no baseline and --require-baseline not given),
1 at least one large regression, 2 usage error or an unusable comparison (different JVM flavour,
unreadable file, no benchmark in common).

THRESHOLD. A benchmark REGRESSED only if, with both error bars taken in its favour, it is still
more than --threshold (default 25 %) slower than the baseline:

    (current - baseline - (err_current + err_baseline)) / baseline > threshold      (time modes)

err is JMH's `scoreError` (the 99.9 % confidence half-width over the run's own iterations and
forks), so a noisy run needs a bigger move to trip the gate. 25 % beyond the error bars is chosen
because shared 2-core CI runners show 10-20 % run-to-run drift on the same code from neighbours and
frequency scaling, which the error bars only partly capture; a real algorithmic regression (an
extra pass, a lost cache, a quadratic) is normally 2x or more. Smaller movements are REPORTED
(WORSE / BETTER) but never fail the run. Throughput modes invert the sign.
"""
import argparse
import json
import statistics
import sys


def load(path):
    with open(path, encoding="utf-8") as f:
        doc = json.load(f)
    if isinstance(doc, list):
        return {"runner": None, "machine": None, "generated": None, "jvm": None, "results": doc}
    if isinstance(doc, dict) and isinstance(doc.get("results"), list):
        return doc
    raise ValueError(path + ": neither a JMH result array nor a baseline wrapper")


def key(r):
    params = r.get("params") or {}
    suffix = ",".join("%s=%s" % (k, params[k]) for k in sorted(params))
    return r["benchmark"].rsplit(".", 2)[-2] + "." + r["benchmark"].rsplit(".", 1)[-1] + (
        "[" + suffix + "]" if suffix else ""
    )


def flavour(doc):
    """(vendor/vm, jdk version) of the first result; the JVM flavour comparisons must match."""
    for r in doc["results"]:
        return (r.get("vmName") or r.get("jvm") or "?", r.get("jdkVersion") or "?")
    return ("?", "?")


def score(r):
    p = r["primaryMetric"]
    err = p.get("scoreError")
    if err is None or err != err or err in (float("inf"), float("-inf")):
        err = 0.0  # JMH reports NaN with a single sample; no error bar to give the benefit of
    return float(p["score"]), float(err), p.get("scoreUnit", "?"), r.get("mode", "avgt")


def compare(args):
    try:
        base = load(args.baseline)
    except FileNotFoundError:
        msg = "bench-compare: no baseline at %s" % args.baseline
        if args.require_baseline:
            print(msg + " (--require-baseline)", file=sys.stderr)
            return 2
        print(msg + ": nothing to compare, passing. Create one with `make bench-baseline`.")
        return 0
    cur = load(args.current)
    fb, fc = flavour(base), flavour(cur)
    print("baseline: %s  runner=%s  machine=%s  jvm=%s %s" % (args.baseline, base.get("runner"), base.get("machine"), *fb))
    print("current : %s  runner=%s  machine=%s  jvm=%s %s" % (args.current, cur.get("runner"), cur.get("machine"), *fc))
    if fb[0] != fc[0] and not args.allow_flavor_mismatch:
        print("bench-compare: JVM flavour differs (%s vs %s): not comparable" % (fb[0], fc[0]), file=sys.stderr)
        return 2
    if base.get("runner") and cur.get("runner") and base["runner"] != cur["runner"]:
        print("WARNING: runner labels differ (%s vs %s)" % (base["runner"], cur["runner"]))
    b = {key(r): r for r in base["results"]}
    c = {key(r): r for r in cur["results"]}
    common = sorted(set(b) & set(c))
    if not common:
        print("bench-compare: no benchmark in common", file=sys.stderr)
        return 2
    scores = {}
    for k in common:
        sb, eb, unit, mode = score(b[k])
        sc, ec, unit2, mode2 = score(c[k])
        if unit != unit2 or mode != mode2:
            print("bench-compare: %s changed unit/mode (%s %s -> %s %s)" % (k, mode, unit, mode2, unit2), file=sys.stderr)
            return 2
        scores[k] = (sb, eb, sc, ec, unit, mode)
    ratios = [
        (v[2] / v[0]) if v[5] != "thrpt" else (v[0] / v[2])
        for v in scores.values()
        if v[0] > 0 and v[2] > 0
    ]  # > 1 = slower
    drift = 1.0
    if not args.no_normalize and len(ratios) >= 5:
        drift = statistics.median(ratios)
    print("machine drift (median current/baseline, %d benchmarks): %.2fx%s" % (len(ratios), statistics.median(ratios) if ratios else 1.0,
          "  (baseline scaled by it)" if drift != 1.0 else "  (not applied)"))
    rows, regressed = [], []
    for k in common:
        sb, eb, sc, ec, unit, mode = scores[k]
        if mode == "thrpt":
            sb, eb = sb / drift, eb / drift
        else:
            sb, eb = sb * drift, eb * drift
        higher_is_better = mode in ("thrpt",)
        worse = (sb - sc) if higher_is_better else (sc - sb)  # positive = slower
        delta = worse / sb if sb else 0.0
        beyond = (worse - (eb + ec)) / sb if sb else 0.0
        if beyond > args.threshold:
            status = "REGRESSED"
            regressed.append(k)
        elif delta > 0 and beyond > 0:
            status = "worse"
        elif delta < 0 and (-worse - (eb + ec)) / sb > 0:
            status = "better"
        else:
            status = "ok (within error)"
        rows.append((k, sb, eb, sc, ec, unit, delta, beyond, status))
    w = max(len(r[0]) for r in rows)
    print()
    print("%-*s  %12s %10s  %12s %10s  %8s %9s  %s" % (w, "benchmark", "baseline", "+/-", "current", "+/-", "delta", "beyond-err", "status"))
    for k, sb, eb, sc, ec, unit, d, bey, st in rows:
        print("%-*s  %12.4g %10.3g  %12.4g %10.3g  %+7.1f%% %+9.1f%%  %s  [%s]" % (w, k, sb, eb, sc, ec, d * 100, bey * 100, st, unit))
    only_b, only_c = sorted(set(b) - set(c)), sorted(set(c) - set(b))
    for k in only_b:
        print("missing from current: " + k)
    for k in only_c:
        print("new (no baseline): " + k)
    print()
    rc = 0
    if drift >= args.max_drift or (args.no_normalize and ratios and statistics.median(ratios) >= args.max_drift):
        print("FAIL: the whole run is %.2fx slower than the baseline (limit %.2fx)" % (statistics.median(ratios), args.max_drift))
        rc = 1
    if regressed:
        print("FAIL: %d large regression(s) (> %.0f%% beyond error bars): %s" % (len(regressed), args.threshold * 100, ", ".join(regressed)))
        rc = 1
    elif rc:
        pass
    elif only_b and args.strict_missing:
        print("FAIL: %d baseline benchmark(s) missing from the current run" % len(only_b))
        rc = 1
    else:
        print("PASS: no benchmark more than %.0f%% slower beyond its error bars" % (args.threshold * 100))
    return rc


def wrap(args):
    doc = load(args.results)
    out = {
        "runner": args.runner,
        "machine": args.machine,
        "generated": args.generated,
        "jvm": "%s %s" % flavour(doc),
        "results": doc["results"],
    }
    with open(args.out, "w", encoding="utf-8") as f:
        json.dump(out, f, indent=1, sort_keys=True)
        f.write("\n")
    print("wrote %s (%d results, runner=%s)" % (args.out, len(out["results"]), args.runner))
    return 0


def main(argv):
    ap = argparse.ArgumentParser(description=__doc__.splitlines()[0])
    sub = ap.add_subparsers(dest="cmd", required=True)
    c = sub.add_parser("compare")
    c.add_argument("baseline")
    c.add_argument("current")
    c.add_argument("--threshold", type=float, default=0.25)
    c.add_argument("--max-drift", type=float, default=2.0)
    c.add_argument("--no-normalize", action="store_true")
    c.add_argument("--require-baseline", action="store_true")
    c.add_argument("--allow-flavor-mismatch", action="store_true")
    c.add_argument("--strict-missing", action="store_true")
    w = sub.add_parser("wrap")
    w.add_argument("results")
    w.add_argument("out")
    w.add_argument("--runner", required=True)
    w.add_argument("--machine", default=None)
    w.add_argument("--generated", default=None)
    args = ap.parse_args(argv)
    try:
        return compare(args) if args.cmd == "compare" else wrap(args)
    except (OSError, ValueError, KeyError) as e:
        print("bench-compare: " + str(e), file=sys.stderr)
        return 2


if __name__ == "__main__":
    sys.exit(main(sys.argv[1:]))
