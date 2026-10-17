# Copyright 2026 zw3rk pte. ltd.; Copyright 2026 Moritz Angermann <moritz@zw3rk.com>
# Licensed under the Apache License, Version 2.0 (NOTICE).
"""Self-test of lib.sh's ndc_run_report, provenance.py and turbo_subset.py (stdlib only).

    python3 -m unittest discover -s conformance/ndc/tests          (from the repository root)

ndc_run_report runs against a throw-away git repository whose path contains a space, with a fake
GRADLE stub script in place of Gradle (the stub writes JUnit XML and a report the way the real task
does, as the scenario in STUB_MODE says). Nothing outside the temporary directory is written.
"""
import json
import os
import shutil
import subprocess
import sys
import tarfile
import tempfile
import time
import unittest

HERE = os.path.dirname(os.path.abspath(__file__))
NDC = os.path.dirname(HERE)
sys.path.insert(0, NDC)
import provenance  # noqa: E402

MODULE, TASK, ID = "mod", "ndcFakeReport", "fake-scenario"
GENERATED = "2026-10-17T12:00:00Z"

# The Gradle stand-in. cwd is the repository; the last argument is ":MODULE:TASK". STUB_MODE picks
# what the "run" does. It writes the report first and the XML after it, like the real tests.
STUB = r"""#!/usr/bin/env bash
set -eu
spec=${@: -1}; mod=${spec#:}; mod=${mod%%:*}; task=${spec##*:}
res=$PWD/$mod/build/test-results/$task
rep=$PWD/$mod/build/reports/ndc
mkdir -p "$res" "$rep"
id=${STUB_ID:-fake-scenario}
mode=${STUB_MODE:-ok}
[ "$mode" != fail ] || { echo "stub: BUILD FAILED" >&2; exit 1; }
[ "$mode" != noreport ] || rm -f "$rep/$id.json"
if [ "$mode" != noreport ]; then
  printf '{"scenario":"%s","generated_at":"%s"}\n' "$id" "${STUB_GENERATED:-2026-10-17T12:00:00Z}" > "$rep/$id.json"
fi
if [ -n "${STUB_SIBLINGS:-}" ]; then
  for pair in $STUB_SIBLINGS; do   # name=generated_at
    printf '{"scenario":"x","generated_at":"%s"}\n' "${pair#*=}" > "$rep/${pair%%=*}"
  done
fi
tests=3 failures=0 errors=0 skipped=0
case $mode in
  failures) failures=1 ;;
  errors) errors=2 ;;
  zero) tests=0 ;;
  allskipped) skipped=3 ;;
  someskipped) skipped=2 ;;
esac
printf '<?xml version="1.0"?>\n<testsuite name="x.Y" tests="%s" skipped="%s" failures="%s" errors="%s" timestamp="t" time="0.5">\n</testsuite>\n' \
  "$tests" "$skipped" "$failures" "$errors" > "$res/TEST-x.Y.xml"
[ "${STUB_CLEAN:-}" = "" ] || rm -f "$PWD/$STUB_CLEAN"
"""


def git(repo, *args):
    env = dict(os.environ, GIT_AUTHOR_NAME="t", GIT_AUTHOR_EMAIL="t@example.invalid",
               GIT_COMMITTER_NAME="t", GIT_COMMITTER_EMAIL="t@example.invalid")
    return subprocess.run(["git", "-C", repo] + list(args), stdout=subprocess.PIPE, stderr=subprocess.STDOUT,
                          text=True, check=True, env=env).stdout.strip()


def touch(path, mtime=None, text="x\n"):
    os.makedirs(os.path.dirname(path), exist_ok=True)
    with open(path, "a") as f:
        f.write(text)
    if mtime is not None:
        os.utime(path, (mtime, mtime))


