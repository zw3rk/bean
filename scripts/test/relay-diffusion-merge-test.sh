#!/usr/bin/env bash
# Copyright 2026 zw3rk pte. ltd.
# Copyright 2026 Moritz Angermann <moritz@zw3rk.com>
# SPDX-License-Identifier: Apache-2.0
#
# relay-diffusion-merge-test.sh — golden test for scripts/relay-diffusion-merge.py.
#
# Builds synthetic per-machine relay-diffusion-<net>.csv fixtures with HAND-COMPUTED merged values
# (the arithmetic is spelled out in the comments below, independent of the script under test), runs
# the real merge script over them, and asserts the output is BYTE-IDENTICAL to the hand-computed
# expectation. Fully offline (pure stdlib python3, no fly/nix/network needed).
#
# Covers, per the task spec:
#   (a) block h100 (slot 100), seen by ALL THREE machines A/B/C — machine B has the earliest
#       first_seen (⇒ the fleet base), machine C has the earliest EXTERNAL pull; asserts
#       base_ns == B's first_seen and merged ext_first_pull_ms == (C's absolute pull) - (B's
#       first_seen). Also exercises: a column only ONE machine reports (ext_announce_ms, from A
#       only), a column NO machine reports (int_announce_ms — must come out blank), and
#       first_pull_ms/class/peer selection when the winning machine (C) differs from the base
#       machine (B) — so first_pull_ms must be RE-BASED onto B's first_seen, not copied verbatim
#       from C's own CSV.
#   (b) block h200 (slot 200), seen by only TWO of the three machines (A, C — B never saw it).
#   (c) block h300 (slot 300), seen by machine A (current 16-column build) and machine "OLD" (an
#       older relay build whose CSV header is missing the two newest columns, ext_announce_ms and
#       int_announce_ms, entirely) — asserts the merge tolerates the narrower header (read-by-name,
#       not by position) and still folds the columns A *does* report.
#
# Run directly:  bash scripts/test/relay-diffusion-merge-test.sh
# Via nix (matches this repo's other script tests): nix develop -c bash scripts/test/relay-diffusion-merge-test.sh
set -euo pipefail

repo_root="$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)"
script="$repo_root/scripts/relay-diffusion-merge.py"
tmp="$(mktemp -d)"
trap 'rm -rf "$tmp"' EXIT

fail() { echo "relay-diffusion-merge-test: FAIL — $1" >&2; exit 1; }

# ── build the fixtures + the hand-computed expectation via python's csv module ────────────────────
# Using csv.DictWriter (not hand-typed comma-separated lines) eliminates field-miscount transcription
# errors; the VALUES themselves are the hand-derived numbers documented inline — the encoding is
# mechanical. This mirrors exactly how relay-diffusion-merge.py itself reads/writes: by column name.
python3 - "$tmp" <<'PY'
import csv, sys

tmp = sys.argv[1]

HEADER = [
    "first_seen_iso", "slot", "hash", "announce_ms", "ext_announces", "int_announces",
    "n_pulls", "ext_pulls", "int_pulls", "first_pull_ms", "first_pull_class", "first_pull_peer",
    "ext_first_pull_ms", "int_first_pull_ms", "ext_announce_ms", "int_announce_ms",
]
# The two newest columns, absent from an OLDER relay build's CSV header (case c).
OLD_HEADER = HEADER[:-2]

def write(path, header, rows):
    with open(path, "w", newline="") as f:
        # lineterminator="\n": csv's 'excel' dialect defaults to "\r\n", but relay-diffusion-merge.py
        # writes "\n" (see its own lineterminator override) — match that so expected.csv is a true
        # byte-for-byte golden against the script's actual output, not merely a content match.
        w = csv.DictWriter(f, fieldnames=header, restval="", extrasaction="ignore", lineterminator="\n")
        w.writeheader()
        for r in rows:
            w.writerow(r)

