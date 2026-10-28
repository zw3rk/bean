# Copyright 2026 zw3rk pte. ltd.; Copyright 2026 Moritz Angermann <moritz@zw3rk.com>
# Licensed under the Apache License, Version 2.0 (NOTICE).
"""Tests for scripts/forge-slo.py. Run: make forge-slo-test
(or: cd scripts && python3 -I -m unittest discover -s test -p 'forge_slo_test.py')."""

import contextlib
import importlib.util
import io
import os
import tempfile
import unittest

HERE = os.path.dirname(os.path.abspath(__file__))
FIX = os.path.join(HERE, "forge-slo-fixtures")
_spec = importlib.util.spec_from_file_location(
    "forge_slo", os.path.join(HERE, os.pardir, "forge-slo.py")
)
slo = importlib.util.module_from_spec(_spec)
_spec.loader.exec_module(slo)


def run(*argv):
    """Run main(); return (exit code, stdout, stderr)."""
    out, err = io.StringIO(), io.StringIO()
    with contextlib.redirect_stdout(out), contextlib.redirect_stderr(err):
        code = slo.main(list(argv))
    return code, out.getvalue(), err.getvalue()


def fx(name):
    return os.path.join(FIX, name)


class ForgeSloTest(unittest.TestCase):
    def test_healthy_window_passes(self):
        code, out, _ = run("--csv", fx("good-30col.csv"))
        self.assertEqual(code, 0, out)
        self.assertIn("forge-slo: PASS", out)
        self.assertIn("10 forges", out)

    def test_bad_window_fails_every_check(self):
        code, out, _ = run("--csv", fx("bad-30col.csv"))
        self.assertEqual(code, 1, out)
        self.assertIn("FAIL slot-to-sent", out)
        self.assertIn("FAIL prebuild miss rate", out)
        self.assertIn("FAIL append_monitor_ms > 100  3 of 10", out)
        self.assertIn("FAIL prebuilt=off  1 of 10", out)
        # the miss reasons are named
        self.assertIn("miss(mempool) x5", out)
        self.assertIn("miss(tip) x2", out)

    def test_old_25_column_file_is_accepted_with_na_for_missing_columns(self):
        code, out, _ = run("--csv", fx("old-25col.csv"))
        self.assertEqual(code, 0, out)
        self.assertIn("n/a  append_monitor_ms", out)
        self.assertIn("6 forges", out)

    def test_log_total_overrides_stage_sum(self):
        # The stage columns of the healthy file are ~20 ms; the log says slot 1000 took 200 ms.
        code, out, _ = run("--csv", fx("good-30col.csv"), "--log", fx("node-log.txt"), "--p90-max", "30")
        self.assertEqual(code, 1, out)
        self.assertIn("10 from the log, 0 from stage columns", out)
        code, out, _ = run("--csv", fx("good-30col.csv"), "--log", fx("node-log.txt"), "--p90-max", "60")
        self.assertEqual(code, 0, out)

    def test_since_narrows_the_window(self):
        code, out, _ = run("--csv", fx("bad-30col.csv"), "--since", "2026-10-28T10:05:00Z")
        self.assertIn("5 forges", out)
        # rows 5..9: one prebuilt=off remains (row 5), the 150 ms monitor stall at 7 too
        self.assertEqual(code, 1, out)
        code, out, _ = run("--csv", fx("bad-30col.csv"), "--since", "2026-10-28T10:08:00Z")
        self.assertIn("2 forges", out)

    def test_thresholds_are_overridable(self):
        code, out, _ = run(
            "--csv", fx("bad-30col.csv"),
            "--p90-max", "1000", "--miss-rate-max", "1", "--monitor-max", "10",
            "--no-expect-prebuild",
        )
        self.assertEqual(code, 0, out)
        code, out, _ = run("--csv", fx("good-30col.csv"), "--p50-max", "1")
        self.assertEqual(code, 1, out)

    def test_empty_window_and_missing_file_exit_2(self):
        code, _, err = run("--csv", fx("good-30col.csv"), "--since", "2027-01-01T00:00:00Z")
        self.assertEqual(code, 2)
        self.assertIn("no forges", err)
        code, _, _ = run("--csv", fx("nope.csv"))
        self.assertEqual(code, 2)

    def test_row_longer_than_its_header_uses_canonical_names(self):
        # A file first written by an older binary (25-column header) then appended to by a newer one.
        with open(fx("old-25col.csv")) as f:
            header = f.readline()
        tail = ("2026-10-28T11:00:00Z,2000,900,pool,abc,HIT,true,12,true,true,false,"
                "1,1,1,1,5,1,1,1,1,10,9,3,1.0,miss(tip),0,500.000,0,0,0\n")
        with tempfile.NamedTemporaryFile("w", suffix=".csv", delete=False) as t:
            t.write(header + tail)
        try:
            code, out, _ = run("--csv", t.name)
        finally:
            os.unlink(t.name)
        self.assertEqual(code, 1, out)
        self.assertIn("append_monitor_ms > 100  1 of 1", out)

    def _tmp(self, text):
        t = tempfile.NamedTemporaryFile("w", suffix=".csv", delete=False)
        t.write(text)
        t.close()
        self.addCleanup(os.unlink, t.name)
        return t.name

    def test_unrelated_csv_is_no_usable_data_not_a_pass(self):
        code, out, err = run("--csv", self._tmp("a,b,c\n1,2,3\n"))
        self.assertEqual(code, 2, out + err)
        self.assertIn("no usable data", out)
        self.assertNotIn("PASS", out)

    def test_blank_stage_columns_are_no_usable_data(self):
        # A file with no prebuilt/monitor columns whose stage columns are all blank: nothing to judge.
        with open(fx("good-30col.csv")) as f:
            header = f.readline().strip().split(",")[: slo.CANONICAL.index("append_ms") + 1]
            first = f.readline().strip().split(",")[: len(header)]
        for c in slo.STAGE_COLUMNS:
            first[header.index(c)] = ""
        code, out, err = run("--csv", self._tmp(",".join(header) + "\n" + ",".join(first) + "\n"))
        self.assertEqual(code, 2, out + err)
        self.assertIn("no usable data", out)
        self.assertNotIn("PASS", out)

    def test_a_failed_check_wins_over_no_data(self):
        # No latency source (stage columns blank) but 150 ms monitor stall: FAIL (1), not 2.
        with open(fx("good-30col.csv")) as f:
            header = f.readline().strip().split(",")
            first = f.readline().strip().split(",")
        for c in slo.STAGE_COLUMNS:
            first[header.index(c)] = ""
        first[header.index("append_monitor_ms")] = "150"
        code, out, _ = run("--csv", self._tmp(",".join(header) + "\n" + ",".join(first) + "\n"))
        self.assertEqual(code, 1, out)
        self.assertIn("n/a  slot-to-sent", out)
        self.assertIn("forge-slo: FAIL", out)

    def test_blank_prebuilt_is_a_named_miss(self):
        with open(fx("good-30col.csv")) as f:
            header = f.readline().strip().split(",")
            first = f.readline().strip().split(",")
        first[header.index("prebuilt")] = ""
        code, out, _ = run("--csv", self._tmp(",".join(header) + "\n" + ",".join(first) + "\n"))
        self.assertEqual(code, 1, out)
        self.assertIn("miss(blank) x1", out)

    def test_percentile_nearest_rank(self):
        self.assertEqual(slo.pct([1, 2, 3, 4, 5, 6, 7, 8, 9, 10], 90), 9)
        self.assertEqual(slo.pct([1, 2, 3, 4, 5, 6, 7, 8, 9, 10], 50), 5)
        self.assertEqual(slo.pct([7], 90), 7)


if __name__ == "__main__":
    unittest.main()
