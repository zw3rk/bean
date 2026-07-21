#!/usr/bin/env python3
# Copyright 2026 zw3rk pte. ltd.
# Copyright 2026 Moritz Angermann <moritz@zw3rk.com>
# SPDX-License-Identifier: Apache-2.0
#
# relay-diffusion-merge.py — merge N per-machine relay-diffusion-<net>.csv files (#99) into ONE
# fleet-wide CSV, one row per block hash, correctly re-normalized onto a single wall-clock axis.
#
# WHY: each fly `bean-relays` machine writes its own /data/relay-diffusion-<net>.csv. Every row's
# `first_seen_iso` is that machine's OWN absolute wall-clock instant it first saw a block, and every
# trailing `*_ms` column is RELATIVE to that machine's own `first_seen_iso` — so two machines' rows for
# the SAME block are not directly comparable (different, machine-local zero points). This script
# re-anchors every machine's events onto the FLEET's earliest sighting of each block (the ACTUAL
# forge → fleet-first-observation latency an operator wants to see), so scripts/forge-plots.R can join
# one CSV to forge-metrics-<net>.csv exactly as it already joins the single-machine file today.
#
# ALGORITHM (per block hash h, across the machine rows that saw h):
#   base_ns   = min(epoch_ns(first_seen_iso))                         — the fleet's first sighting.
#   for each relative-ms column E in {announce_ms, ext_first_pull_ms, int_first_pull_ms,
#                                      ext_announce_ms, int_announce_ms}:
#     abs_ns(row) = epoch_ns(row.first_seen_iso) + round(row[E] * 1e6)   (skip rows where E is blank)
#     fleet_ns    = min(abs_ns(row) for row with E present)               (blank if no row had E)
#     merged E    = (fleet_ns - base_ns) / 1e6                            (clamped to 0, 3 decimals)
#   first_pull_ms / first_pull_class / first_pull_peer are carried as a matched triple from whichever
#   machine had the smallest ABSOLUTE first pull — first_pull_ms is folded exactly like the columns
#   above (so it reads correctly against the merged first_seen_iso); class/peer are that same row's.
#   ext_announces / int_announces / n_pulls / ext_pulls / int_pulls are SUMMED across machines — every
#   machine that announced or pulled the block did so independently, so the fleet total is additive.
#   first_seen_iso (output) = ISO of base_ns; slot/hash are read off the base (earliest) row.
#
# Output rows are sorted by (slot, hash) for a deterministic, diff-friendly CSV. Columns are read BY
# NAME (csv.DictReader), never by position, so an older relay build whose CSV is missing the two
# newest columns (ext_announce_ms/int_announce_ms — added after those machines' images were built)
# degrades gracefully: the absent columns are simply treated as blank for that machine's rows, never a
# hard failure. Pure stdlib (csv, datetime, calendar) — no 3rd-party dependency.
#
# USAGE:
#   python3 scripts/relay-diffusion-merge.py [--out OUT.csv] IN1.csv [IN2.csv ...]
#   python3 scripts/relay-diffusion-merge.py --out merged.csv '/tmp/relay-pull/*/relay-diffusion-preview.csv'
#     (an argument containing *, ?, or [ is expanded as a glob; a bare path is used literally so the
#     caller can pass exact filenames without relying on shell globbing having already happened)
#   Omitting --out writes the merged CSV to stdout.
#
# SELF-TEST: scripts/test/relay-diffusion-merge-test.sh (hand-computed synthetic fixtures, run offline;
# see that script's header for the exact command).
#
# Run inside the nix dev shell for a pinned interpreter (`nix develop -c python3 scripts/relay-diffusion-merge.py …`),
# though any python3 ≥ 3.8 on PATH works since this file has no external dependencies.

import argparse
import calendar
import csv
import datetime
import glob
import re
import sys
from pathlib import Path

# The canonical 16-column header, in the exact order every relay-diffusion-<net>.csv (and this
# script's merged output) carries it. Never reorder — forge-plots.R and downstream tooling read by
# name, but keeping column order stable keeps hand-diffing / hexdumps meaningful.
HEADER = [
    "first_seen_iso", "slot", "hash", "announce_ms", "ext_announces", "int_announces",
    "n_pulls", "ext_pulls", "int_pulls", "first_pull_ms", "first_pull_class", "first_pull_peer",
    "ext_first_pull_ms", "int_first_pull_ms", "ext_announce_ms", "int_announce_ms",
]

# Relative-ms columns folded via "min absolute time across machines, then re-based to the fleet's
# first sighting". first_pull_ms is handled alongside these (same fold), but separately from this
# list because it also carries the first_pull_class/first_pull_peer sidecar fields from the same row.
TS_COLS = ["announce_ms", "ext_first_pull_ms", "int_first_pull_ms", "ext_announce_ms", "int_announce_ms"]