# ── case (a): block h100 / slot 100 — seen by A, B, C ──────────────────────────────────────────
# first_seen_iso:  A=12:00:00.500000  B=12:00:00.100000 (EARLIEST -> fleet base)  C=12:00:00.300000
a_h100 = {
    "first_seen_iso": "2026-07-15T12:00:00.500000Z", "slot": "100", "hash": "h100",
    "announce_ms": "5.000",             # abs = .500000+.005 = .505000
    "ext_announces": "1", "int_announces": "3", "n_pulls": "2", "ext_pulls": "1", "int_pulls": "1",
    "first_pull_ms": "900.000", "first_pull_class": "ext", "first_pull_peer": "peerA",  # abs=12:00:01.400000
    "ext_first_pull_ms": "200.000",     # abs = .500000+.200 = .700000
    "int_first_pull_ms": "",            # A never saw an internal pull
    "ext_announce_ms": "10.000",        # abs = .500000+.010 = .510000  (only A reports this column)
    "int_announce_ms": "",              # NO machine reports this column -> must merge to blank
}
b_h100 = {
    "first_seen_iso": "2026-07-15T12:00:00.100000Z", "slot": "100", "hash": "h100",  # <- fleet base
    "announce_ms": "2.000",             # abs = .100000+.002 = .102000  <- MIN across A/B/C -> wins
    "ext_announces": "2", "int_announces": "1", "n_pulls": "1", "ext_pulls": "0", "int_pulls": "1",
    "first_pull_ms": "250.000", "first_pull_class": "int", "first_pull_peer": "peerB",  # abs=12:00:00.350000
    "ext_first_pull_ms": "",            # B never saw an external pull
    "int_first_pull_ms": "30.000",      # abs = .100000+.030 = .130000  (only B reports this column)
    "ext_announce_ms": "", "int_announce_ms": "",
}
c_h100 = {
    "first_seen_iso": "2026-07-15T12:00:00.300000Z", "slot": "100", "hash": "h100",
    "announce_ms": "8.000",             # abs = .300000+.008 = .308000
    "ext_announces": "1", "int_announces": "2", "n_pulls": "1", "ext_pulls": "1", "int_pulls": "0",
    "first_pull_ms": "20.000", "first_pull_class": "ext", "first_pull_peer": "peerC",  # abs=12:00:00.320000 <- MIN of A/B/C's first_pull -> C wins
    "ext_first_pull_ms": "20.000",      # abs = .300000+.020 = .320000  <- MIN of A/C (B blank) -> C wins
    "int_first_pull_ms": "", "ext_announce_ms": "", "int_announce_ms": "",
}

# ── case (b): block h200 / slot 200 — seen by A and C only (B never observed it) ───────────────
a_h200 = {
    "first_seen_iso": "2026-07-15T12:05:00.000000Z", "slot": "200", "hash": "h200",  # <- earlier -> fleet base
    "announce_ms": "5.000",             # abs = 12:05:00.005000  <- MIN of A/C -> wins
    "ext_announces": "1", "int_announces": "0", "n_pulls": "1", "ext_pulls": "1", "int_pulls": "0",
    "first_pull_ms": "50.000", "first_pull_class": "ext", "first_pull_peer": "peerA2",  # abs=12:05:00.050000 (C has none -> A wins by default)
    "ext_first_pull_ms": "", "int_first_pull_ms": "", "ext_announce_ms": "", "int_announce_ms": "",
}
c_h200 = {
    "first_seen_iso": "2026-07-15T12:05:00.400000Z", "slot": "200", "hash": "h200",
    "announce_ms": "3.000",             # abs = 12:05:00.403000 (later than A's .005000)
    "ext_announces": "0", "int_announces": "1", "n_pulls": "0", "ext_pulls": "0", "int_pulls": "0",
    "first_pull_ms": "", "first_pull_class": "", "first_pull_peer": "",
    "ext_first_pull_ms": "10.000",      # abs = .400000+.010 = .410000  (only C reports this column)
    "int_first_pull_ms": "", "ext_announce_ms": "", "int_announce_ms": "",
}

