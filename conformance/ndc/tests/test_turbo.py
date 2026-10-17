# Copyright 2026 zw3rk pte. ltd.; Copyright 2026 Moritz Angermann <moritz@zw3rk.com>
# Licensed under the Apache License, Version 2.0 (NOTICE).
"""Self-test of the report layout turbo.sh collects (stdlib only).

    python3 -m unittest discover -s conformance/ndc/tests          (from the repository root)

turbo.sh runs against a throw-away copy of itself and lib.sh with NDC_SKIP_GRADLE=1 and fabricated
Gradle output: it must put the two reports (and nothing else) in OUT_DIR, the diagnostics in
OUT_DIR/../ndc-details/, and refuse reports and diagnostics that come from different runs.
"""
import json
import os
import shutil
import subprocess
import tempfile
import time
import unittest

HERE = os.path.dirname(os.path.abspath(__file__))
NDC = os.path.dirname(HERE)
STAMP = "2026-10-17T10:00:00Z"
IDS = ["%064X-v1.flat" % i for i in range(10000)]


def report(stamp):
    return {"schema_version": "1", "scenario": "uplc-turbo", "generated_at": stamp,
            "implementation": {"name": "cardano-bean", "language": "Java"},
            "benchmarks": [{"bench": i} for i in IDS]}


def write_json(path, doc):
    os.makedirs(os.path.dirname(path), exist_ok=True)
    with open(path, "w") as f:
        json.dump(doc, f)


class TurboLayout(unittest.TestCase):
    def setUp(self):
        self.tmp = tempfile.TemporaryDirectory()
        self.root = self.tmp.name
        ndc = os.path.join(self.root, "conformance", "ndc")
        os.makedirs(ndc)
        past = time.time() - 3600
        for f in ("turbo.sh", "lib.sh"):
            shutil.copy(os.path.join(NDC, f), os.path.join(ndc, f))
            os.utime(os.path.join(ndc, f), (past, past))
        os.utime(ndc, (past, past))
        for d in ("plutus-uplc/src", "testkit/src", "buildSrc/src"):  # lib.sh's source-newer scan
            os.makedirs(os.path.join(self.root, d))
        subset = os.path.join(self.root, ".cache", "ndc", "turbo", "subset")
        os.makedirs(subset)
        with open(os.path.join(subset, "ids.tsv"), "w") as f:
            f.writelines("%s\t290\n" % i for i in IDS)
        self.built = os.path.join(self.root, "plutus-uplc", "build", "reports")
        self.out = os.path.join(self.root, "out", "ndc")

    def tearDown(self):
        self.tmp.cleanup()

    def fabricate(self, diag_stamp=STAMP):
        """What `:plutus-uplc:ndcTurboReport` leaves behind: both reports, the diagnostics, the JUnit XML."""
        write_json(os.path.join(self.built, "ndc", "uplc-turbo.as-shipped.json"), report(STAMP))
        write_json(os.path.join(self.built, "ndc", "uplc-turbo.current-thread.json"), report(STAMP))
        write_json(os.path.join(self.built, "ndc-details", "uplc-turbo.diagnostics.json"),
                   {"generated_at": diag_stamp})
        xml = os.path.join(self.root, "plutus-uplc", "build", "test-results", "ndcTurboReport", "TEST-x.xml")
        os.makedirs(os.path.dirname(xml))
        with open(xml, "w") as f:
            f.write('<testsuite name="x" tests="1" skipped="0" failures="0" errors="0" time="1.0">\n</testsuite>\n')

    def run_turbo(self):
        e = dict(os.environ, NDC_SKIP_GRADLE="1")
        return subprocess.run(["bash", os.path.join(self.root, "conformance", "ndc", "turbo.sh"), self.out],
                              stdout=subprocess.PIPE, stderr=subprocess.STDOUT, text=True, env=e)

    def test_out_dir_holds_only_the_two_reports_and_diagnostics_go_beside_it(self):
        self.fabricate()
        # leftovers of earlier layouts must not survive in OUT_DIR
        for stale in ("uplc-turbo.json", "uplc-turbo.public-entries.json", "uplc-turbo.diagnostics.json"):
            write_json(os.path.join(self.out, stale), {})
        p = self.run_turbo()
        self.assertEqual(0, p.returncode, p.stdout)
        self.assertEqual(["uplc-turbo.as-shipped.json", "uplc-turbo.current-thread.json"],
                         sorted(os.listdir(self.out)))
        details = os.path.join(self.root, "out", "ndc-details")
        self.assertEqual(["uplc-turbo.diagnostics.json"], os.listdir(details))

    def test_diagnostics_from_another_run_are_refused(self):
        self.fabricate(diag_stamp="2026-10-16T10:00:00Z")
        p = self.run_turbo()
        self.assertNotEqual(0, p.returncode, p.stdout)
        self.assertIn("different runs", p.stdout)

    def test_missing_diagnostics_are_refused(self):
        self.fabricate()
        os.remove(os.path.join(self.built, "ndc-details", "uplc-turbo.diagnostics.json"))
        p = self.run_turbo()
        self.assertNotEqual(0, p.returncode, p.stdout)
        self.assertIn("no uplc-turbo.diagnostics.json", p.stdout)


if __name__ == "__main__":
    unittest.main()