# Per-block counters that are additive across machines (each machine independently announces/pulls).
COUNT_COLS = ["ext_announces", "int_announces", "n_pulls", "ext_pulls", "int_pulls"]

# first_seen_iso format: "YYYY-MM-DDTHH:MM:SS[.ffffff]Z" — ISO-8601 UTC, microsecond fraction, a
# trailing literal Z (never a numeric offset). The fraction is optional in the parser (defensive; real
# relay CSVs always emit six digits) but always emitted as exactly six digits on output.
_TS_RE = re.compile(r"^(\d{4})-(\d{2})-(\d{2})T(\d{2}):(\d{2}):(\d{2})(?:\.(\d+))?Z$")


def parse_iso_ns(ts: str) -> int:
    """Parse an ISO-8601 UTC timestamp into integer nanoseconds since the Unix epoch.

    Uses calendar.timegm (treats the broken-down time as UTC, no local-timezone/DST ambiguity) plus
    integer microsecond arithmetic throughout, so there is no floating-point precision loss — every
    relay-diffusion timestamp is microsecond-precision, and nanoseconds are the finest grain any of
    the *_ms offsets in this file can resolve to (three decimal places = one microsecond)."""
    m = _TS_RE.match(ts)
    if not m:
        raise ValueError(f"not an ISO-8601 UTC timestamp: {ts!r}")
    y, mo, d, h, mi, sec, frac = m.groups()
    epoch_s = calendar.timegm((int(y), int(mo), int(d), int(h), int(mi), int(sec), 0, 0, 0))
    micros = int((frac or "0").ljust(6, "0")[:6])
    return (epoch_s * 1_000_000 + micros) * 1000


def format_iso_ns(ns: int) -> str:
    """Inverse of parse_iso_ns: integer epoch-nanoseconds -> the same ISO-8601 UTC string format."""
    us = ns // 1000
    epoch_s, micros = divmod(us, 1_000_000)
    dt = datetime.datetime.fromtimestamp(epoch_s, tz=datetime.timezone.utc)
    return dt.strftime("%Y-%m-%dT%H:%M:%S") + ".%06dZ" % micros


def _num_or_none(raw: dict, col: str):
    """Read column `col` from a DictReader row as a float, or None if blank/absent/unparsable.

    Reading via dict.get (rather than raw[col]) is what makes a missing column — an older relay
    build's CSV that never had ext_announce_ms/int_announce_ms in its header — degrade to "blank"
    instead of a KeyError: DictReader simply never populates a key for a column its header lacks."""
    v = raw.get(col)
    if v is None:
        return None
    v = v.strip()
    if not v:
        return None
    try:
        return float(v)
    except ValueError:
        return None


def _fmt_ms(delta_ns: int) -> str:
    """Format a nanosecond delta as a 3-decimal millisecond string, floored at 0.

    base_ns is the fleet-wide minimum first_seen, and every folded event is >= its own machine's
    first_seen, so delta_ns is non-negative by construction; the clamp only absorbs a sub-nanosecond
    float-rounding artifact at the boundary (a folded event landing exactly on base_ns)."""
    val = delta_ns / 1_000_000.0
    if val < 0:
        val = 0.0
    return f"{val:.3f}"


def _slot_sort_key(slot: str):
    """Sort numerically when slot parses as an int (the normal case); fall back to the raw string so a
    malformed/blank slot never crashes the sort — it just sorts after every well-formed row."""
    try:
        return (0, int(slot))
    except (TypeError, ValueError):
        return (1, slot)