# ── case (c): block h300 / slot 300 — machine A (full 16-col) + OLD (14-col, no *_announce_ms) ──
a_h300 = {
    "first_seen_iso": "2026-07-15T12:10:00.000000Z", "slot": "300", "hash": "h300",  # <- earlier -> fleet base
    "announce_ms": "4.000",             # abs = 12:10:00.004000  <- MIN of A/OLD -> wins
    "ext_announces": "1", "int_announces": "1", "n_pulls": "0", "ext_pulls": "0", "int_pulls": "0",
    "first_pull_ms": "", "first_pull_class": "", "first_pull_peer": "",   # A never pulled -> OLD wins by default
    "ext_first_pull_ms": "", "int_first_pull_ms": "",
    "ext_announce_ms": "8.000",         # abs = .000000+.008 = .008000  (OLD's header lacks this column entirely)
    "int_announce_ms": "6.000",         # abs = .000000+.006 = .006000  (ditto)
}
old_h300 = {
    "first_seen_iso": "2026-07-15T12:10:00.100000Z", "slot": "300", "hash": "h300",
    "announce_ms": "1.000",             # abs = .100000+.001 = .101000 (later than A's .004000)
    "ext_announces": "0", "int_announces": "0", "n_pulls": "1", "ext_pulls": "0", "int_pulls": "1",
    "first_pull_ms": "15.000", "first_pull_class": "int", "first_pull_peer": "peerOLD",  # abs=12:10:00.115000 <- only pull -> OLD wins
    "ext_first_pull_ms": "",
    "int_first_pull_ms": "15.000",      # abs = .100000+.015 = .115000  (only OLD reports this column)
    # ext_announce_ms / int_announce_ms: OMITTED — OLD_HEADER has no such columns at all.
}

write(f"{tmp}/machine_a.csv",   HEADER,     [a_h100, a_h200, a_h300])
write(f"{tmp}/machine_b.csv",   HEADER,     [b_h100])
write(f"{tmp}/machine_c.csv",   HEADER,     [c_h100, c_h200])
write(f"{tmp}/machine_old.csv", OLD_HEADER, [old_h300])

