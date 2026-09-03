#!/usr/bin/env python3
"""Check every golden-data path claimed by the catalogue against the disk.

A finding that points at an existing Haskell golden file is far cheaper to turn
into a vector than one that needs ground truth generated from scratch, so it is
worth knowing which claims actually resolve. Paths are resolved relative to the
sibling-repo root that holds cardano-ledger, ouroboros-consensus and cardano-node.
"""
from __future__ import annotations

import json
import re
import sys
from pathlib import Path

ROOT = Path(__file__).resolve().parents[1]
SIBLINGS = ROOT.parents[1]
MANIFEST = ROOT / "MANIFEST.json"

PATHISH = re.compile(r"[A-Za-z0-9_./-]+\.(?:hs|cddl|json|cbor|txt|md)")


REPOS = ("cardano-ledger", "ouroboros-consensus", "cardano-node", "cardano-base")

_BY_BASENAME: dict[str, list[Path]] | None = None


def index_basenames() -> dict[str, list[Path]]:
    """Index every candidate golden/source file by basename, once.

    Catalogue entries frequently elide a long path to `.../Imp/GovSpec.hs`. That
    still identifies the file unambiguously in practice, so fall back to a
    basename lookup rather than reporting a false miss.
    """
    global _BY_BASENAME
    if _BY_BASENAME is not None:
        return _BY_BASENAME
    index: dict[str, list[Path]] = {}
    suffixes = {".hs", ".cddl", ".json", ".cbor", ".txt", ".md"}
    for repo in REPOS:
        root = SIBLINGS / repo
        if not root.is_dir():
            continue
        for path in root.rglob("*"):
            if path.suffix in suffixes and ".git" not in path.parts and "dist-newstyle" not in path.parts:
                index.setdefault(path.name, []).append(path)
    _BY_BASENAME = index
    return index


def resolve(candidate: str) -> Path | None:
    candidate = candidate.lstrip("./")
    direct = SIBLINGS / candidate
    if direct.exists():
        return direct
    # Some entries are written relative to a repo root rather than the sibling dir.
    for repo in REPOS:
        guess = SIBLINGS / repo / candidate
        if guess.exists():
            return guess
    # Fall back to an unambiguous basename match, honouring any trailing path
    # segments the catalogue did keep (e.g. ".../Imp/GovSpec.hs").
    tail = candidate.lstrip(".").lstrip("/")
    hits = index_basenames().get(Path(tail).name, [])
    if tail != Path(tail).name:
        hits = [h for h in hits if str(h).endswith(tail)]
    if len(hits) == 1:
        return hits[0]
    return None


def main() -> int:
    manifest = json.loads(MANIFEST.read_text(encoding="utf-8"))
    resolved: dict[str, list[str]] = {}
    missing: list[tuple[str, str]] = []
    none_claimed = 0

    for finding in manifest["findings"]:
        claim = finding.get("goldenData", "")
        if not claim or claim.strip().upper().startswith("NONE"):
            none_claimed += 1
            continue
        paths = PATHISH.findall(claim)
        if not paths:
            continue
        for path in paths:
            hit = resolve(path)
            if hit:
                resolved.setdefault(str(hit.relative_to(SIBLINGS)), []).append(finding["id"])
            else:
                missing.append((finding["id"], path))

    print(f"findings                : {len(manifest['findings'])}")
    print(f"claiming no golden data : {none_claimed}")
    print(f"distinct golden files   : {len(resolved)}")
    print(f"unresolvable claims     : {len(missing)}")
    print()
    print("== reusable golden files, most-cited first ==")
    for path, ids in sorted(resolved.items(), key=lambda kv: -len(kv[1]))[:40]:
        size = (SIBLINGS / path).stat().st_size
        print(f"{len(ids):>3} finding(s)  {size:>10,}B  {path}")
        print(f"                            {' '.join(sorted(set(ids)))}")
    if missing:
        print()
        print("== unresolvable golden-data claims ==")
        for fid, path in missing:
            print(f"  {fid}: {path}")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
