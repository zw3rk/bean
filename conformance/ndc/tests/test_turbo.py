# Copyright 2026 zw3rk pte. ltd.; Copyright 2026 Moritz Angermann <moritz@zw3rk.com>
# Licensed under the Apache License, Version 2.0 (NOTICE).
"""Self-test of the report layout turbo.sh collects (stdlib only).

    python3 -m unittest discover -s conformance/ndc/tests          (from the repository root)

turbo.sh runs against a throw-away copy of itself and the integrated lib.sh, provenance.py,
validate.py and turbo_subset.py, with fabricated Gradle output (NDC_SKIP_GRADLE=1) or a Gradle stub:
it must put the two reports (and nothing else) in OUT_DIR, the diagnostics in OUT_DIR/../ndc-details/,
write a provenance sidecar for BOTH bases there, refuse reports and diagnostics that come from
different runs, and leave other files of ndc-details (the probe) alone when it cleans before a run.
"""
import json
import os
import shutil
import io
import subprocess
import tarfile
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
        for f in ("turbo.sh", "lib.sh", "provenance.py", "validate.py", "turbo_subset.py"):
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

    def fabricate(self, diag_stamp=STAMP, build=None):
        """What `:plutus-uplc:ndcTurboReport` leaves behind: both reports, the diagnostics, the JUnit XML."""
        build = build or os.path.join(self.root, "plutus-uplc", "build")
        write_json(os.path.join(build, "reports", "ndc", "uplc-turbo.as-shipped.json"), report(STAMP))
        write_json(os.path.join(build, "reports", "ndc", "uplc-turbo.current-thread.json"), report(STAMP))
        write_json(os.path.join(build, "reports", "ndc-details", "uplc-turbo.diagnostics.json"),
                   {"generated_at": diag_stamp})
        xml = os.path.join(build, "test-results", "ndcTurboReport", "TEST-x.xml")
        os.makedirs(os.path.dirname(xml))
        with open(xml, "w") as f:
            f.write('<testsuite name="x" tests="1" skipped="0" failures="0" errors="0" time="1.0">\n</testsuite>\n')

    @staticmethod
    def read_json(path):
        with open(path) as f:
            return json.load(f)

    def sidecar(self, name):
        with open(os.path.join(self.root, "out", "ndc-details", name + ".provenance.json")) as f:
            return json.load(f)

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
        # the diagnostics and one provenance sidecar per basis; the sidecars are not in OUT_DIR
        self.assertEqual(["uplc-turbo.as-shipped.provenance.json", "uplc-turbo.current-thread.provenance.json",
                          "uplc-turbo.diagnostics.json"], sorted(os.listdir(details)))
        for basis in ("as-shipped", "current-thread"):
            sc = self.sidecar("uplc-turbo." + basis)
            self.assertEqual("uplc-turbo.%s.json" % basis, sc["report"])
            self.assertEqual(STAMP, sc["generated_at"])
            self.assertEqual(":plutus-uplc:ndcTurboReport", sc["gradle_task"])
            self.assertEqual("inferred-at-collection", sc["binding"])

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

    # -- a real (stubbed) Gradle run: the pre-run cleaning and the observed binding ----------------

    GRADLE_STUB = """#!/usr/bin/env bash
set -eu
cp -R "$STUB_PAYLOAD/." "$PWD/plutus-uplc/build/"
"""

    def run_turbo_with_gradle(self):
        """turbo.sh without NDC_SKIP_GRADLE: a fake corpus, a zstd stand-in and a Gradle stub that copies a payload."""
        cache = os.path.join(self.root, ".cache", "ndc")
        shutil.rmtree(os.path.join(cache, "turbo", "subset"))  # the real extraction runs from the fake corpus
        ref = os.path.join(cache, "pragma", "scenarios", "uplc-turbo", "preview", "cardano-node.json.zst")
        write_json(ref, report(STAMP))  # not compressed: the zstd stand-in below just prints it
        tarball = os.path.join(cache, "turbo", "turbo.tar.xz")
        with tarfile.open(tarball, "w:xz") as tar:
            for i in IDS:
                info = tarfile.TarInfo("corpus/123/" + i)
                info.size = 2
                tar.addfile(info, io.BytesIO(b"x\n"))
        with open(os.path.join(cache, "turbo", ".verified-sha256"), "w") as f:
            f.write("0" * 64 + "\n")
        bindir = os.path.join(self.root, "bin")
        os.makedirs(bindir)
        zstd = os.path.join(bindir, "zstd")
        with open(zstd, "w") as f:
            f.write('#!/bin/sh\ncat "$2"\n')
        stub = os.path.join(self.root, "gradle-stub.sh")
        with open(stub, "w") as f:
            f.write(self.GRADLE_STUB)
        for x in (zstd, stub):
            os.chmod(x, 0o755)
        payload = os.path.join(self.root, "payload")
        self.fabricate(build=payload)
        e = dict(os.environ, GRADLE=stub, STUB_PAYLOAD=payload, PATH=bindir + os.pathsep + os.environ["PATH"])
        e.pop("NDC_SKIP_GRADLE", None)
        return subprocess.run(["bash", os.path.join(self.root, "conformance", "ndc", "turbo.sh"), self.out],
                              stdout=subprocess.PIPE, stderr=subprocess.STDOUT, text=True, env=e)

    def test_a_real_run_keeps_the_probe_and_removes_only_its_own_stale_outputs(self):
        details = os.path.join(self.built, "ndc-details")
        write_json(os.path.join(details, "uplc-turbo.probe.json"), {"probe": True})
        write_json(os.path.join(self.built, "ndc", "uplc-turbo.stale-basis.json"), {})
        p = self.run_turbo_with_gradle()
        self.assertEqual(0, p.returncode, p.stdout)
        self.assertEqual({"probe": True}, self.read_json(os.path.join(details, "uplc-turbo.probe.json")))
        self.assertFalse(os.path.exists(os.path.join(self.built, "ndc", "uplc-turbo.stale-basis.json")))
        self.assertEqual(["uplc-turbo.as-shipped.json", "uplc-turbo.current-thread.json"],
                         sorted(os.listdir(self.out)))
        for basis in ("as-shipped", "current-thread"):
            self.assertEqual("observed", self.sidecar("uplc-turbo." + basis)["binding"])


if __name__ == "__main__":
    unittest.main()
