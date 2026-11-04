# Copyright 2026 zw3rk pte. ltd.; Copyright 2026 Moritz Angermann <moritz@zw3rk.com>
# Licensed under the Apache License, Version 2.0 (NOTICE).
"""Self-test of preview.sh and offline_run.py (stdlib only).

    python3 -m unittest discover -s conformance/ndc/tests          (from the repository root)

preview.sh tests need the verified pragma cache (`make ndc-fetch`) and are skipped, with a message,
when it is absent. They write only to a temporary directory.
"""
import json
import os
import shutil
import subprocess
import sys
import tempfile
import unittest

HERE = os.path.dirname(os.path.abspath(__file__))
NDC = os.path.dirname(HERE)
REPO = os.path.abspath(os.path.join(NDC, "..", ".."))
PRAGMA = os.path.join(REPO, ".cache", "ndc", "pragma")
HAVE_CACHE = os.path.isfile(os.path.join(PRAGMA, "scripts", "build.py")) and os.path.isfile(
    os.path.join(REPO, ".cache", "ndc", "uplc-conformance", ".verified-sha256"))
IMPL = {"name": "cardano-bean"}
sys.path.insert(0, NDC)
import provenance  # noqa: E402


def head():
    return subprocess.run(["git", "-C", REPO, "rev-parse", "HEAD"], stdout=subprocess.PIPE, text=True,
                          check=True).stdout.strip()


def details_dir(reports_dir):
    """Where preview.sh looks for provenance: ../ndc-details beside the reports directory."""
    return os.path.join(os.path.dirname(reports_dir), "ndc-details")


def write_provenance(reports_dir, name, commit=None, dirty=False, dirty_paths=(), **override):
    """A sidecar as lib.sh would write it, for the report <reports_dir>/<name>."""
    report = os.path.join(reports_dir, name)
    doc = {"schema": "ndc-provenance/1", "report": name, "report_sha256": provenance._sha256(report),
           "generated_at": provenance._generated_at(report), "commit": commit or head(), "dirty": dirty,
           "dirty_paths": list(dirty_paths), "gradle_task": ":selftest:task", "host": "selftest"}
    doc.update(override)
    d = details_dir(reports_dir)
    os.makedirs(d, exist_ok=True)
    with open(provenance.sidecar_path(d, report), "w") as f:
        json.dump(doc, f)


def env():
    e = dict(os.environ)
    e["NDC_SKIP_TURBO"] = "1"  # preview.sh does not need the turbo tarball
    return e


def read(path):
    with open(path) as f:
        return f.read()


def run(*args, **kw):
    return subprocess.run(list(args), stdout=subprocess.PIPE, stderr=subprocess.STDOUT, text=True, env=env(), **kw)


class OfflineRun(unittest.TestCase):
    def script(self, d, body):
        p = os.path.join(d, "s.py")
        with open(p, "w") as f:
            f.write(body)
        return p

    def test_blocks_and_reports_a_swallowed_connection_attempt(self):
        with tempfile.TemporaryDirectory() as d:
            s = self.script(d, "import urllib.request\ntry:\n    urllib.request.urlopen('https://example.invalid/x')\n"
                               "except Exception as e:\n    print('swallowed', e)\n")
            log = os.path.join(d, "log")
            p = run(sys.executable, os.path.join(NDC, "offline_run.py"), log, s)
            self.assertEqual(1, p.returncode, p.stdout)
            self.assertIn("swallowed", p.stdout)
            self.assertIn("urllib.request.urlopen", read(log))

    def test_logs_the_address_not_the_socket_object(self):
        with tempfile.TemporaryDirectory() as d:
            s = self.script(d, "import socket\ntry:\n    socket.socket().connect(('192.0.2.1', 9))\nexcept OSError:\n    pass\n")
            log = os.path.join(d, "log")
            self.assertEqual(1, run(sys.executable, os.path.join(NDC, "offline_run.py"), log, s).returncode)
            text = read(log)
            self.assertIn("192.0.2.1", text)
            self.assertNotIn("<socket", text)

    def test_blocks_raw_sockets(self):
        with tempfile.TemporaryDirectory() as d:
            s = self.script(d, "import socket\ntry:\n    socket.create_connection(('127.0.0.1', 9))\nexcept OSError:\n    pass\n")
            log = os.path.join(d, "log")
            self.assertEqual(1, run(sys.executable, os.path.join(NDC, "offline_run.py"), log, s).returncode)
            self.assertIn("socket.create_connection", read(log))

    def test_clean_script_passes_and_keeps_its_exit_status(self):
        with tempfile.TemporaryDirectory() as d:
            ok = self.script(d, "print('fine')\n")
            self.assertEqual(0, run(sys.executable, os.path.join(NDC, "offline_run.py"), os.path.join(d, "l"), ok).returncode)
            bad = self.script(d, "import sys\nsys.exit(3)\n")
            self.assertEqual(3, run(sys.executable, os.path.join(NDC, "offline_run.py"), os.path.join(d, "l"), bad).returncode)