class Lib(unittest.TestCase):
    def setUp(self):
        self.tmp = tempfile.mkdtemp(prefix="ndc-lib-test-")
        self.addCleanup(shutil.rmtree, self.tmp, True)
        # The repository path contains a space: a `for x in $(find ...)` loop would split it.
        self.repo = os.path.join(self.tmp, "my repo")
        ndc = os.path.join(self.repo, "conformance", "ndc")
        os.makedirs(ndc)
        for f in ("lib.sh", "provenance.py", "validate.py"):
            shutil.copy(os.path.join(NDC, f), ndc)
        for f in (MODULE + "/src/Main.java", MODULE + "/build.gradle.kts", "settings.gradle.kts", "gradle.properties",
                  "build.gradle.kts", "testkit/src/T.java", "testkit/build.gradle.kts", "buildSrc/build.gradle.kts",
                  "buildSrc/src/B.kt", "gradle/libs.versions.toml", "dep/src/main/Dep.java", "dep/build.gradle.kts"):
            touch(os.path.join(self.repo, f))
        with open(os.path.join(self.repo, ".gitignore"), "w") as f:
            f.write("build/\n**/build/\n__pycache__/\n")
        git(self.repo, "init", "-q")
        git(self.repo, "add", "-A")
        git(self.repo, "commit", "-q", "-m", "init")
        self.stub = os.path.join(self.tmp, "stub.sh")  # no space: GRADLE is word-split by design
        with open(self.stub, "w") as f:
            f.write(STUB)
        os.chmod(self.stub, 0o755)
        self.out = os.path.join(self.repo, "build", "reports", "ndc")
        self.details = os.path.join(self.repo, "build", "reports", "ndc-details")

    # -- helpers ---------------------------------------------------------------------------------

    def env(self, **extra):
        e = dict(os.environ, GRADLE=self.stub)
        for k in ("NDC_SKIP_GRADLE", "NDC_DETAILS_DIR", "NDC_BUILD_HOST", "STUB_MODE", "STUB_ID", "STUB_SIBLINGS",
                  "STUB_GENERATED", "STUB_CLEAN"):
            e.pop(k, None)
        e.update(extra)
        return e

    def collect(self, run_id=ID, **env):
        """Run ndc_run_report like a driver does; return the CompletedProcess (stdout+stderr merged)."""
        script = ('set -euo pipefail; . "%s/conformance/ndc/lib.sh"; ndc_run_report %s %s %s "%s" 60'
                  % (self.repo, MODULE, TASK, run_id, self.out))
        return subprocess.run(["bash", "-c", script], stdout=subprocess.PIPE, stderr=subprocess.STDOUT, text=True,
                              env=self.env(**env))

    def stub_run(self, **env):
        """The 'remote' run: the stub alone, as remote-gradle.sh would have done on a build host."""
        p = subprocess.run([self.stub, "--no-daemon", ":%s:%s" % (MODULE, TASK)], cwd=self.repo,
                           stdout=subprocess.PIPE, stderr=subprocess.STDOUT, text=True, env=self.env(**env))
        self.assertEqual(0, p.returncode, p.stdout)

    def built_report(self, run_id=ID):
        return os.path.join(self.repo, MODULE, "build", "reports", "ndc", run_id + ".json")

    def sidecar(self, name=ID):
        with open(os.path.join(self.details, name + ".provenance.json")) as f:
            return json.load(f)

    # -- the run and its evidence ----------------------------------------------------------------

    def test_a_good_run_collects_the_report(self):
        p = self.collect()
        self.assertEqual(0, p.returncode, p.stdout)
        self.assertTrue(os.path.isfile(os.path.join(self.out, ID + ".json")))

    def test_a_failed_gradle_run_is_an_error_and_leaves_no_report(self):
        p = self.collect(STUB_MODE="fail")
        self.assertNotEqual(0, p.returncode)
        self.assertIn("failed (or exceeded", p.stdout)
        self.assertFalse(os.path.exists(os.path.join(self.out, ID + ".json")))
        self.assertFalse(os.path.exists(os.path.join(self.details, ID + ".provenance.json")))

    def test_a_failed_run_does_not_pass_on_a_report_left_by_an_earlier_run(self):
        self.assertEqual(0, self.collect().returncode)
        shutil.rmtree(self.out)
        shutil.rmtree(self.details)
        p = self.collect(STUB_MODE="fail")  # the earlier built report is deleted before the run
        self.assertNotEqual(0, p.returncode)
        self.assertFalse(os.path.exists(self.built_report()))
        self.assertFalse(os.path.exists(os.path.join(self.out, ID + ".json")))

    def test_junit_failures_make_the_run_failed(self):
        p = self.collect(STUB_MODE="failures")
        self.assertNotEqual(0, p.returncode)
        self.assertIn("failures=1 errors=0; a failed run is not evidence", p.stdout)
        self.assertFalse(os.path.exists(os.path.join(self.out, ID + ".json")))

    def test_junit_errors_make_the_run_failed(self):
        p = self.collect(STUB_MODE="errors")
        self.assertNotEqual(0, p.returncode)
        self.assertIn("failures=0 errors=2; a failed run is not evidence", p.stdout)

    def test_zero_tests_is_not_evidence(self):
        p = self.collect(STUB_MODE="zero")
        self.assertNotEqual(0, p.returncode)
        self.assertIn("ran no tests in this run", p.stdout)
        self.assertFalse(os.path.exists(os.path.join(self.out, ID + ".json")))

    def test_skipped_tests_are_not_evidence(self):
        p = self.collect(STUB_MODE="allskipped")  # tests=3 skipped=3: nothing executed
        self.assertNotEqual(0, p.returncode)
        self.assertIn("ran no tests in this run", p.stdout)

    def test_one_executed_test_among_skipped_ones_is_evidence(self):
        p = self.collect(STUB_MODE="someskipped")  # tests=3 skipped=2
        self.assertEqual(0, p.returncode, p.stdout)

    def test_a_run_that_wrote_no_report_is_an_error(self):
        p = self.collect(STUB_MODE="noreport")
        self.assertNotEqual(0, p.returncode)
        self.assertIn("wrote no report", p.stdout)

    def test_a_path_with_a_space_is_found_and_not_split(self):
        # XML file name with a space too: the evidence loop must see it as one path, not two.
        p = self.collect()
        self.assertEqual(0, p.returncode, p.stdout)
        res = os.path.join(self.repo, MODULE, "build", "test-results", TASK)
        os.rename(os.path.join(res, "TEST-x.Y.xml"), os.path.join(res, "TEST-x Y.xml"))
        p = self.collect(NDC_SKIP_GRADLE="1")
        self.assertEqual(0, p.returncode, p.stdout)

    def test_a_failing_xml_with_a_space_in_its_path_is_still_seen(self):
        self.stub_run(STUB_MODE="failures")
        res = os.path.join(self.repo, MODULE, "build", "test-results", TASK)
        os.rename(os.path.join(res, "TEST-x.Y.xml"), os.path.join(res, "TEST-x Y.xml"))
        p = self.collect(NDC_SKIP_GRADLE="1")
        self.assertNotEqual(0, p.returncode)
        self.assertIn("a failed run is not evidence", p.stdout)

    # -- NDC_SKIP_GRADLE mode --------------------------------------------------------------------

    def test_skip_mode_collects_a_fresh_run(self):
        self.stub_run()
        p = self.collect(NDC_SKIP_GRADLE="1")
        self.assertEqual(0, p.returncode, p.stdout)
        self.assertTrue(os.path.isfile(os.path.join(self.out, ID + ".json")))

    def test_skip_mode_refuses_a_stale_report_beside_a_later_run_xml(self):
        self.stub_run()
        old = time.time() - 3600
        os.utime(self.built_report(), (old, old))  # the report is from an hour before the XML
        p = self.collect(NDC_SKIP_GRADLE="1")
        self.assertNotEqual(0, p.returncode)
        self.assertIn("stale report", p.stdout)
        self.assertFalse(os.path.exists(os.path.join(self.out, ID + ".json")))

    def test_skip_mode_refuses_a_run_that_failed(self):
        self.stub_run(STUB_MODE="failures")
        p = self.collect(NDC_SKIP_GRADLE="1")
        self.assertNotEqual(0, p.returncode)

    def test_skip_mode_refuses_zero_tests_and_all_skipped(self):
        for mode in ("zero", "allskipped"):
            self.stub_run(STUB_MODE=mode)
            p = self.collect(NDC_SKIP_GRADLE="1")
            self.assertNotEqual(0, p.returncode, mode)
            self.assertIn("ran no tests", p.stdout)

    def newer(self, rel):
        """touch REL so that it is newer than the report (by 30 s: beyond mtime granularity)."""
        t = os.path.getmtime(self.built_report()) + 30
        touch(os.path.join(self.repo, rel), t)

    def age_sources(self):
        """Every source file an hour old, so only the file a test touches can be newer than the report."""
        old = time.time() - 3600
        for root, dirs, files in os.walk(self.repo):
            dirs[:] = [d for d in dirs if d not in (".git", "build")]
            for f in files:
                os.utime(os.path.join(root, f), (old, old))

    def assert_stale(self, rel):
        self.age_sources()
        self.stub_run()
        self.newer(rel)
        p = self.collect(NDC_SKIP_GRADLE="1")
        self.assertNotEqual(0, p.returncode, rel)
        self.assertIn("report predates the source", p.stdout, rel)
        self.assertIn(rel, p.stdout)

    def test_skip_mode_refuses_a_report_older_than_the_sources_it_measured(self):
        for rel in (MODULE + "/src/Main.java", "testkit/src/T.java", "buildSrc/src/B.kt", "conformance/ndc/pins.env"):
            with self.subTest(rel):
                self.assert_stale(rel)

    def test_skip_mode_refuses_a_report_older_than_the_gradle_build_files(self):
        for rel in ("settings.gradle.kts", "gradle.properties", "build.gradle.kts", MODULE + "/build.gradle.kts",
                    "testkit/build.gradle.kts", "buildSrc/build.gradle.kts", "gradle/libs.versions.toml"):
            with self.subTest(rel):
                self.assert_stale(rel)

    def test_skip_mode_refuses_a_report_older_than_a_dependency_module(self):
        """The module under test depends on others (ledger-conway on :plutus-uplc ...): any module's source counts."""
        for rel in ("dep/src/main/Dep.java", "dep/src/test/DepTest.java", "dep/build.gradle.kts"):
            with self.subTest(rel):
                self.assert_stale(rel)

    def test_skip_mode_ignores_a_dependency_modules_build_output(self):
        self.age_sources()
        self.stub_run()
        self.newer("dep/build/classes/X.class")
        self.assertEqual(0, self.collect(NDC_SKIP_GRADLE="1").returncode)

    def test_skip_mode_ignores_build_output_and_bytecode_newer_than_the_report(self):
        self.age_sources()
        self.stub_run()
        for rel in ("buildSrc/build/classes/X.class", "buildSrc/.gradle/x", "conformance/ndc/__pycache__/lib.pyc",
                    MODULE + "/build/other.txt"):
            self.newer(rel)
        p = self.collect(NDC_SKIP_GRADLE="1")
        self.assertEqual(0, p.returncode, p.stdout)

    def test_skip_mode_with_an_untouched_tree_is_fine_after_all_files_were_checked(self):
        self.stub_run()
        self.assertEqual(0, self.collect(NDC_SKIP_GRADLE="1").returncode)

    # -- provenance sidecar (NDC-R2) -------------------------------------------------------------

    def test_provenance_sidecar_records_commit_clean_task_hash_and_generated_at(self):
        p = self.collect(NDC_BUILD_HOST="builder-7")
        self.assertEqual(0, p.returncode, p.stdout)
        prov = self.sidecar()
        self.assertEqual(git(self.repo, "rev-parse", "HEAD"), prov["commit"])
        self.assertFalse(prov["dirty"], prov)
        self.assertEqual([], prov["dirty_paths"])
        self.assertEqual(":%s:%s" % (MODULE, TASK), prov["gradle_task"])
        self.assertEqual(GENERATED, prov["generated_at"])
        self.assertEqual(provenance._sha256(os.path.join(self.out, ID + ".json")), prov["report_sha256"])
        self.assertEqual("builder-7", prov["host"])
        self.assertEqual(ID + ".json", prov["report"])

    def test_provenance_lives_outside_the_reports_directory(self):
        self.assertEqual(0, self.collect().returncode)
        self.assertEqual([ID + ".json"], sorted(os.listdir(self.out)))
        self.assertTrue(os.path.isfile(os.path.join(self.details, ID + ".provenance.json")))
        # the report itself has no extra field (the cbor and turbo schemas forbid them)
        with open(os.path.join(self.out, ID + ".json")) as f:
            self.assertEqual({"scenario", "generated_at"}, set(json.load(f)))

    def test_provenance_host_defaults_to_this_machine_when_gradle_ran_here_and_is_unknown_otherwise(self):
        self.assertEqual(0, self.collect().returncode)
        self.assertTrue(self.sidecar()["host"])
        shutil.rmtree(self.details)
        self.stub_run()
        self.assertEqual(0, self.collect(NDC_SKIP_GRADLE="1").returncode)
        self.assertIsNone(self.sidecar()["host"])

    def test_provenance_binding_is_observed_when_gradle_ran_here_and_inferred_when_collected(self):
        self.assertEqual(0, self.collect().returncode)
        self.assertEqual("observed", self.sidecar()["binding"])
        self.stub_run()
        self.assertEqual(0, self.collect(NDC_SKIP_GRADLE="1").returncode)
        self.assertEqual("inferred-at-collection", self.sidecar()["binding"])
        entries, refusals = provenance.check(self.repo, self.details, False, [os.path.join(self.out, ID + ".json")])
        self.assertEqual([], refusals)
        self.assertEqual("inferred-at-collection", entries[ID + ".json"]["binding"])

    def test_skip_mode_takes_the_host_from_the_build_hosts_marker_but_env_wins(self):
        self.stub_run()
        marker = os.path.join(self.repo, MODULE, "build", "reports", "ndc", ".ndc-build-host")
        with open(marker, "w") as f:
            f.write("aarch64-darwin-4\n")
        self.assertEqual(0, self.collect(NDC_SKIP_GRADLE="1").returncode)
        self.assertEqual("aarch64-darwin-4", self.sidecar()["host"])
        self.assertEqual(0, self.collect(NDC_SKIP_GRADLE="1", NDC_BUILD_HOST="override").returncode)
        self.assertEqual("override", self.sidecar()["host"])

    def test_provenance_flags_a_dirty_tree_and_lists_the_paths(self):
        touch(os.path.join(self.repo, MODULE, "src", "Main.java"), text="edit\n")
        touch(os.path.join(self.repo, "new file.txt"))  # untracked, with a space
        self.assertEqual(0, self.collect().returncode)
        prov = self.sidecar()
        self.assertTrue(prov["dirty"])
        self.assertEqual(sorted([MODULE + "/src/Main.java", "new file.txt"]), prov["dirty_paths"])
        self.assertEqual(git(self.repo, "rev-parse", "HEAD"), prov["commit"])

    def test_a_tree_dirty_at_the_start_is_dirty_even_if_clean_at_collection(self):
        touch(os.path.join(self.repo, "scratch.txt"))
        # the stub deletes the file while the "run" is going on
        self.assertEqual(0, self.collect(STUB_CLEAN="scratch.txt").returncode)
        prov = self.sidecar()
        self.assertTrue(prov["dirty"], prov)
        self.assertEqual(["scratch.txt"], prov["dirty_paths"])

    def test_a_head_that_moves_during_the_run_is_recorded_as_dirty(self):
        before = git(self.repo, "rev-parse", "HEAD")
        snap = provenance.snapshot(self.repo)
        touch(os.path.join(self.repo, "later.txt"))
        git(self.repo, "add", "later.txt")
        git(self.repo, "commit", "-q", "-m", "later")
        report = os.path.join(self.tmp, ID + ".json")
        with open(report, "w") as f:
            json.dump({"scenario": ID, "generated_at": GENERATED}, f)
        provenance.write(self.repo, self.details, ":m:t", snap, "h", [report])
        prov = self.sidecar()
        self.assertTrue(prov["dirty"])
        self.assertIn("(HEAD moved from %s during the run)" % before, prov["dirty_paths"])
        self.assertEqual(git(self.repo, "rev-parse", "HEAD"), prov["commit"])

    def test_a_directory_that_is_not_a_repository_is_dirty_with_no_commit(self):
        plain = os.path.join(self.tmp, "plain")
        os.mkdir(plain)
        report = os.path.join(self.tmp, ID + ".json")
        with open(report, "w") as f:
            json.dump({"scenario": ID, "generated_at": GENERATED}, f)
        provenance.write(plain, self.details, ":m:t", None, "", [report])
        prov = self.sidecar()
        self.assertTrue(prov["dirty"])
        self.assertIsNone(prov["commit"])

    def test_a_clean_run_after_a_dirty_one_overwrites_the_sidecar(self):
        touch(os.path.join(self.repo, "scratch.txt"))
        self.assertEqual(0, self.collect().returncode)
        self.assertTrue(self.sidecar()["dirty"])
        os.remove(os.path.join(self.repo, "scratch.txt"))
        self.assertEqual(0, self.collect().returncode)
        self.assertFalse(self.sidecar()["dirty"])

    def test_sibling_reports_of_the_same_run_get_a_sidecar_others_do_not(self):
        sid = "uplc-turbo.as-shipped"
        p = self.collect(run_id=sid, STUB_ID=sid, STUB_GENERATED=GENERATED,
                         STUB_SIBLINGS="uplc-turbo.current-thread.json=%s uplc-turbo.old-basis.json=2020-01-01T00:00:00Z "
                                       "uplc-turbo.diagnostics.json=%s" % (GENERATED, GENERATED))
        self.assertEqual(0, p.returncode, p.stdout)
        self.assertEqual(["uplc-turbo.as-shipped.provenance.json", "uplc-turbo.current-thread.provenance.json"],
                         sorted(os.listdir(self.details)))
        self.assertEqual("uplc-turbo.current-thread.json", self.sidecar("uplc-turbo.current-thread")["report"])
        self.assertIn("not from the same run", p.stdout)

    def test_a_failed_rerun_leaves_no_sidecar_of_the_scenario_not_even_a_sibling_basis(self):
        sid = "uplc-turbo.as-shipped"
        sibs = "uplc-turbo.current-thread.json=%s" % GENERATED
        self.assertEqual(0, self.collect(run_id=sid, STUB_ID=sid, STUB_GENERATED=GENERATED,
                                         STUB_SIBLINGS=sibs).returncode)
        # a different scenario whose id merely starts with the same letters, and a non-sidecar file
        decoys = ["uplc-turbo-extra.provenance.json", "uplc-turbo.probe.json"]
        for d in decoys:
            touch(os.path.join(self.details, d), text="{}\n")
        self.assertEqual(["uplc-turbo.as-shipped.provenance.json", "uplc-turbo.current-thread.provenance.json"],
                         sorted(f for f in os.listdir(self.details) if f not in decoys))
        p = self.collect(run_id=sid, STUB_ID=sid, STUB_MODE="fail")
        self.assertNotEqual(0, p.returncode)
        self.assertEqual(sorted(decoys), sorted(os.listdir(self.details)))

    # -- the provenance check --------------------------------------------------------------------

    def test_check_accepts_a_clean_report_at_head_and_refuses_otherwise(self):
        self.assertEqual(0, self.collect().returncode)
        report = os.path.join(self.out, ID + ".json")
        entries, refusals = provenance.check(self.repo, self.details, False, [report])
        self.assertEqual([], refusals)
        self.assertEqual("recorded", entries[ID + ".json"]["provenance"])
        # a later commit makes it stale
        touch(os.path.join(self.repo, "more.txt"))
        git(self.repo, "add", "more.txt")
        git(self.repo, "commit", "-q", "-m", "more")
        entries, refusals = provenance.check(self.repo, self.details, False, [report])
        self.assertEqual(1, len(refusals))
        self.assertIn("but HEAD of", refusals[0][1][0])
        entries, refusals = provenance.check(self.repo, self.details, True, [report])
        self.assertEqual([], refusals)
        self.assertEqual(1, len(entries[ID + ".json"]["stale_allowed"]))


