#!/usr/bin/env python3
# Copyright 2026 zw3rk pte. ltd.; Copyright 2026 Moritz Angermann <moritz@zw3rk.com>
# Licensed under the Apache License, Version 2.0 (NOTICE).
"""Build provenance for NDC reports: which code produced a report, and whether the preview may score it.

    provenance.py snapshot --repo DIR
    provenance.py write --repo DIR --details DIR --task :module:task [--start JSON] [--host NAME]
                        [--sibling REPORT]... REPORT
    provenance.py check --repo DIR --details DIR [--allow-stale] [--out FILE] REPORT...

`write` (called by lib.sh's ndc_run_report after a driver collected a report) records, per report,
`DETAILS/<report stem>.provenance.json`: the git commit of the worktree, a dirty flag with the list of
dirty paths, the Gradle task, the report's `generated_at`, the report's SHA-256 and the host if known.
The sidecar lives OUTSIDE the reports directory on purpose: the cbor and turbo schemas forbid extra
fields in a report, and validators and the preview must never mistake it for a report.

`snapshot` prints the commit and dirty paths now; lib.sh takes one before the Gradle run and hands it
back as --start, so a tree that was dirty (or a HEAD that moved) while the task ran is recorded as dirty
even if it is clean again when the report is collected.

`check` (called by preview.sh) refuses a report whose provenance is missing, is for other bytes or
another generated_at, records a dirty tree, or records a commit that is not HEAD of --repo. With
--allow-stale (NDC_ALLOW_STALE=1) it does not refuse but records every reason in the output, so the
scores file says that a stale report was allowed. Exit status 0 when every report passes (or is
allowed), 1 otherwise. --out receives {report file name: entry} for bean-scores.json.
"""
import argparse
import datetime
import hashlib
import json
import os
import subprocess
import sys

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
import validate  # noqa: E402  (strict JSON loading, report stems)

MAX_PATHS = 200


def _git(repo, *args):
    p = subprocess.run(["git", "-C", repo] + list(args), stdout=subprocess.PIPE, stderr=subprocess.PIPE)
    if p.returncode != 0:
        raise RuntimeError(p.stderr.decode(errors="replace").strip() or "git %s failed" % args[0])
    return p.stdout


def snapshot(repo):
    """{"commit": sha or None, "dirty_paths": [...], "error": str or None} for the worktree at REPO."""
    try:
        commit = _git(repo, "rev-parse", "HEAD").decode().strip()
        recs = _git(repo, "status", "--porcelain=v1", "-z", "--untracked-files=all").decode(
            "utf-8", "surrogateescape").split("\0")
    except (OSError, RuntimeError) as e:
        return {"commit": None, "dirty_paths": [], "error": str(e)}
    paths, i = [], 0
    while i < len(recs):
        rec = recs[i]
        i += 1
        if len(rec) < 4:
            continue
        paths.append(rec[3:])
        if rec[0] in "RC":  # a rename or copy record is followed by its origin path
            i += 1
    return {"commit": commit, "dirty_paths": sorted(set(paths)), "error": None}


def _sha256(path):
    h = hashlib.sha256()
    with open(path, "rb") as f:
        for chunk in iter(lambda: f.read(1 << 20), b""):
            h.update(chunk)
    return h.hexdigest()


def _generated_at(path):
    try:
        doc = validate.strict_loads(validate._read_bytes(path).decode("utf-8"))
    except (OSError, ValueError, RuntimeError):
        return None
    g = doc.get("generated_at") if isinstance(doc, dict) else None
    return g if isinstance(g, (str, int)) and not isinstance(g, bool) else None


def sidecar_path(details, report):
    return os.path.join(details, validate.stem(report) + ".provenance.json")


def write(repo, details, task, start, host, reports, siblings=()):
    # A sibling (another basis of the same scenario) belongs to this run only when its generated_at
    # equals the main report's; any other is left without a sidecar, so the preview refuses it.
    main_at = _generated_at(reports[0])
    for sib in siblings:
        if main_at is not None and _generated_at(sib) == main_at:
            reports = list(reports) + [sib]
        else:
            print("ndc: provenance: %s is not from the same run as %s; no sidecar for it" % (sib, reports[0]),
                  file=sys.stderr)
    now = snapshot(repo)
    dirty = list(now["dirty_paths"])
    moved = bool(start and start.get("commit") and now["commit"] != start["commit"])
    if start:
        dirty = sorted(set(dirty) | set(start.get("dirty_paths", [])))
    if now["error"]:
        dirty.append("(git: %s)" % now["error"])
    if moved:
        dirty.append("(HEAD moved from %s during the run)" % start["commit"])
    os.makedirs(details, exist_ok=True)
    for report in reports:
        doc = {
            "schema": "ndc-provenance/1",
            "report": os.path.basename(report),
            "report_sha256": _sha256(report),
            "generated_at": _generated_at(report),
            "commit": now["commit"],
            "dirty": bool(dirty) or now["commit"] is None,
            "dirty_paths": dirty[:MAX_PATHS],
            "dirty_path_count": len(dirty),
            "gradle_task": task,
            "host": host or None,
            "recorded_at": datetime.datetime.now(datetime.timezone.utc).strftime("%Y-%m-%dT%H:%M:%SZ"),
        }
        target = sidecar_path(details, report)
        with open(target + ".tmp", "w", encoding="utf-8") as f:
            json.dump(doc, f, indent=2)
            f.write("\n")
        os.replace(target + ".tmp", target)
        print("ndc: provenance written to %s" % target)