@unittest.skipUnless(HAVE_CACHE, "pragma/amaru cache absent; run `make ndc-fetch`")
class Preview(unittest.TestCase):
    def reports(self, d):
        """A hand-built, schema-valid bean report set with known scores."""
        scen_dir = os.path.join(PRAGMA, "scenarios", "ledger-rules", "fixtures", "scenarios")
        defs = sorted(f for f in os.listdir(scen_dir) if f.endswith(".json"))
        def expected_ledger(fn):
            exp = json.loads(read(os.path.join(scen_dir, fn))).get("expected", "Pass")
            if exp == "Pass":
                return "pass"
            if isinstance(exp, dict):
                return "DecodingFailure" if exp.get("decoding_failure") else exp.get("predicate", "failed")
            return "failed"
        ledger = [{"id": fn[:5], "result": expected_ledger(fn) if n >= 7 else "fail"} for n, fn in enumerate(defs)]  # 7 failures
        with open(os.path.join(PRAGMA, "scenarios", "uplc-conformance", "expectations.json")) as f:
            uplc_exp = json.load(f)["scenarios"]
        env_ = lambda sid: {"version": "1", "scenario": sid, "generated_at": "2026-10-17T12:00:00Z",
                            "implementation": dict(IMPL)}
        docs = {
            "cbor-decoding": {
                "version": "2",
                "generated_at": 1791883758603,
                "protocol_version": "11.0",
                "dataset_commit": "0" * 40,
                "implementation_commit": head(),
                "results": {"r/valid/%05d.input.cbor" % i: True for i in range(100)},
            },
            "ledger-rules": dict(env_("ledger-rules"), scenarios=ledger),
            "uplc-conformance": dict(env_("uplc-conformance"), scenarios=uplc_exp[:1]),
        }
        for sid, doc in docs.items():
            with open(os.path.join(d, sid + ".json"), "w") as f:
                json.dump(doc, f)  # uplc-turbo deliberately absent: bean shows as unavailable there
            write_provenance(d, sid + ".json")
        return len(defs)

    def turbo(self, d, basis, error, provenance_too=True):
        """A schema-valid uplc-turbo report for one basis (the language field identifies it)."""
        name = "uplc-turbo.%s.json" % basis
        with open(os.path.join(d, name), "w") as f:
            json.dump({"version": "1", "scenario": "uplc-turbo", "generated_at": "2026-10-17T12:00:00Z",
                       "implementation": {"name": "cardano-bean", "language": error}, "benchmarks": []}, f)
        if provenance_too:
            write_provenance(d, name)

    def test_builds_offline_and_scores_bean(self):
        with tempfile.TemporaryDirectory() as d:
            rep, out = os.path.join(d, "reports"), os.path.join(d, "preview")
            os.mkdir(rep)
            n_defs = self.reports(rep)
            p = run(os.path.join(NDC, "preview.sh"), rep, out)
            self.assertEqual(0, p.returncode, p.stdout)
            self.assertIn("removed node dingo", p.stdout)
            attempts = os.path.join(out, "network-attempts.log")
            self.assertFalse(os.path.exists(attempts) and read(attempts).strip())
            scores = json.loads(read(os.path.join(out, "bean-scores.json")))
            by = {s["id"]: s for s in scores["scenarios"]}
            self.assertEqual((n_defs - 7, n_defs), (by["ledger-rules"]["passed"], by["ledger-rules"]["denominator"]))
            self.assertEqual(100, by["cbor-decoding"]["passed"])
            self.assertEqual((1, 1064), (by["uplc-conformance"]["passed"], by["uplc-conformance"]["total"]))
            self.assertFalse(by["uplc-turbo"]["configured"])
            # the cross-node turbo budget vote is recorded (no turbo report for bean: it did not vote)
            vote = scores["turbo_budget_vote"]
            self.assertNotIn("cardano-bean", vote["voters"])
            self.assertNotIn("dingo", vote["voters"])
            self.assertEqual(0, vote["budget_outlier_count_for_bean"])
            self.assertGreater(len(vote["voters"]), 0)
            self.assertIn("cardano-bean", [n for n in scores["all_nodes_overall"]])
            self.assertNotIn("dingo", scores["all_nodes_overall"])
            # the copy carries no git metadata and no cache marker
            self.assertFalse(os.path.exists(os.path.join(out, "site-src", ".git")))
            # a second run replaces the directory it created
            self.assertEqual(0, run(os.path.join(NDC, "preview.sh"), rep, out).returncode)

    def test_a_download_attempt_fails_the_build_and_is_logged(self):
        # NDC_PREVIEW_KEEP_NODES=1 skips the node-removal step, so Dingo (github_releases sources, no
        # preview report) stays and build.py reaches for the network: the build must fail, naming the URL.
        with tempfile.TemporaryDirectory() as d:
            rep, out = os.path.join(d, "reports"), os.path.join(d, "preview")
            os.mkdir(rep)
            self.reports(rep)
            e = env()
            e["NDC_PREVIEW_KEEP_NODES"] = "1"
            p = subprocess.run([os.path.join(NDC, "preview.sh"), rep, out], stdout=subprocess.PIPE,
                               stderr=subprocess.STDOUT, text=True, env=e)
            self.assertNotEqual(0, p.returncode, p.stdout)
            self.assertIn("tried to use the network", p.stdout)
            log = read(os.path.join(out, "network-attempts.log"))
            self.assertIn("urllib.request.urlopen", log)
            self.assertIn("http", log)

    def test_refuses_a_directory_it_did_not_create(self):
        with tempfile.TemporaryDirectory() as d:
            rep, out = os.path.join(d, "reports"), os.path.join(d, "mine")
            os.mkdir(rep)
            os.mkdir(out)
            keep = os.path.join(out, "precious.txt")
            with open(keep, "w") as f:
                f.write("x")
            self.reports(rep)
            p = run(os.path.join(NDC, "preview.sh"), rep, out)
            self.assertNotEqual(0, p.returncode)
            self.assertIn("refusing to replace", p.stdout)
            self.assertTrue(os.path.exists(keep))

    def test_invalid_bean_report_is_refused(self):
        with tempfile.TemporaryDirectory() as d:
            rep, out = os.path.join(d, "reports"), os.path.join(d, "preview")
            os.mkdir(rep)
            self.reports(rep)
            with open(os.path.join(rep, "ledger-rules.json"), "w") as f:
                json.dump({"schema_version": "1", "scenario": "ledger-rules"}, f)
            p = run(os.path.join(NDC, "preview.sh"), rep, out)
            self.assertNotEqual(0, p.returncode)
            self.assertIn("FAIL", p.stdout)

    def test_no_reports_is_an_error(self):
        with tempfile.TemporaryDirectory() as d:
            rep = os.path.join(d, "reports")
            os.mkdir(rep)
            p = run(os.path.join(NDC, "preview.sh"), rep, os.path.join(d, "preview"))
            self.assertNotEqual(0, p.returncode)
            self.assertIn("no bean report found", p.stdout)


    # ---- provenance (NDC-R2) -------------------------------------------------------------------

    def setup_reports(self, d):
        rep, out = os.path.join(d, "reports"), os.path.join(d, "preview")
        os.mkdir(rep)
        self.reports(rep)
        return rep, out

    def preview(self, rep, out, **env_):
        e = env()
        e.update(env_)
        return subprocess.run([os.path.join(NDC, "preview.sh"), rep, out], stdout=subprocess.PIPE,
                              stderr=subprocess.STDOUT, text=True, env=e)

    def test_scores_list_each_scenarios_source_commit_dirty_flag_and_generated_at(self):
        with tempfile.TemporaryDirectory() as d:
            rep, out = self.setup_reports(d)
            p = self.preview(rep, out)
            self.assertEqual(0, p.returncode, p.stdout)
            scores = json.loads(read(os.path.join(out, "bean-scores.json")))
            self.assertEqual(head(), scores["head"])
            self.assertFalse(scores["allow_stale"])
            self.assertEqual({}, scores["stale_allowed"])
            by = {s["id"]: s for s in scores["scenarios"]}
            for sid in ("cbor-decoding", "ledger-rules", "uplc-conformance"):
                src = by[sid]["source"]
                self.assertEqual(os.path.join(rep, sid + ".json"), src["source_file"], sid)
                expected_gen = 1791883758603 if sid == "cbor-decoding" else "2026-10-17T12:00:00Z"
                self.assertEqual((head(), False, expected_gen, "recorded"),
                                 (src["commit"], src["dirty"], src["generated_at"], src["provenance"]), sid)
            self.assertIsNone(by["uplc-turbo"]["source"])  # unavailable: no report, so no source

    def assert_refused(self, d, reason, mutate, waivable=True):
        """mutate(rep) spoils the provenance of ledger-rules.json: refused. A stale one (dirty, not HEAD) is
        scored with NDC_ALLOW_STALE=1 and the scores say why; "no provenance" (missing sidecar, other bytes,
        another generated_at) stays refused even then (waivable=False)."""
        rep, out = self.setup_reports(d)
        mutate(rep)
        p = self.preview(rep, out)
        self.assertNotEqual(0, p.returncode, p.stdout)
        self.assertIn("refusing ledger-rules.json", p.stdout)
        self.assertIn(reason, p.stdout)
        self.assertIn("NDC_ALLOW_STALE=1", p.stdout)
        self.assertFalse(os.path.exists(os.path.join(out, "bean-scores.json")))
        p = self.preview(rep, out, NDC_ALLOW_STALE="1")
        if not waivable:
            self.assertNotEqual(0, p.returncode, p.stdout)
            self.assertIn("refusing ledger-rules.json", p.stdout)
            self.assertIn(reason, p.stdout)
            self.assertFalse(os.path.exists(os.path.join(out, "bean-scores.json")))
            return
        self.assertEqual(0, p.returncode, p.stdout)
        scores = json.loads(read(os.path.join(out, "bean-scores.json")))
        self.assertTrue(scores["allow_stale"])
        self.assertIn(reason, " ".join(scores["stale_allowed"]["ledger-rules.json"]))
        row = next(s for s in scores["scenarios"] if s["id"] == "ledger-rules")
        self.assertIn(reason, " ".join(row["source"]["stale_allowed"]))
        self.assertIn("NDC_ALLOW_STALE=1: ledger-rules.json scored despite", p.stdout)
        # the other reports were fine and are not marked
        self.assertEqual(["ledger-rules.json"], sorted(scores["stale_allowed"]))

    def test_refuses_a_report_with_no_provenance(self):
        with tempfile.TemporaryDirectory() as d:
            self.assert_refused(d, "no usable provenance sidecar",
                                lambda rep: os.remove(os.path.join(details_dir(rep), "ledger-rules.provenance.json")),
                                waivable=False)

    def test_refuses_a_report_built_from_a_dirty_tree(self):
        with tempfile.TemporaryDirectory() as d:
            self.assert_refused(d, "built from a dirty tree (ledger-conway/Foo.java)",
                                lambda rep: write_provenance(rep, "ledger-rules.json", dirty=True,
                                                             dirty_paths=["ledger-conway/Foo.java"]))

    def test_refuses_a_report_whose_commit_is_not_head(self):
        with tempfile.TemporaryDirectory() as d:
            other = "0" * 40
            self.assert_refused(d, "built at commit %s but HEAD of" % other,
                                lambda rep: write_provenance(rep, "ledger-rules.json", commit=other))

    def test_refuses_a_provenance_that_describes_other_bytes(self):
        with tempfile.TemporaryDirectory() as d:
            self.assert_refused(d, "describes other bytes",
                                lambda rep: write_provenance(rep, "ledger-rules.json", report_sha256="0" * 64),
                                waivable=False)

    def test_refuses_a_provenance_with_another_generated_at(self):
        with tempfile.TemporaryDirectory() as d:
            self.assert_refused(d, "differs from the report's",
                                lambda rep: write_provenance(rep, "ledger-rules.json",
                                                             generated_at="2026-10-16T12:00:00Z"),
                                waivable=False)

    def test_a_dirty_flag_that_is_not_false_is_dirty(self):
        with tempfile.TemporaryDirectory() as d:
            self.assert_refused(d, "built from a dirty tree",
                                lambda rep: write_provenance(rep, "ledger-rules.json", dirty=None))

    def test_the_sidecar_is_not_a_report(self):
        # The details directory sits beside the reports directory, never inside it.
        with tempfile.TemporaryDirectory() as d:
            rep, out = self.setup_reports(d)
            self.assertFalse([f for f in os.listdir(rep) if "provenance" in f])
            self.assertEqual(0, self.preview(rep, out).returncode)

    # ---- the uplc-turbo basis (NDC-R1) ---------------------------------------------------------

    def turbo_row(self, out):
        scores = json.loads(read(os.path.join(out, "bean-scores.json")))
        return scores, next(s for s in scores["scenarios"] if s["id"] == "uplc-turbo")

    def test_turbo_defaults_to_the_as_shipped_basis_and_records_the_caveat(self):
        with tempfile.TemporaryDirectory() as d:
            rep, out = self.setup_reports(d)
            self.turbo(rep, "as-shipped", "AS-SHIPPED")
            self.turbo(rep, "current-thread", "CURRENT-THREAD")
            p = self.preview(rep, out)
            self.assertEqual(0, p.returncode, p.stdout)
            scores, row = self.turbo_row(out)
            self.assertEqual("as-shipped", scores["turbo_basis"])
            self.assertEqual("as-shipped", row["basis"])
            self.assertEqual("uplc-turbo measured on as-shipped; the other basis is uplc-turbo.current-thread.json; "
                             "never quote the current-thread score alone", scores["turbo_caveat"])
            self.assertEqual(scores["turbo_caveat"], row["caveat"])
            self.assertEqual(os.path.join(rep, "uplc-turbo.as-shipped.json"), row["source"]["source_file"])
            self.assertIn(scores["turbo_caveat"], p.stdout)
            copied = os.path.join(out, "site-src", "scenarios", "uplc-turbo", "preview", "cardano-bean.json")
            self.assertEqual(read(os.path.join(rep, "uplc-turbo.as-shipped.json")), read(copied))
            self.assertEqual("AS-SHIPPED", json.loads(read(copied))["implementation"]["language"])

    def test_turbo_basis_current_thread_is_selected_by_the_environment(self):
        with tempfile.TemporaryDirectory() as d:
            rep, out = self.setup_reports(d)
            self.turbo(rep, "as-shipped", "AS-SHIPPED")
            self.turbo(rep, "current-thread", "CURRENT-THREAD")
            p = self.preview(rep, out, NDC_TURBO_BASIS="current-thread")
            self.assertEqual(0, p.returncode, p.stdout)
            scores, row = self.turbo_row(out)
            self.assertEqual("current-thread", scores["turbo_basis"])
            copied = os.path.join(out, "site-src", "scenarios", "uplc-turbo", "preview", "cardano-bean.json")
            self.assertEqual("CURRENT-THREAD", json.loads(read(copied))["implementation"]["language"])
            self.assertEqual("uplc-turbo measured on current-thread; the other basis is uplc-turbo.as-shipped.json; "
                             "never quote the current-thread score alone", scores["turbo_caveat"])

    def test_turbo_does_not_fall_back_to_the_other_basis(self):
        with tempfile.TemporaryDirectory() as d:
            rep, out = self.setup_reports(d)
            self.turbo(rep, "current-thread", "CURRENT-THREAD")  # only the non-default basis exists
            p = self.preview(rep, out)
            self.assertEqual(0, p.returncode, p.stdout)
            self.assertIn("no bean report for uplc-turbo.as-shipped", p.stdout)
            scores, row = self.turbo_row(out)
            self.assertFalse(row["configured"])
            self.assertIsNone(scores["turbo_basis"])
            self.assertIsNone(scores["turbo_caveat"])

    def test_an_unqualified_turbo_report_is_refused(self):
        with tempfile.TemporaryDirectory() as d:
            rep, out = self.setup_reports(d)
            self.turbo(rep, "as-shipped", "AS-SHIPPED")
            shutil.copy(os.path.join(rep, "uplc-turbo.as-shipped.json"), os.path.join(rep, "uplc-turbo.json"))
            p = self.preview(rep, out)
            self.assertNotEqual(0, p.returncode, p.stdout)
            self.assertIn("unqualified turbo report", p.stdout)

    def test_an_unknown_turbo_basis_is_refused(self):
        with tempfile.TemporaryDirectory() as d:
            rep, out = self.setup_reports(d)
            p = self.preview(rep, out, NDC_TURBO_BASIS="whatever")
            self.assertNotEqual(0, p.returncode, p.stdout)
            self.assertIn("NDC_TURBO_BASIS must be as-shipped or current-thread", p.stdout)

    def test_a_turbo_basis_report_needs_its_own_provenance(self):
        with tempfile.TemporaryDirectory() as d:
            rep, out = self.setup_reports(d)
            self.turbo(rep, "as-shipped", "AS-SHIPPED", provenance_too=False)
            p = self.preview(rep, out)
            self.assertNotEqual(0, p.returncode, p.stdout)
            self.assertIn("refusing uplc-turbo.as-shipped.json", p.stdout)

    def test_a_turbo_report_whose_scenario_field_is_wrong_is_invalid(self):
        with tempfile.TemporaryDirectory() as d:
            rep, out = self.setup_reports(d)
            self.turbo(rep, "as-shipped", "x")
            path = os.path.join(rep, "uplc-turbo.as-shipped.json")
            doc = json.loads(read(path))
            doc["scenario"] = "cbor-decoding"
            with open(path, "w") as f:
                json.dump(doc, f)
            write_provenance(rep, "uplc-turbo.as-shipped.json")
            p = self.preview(rep, out)
            self.assertNotEqual(0, p.returncode, p.stdout)
            self.assertIn("/scenario", p.stdout)

    # ---- the rm guard --------------------------------------------------------------------------

    def fake_repo(self, d):
        """A copy of conformance/ndc in d/fake sharing the real cache, so preview.sh runs from it."""
        fake = os.path.join(d, "fake")
        os.makedirs(os.path.join(fake, "conformance"))
        shutil.copytree(NDC, os.path.join(fake, "conformance", "ndc"), ignore=shutil.ignore_patterns("__pycache__", "tests"))
        os.symlink(os.path.join(REPO, "conformance", "cbor-dataset"), os.path.join(fake, "conformance", "cbor-dataset"))
        os.symlink(os.path.join(REPO, ".cache"), os.path.join(fake, ".cache"))
        return fake

    def assert_guard(self, d, preview_dir, fake, home):
        """preview_dir carries the marker (so only the guard can stop the wipe) and a sentinel."""
        os.makedirs(preview_dir, exist_ok=True)
        marker, sentinel = os.path.join(preview_dir, ".ndc-preview-dir"), os.path.join(preview_dir, "sentinel")
        open(marker, "w").close()
        with open(sentinel, "w") as f:
            f.write("x")
        rep = os.path.join(d, "reports")
        os.makedirs(rep, exist_ok=True)
        self.reports(rep)
        e = env()
        e["HOME"] = home
        p = subprocess.run([os.path.join(fake, "conformance", "ndc", "preview.sh"), rep, preview_dir],
                           stdout=subprocess.PIPE, stderr=subprocess.STDOUT, text=True, env=e)
        self.assertNotEqual(0, p.returncode, p.stdout)
        self.assertIn("refusing to use", p.stdout)
        self.assertTrue(os.path.exists(sentinel), "the guard let the wipe run in %s" % preview_dir)
        self.assertTrue(os.path.exists(marker))

    def test_the_rm_guard_refuses_the_repository_root(self):
        with tempfile.TemporaryDirectory() as d:
            fake = self.fake_repo(d)
            self.assert_guard(d, fake, fake, os.path.join(d, "home"))

    def test_the_rm_guard_refuses_an_ancestor_of_the_repository(self):
        with tempfile.TemporaryDirectory() as d:
            fake = self.fake_repo(d)
            self.assert_guard(d, d, fake, os.path.join(d, "unrelated-home"))  # d contains d/fake

    def test_the_rm_guard_refuses_home_and_its_ancestors(self):
        with tempfile.TemporaryDirectory() as d:
            fake = self.fake_repo(d)
            home = os.path.join(d, "outer", "home")
            os.makedirs(home)
            elsewhere = tempfile.mkdtemp(prefix="ndc-elsewhere-")
            self.addCleanup(shutil.rmtree, elsewhere, True)
            fake2 = os.path.join(elsewhere, "fake")
            shutil.copytree(fake, fake2, symlinks=True)  # a repository that is not under HOME
            self.assert_guard(d, home, fake2, home)                         # HOME itself
            self.assert_guard(d, os.path.join(d, "outer"), fake2, home)     # the parent of HOME

    def test_the_rm_guard_still_allows_a_subdirectory_of_the_repository_and_of_home(self):
        with tempfile.TemporaryDirectory() as d:
            rep, out = self.setup_reports(d)
            e = env()
            e["HOME"] = d  # the preview dir is below HOME: allowed
            p = subprocess.run([os.path.join(NDC, "preview.sh"), rep, out], stdout=subprocess.PIPE,
                               stderr=subprocess.STDOUT, text=True, env=e)
            self.assertEqual(0, p.returncode, p.stdout)


if __name__ == "__main__":
    unittest.main()