# ── the hand-computed fleet-merged expectation (see the per-field arithmetic in the comments above) ─
expected = [
    {   # h100: base=B(.100000Z); announce=B's .002(abs .102000, earliest); ext_first_pull=C's .020
        # (abs .320000, earliest) rebased to B -> .320000-.100000=.220000s=220.000ms; int_first_pull=
        # B's own .030 (only reporter, B is also base -> unchanged); ext_announce_ms=A's .010 rebased
        # -> .510000-.100000=.410000s=410.000ms (only reporter); int_announce_ms=blank (nobody reports
        # it); first_pull: C's abs .320000 is the fleet minimum (beats A's .500000+.900000=1.400000 and
        # B's .100000+.250000=.350000) -> rebased .320000-.100000=220.000ms, class/peer=C's.
        "first_seen_iso": "2026-07-15T12:00:00.100000Z", "slot": "100", "hash": "h100",
        "announce_ms": "2.000",
        "ext_announces": "4", "int_announces": "6", "n_pulls": "4", "ext_pulls": "2", "int_pulls": "2",
        "first_pull_ms": "220.000", "first_pull_class": "ext", "first_pull_peer": "peerC",
        "ext_first_pull_ms": "220.000", "int_first_pull_ms": "30.000",
        "ext_announce_ms": "410.000", "int_announce_ms": "",
    },
    {   # h200: base=A(12:05:00.000000Z); announce=A's .005 (earliest, A is base -> unchanged);
        # ext_first_pull=C's .010 rebased -> (.400000+.010000)-.000000=.410000s=410.000ms (only
        # reporter); int_first_pull/ext_announce/int_announce: nobody reports -> blank; first_pull:
        # only A reports (50.000, A is base -> unchanged), class/peer=A's.
        "first_seen_iso": "2026-07-15T12:05:00.000000Z", "slot": "200", "hash": "h200",
        "announce_ms": "5.000",
        "ext_announces": "1", "int_announces": "1", "n_pulls": "1", "ext_pulls": "1", "int_pulls": "0",
        "first_pull_ms": "50.000", "first_pull_class": "ext", "first_pull_peer": "peerA2",
        "ext_first_pull_ms": "410.000", "int_first_pull_ms": "", "ext_announce_ms": "", "int_announce_ms": "",
    },
    {   # h300: base=A(12:10:00.000000Z); announce=A's .004 (earliest, base -> unchanged); ext_first_pull:
        # nobody reports -> blank; int_first_pull=OLD's .015 rebased -> (.100000+.015000)-.000000=
        # .115000s=115.000ms (only reporter, its column IS present in OLD's header); ext_announce_ms=
        # A's .008 (only reporter, OLD's header lacks the column) -> unchanged 8.000; int_announce_ms=
        # A's .006 (ditto) -> unchanged 6.000; first_pull: only OLD reports (abs .100000+.015000=
        # .115000) -> rebased 115.000ms, class/peer=OLD's.
        "first_seen_iso": "2026-07-15T12:10:00.000000Z", "slot": "300", "hash": "h300",
        "announce_ms": "4.000",
        "ext_announces": "1", "int_announces": "1", "n_pulls": "1", "ext_pulls": "0", "int_pulls": "1",
        "first_pull_ms": "115.000", "first_pull_class": "int", "first_pull_peer": "peerOLD",
        "ext_first_pull_ms": "", "int_first_pull_ms": "115.000",
        "ext_announce_ms": "8.000", "int_announce_ms": "6.000",
    },
]
write(f"{tmp}/expected.csv", HEADER, expected)
PY

# ── run the real merge script over the four fixtures, explicit paths ───────────────────────────────
python3 "$script" \
  "$tmp/machine_a.csv" "$tmp/machine_b.csv" "$tmp/machine_c.csv" "$tmp/machine_old.csv" \
  --out "$tmp/actual.csv" \
  || fail "relay-diffusion-merge.py exited non-zero on the explicit-path run"

diff -u "$tmp/expected.csv" "$tmp/actual.csv" >"$tmp/diff.out" 2>&1 \
  || fail "merged CSV does not byte-match the hand-computed expectation:
$(cat "$tmp/diff.out")"

# ── same fixtures via a GLOB argument — must produce the byte-identical merge (order-independent,
# since output is sorted by slot/hash regardless of which order the shell/glob happened to list the
# input files in). Exercises the _expand_inputs() glob path (a quoted pattern, expanded IN Python —
# not pre-expanded by this test's own shell, since the pattern is single-quoted below).
python3 "$script" "$tmp"'/machine_*.csv' --out "$tmp/actual-glob.csv" \
  || fail "relay-diffusion-merge.py exited non-zero on the glob run"
diff -u "$tmp/expected.csv" "$tmp/actual-glob.csv" >"$tmp/diff-glob.out" 2>&1 \
  || fail "glob-expanded merge does not byte-match the explicit-path merge:
$(cat "$tmp/diff-glob.out")"

# ── a missing input file must warn, not crash (the overlay is optional; regen-forge-pdfs.sh relies on
# a best-effort merge that never hard-fails the forge PDF render over an absent/unreachable machine) ─
python3 "$script" "$tmp/machine_a.csv" "$tmp/does-not-exist.csv" --out "$tmp/actual-missing.csv" \
  2>"$tmp/stderr-missing.out" \
  || fail "relay-diffusion-merge.py exited non-zero when one input file was missing"
grep -q "skipping missing file" "$tmp/stderr-missing.out" \
  || fail "no warning emitted for a missing input file"
[ -s "$tmp/actual-missing.csv" ] || fail "missing-file run produced no output at all"

echo "relay-diffusion-merge-test: PASS"