class TurboSubset(unittest.TestCase):
    def run_subset(self, epoch_dir):
        tmp = tempfile.mkdtemp(prefix="ndc-subset-test-")
        self.addCleanup(shutil.rmtree, tmp, True)
        tar = os.path.join(tmp, "t.tar.xz")
        src = os.path.join(tmp, "payload")
        os.makedirs(os.path.join(src, epoch_dir))
        with open(os.path.join(src, epoch_dir, "abc"), "w") as f:
            f.write("script")
        with tarfile.open(tar, "w:xz") as t:
            t.add(os.path.join(src, epoch_dir, "abc"), arcname="%s/abc" % epoch_dir)
        ref = os.path.join(tmp, "ref.json")
        with open(ref, "w") as f:
            json.dump({"benchmarks": [{"bench": "abc"}]}, f)
        subset = os.path.join(tmp, "subset")
        p = subprocess.run([sys.executable, "-I", os.path.join(NDC, "turbo_subset.py"), tar, "sha", ref, subset],
                           stdout=subprocess.PIPE, stderr=subprocess.STDOUT, text=True)
        return p, subset

    def test_an_ascii_epoch_directory_is_accepted(self):
        p, subset = self.run_subset("123")
        self.assertEqual(0, p.returncode, p.stdout)
        with open(os.path.join(subset, "ids.tsv")) as f:
            self.assertEqual("abc\t123\n", f.read())

    def test_a_non_ascii_digit_epoch_directory_is_refused(self):
        for epoch in ("٣", "²", "1٢"):  # Arabic-Indic three, superscript two: str.isdigit() is True
            self.assertTrue(epoch.isdigit())
            p, _ = self.run_subset(epoch)
            self.assertNotEqual(0, p.returncode, epoch)
            self.assertIn("not an epoch number", p.stdout)

    def test_a_non_numeric_epoch_directory_is_refused(self):
        p, _ = self.run_subset("abc-dir")
        self.assertNotEqual(0, p.returncode)
        self.assertIn("not an epoch number", p.stdout)


