#!/usr/bin/env python3
# Copyright 2026 zw3rk pte. ltd.; Copyright 2026 Moritz Angermann <moritz@zw3rk.com>
# Licensed under the Apache License, Version 2.0 (NOTICE).
"""Score bean's uplc-turbo report the way the pragma site does, and break the failures down.

    turbo_score.py BEAN_REPORT.json [--json OUT.json]

The scoring functions are the site's own: the pinned `scripts/build.py` is loaded from the cache
(`turbo_budget_analysis`, `turbo_benchmark_failed`, `turbo_passes`), so a pass count here is the pass
count `make ndc-preview` shows. Reference reports: the pinned preview reports of cardano-node (the
Haskell plutus evaluator) and amaru. Nothing is optimised or matched: this only reads.

Prints, for each node, the site's pass count; for bean, the failure split (cpu-time, memory, budget
disagreement, error rows), the budget disagreements grouped by what differs, the ratio distribution
and the top offenders.
"""
import argparse
import importlib.util
import json
import os
import shutil
import statistics
import subprocess
import sys
import tempfile
from collections import Counter, defaultdict

HERE = os.path.dirname(os.path.abspath(__file__))
CACHE = os.environ.get("NDC_CACHE_DIR", os.path.join(HERE, "..", "..", ".cache", "ndc"))
PRAGMA = os.path.join(CACHE, "pragma")


def zstd_bin():
    found = shutil.which("zstd")
    if found:
        return found
    repo = os.path.join(HERE, "..", "..")
    out = subprocess.run(
        ["nix", "develop", "-c", "sh", "-c", "command -v zstd"],
        cwd=repo, capture_output=True, text=True, check=True,
    ).stdout.strip().splitlines()
    return out[-1]


def load_reference(name):
    path = os.path.join(PRAGMA, "scenarios", "uplc-turbo", "preview", name + ".json.zst")
    data = subprocess.run([zstd_bin(), "-dc", path], capture_output=True, check=True).stdout
    return json.loads(data)


def load_build():
    scripts_dir = os.path.join(PRAGMA, "scripts")
    if scripts_dir not in sys.path:
        sys.path.insert(0, scripts_dir)
    spec = importlib.util.spec_from_file_location(
        "pragma_turbo_build",
        os.path.join(PRAGMA, "scenarios", "uplc-turbo", "build.py"),
    )
    mod = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(mod)
    schema = json.loads(
        open(os.path.join(PRAGMA, "scenarios", "uplc-turbo", "schema.json"), encoding="utf-8").read()
    )
    benchmark_ids = schema["$defs"]["benchmark"]["properties"]["bench"]["enum"]

    class Compat:
        @staticmethod
        def turbo_benchmarks(report):
            return mod.benchmarks(report, benchmark_ids)

        @staticmethod
        def turbo_budget_analysis(entries):
            disagreements, failed_by_node = mod.budget_analysis(entries, benchmark_ids)
            flat_failed = {
                nid: (fb.get("cpu", set()) | fb.get("memory", set()))
                for nid, fb in failed_by_node.items()
            }
            return disagreements, flat_failed

        @staticmethod
        def report_score(report, _scenario_id, _expected, budget_failures):
            if isinstance(budget_failures, set):
                bf = {"cpu": budget_failures, "memory": budget_failures}
            else:
                bf = budget_failures or {"cpu": set(), "memory": set()}
            items = {item["bench"]: item for item in mod.benchmarks(report, benchmark_ids)}
            passed = sum(
                not mod.benchmark_failed(items.get(bench), bf)
                for bench in benchmark_ids
            )
            return passed, len(benchmark_ids)

        @staticmethod
        def turbo_passes(item, dimension):
            return mod.dimension_pass(item, dimension)

        @staticmethod
        def turbo_ratio(item, dimension):
            m = mod.measurements(item)
            if dimension == "cpu":
                return (1.0 + m["cpu_delta_raw"]) if m["cpu_delta_raw"] is not None else None
            return (1.0 + m["mem_delta_raw"]) if m["mem_delta_raw"] is not None else None

    return Compat()


