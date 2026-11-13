#!/usr/bin/env -S python3 -I
# Copyright 2026 zw3rk pte. ltd.
# Copyright 2026 Moritz Angermann <moritz@zw3rk.com>
#
# Licensed under the Apache License, Version 2.0 (the "License");
# you may not use this file except in compliance with the License.
# You may obtain a copy of the License at
#
#     http://www.apache.org/licenses/LICENSE-2.0
#
# Unless required by applicable law or agreed to in writing, software
# distributed under the License is distributed on an "AS IS" BASIS,
# WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
# See the License for the specific language governing permissions and
# limitations under the License.
"""Tests for scripts/ratify-shadow-check.py (python3 -I scripts/test/ratify_shadow_check_test.py)."""
import csv
import importlib.machinery
import importlib.util
import io
import json
import os
import tempfile
import unittest
from contextlib import redirect_stdout

HERE = os.path.dirname(os.path.abspath(__file__))
SCRIPT = os.path.join(HERE, "..", "ratify-shadow-check.py")
loader = importlib.machinery.SourceFileLoader("ratify_shadow_check", SCRIPT)
spec = importlib.util.spec_from_loader("ratify_shadow_check", loader)
rsc = importlib.util.module_from_spec(spec)
loader.exec_module(rsc)

HEADER = [
    "epoch",
    "verdict",
    "pparams_blake2b256",
    "flip_changes_columns",
    "treasury",
    "enacted_ids",
    "root_constitution",
    "min_fee_a",
    "influence",
    "cost_model_plutusv1",
    "cost_model_plutusv2",
    "gov_action_deposit",
    "pvtpp_security_group",
    "pparams_cbor",
]


def row(**over):
    r = {
        "epoch": "600",
        "verdict": "agree",
        "pparams_blake2b256": "ab",
        "flip_changes_columns": "none",
        "treasury": "1000",
        "enacted_ids": "",
        "root_constitution": "",
        "min_fee_a": "44",
        "influence": "3/10",
        "cost_model_plutusv1": "1 2 3",
        "cost_model_plutusv2": "4 5",
        "gov_action_deposit": "100",
        "pvtpp_security_group": "51/100",
        "pparams_cbor": "",
    }
    r.update(over)
    return r


def koios(**over):
    k = {
        "min_fee_a": 44,
        "influence": 0.3,
        "cost_models": {"PlutusV1": [1, 2, 3], "PlutusV2": [4, 5]},
        "gov_action_deposit": "100",
        "pvtpp_security_group": 0.51,
    }
    k.update(over)
    return k