class CheckWaiver(unittest.TestCase):
    """NDC_ALLOW_STALE waives 'dirty' and 'not HEAD' only, never a missing or mismatched sidecar."""

    def setUp(self):
        self.tmp = tempfile.mkdtemp(prefix="ndc-waiver-test-")
        self.addCleanup(shutil.rmtree, self.tmp, True)
        self.repo = os.path.join(self.tmp, "repo")
        os.makedirs(self.repo)
        touch(os.path.join(self.repo, "a.txt"))
        git(self.repo, "init", "-q")
        git(self.repo, "add", "-A")
        git(self.repo, "commit", "-q", "-m", "init")
        self.details = os.path.join(self.tmp, "details")
        self.report = os.path.join(self.tmp, ID + ".json")
        with open(self.report, "w") as f:
            json.dump({"scenario": ID, "generated_at": GENERATED}, f)
        provenance.write(self.repo, self.details, ":m:t", provenance.snapshot(self.repo), "h", [self.report])

    def sidecar_file(self):
        return os.path.join(self.details, ID + ".provenance.json")

    def test_a_dirty_or_old_commit_is_waived_and_recorded(self):
        touch(os.path.join(self.repo, "a.txt"), text="more\n")
        git(self.repo, "commit", "-qam", "next")  # the sidecar is now for a commit that is not HEAD
        entries, refusals = provenance.check(self.repo, self.details, True, [self.report])
        self.assertEqual([], refusals)
        self.assertEqual(1, len(entries[ID + ".json"]["stale_allowed"]))
        self.assertIsNotNone(entries[ID + ".json"]["commit"])

    def test_a_missing_sidecar_is_refused_even_with_allow_stale(self):
        os.remove(self.sidecar_file())
        entries, refusals = provenance.check(self.repo, self.details, True, [self.report])
        self.assertEqual(1, len(refusals))
        self.assertEqual("missing", entries[ID + ".json"]["provenance"])
        self.assertEqual([], entries[ID + ".json"]["stale_allowed"])

    def test_a_sidecar_for_other_bytes_is_refused_even_with_allow_stale(self):
        with open(self.report, "w") as f:
            json.dump({"scenario": ID, "generated_at": GENERATED, "x": 1}, f)
        entries, refusals = provenance.check(self.repo, self.details, True, [self.report])
        self.assertEqual(1, len(refusals))
        self.assertIn("other bytes", " ".join(refusals[0][1]))
        e = entries[ID + ".json"]
        self.assertEqual([], e["stale_allowed"])
        self.assertIsNone(e["commit"])  # a commit not known to belong to these bytes is not reported
        self.assertIsNone(e["dirty"])

    def test_a_sidecar_for_another_generated_at_is_refused_even_with_allow_stale(self):
        with open(self.sidecar_file()) as f:
            doc = json.load(f)
        doc["generated_at"] = "2020-01-01T00:00:00Z"
        with open(self.sidecar_file(), "w") as f:
            json.dump(doc, f)
        entries, refusals = provenance.check(self.repo, self.details, True, [self.report])
        self.assertEqual(1, len(refusals))
        self.assertIn("generated_at", " ".join(refusals[0][1]))


if __name__ == "__main__":
    unittest.main()