def quantiles(values, qs=(0.0, 0.1, 0.25, 0.5, 0.75, 0.9, 0.99, 1.0)):
    if not values:
        return {}
    v = sorted(values)
    return {str(q): v[min(len(v) - 1, int(q * (len(v) - 1) + 0.5))] for q in qs}


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("report")
    ap.add_argument("--json")
    ap.add_argument("--top", type=int, default=10)
    args = ap.parse_args()

    b = load_build()
    bean = json.load(open(args.report, encoding="utf-8"))
    node = load_reference("cardano-node")
    amaru = load_reference("amaru")
    entries = [
        {"id": "cardano-node", "report": node},
        {"id": "amaru", "report": amaru},
        {"id": "cardano-bean", "report": bean},
    ]
    disagreements, failed_by = b.turbo_budget_analysis(entries)

    result = {"nodes": {}}
    for e in entries:
        passed, total = b.report_score(e["report"], "uplc-turbo", None, failed_by.get(e["id"], set()))
        no_budget = b.report_score(e["report"], "uplc-turbo", None, set())[0]
        result["nodes"][e["id"]] = {
            "passed": passed, "total": total,
            "passed_ignoring_budget_agreement": no_budget,
            "budget_outlier_benchmarks": len(failed_by.get(e["id"], set())),
        }
        print(f"{e['id']:13s} {passed:6d} / {total}   (budget-outlier ids: {len(failed_by.get(e['id'], set()))}, "
              f"pass if budget agreement were ignored: {no_budget})")

    # --- bean failure split -------------------------------------------------------------------
    items = b.turbo_benchmarks(bean)
    budget_fail = failed_by.get("cardano-bean", set())
    split = Counter()
    cpu_fail, mem_fail, err = [], [], []
    for it in items:
        if it.get("error"):
            err.append(it)
            split["error row"] += 1
            continue
        c = b.turbo_passes(it, "cpu") is False
        m = b.turbo_passes(it, "memory") is False
        if c:
            cpu_fail.append(it)
        if m:
            mem_fail.append(it)
        bf = it["bench"] in budget_fail
        key = "+".join(k for k, v in (("cpu", c), ("mem", m), ("budget-disagreement", bf)) if v) or "pass"
        split[key] += 1
    print("\nbean outcome split (exclusive):")
    for k, v in sorted(split.items(), key=lambda kv: -kv[1]):
        print(f"  {v:6d}  {k}")
    print(f"  cpu-time fails (inclusive): {len(cpu_fail)};  memory fails (inclusive): {len(mem_fail)};  "
          f"budget-outlier ids: {len(budget_fail)};  error rows: {len(err)}")
    result["split"] = dict(split)
    result["cpu_fails"] = len(cpu_fail)
    result["mem_fails"] = len(mem_fail)
    result["error_rows"] = len(err)

    # --- budget disagreements -----------------------------------------------------------------
    print(f"\nbudget disagreements (any node differs): {disagreements['total']}  by outlier node: {disagreements['by_node']}")
    index = {n["id"]: {x["bench"]: x for x in b.turbo_benchmarks(n["report"])} for n in entries}
    groups = defaultdict(list)
    for bench in {x["bench"] for x in items}:
        row = {n: index[n].get(bench, {}) for n in index}
        diffs = []
        for dim in ("budget_cpu", "budget_mem"):
            vals = {n: row[n].get(dim) for n in row}
            if len(set(v for v in vals.values() if v is not None)) > 1:
                diffs.append(dim)
        if diffs:
            outliers = sorted(n for n in index if bench in failed_by.get(n, set()))
            groups[(tuple(diffs), tuple(outliers))].append(bench)
    result["budget_groups"] = []
    for (dims, outliers), benches in sorted(groups.items(), key=lambda kv: -len(kv[1])):
        sample = benches[0]
        row = {n: (index[n].get(sample, {}).get("budget_cpu"), index[n].get(sample, {}).get("budget_mem")) for n in index}
        print(f"  {len(benches):5d} ids  differ in {'+'.join(dims)}  outlier(s): {','.join(outliers) or 'none (no clear majority; Haskell wins)'}")
        print(f"        e.g. {sample}\n             (cpu,mem) {row}")
        result["budget_groups"].append({"dims": dims, "outliers": outliers, "count": len(benches), "example": sample, "values": row})

    # --- ratios ---------------------------------------------------------------------------------
    for n in entries:
        its = b.turbo_benchmarks(n["report"])
        cr = [b.turbo_ratio(i, "cpu") for i in its if not i.get("error")]
        mr = [b.turbo_ratio(i, "memory") for i in its if not i.get("error")]
        cr = [x for x in cr if x is not None]
        mr = [x for x in mr if x is not None]
        q = lambda xs: {k: round(v, 3) for k, v in quantiles(xs).items()}
        print(f"\n{n['id']}: (cpu+flat)/budget_cpu_us ratio quantiles {q(cr)}")
        print(f"{n['id']}: mem_bytes/budget_mem ratio quantiles    {q(mr)}")
        result["nodes"][n["id"]]["cpu_ratio_q"] = q(cr)
        result["nodes"][n["id"]]["mem_ratio_q"] = q(mr)
        for dim in ("cpu_us", "flat_us"):
            vals = [i[dim] for i in its if isinstance(i.get(dim), (int, float))]
            if vals:
                print(f"{n['id']}: {dim} median {statistics.median(vals):.1f} mean {statistics.mean(vals):.1f} max {max(vals):.1f}")

    # --- top offenders -------------------------------------------------------------------------
    def top(label, rows, key):
        rows = sorted(rows, key=key, reverse=True)[: args.top]
        print(f"\ntop {label}:")
        for it in rows:
            flat_us = it.get("flat_us") or 0.0
            size_bytes = it.get("size_bytes") or 0
            print(f"  ratio {key(it):8.2f}  cpu_us {it['cpu_us']:10.1f} flat_us {flat_us:9.1f} "
                  f"budget_cpu {it['budget_cpu']:>12} mem_bytes {it['mem_bytes']:>12.0f} budget_mem {it['budget_mem']:>9} "
                  f"size {size_bytes:>6}  {it['bench'][:20]}..{it['bench'][-30:]}")
    ok = [i for i in items if not i.get("error")]
    top("cpu offenders", ok, lambda i: b.turbo_ratio(i, "cpu") or 0)
    top("memory offenders", ok, lambda i: b.turbo_ratio(i, "memory") or 0)

    # Size dependence: does the failing share move with script size or budget?
    if ok and all("size_bytes" in i for i in ok):
        sizes = sorted(i["size_bytes"] for i in ok)
        cuts = [sizes[int(len(sizes) * f)] for f in (0.25, 0.5, 0.75)]
        print(f"\ncpu fail share by size quartile (cut points {cuts}):")
        buckets = defaultdict(lambda: [0, 0])
        for i in ok:
            qi = sum(i["size_bytes"] > c for c in cuts)
            buckets[qi][1] += 1
            buckets[qi][0] += b.turbo_passes(i, "cpu") is False
        for qi in sorted(buckets):
            f, t = buckets[qi]
            print(f"  quartile {qi}: {f}/{t} cpu fails ({100.0 * f / t:.1f}%)")
    if ok:
        bud = sorted(i["budget_cpu"] for i in ok)
        cuts = [bud[int(len(bud) * f)] for f in (0.25, 0.5, 0.75)]
        print(f"cpu fail share by budget_cpu quartile (cut points {cuts}):")
        buckets = defaultdict(lambda: [0, 0])
        for i in ok:
            qi = sum(i["budget_cpu"] > c for c in cuts)
            buckets[qi][1] += 1
            buckets[qi][0] += b.turbo_passes(i, "cpu") is False
        for qi in sorted(buckets):
            f, t = buckets[qi]
            print(f"  quartile {qi}: {f}/{t} cpu fails ({100.0 * f / t:.1f}%)")

    if args.json:
        with open(args.json, "w", encoding="utf-8") as f:
            json.dump(result, f, indent=2)


if __name__ == "__main__":
    main()
