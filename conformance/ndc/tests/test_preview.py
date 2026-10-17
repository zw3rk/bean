# Copyright 2026 zw3rk pte. ltd.; Copyright 2026 Moritz Angermann <moritz@zw3rk.com>
# Licensed under the Apache License, Version 2.0 (NOTICE).
"""Self-test of preview.sh and offline_run.py (stdlib only).

    python3 -m unittest discover -s conformance/ndc/tests          (from the repository root)

preview.sh tests need the verified pragma cache (`make ndc-fetch`) and are skipped, with a message,
when it is absent. They write only to a temporary directory.
"""
import json
import os
import subprocess
import sys
import tempfile
import unittest

HERE = os.path.dirname(os.path.abspath(__file__))
NDC = os.path.dirname(HERE)
REPO = os.path.abspath(os.path.join(NDC, "..", ".."))
PRAGMA = os.path.join(REPO, ".cache", "ndc", "pragma")
HAVE_CACHE = os.path.isfile(os.path.join(PRAGMA, "scripts", "build.py")) and os.path.isfile(
    os.path.join(REPO, ".cache", "ndc", "amaru", ".verified-commit"))
IMPL = {"name": "cardano-bean", "language": "Java"}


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
        defs = sorted(f[:5] for f in os.listdir(os.path.join(PRAGMA, "scenarios", "ledger-rules", "fixtures", "scenarios"))
                      if f.endswith(".json"))
        ledger = [{"id": i, "result": "pass" if n >= 7 else "fail"} for n, i in enumerate(defs)]  # 7 failures
        env_ = lambda sid: {"schema_version": "1", "scenario": sid, "generated_at": "2026-10-17T12:00:00Z",
                            "implementation": dict(IMPL)}
        docs = {
            "cbor-decoding": dict(env_("cbor-decoding"), corpus="selftest", protocol_version="10.0",
                                  totals={"a_expected": 100, "a_actual": 100}, rules={"r": {"expected": 100, "actual": 100}}),
            "ledger-rules": dict(env_("ledger-rules"), corpus="selftest", scenarios=ledger,
                                 totals={"passed": len(defs) - 7, "failed": 7, "total": len(defs)}),
            "uplc-conformance": dict(env_("uplc-conformance"), protocol_version="10.0",
                                     cost_models=[{"id": "m", "description": "d"}],
                                     totals={"total": 1, "passed": 1, "failed": 0,
                                             "evaluation": {"passed": 1, "failed": 0, "total": 1},
                                             "budget": {"passed": 1, "failed": 0, "total": 1}},
                                     scenarios=[{"id": "v", "title": "t", "group": "g", "cost_model_id": "m", "passed": True,
                                                 "evaluation": {"expected": 1, "actual": 1, "passed": True},
                                                 "budget": {"expected": 1, "actual": 1, "passed": True}}]),
        }
        for sid, doc in docs.items():
            with open(os.path.join(d, sid + ".json"), "w") as f:
                json.dump(doc, f)  # uplc-turbo deliberately absent: bean shows as unavailable there
        return len(defs)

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
            self.assertEqual((1, 1), (by["uplc-conformance"]["passed"], by["uplc-conformance"]["total"]))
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


if __name__ == "__main__":
    unittest.main()
