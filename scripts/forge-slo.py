#!/usr/bin/env python3
# Copyright 2026 zw3rk pte. ltd.; Copyright 2026 Moritz Angermann <moritz@zw3rk.com>
# Licensed under the Apache License, Version 2.0 (NOTICE).
"""Live forge SLO checker (make forge-slo).

Reads a forge-stage-detail-<net>.csv (one row per forged block; written by ProducerService) and,
optionally, the node log, and checks the forge latency SLOs over a window:

  1. slot-to-sent latency p90 (and optionally p50). Per forge this is the log's "wake Xms + work
     Yms = Zms after slot start" total when LOG is given and has the block, otherwise the sum of
     the CSV stage columns (vrf .. append; no wake time, so a lower bound).
  2. pre-build miss rate: rows whose prebuilt is not "hit", among rows where it is not "off".
  3. count of forges whose append_monitor_ms exceeds a bound (the chain-monitor stall).
  4. count of forges with prebuilt=off (must be 0 while the profile expects pre-build).

Exit status: 0 all checks pass, 1 an SLO is violated, 2 no usable data / bad usage. Standard
library only. Older CSVs with fewer columns are accepted; a check whose column is absent is
reported as n/a and does not fail.
"""

import argparse
import csv
import re
import sys
from datetime import datetime, timezone

# The header ProducerService writes today (FORGE_STAGE_DETAIL_HEADER). Used to name the columns of
# a row that is longer than its file's header (a file first written by an older binary and then
# appended to by a newer one).
CANONICAL = (
    "ts_iso,slot,block_no,pool,hash,vrf_cache_status,vrf_cache_hit,schedule_epoch,"
    "schedule_present,schedule_covers_slot,schedule_build_inflight,vrf_ms,kes_evolve_ms,"
    "forge_gate_ms,tip_read_ms,body_build_ms,body_hash_or_cert_ms,header_body_ms,"
    "kes_sign_ms,enc_ms,append_ms,block_bytes,tx_count,fullness_pct,prebuilt,"
    "append_backlog_ms,append_monitor_ms,append_locked_ms,append_commit_ms,append_gc_ms"
).split(",")

# Slot-time stages that sum to the work between the slot boundary and the block being sent
# (append_ms already contains the append_* sub-stages, so those are not added again).
STAGE_COLUMNS = (
    "vrf_ms,kes_evolve_ms,forge_gate_ms,tip_read_ms,body_build_ms,body_hash_or_cert_ms,"
    "header_body_ms,kes_sign_ms,enc_ms,append_ms"
).split(",")

LOG_RE = re.compile(
    r"forged block (\d+) at slot (\d+) \(wake (\d+)ms \+ work (\d+)ms = (\d+)ms after slot start\)"
)


def parse_ts(text):
    """An ISO-8601 timestamp (Z or offset; naive means UTC) as an aware datetime, or None."""
    try:
        t = datetime.fromisoformat(text.strip().replace("Z", "+00:00"))
    except ValueError:
        return None
    return t if t.tzinfo else t.replace(tzinfo=timezone.utc)


def read_csv(path, since=None):
    """Rows of the stage-detail CSV as dicts, from `since` (aware datetime) on."""
    rows = []
    with open(path, newline="", encoding="utf-8") as f:
        reader = csv.reader(f)
        header = None
        for rec in reader:
            if not rec:
                continue
            if rec[0] == "ts_iso":  # the header, or one repeated by a re-created file
                header = rec
                continue
            if header is None:
                header = list(CANONICAL[: len(rec)])
            names = list(header)
            if len(rec) > len(names):
                names += CANONICAL[len(names) : len(rec)]
            row = dict(zip(names, rec))
            ts = parse_ts(row.get("ts_iso", ""))
            if since is not None and (ts is None or ts < since):
                continue
            rows.append(row)
    return rows


def read_log(path, wanted_slots):
    """{slot: total_ms} from `forged block N at slot S (wake .. + work .. = Zms ..)` lines.

    Streams the file (node logs reach many GB) and keeps only the slots in `wanted_slots`.
    """
    out = {}
    with open(path, errors="replace") as f:
        for line in f:
            if "forged block" not in line:
                continue
            m = LOG_RE.search(line)
            if m and int(m.group(2)) in wanted_slots:
                out[int(m.group(2))] = float(m.group(5))
    return out


def num(row, col):
    """A float column, or None when the column is absent or blank."""
    v = row.get(col)
    if v is None or v == "":
        return None
    try:
        return float(v)
    except ValueError:
        return None