def merge_block(block_hash: str, rows: list) -> dict:
    """Merge every machine's row for ONE block hash into a single fleet-wide row (see module docstring
    for the algorithm). `rows` is a list of {"first_seen_ns": int, "raw": dict} — `raw` is the
    DictReader row as read from that machine's CSV."""
    base_ns = min(r["first_seen_ns"] for r in rows)
    # min() with a key is stable (returns the FIRST minimal element in iteration order), so ties break
    # deterministically on input order rather than dict/hash-iteration order.
    base_row = min(rows, key=lambda r: r["first_seen_ns"])

    out = {
        "first_seen_iso": format_iso_ns(base_ns),
        "slot": base_row["raw"].get("slot", "") or "",
        "hash": block_hash,
    }

    for col in TS_COLS:
        best_abs = None
        for r in rows:
            v = _num_or_none(r["raw"], col)
            if v is None:
                continue
            abs_ns = r["first_seen_ns"] + round(v * 1_000_000)
            if best_abs is None or abs_ns < best_abs:
                best_abs = abs_ns
        out[col] = _fmt_ms(best_abs - base_ns) if best_abs is not None else ""

    for col in COUNT_COLS:
        total = 0
        for r in rows:
            v = r["raw"].get(col)
            if v is None or not v.strip():
                continue
            try:
                total += int(float(v))
            except ValueError:
                pass  # a corrupt count field contributes 0 rather than aborting the whole merge
        out[col] = str(total)

    # first_pull_ms/class/peer: fold first_pull_ms exactly like the TS_COLS above (smallest absolute
    # time, re-based to base_ns), then take class/peer from THAT SAME winning row — they describe the
    # winning pull event, not an independent per-column fold.
    best_abs, best_row = None, None
    for r in rows:
        v = _num_or_none(r["raw"], "first_pull_ms")
        if v is None:
            continue
        abs_ns = r["first_seen_ns"] + round(v * 1_000_000)
        if best_abs is None or abs_ns < best_abs:
            best_abs, best_row = abs_ns, r
    if best_row is not None:
        out["first_pull_ms"] = _fmt_ms(best_abs - base_ns)
        out["first_pull_class"] = best_row["raw"].get("first_pull_class") or ""
        out["first_pull_peer"] = best_row["raw"].get("first_pull_peer") or ""
    else:
        out["first_pull_ms"] = ""
        out["first_pull_class"] = ""
        out["first_pull_peer"] = ""

    return out


def _expand_inputs(patterns: list) -> list:
    """Expand each CLI argument: a string containing shell-glob metacharacters (*, ?, [) is globbed
    with Python's glob module (so a caller can pass a QUOTED glob and let this script expand it,
    rather than relying on the invoking shell to have already done so); anything else is used as a
    literal path. A glob matching nothing is a warning, not a hard error — the overlay is optional."""
    paths = []
    for pat in patterns:
        if any(ch in pat for ch in "*?["):
            matched = sorted(glob.glob(pat))
            if not matched:
                print(f"relay-diffusion-merge: warning: glob matched no files: {pat}", file=sys.stderr)
            paths.extend(matched)
        else:
            paths.append(pat)
    return paths


def _read_rows(paths: list) -> dict:
    """Read every input CSV and group rows by block hash. Missing files, unreadable files, and files
    lacking the required hash/first_seen_iso columns are skipped with a stderr warning rather than
    aborting — one bad/absent machine must never sink the whole fleet merge."""
    rows_by_hash: dict = {}
    for p in paths:
        path = Path(p)
        if not path.is_file():
            print(f"relay-diffusion-merge: warning: skipping missing file: {p}", file=sys.stderr)
            continue
        with path.open(newline="") as f:
            reader = csv.DictReader(f)
            fields = reader.fieldnames or []
            if "hash" not in fields or "first_seen_iso" not in fields:
                print(f"relay-diffusion-merge: warning: skipping {p} — no hash/first_seen_iso column", file=sys.stderr)
                continue
            for raw in reader:
                h = (raw.get("hash") or "").strip()
                fs = (raw.get("first_seen_iso") or "").strip()
                if not h or not fs:
                    continue  # a malformed/partial trailing line — skip rather than crash the merge
                try:
                    fs_ns = parse_iso_ns(fs)
                except ValueError as e:
                    print(f"relay-diffusion-merge: warning: {p}: {e} — skipping row", file=sys.stderr)
                    continue
                rows_by_hash.setdefault(h, []).append({"first_seen_ns": fs_ns, "raw": raw})
    return rows_by_hash


def main(argv: list) -> int:
    ap = argparse.ArgumentParser(
        description="Merge per-machine relay-diffusion-<net>.csv files into one fleet-wide CSV.")
    ap.add_argument("inputs", nargs="+", help="input CSV paths, or quoted glob pattern(s)")
    ap.add_argument("--out", "-o", default=None, help="output path (default: stdout)")
    args = ap.parse_args(argv)

    paths = _expand_inputs(args.inputs)
    rows_by_hash = _read_rows(paths)

    out_rows = [merge_block(h, rows) for h, rows in rows_by_hash.items()]
    out_rows.sort(key=lambda r: (_slot_sort_key(r["slot"]), r["hash"]))

    out_f = open(args.out, "w", newline="") if args.out else sys.stdout
    try:
        # lineterminator="\n" — csv's default is "\r\n"; force LF so the output is byte-identical
        # across platforms and diff-friendly against hand-computed golden fixtures.
        w = csv.writer(out_f, lineterminator="\n")
        w.writerow(HEADER)
        for r in out_rows:
            w.writerow([r[c] for c in HEADER])
    finally:
        if args.out:
            out_f.close()
    return 0


if __name__ == "__main__":
    sys.exit(main(sys.argv[1:]))