class CheckRowTest(unittest.TestCase):
    def test_agree(self):
        verdict, differs, unchecked, _ = rsc.check_row(row(), HEADER, koios(), None, set())
        self.assertEqual("AGREE", verdict)
        self.assertEqual([], differs)
        self.assertEqual([], unchecked)

    def test_a_column_koios_lacks_is_listed_unchecked(self):
        k = koios()
        del k["pvtpp_security_group"]
        verdict, _, unchecked, _ = rsc.check_row(row(), HEADER, k, None, set())
        self.assertEqual(["pvtpp_security_group"], unchecked)
        self.assertEqual("AGREE", verdict, "not a flip column: listed, not blocking")

    def test_a_flip_column_not_compared_is_unchecked_not_agree(self):
        k = koios()
        del k["cost_models"]
        verdict, _, unchecked, _ = rsc.check_row(
            row(flip_changes_columns="cost_model_plutusv1|cost_model_plutusv2"), HEADER, k, None, set()
        )
        self.assertEqual("UNCHECKED", verdict)
        self.assertIn("cost_model_plutusv1", unchecked)

    def test_a_flip_position_without_a_column_is_unchecked(self):
        verdict, _, _, _ = rsc.check_row(row(flip_changes_columns="idx45"), HEADER, koios(), None, set())
        self.assertEqual("UNCHECKED", verdict)

    def test_a_differing_cost_model_disagrees(self):
        verdict, differs, _, _ = rsc.check_row(
            row(cost_model_plutusv1="1 2 4"), HEADER, koios(), None, set()
        )
        self.assertEqual("DISAGREE", verdict)
        self.assertEqual(["cost_model_plutusv1"], differs)

    def test_cost_models_are_matched_by_language_key_not_dict_order(self):
        k = koios(cost_models={"plutus:v2": [4, 5], "PlutusScriptV1": [1, 2, 3]})
        verdict, differs, unchecked, _ = rsc.check_row(row(), HEADER, k, None, set())
        self.assertEqual(("AGREE", [], []), (verdict, differs, unchecked))

    def test_a_numeric_keyed_dict_model_is_ordered_by_key(self):
        k = koios(cost_models={"PlutusV1": {"2": 3, "0": 1, "1": 2}, "PlutusV2": [4, 5]})
        verdict, _, _, _ = rsc.check_row(row(), HEADER, k, None, set())
        self.assertEqual("AGREE", verdict)

    def test_a_named_dict_model_is_unchecked(self):
        k = koios(cost_models={"PlutusV1": {"b": 2, "a": 1, "c": 3}, "PlutusV2": [4, 5]})
        _, _, unchecked, _ = rsc.check_row(row(), HEADER, k, None, set())
        self.assertEqual(["cost_model_plutusv1"], unchecked)

    def test_a_map_with_gaps_in_its_numeric_keys_is_unchecked_not_reordered(self):
        for keys in ({"0": 1, "2": 3}, {"1": 1, "2": 2}, {"0": 1, "1": 2, "03": 3}):
            k = koios(cost_models={"PlutusV1": keys, "PlutusV2": [4, 5]})
            _, _, unchecked, _ = rsc.check_row(row(), HEADER, k, None, set())
            self.assertEqual(["cost_model_plutusv1"], unchecked, keys)

    def test_a_rational_compares_with_the_decimal(self):
        verdict, _, _, _ = rsc.check_row(row(influence="3/10"), HEADER, koios(influence="0.3"), None, set())
        self.assertEqual("AGREE", verdict)
        verdict, differs, _, _ = rsc.check_row(row(influence="3/10"), HEADER, koios(influence=0.31), None, set())
        self.assertEqual(["influence"], differs)

    def test_enacted_ids_must_match(self):
        verdict, differs, _, _ = rsc.check_row(row(enacted_ids="aa#0"), HEADER, koios(), None, set())
        self.assertEqual("DISAGREE", verdict)
        self.assertEqual(["enacted_ids"], differs)

    def test_a_treasury_difference_is_a_note_not_a_verdict(self):
        verdict, _, _, note = rsc.check_row(row(), HEADER, koios(), [{"treasury": "999"}], set())
        self.assertEqual("AGREE", verdict)
        self.assertIn("koios=999", note)


class MainTest(unittest.TestCase):
    def run_main(self, rows, files):
        with tempfile.TemporaryDirectory() as d:
            path = os.path.join(d, "s.csv")
            with open(path, "w", newline="", encoding="utf-8") as f:
                w = csv.DictWriter(f, fieldnames=HEADER)
                w.writeheader()
                for r in rows:
                    w.writerow(r)
            kd = os.path.join(d, "k")
            os.mkdir(kd)
            for name, body in files.items():
                with open(os.path.join(kd, name), "w", encoding="utf-8") as f:
                    json.dump(body, f)
            out = io.StringIO()
            with redirect_stdout(out):
                code = rsc.main(["--csv", path, "--network", "mainnet", "--koios-dir", kd])
            return code, out.getvalue()

    def test_from_epoch_skips_earlier_rows(self):
        files = {"epoch_params-600.json": [koios()], "proposal_list.json": []}
        with tempfile.TemporaryDirectory() as d:
            path = os.path.join(d, "s.csv")
            with open(path, "w", newline="", encoding="utf-8") as f:
                w = csv.DictWriter(f, fieldnames=HEADER)
                w.writeheader()
                w.writerow(row(epoch="599", min_fee_a="1"))  # would DISAGREE (and has no Koios file)
                w.writerow(row())
            kd = os.path.join(d, "k")
            os.mkdir(kd)
            for name, body in files.items():
                with open(os.path.join(kd, name), "w", encoding="utf-8") as f:
                    json.dump(body, f)
            out = io.StringIO()
            with redirect_stdout(out):
                code = rsc.main(
                    ["--csv", path, "--network", "mainnet", "--koios-dir", kd, "--from-epoch", "600"]
                )
            self.assertEqual(0, code)
            self.assertNotIn("epoch 599", out.getvalue())

    def test_exit_codes(self):
        files = {"epoch_params-600.json": [koios()], "proposal_list.json": []}
        self.assertEqual(0, self.run_main([row()], files)[0])
        self.assertEqual(1, self.run_main([row(min_fee_a="45")], files)[0])
        self.assertEqual(3, self.run_main([row(flip_changes_columns="idx45")], files)[0])
        code, out = self.run_main([row(epoch="601")], files)
        self.assertEqual(3, code, "no Koios epoch_params: unchecked")
        self.assertIn("UNCHECKED", out)


if __name__ == "__main__":
    unittest.main()
