#!/usr/bin/env python3
"""Validate every test vector against the format in VECTORS.md.

The point of this check is not tidiness. Two failure modes here are expensive:
a vector whose `id` does not match a real finding is orphaned and will never be
maintained, and a vector claiming `VERIFIED` without provenance quietly promotes
a guess to ground truth. Both are caught below.
"""
from __future__ import annotations

import json
import sys
from pathlib import Path

ROOT = Path(__file__).resolve().parents[1]
VECTORS = ROOT / "vectors"
MANIFEST = ROOT / "MANIFEST.json"

REQUIRED = ("id", "title", "domain", "severity", "kind", "groundTruth", "cases", "status")
KINDS = {
    "hash", "encode", "decode", "roundtrip", "arithmetic",
    "predicate", "transition", "select", "wire",
}
STATUSES = {"SPEC_ONLY", "GROUND_TRUTH_PENDING", "VERIFIED", "IMPLEMENTED"}
METHODS = {"haskell-golden", "haskell-run", "computed-locally", "derived-from-source"}
# A vector may only claim VERIFIED if its expected values came from somewhere
# trustworthy. Reading them off the source is explicitly not enough.
METHODS_ALLOWING_VERIFIED = {"haskell-golden", "haskell-run", "computed-locally"}


def check(path: Path, known: dict[str, str], severities: dict[str, str]) -> list[str]:
    rel = path.relative_to(ROOT)
    problems: list[str] = []
    try:
        vector = json.loads(path.read_text(encoding="utf-8"))
    except json.JSONDecodeError as exc:
        return [f"{rel}: invalid JSON — {exc}"]

    for field in REQUIRED:
        if field not in vector:
            problems.append(f"{rel}: missing required field '{field}'")
    if problems:
        return problems

    vid = vector["id"]
    if vid not in known:
        problems.append(f"{rel}: id '{vid}' does not match any catalogued finding")
    elif known[vid] != vector["domain"]:
        problems.append(
            f"{rel}: domain '{vector['domain']}' but the catalogue puts {vid} in '{known[vid]}'"
        )
    if path.stem != vid:
        problems.append(f"{rel}: filename does not match id '{vid}'")
    catalogue_severity = severities.get(vid)
    if catalogue_severity and vector["severity"] != catalogue_severity:
        problems.append(
            f"{rel}: severity '{vector['severity']}' but the catalogue grades {vid} "
            f"'{catalogue_severity}'. The catalogue is authoritative — a vector that disagrees "
            f"misreports how bad a failure is."
        )
    if path.parent.name != vector["domain"]:
        problems.append(f"{rel}: sits in vectors/{path.parent.name}/ but declares domain '{vector['domain']}'")

    if vector["kind"] not in KINDS:
        problems.append(f"{rel}: unknown kind '{vector['kind']}' (expected one of {sorted(KINDS)})")
    if vector["status"] not in STATUSES:
        problems.append(f"{rel}: unknown status '{vector['status']}'")

    ground = vector["groundTruth"]
    method = ground.get("method")
    if method not in METHODS:
        problems.append(f"{rel}: groundTruth.method '{method}' is not one of {sorted(METHODS)}")
    elif vector["status"] == "VERIFIED" and method not in METHODS_ALLOWING_VERIFIED:
        problems.append(
            f"{rel}: status VERIFIED with method '{method}'. A value read off the source is not "
            f"ground truth — use GROUND_TRUTH_PENDING until it is confirmed."
        )
    if method in ("haskell-golden", "haskell-run") and not (ground.get("source") or ground.get("command")):
        problems.append(f"{rel}: method '{method}' needs a 'source' or 'command' naming the provenance")
    if vector["status"] == "GROUND_TRUTH_PENDING" and "statusNote" not in vector:
        problems.append(f"{rel}: GROUND_TRUTH_PENDING must carry a 'statusNote' saying what would confirm it")

    cases = vector["cases"]
    if not isinstance(cases, list) or not cases:
        problems.append(f"{rel}: 'cases' must be a non-empty list")
    else:
        for index, case in enumerate(cases):
            where = f"{rel}: case {index}"
            for field in ("name", "given", "expect"):
                if field not in case:
                    problems.append(f"{where}: missing '{field}'")
            if not case.get("discriminates"):
                problems.append(
                    f"{where} ('{case.get('name', '?')}'): no 'discriminates'. State which wrong "
                    f"implementation this case catches, or drop the case."
                )
    return problems


def main() -> int:
    if not MANIFEST.exists():
        print("MANIFEST.json missing; run build_manifest.py first", file=sys.stderr)
        return 1
    manifest = json.loads(MANIFEST.read_text(encoding="utf-8"))
    known = {f["id"]: f["domain"] for f in manifest["findings"]}
    severities = {f["id"]: f["severity"] for f in manifest["findings"]}

    # rglob, not vectors/*/*.json: a vector written to the wrong depth would otherwise
    # sit unchecked, which is the one thing a checker must not allow.
    files = sorted(VECTORS.rglob("*.json"))
    stray = [f for f in files if f.parent == VECTORS]
    if stray:
        print("vectors sitting directly in vectors/ rather than in a domain directory:")
        for f in stray:
            print(f"  {f.relative_to(ROOT)}")
        return 1
    # Extracted corpora are data, not vectors, and carry no id.
    files = [f for f in files if not f.name.endswith("-sample.json")]

    problems: list[str] = []
    for path in files:
        problems.extend(check(path, known, severities))

    print(f"checked {len(files)} vectors")
    if problems:
        print()
        for problem in problems:
            print(f"  {problem}")
        return 1
    print("all vectors well-formed")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