def pct(values, q):
    """Nearest-rank percentile of a non-empty list."""
    s = sorted(values)
    rank = max(1, -(-len(s) * q // 100))  # ceil(len * q / 100)
    return s[int(rank) - 1]


def pb(row):
    """The prebuilt status of a row; a blank cell is a miss with the reason `blank`."""
    v = (row.get("prebuilt") or "").strip()
    return v if v else "miss(blank)"


def stage_sum(row):
    parts = [num(row, c) for c in STAGE_COLUMNS]
    present = [p for p in parts if p is not None]
    return sum(present) if present else None


def evaluate(rows, log_totals, args):
    """Return (lines, ok). `rows` is the window, `log_totals` {slot: ms} from the log."""
    lines = []
    ok = True

    # 1. slot-to-sent
    lat = []
    from_log = 0
    for r in rows:
        slot = int(r["slot"]) if r.get("slot", "").isdigit() else None
        if slot in log_totals:
            lat.append(log_totals[slot])
            from_log += 1
        else:
            s = stage_sum(r)
            if s is not None:
                lat.append(s)
    if lat:
        src = f"{from_log} from the log, {len(lat) - from_log} from stage columns"
        p50, p90, mx = pct(lat, 50), pct(lat, 90), max(lat)
        bad90 = p90 > args.p90_max
        bad50 = args.p50_max is not None and p50 > args.p50_max
        ok &= not (bad90 or bad50)
        lines.append(
            f"{'FAIL' if bad90 or bad50 else 'ok  '} slot-to-sent  p50 {p50:.1f} ms"
            f"{f' (max {args.p50_max:g})' if args.p50_max is not None else ''}"
            f"  p90 {p90:.1f} ms (max {args.p90_max:g})  max {mx:.1f} ms  [{src}]"
        )
    else:
        lines.append("n/a  slot-to-sent  no latency source in the window")

    # 2. pre-build miss rate (rows with prebuilt != off)
    if any("prebuilt" in r for r in rows):
        tracked = [r for r in rows if pb(r) != "off"]
        misses = [r for r in tracked if pb(r) != "hit"]
        if tracked:
            rate = len(misses) / len(tracked)
            bad = rate > args.miss_rate_max
            ok &= not bad
            reasons = {}
            for r in misses:
                k = pb(r)
                reasons[k] = reasons.get(k, 0) + 1
            why = ", ".join(f"{k} x{v}" for k, v in sorted(reasons.items())) or "none"
            lines.append(
                f"{'FAIL' if bad else 'ok  '} prebuild miss rate  {rate * 100:.1f}% "
                f"({len(misses)}/{len(tracked)}, max {args.miss_rate_max * 100:g}%)  misses: {why}"
            )
        else:
            lines.append("n/a  prebuild miss rate  every forge in the window has prebuilt=off")
    else:
        lines.append("n/a  prebuild miss rate  no prebuilt column (older CSV)")

    # 3. append monitor stalls
    mon = [num(r, "append_monitor_ms") for r in rows]
    mon = [m for m in mon if m is not None]
    if mon:
        over = [m for m in mon if m > args.monitor_ms]
        bad = len(over) > args.monitor_max
        ok &= not bad
        lines.append(
            f"{'FAIL' if bad else 'ok  '} append_monitor_ms > {args.monitor_ms:g}  "
            f"{len(over)} of {len(mon)} (max {args.monitor_max})"
            + (f"  worst {max(over):.1f} ms" if over else "")
        )
    else:
        lines.append("n/a  append_monitor_ms  no such column (older CSV)")

    # 4. prebuilt=off while pre-build is expected
    if args.expect_prebuild and any("prebuilt" in r for r in rows):
        off = [r for r in rows if pb(r) == "off"]
        bad = len(off) > 0
        ok &= not bad
        lines.append(
            f"{'FAIL' if bad else 'ok  '} prebuilt=off  {len(off)} of {len(rows)} "
            "(must be 0: the profile expects pre-build)"
        )
    elif not args.expect_prebuild:
        lines.append("n/a  prebuilt=off  not expected to be on (--no-expect-prebuild)")
    else:
        lines.append("n/a  prebuilt=off  no prebuilt column (older CSV)")
    return lines, ok


def build_parser():
    p = argparse.ArgumentParser(
        description="Check forge-stage-detail CSV (and node log) against the forge SLOs."
    )
    p.add_argument("--csv", required=True, help="forge-stage-detail-<net>.csv")
    p.add_argument("--log", help="node log with 'forged block N at slot S (wake ..)' lines")
    p.add_argument("--since", help="only forges at or after this ISO-8601 time (UTC if naive)")
    p.add_argument("--p90-max", type=float, default=150.0, help="slot-to-sent p90 bound, ms")
    p.add_argument("--p50-max", type=float, default=None, help="slot-to-sent p50 bound, ms")
    p.add_argument("--miss-rate-max", type=float, default=0.20, help="pre-build miss rate, 0..1")
    p.add_argument("--monitor-ms", type=float, default=100.0, help="append_monitor_ms bound")
    p.add_argument("--monitor-max", type=int, default=0, help="allowed forges above the bound")
    p.add_argument(
        "--no-expect-prebuild",
        dest="expect_prebuild",
        action="store_false",
        help="do not fail on prebuilt=off (profile without pre-build)",
    )
    return p


def main(argv=None):
    args = build_parser().parse_args(argv)
    since = None
    if args.since:
        since = parse_ts(args.since)
        if since is None:
            print(f"forge-slo: cannot parse --since {args.since!r}", file=sys.stderr)
            return 2
    try:
        rows = read_csv(args.csv, since)
        log_totals = {}
        if args.log and rows:
            wanted = {int(r["slot"]) for r in rows if r.get("slot", "").isdigit()}
            log_totals = read_log(args.log, wanted)
    except OSError as e:
        print(f"forge-slo: {e}", file=sys.stderr)
        return 2
    if not rows:
        print("forge-slo: no forges in the window", file=sys.stderr)
        return 2
    lines, ok = evaluate(rows, log_totals, args)
    first, last = rows[0].get("ts_iso", "?"), rows[-1].get("ts_iso", "?")
    print(f"forge-slo: {len(rows)} forges, {first} .. {last}")
    for line in lines:
        print("  " + line)
    # A failed check wins. A pass needs evidence: with no latency source, or every check n/a,
    # nothing could be judged.
    if ok and (lines[0].startswith("n/a") or all(line.startswith("n/a") for line in lines)):
        print("forge-slo: no usable data (no latency source, or every check n/a)")
        return 2
    print("forge-slo: " + ("PASS" if ok else "FAIL"))
    return 0 if ok else 1


if __name__ == "__main__":
    sys.exit(main())