def check(repo, details, allow_stale, reports):
    """Return (entries by report file name, refusals). A refusal is (file, [reasons])."""
    head = snapshot(repo)["commit"]
    entries, refusals = {}, []
    for report in reports:
        name = os.path.basename(report)
        reasons, prov = [], None
        target = sidecar_path(details, report)
        try:
            with open(target, encoding="utf-8") as f:
                prov = validate.strict_loads(f.read())
            if not isinstance(prov, dict):
                raise ValueError("not a JSON object")
        except (OSError, ValueError) as e:
            reasons.append("no usable provenance sidecar %s (%s); rerun the driver" % (target, e))
            prov = None
        entry = {"source_file": os.path.abspath(report), "commit": None, "dirty": None, "dirty_paths": None,
                 "generated_at": _generated_at(report), "provenance": "missing", "stale_allowed": []}
        if prov is not None:
            entry.update(provenance="recorded", commit=prov.get("commit"), dirty=prov.get("dirty"),
                         dirty_paths=prov.get("dirty_paths"), gradle_task=prov.get("gradle_task"),
                         host=prov.get("host"))
            if prov.get("report_sha256") != _sha256(report):
                reasons.append("the provenance sidecar describes other bytes than %s" % report)
            if prov.get("generated_at") != entry["generated_at"]:
                reasons.append("the provenance generated_at %r differs from the report's %r"
                               % (prov.get("generated_at"), entry["generated_at"]))
            if prov.get("dirty") is not False:
                reasons.append("built from a dirty tree (%s)" % ", ".join(
                    (prov.get("dirty_paths") or ["unknown paths"])[:5]))
            if not isinstance(prov.get("commit"), str) or prov.get("commit") != head:
                reasons.append("built at commit %s but HEAD of %s is %s" % (prov.get("commit"), repo, head))
        if reasons:
            entry["stale_allowed"] = reasons if allow_stale else []
            if not allow_stale:
                refusals.append((name, reasons))
        entries[name] = entry
    return entries, refusals


def main(argv=None):
    ap = argparse.ArgumentParser(description=__doc__.split("\n\n")[0])
    sub = ap.add_subparsers(dest="cmd", required=True)
    s = sub.add_parser("snapshot")
    s.add_argument("--repo", required=True)
    w = sub.add_parser("write")
    w.add_argument("--repo", required=True)
    w.add_argument("--details", required=True)
    w.add_argument("--task", required=True)
    w.add_argument("--start", default="")
    w.add_argument("--host", default="")
    w.add_argument("--sibling", action="append", default=[], help="same-run report of another basis")
    w.add_argument("reports", nargs="+")
    c = sub.add_parser("check")
    c.add_argument("--repo", required=True)
    c.add_argument("--details", required=True)
    c.add_argument("--allow-stale", action="store_true")
    c.add_argument("--out")
    c.add_argument("reports", nargs="+")
    a = ap.parse_args(argv)
    if a.cmd == "snapshot":
        print(json.dumps(snapshot(a.repo)))
        return 0
    if a.cmd == "write":
        write(a.repo, a.details, a.task, json.loads(a.start) if a.start else None, a.host, a.reports, a.sibling)
        return 0
    entries, refusals = check(a.repo, a.details, a.allow_stale, a.reports)
    for name, reasons in refusals:
        print("ndc-provenance: refusing %s:" % name, file=sys.stderr)
        for r in reasons:
            print("  - %s" % r, file=sys.stderr)
    for name, e in entries.items():
        if e["stale_allowed"]:
            print("ndc-provenance: NDC_ALLOW_STALE=1: allowing %s despite: %s" % (name, "; ".join(e["stale_allowed"])))
    if a.out:
        with open(a.out, "w", encoding="utf-8") as f:
            json.dump(entries, f, indent=2)
            f.write("\n")
    if refusals:
        print("ndc-provenance: rerun the drivers on a clean checkout of HEAD, or set NDC_ALLOW_STALE=1 to "
              "score these reports anyway (the scores file will say so)", file=sys.stderr)
        return 1
    return 0


if __name__ == "__main__":
    sys.exit(main())
