# Copyright 2026 zw3rk pte. ltd.; Copyright 2026 Moritz Angermann <moritz@zw3rk.com>
# Licensed under the Apache License, Version 2.0 (NOTICE).
"""Self-test of conformance/ndc/validate.py (stdlib only).

    python3 -m unittest discover -s conformance/ndc/tests          (from the repository root)

The reference reports come from the gitignored pragma cache (`make ndc-fetch`); those tests are
skipped, with a message, when it is absent. Nothing from the cache is copied into the repository.
"""
import copy
import json
import os
import shutil
import sys
import tempfile
import unittest

HERE = os.path.dirname(os.path.abspath(__file__))
sys.path.insert(0, os.path.dirname(HERE))
import validate  # noqa: E402

REPO = os.path.abspath(os.path.join(HERE, "..", "..", ".."))
SCHEMAS = os.environ.get("NDC_SCHEMAS", os.path.join(REPO, ".cache", "ndc", "pragma", "scenarios"))
HAVE_CACHE = os.path.isfile(os.path.join(SCHEMAS, "cbor-decoding", "schema.json"))
NO_CACHE = "pragma cache absent at %s; run `make ndc-fetch`" % SCHEMAS

SCENARIOS = ("cbor-decoding", "ledger-rules", "uplc-conformance", "uplc-turbo")
IMPL = {"name": "cardano-bean"}


def envelope(sid, **extra):
    return dict({"version": "1", "scenario": sid, "generated_at": "2026-10-17T12:00:00Z",
                 "implementation": dict(IMPL)}, **extra)


def error_report(sid):
    if sid == "cbor-decoding":
        return {
            "version": "2",
            "generated_at": 1791883758603,
            "protocol_version": "11.0",
            "dataset_commit": "0" * 40,
            "implementation_commit": "1" * 40,
            "results": {"r/valid/00001.input.cbor": True},
        }
    if sid == "uplc-turbo":
        return envelope(sid, benchmarks=[])
    return envelope(sid, scenarios=[])


class Tmp(unittest.TestCase):
    def setUp(self):
        self.dir = tempfile.mkdtemp(prefix="ndc-validate-test-")
        self.addCleanup(shutil.rmtree, self.dir, True)

    def write(self, sid, doc):
        p = os.path.join(self.dir, sid + ".json")
        with open(p, "w") as f:
            json.dump(doc, f)
        return p

    def errors(self, sid, doc):
        return validate.validate_file(self.write(sid, doc), SCHEMAS)


@unittest.skipUnless(HAVE_CACHE, NO_CACHE)
class ReferenceReports(unittest.TestCase):
    """The reference reports in scenarios/*/preview/ against the schemas next to them."""

    # Measured against pragma 13bb269: the suite ships no cbor-decoding preview reports at all
    # (and no amaru ledger-rules/uplc-conformance ones), so every remaining reference report must
    # validate. Pinned here so a change in either direction is noticed.
    KNOWN_INVALID = {}
    EXPECTED_REPORTS = {
        "ledger-rules/preview/cardano-node.json.zst",
        "uplc-conformance/preview/cardano-node.json.zst",
        "uplc-turbo/preview/amaru.json.zst",
        "uplc-turbo/preview/cardano-node.json.zst",
    }

    def reports(self):
        out = []
        for sid in sorted(os.listdir(SCHEMAS)):
            d = os.path.join(SCHEMAS, sid, "preview")
            if os.path.isdir(d):
                out += [os.path.join(d, f) for f in sorted(os.listdir(d)) if f.endswith(validate.REPORT_SUFFIXES)]
        return out

    def test_reference_reports_validate_except_the_known_deviations(self):
        reports = self.reports()
        self.assertEqual(self.EXPECTED_REPORTS, {os.path.relpath(p, SCHEMAS) for p in reports}, reports)
        zst = [r for r in reports if r.endswith(".zst")]
        self.assertTrue(zst, "no turbo .zst reference report found")
        for path in reports:
            rel = os.path.relpath(path, SCHEMAS)
            errs = validate.validate_file(path, SCHEMAS)
            if rel in self.KNOWN_INVALID:
                self.assertTrue(errs, "%s is now valid; drop it from KNOWN_INVALID" % rel)
                self.assertIn(self.KNOWN_INVALID[rel], "\n".join("%s: %s" % e for e in errs), rel)
            else:
                self.assertEqual([], errs, rel)

    def test_main_prints_one_line_per_report_and_exits_nonzero_on_failure(self):
        import io
        import contextlib
        import tempfile
        buf = io.StringIO()
        ok = os.path.join(SCHEMAS, "ledger-rules", "preview", "cardano-node.json.zst")
        with contextlib.redirect_stdout(buf):
            self.assertEqual(0, validate.main(["--schemas", SCHEMAS, ok]))
        self.assertIn("OK   " + ok, buf.getvalue())
        with tempfile.TemporaryDirectory() as d:
            bad = os.path.join(d, "ledger-rules.json")
            with open(bad, "w") as f:
                json.dump(envelope("ledger-rules", scenarios=[{"id": "00001"}]), f)
            with contextlib.redirect_stdout(buf):
                self.assertEqual(1, validate.main(["--schemas", SCHEMAS, bad]))


@unittest.skipUnless(HAVE_CACHE, NO_CACHE)
class NegativeCases(Tmp):
    def test_minimal_error_reports_are_valid(self):
        for sid in SCENARIOS:
            self.assertEqual([], self.errors(sid, error_report(sid)), sid)

    def test_missing_schema_version(self):
        doc = error_report("uplc-conformance")
        del doc["version"]
        self.assertTrue(any("version" in m for _, m in self.errors("uplc-conformance", doc)))

    def test_wrong_scenario_const(self):
        doc = error_report("cbor-decoding")
        doc["scenario"] = "ledger-rules"
        errs = self.errors("cbor-decoding", doc)
        self.assertTrue(any(p == "/scenario" for p, _ in errs), errs)

    def test_scenario_missing_entirely(self):
        doc = error_report("ledger-rules")
        del doc["scenario"]
        self.assertTrue(self.errors("ledger-rules", doc))

    def test_ledger_id_pattern(self):
        for bad in ("1234", "123456", "abcde", "12345\n", "00001 "):
            doc = envelope("ledger-rules", scenarios=[{"id": bad, "result": "pass"}])
            errs = self.errors("ledger-rules", doc)
            self.assertTrue(any(p == "/scenarios/0/id" for p, _ in errs), (bad, errs))
        good = envelope("ledger-rules", scenarios=[{"id": "00001", "result": "pass"}])
        self.assertEqual([], self.errors("ledger-rules", good))

    def test_one_of_violated_by_error_and_totals_together(self):
        doc = envelope("ledger-rules", scenarios=[{"id": "00001", "result": "NotAPredicate"}])
        errs = self.errors("ledger-rules", doc)
        self.assertTrue(any("oneOf" in m for _, m in errs), errs)

    def test_additional_properties_false_in_a_turbo_benchmark(self):
        bench_id = (
            "000C2BA7AB91F79802EBEC27E31AB4588EF2CE6F003E48510CC2B973B44D2CBA-0-"
            "49EF6C1994BC7C94B13386AE9526221D59839E8696A3357977E8E5AF-v2.flat"
        )
        bench = {"bench": bench_id, "plutus_version": "V3", "protocol_version": "10.0", "budget_cpu": 1,
                 "budget_mem": 1, "cpu_us": 1.5, "mem_bytes": 3}
        doc = envelope("uplc-turbo", benchmarks=[bench])
        self.assertEqual([], self.errors("uplc-turbo", doc))
        extra = copy.deepcopy(doc)
        extra["benchmarks"][0]["note"] = "x"
        errs = self.errors("uplc-turbo", extra)
        self.assertTrue(any(p == "/benchmarks/0/note" and "additional" in m for p, m in errs), errs)
        wrong_enum = copy.deepcopy(doc)
        wrong_enum["benchmarks"][0]["plutus_version"] = "V4"
        self.assertTrue(self.errors("uplc-turbo", wrong_enum))

    def test_generated_at_must_be_rfc3339_or_integer_where_allowed(self):
        for bad in ("yesterday", "2026-13-01T00:00:00Z", "2026-10-17 12:00:00Z", "2026-10-17T12:00:00"):
            doc = error_report("ledger-rules")
            doc["generated_at"] = bad
            self.assertTrue(self.errors("ledger-rules", doc), bad)
        doc = error_report("cbor-decoding")
        doc["generated_at"] = 1791883758603
        self.assertEqual([], self.errors("cbor-decoding", doc))
        doc["generated_at"] = {"secs": 1, "nanos": 2}
        self.assertTrue(self.errors("cbor-decoding", doc))
        doc["generated_at"] = True  # bool is not an integer
        self.assertTrue(self.errors("cbor-decoding", doc))

    def test_scenario_id_comes_from_the_file_name(self):
        # a report whose file is named for another scenario is invalid even if internally consistent
        path = self.write("ledger-rules", error_report("uplc-conformance"))
        errs = validate.validate_file(path, SCHEMAS)
        self.assertTrue(any(p == "/scenario" for p, _ in errs), errs)

    def test_gz_report(self):
        import gzip
        p = os.path.join(self.dir, "cbor-decoding.json.gz")
        with gzip.open(p, "wt") as f:
            json.dump(error_report("cbor-decoding"), f)
        self.assertEqual([], validate.validate_file(p, SCHEMAS))

    def test_gzip_suffix_report(self):
        import gzip
        p = os.path.join(self.dir, "cbor-decoding.json.gzip")
        with gzip.open(p, "wt") as f:
            json.dump(error_report("cbor-decoding"), f)
        self.assertEqual([], validate.validate_file(p, SCHEMAS))
        self.assertEqual("cbor-decoding", validate.stem(p))

    def test_non_ascii_digits_are_not_rfc3339(self):
        doc = error_report("ledger-rules")
        doc["generated_at"] = "\u0662\u0660\u0662\u0666-10-17T12:00:00Z"  # Arabic-Indic digits
        self.assertTrue(self.errors("ledger-rules", doc))

    def test_no_report_found_exits_nonzero(self):
        empty = tempfile.mkdtemp(dir=self.dir)
        self.assertEqual(1, validate.main(["--schemas", SCHEMAS, empty]))


class KeywordsAndFailClosed(unittest.TestCase):
    """Validator semantics on tiny inline schemas (no pragma cache needed)."""

    def v(self, schema, inst):
        return validate.Validator(schema).validate(inst)

    def test_pattern_dollar_means_end_of_string_everywhere(self):
        # Python's `$` also matches before a trailing newline; ECMA 262 (no m flag) does not.
        for pat, good, bad in (
            (r"^[0-9]{5}$", "12345", "12345\n"),
            (r"^(a$|b$)", "a", "a\n"),            # `$` inside an alternation
            (r"^a\$b$", "a$b", "a$b\n"),          # an escaped `$` stays literal
            (r"^[$]x$", "$x", "$x\n"),            # `$` inside a character class stays literal
            (r"^\d+$", "123", "\u0661\u0662"),    # \d is ASCII only
        ):
            schema = {"type": "string", "pattern": pat}
            self.assertEqual([], self.v(schema, good), (pat, good))
            self.assertTrue(self.v(schema, bad), (pat, bad))

    def test_unknown_keyword_is_an_error_at_any_depth(self):
        for schema in (
            {"type": "object", "uniqueItems": True},
            {"properties": {"a": {"maxLength": 3}}},
            {"$defs": {"d": {"dependentRequired": {}}}, "type": "object"},
            {"oneOf": [{"type": "string"}, {"contains": {}}]},
            {"items": {"properties": {"x": {"exclusiveMinimum": 0}}}},
        ):
            with self.assertRaises(validate.SchemaError, msg=schema):
                validate.Validator(schema)

    def test_unsupported_ref_and_format_and_type_are_errors(self):
        for schema in ({"$ref": "http://x/y.json"}, {"$ref": "#/properties/a"},
                       {"format": "uri"}, {"type": "date"}):
            with self.assertRaises(validate.SchemaError, msg=schema):
                validate.Validator(schema)

    def test_unresolved_ref(self):
        with self.assertRaises(validate.SchemaError):
            self.v({"$ref": "#/$defs/nope"}, 1)

    def test_property_named_like_a_keyword_is_not_a_keyword(self):
        self.assertEqual([], self.v({"properties": {"title": {"type": "string"},
                                                    "uniqueItems": {"type": "integer"}}}, {"uniqueItems": 1}))

    def test_annotations_are_ignored(self):
        validate.Validator({"$schema": "x", "$id": "y", "title": "t", "description": "d", "type": "null"})

    def test_types(self):
        self.assertEqual([], self.v({"type": ["integer", "null"]}, None))
        self.assertEqual([], self.v({"type": "integer"}, 3.0))
        self.assertTrue(self.v({"type": "integer"}, 3.5))
        self.assertTrue(self.v({"type": "number"}, True))
        self.assertTrue(self.v({"type": "integer"}, "3"))

    def test_const_enum_minimum_minlength(self):
        self.assertTrue(self.v({"const": 1}, True))
        self.assertEqual([], self.v({"const": 1}, 1.0))
        self.assertTrue(self.v({"enum": ["V1", "V2"]}, "V3"))
        self.assertTrue(self.v({"minimum": 0}, -1))
        self.assertTrue(self.v({"minLength": 1}, ""))

    def test_not_anyof_allof_oneof(self):
        self.assertTrue(self.v({"not": {"type": "string"}}, "a"))
        self.assertTrue(self.v({"anyOf": [{"type": "string"}, {"type": "null"}]}, 1))
        self.assertEqual([], self.v({"anyOf": [{"type": "string"}, {"type": "null"}]}, None))
        self.assertTrue(self.v({"allOf": [{"type": "integer"}, {"minimum": 5}]}, 3))
        self.assertTrue(self.v({"oneOf": [{"type": "integer"}, {"minimum": 0}]}, 1))  # matches both

    def test_if_then(self):
        s = {"if": {"required": ["e"]}, "then": {"properties": {"x": {"type": "null"}}}}
        self.assertEqual([], self.v(s, {"x": 1}))
        self.assertTrue(self.v(s, {"e": 1, "x": 1}))
        with self.assertRaises(validate.SchemaError):
            validate.Validator({"then": {}})

    def test_additional_properties_schema(self):
        s = {"properties": {"a": {}}, "additionalProperties": {"type": "integer"}}
        self.assertEqual([], self.v(s, {"a": "x", "b": 1}))
        self.assertTrue(self.v(s, {"b": "x"}))


class RefsUpFront(unittest.TestCase):
    """NDC-R4: every $ref is resolved when the schema is checked, not when an instance reaches it."""

    def test_a_dangling_ref_in_an_unreachable_branch_is_an_error(self):
        for schema in (
            {"$defs": {"a": {"type": "null"}}, "properties": {"x": {"$ref": "#/$defs/missing"}}},
            {"type": "object", "if": {"required": ["never"]}, "then": {"$ref": "#/$defs/missing"}},
            {"$defs": {"a": {"$ref": "#/$defs/missing"}}},
            {"oneOf": [{"type": "null"}, {"items": {"$ref": "#/$defs/nope"}}]},
        ):
            with self.assertRaises(validate.SchemaError, msg=schema):
                validate.Validator(schema)
        with self.assertRaises(validate.SchemaError):
            validate.check_schema({"properties": {"x": {"$ref": "#/$defs/d"}}})  # no $defs at all

    def test_resolvable_refs_and_recursion_through_a_property_are_fine(self):
        schema = {"$defs": {"tree": {"type": "object", "properties": {"kids": {"type": "array",
                                                                                "items": {"$ref": "#/$defs/tree"}}}}},
                  "$ref": "#/$defs/tree"}
        v = validate.Validator(schema)
        self.assertEqual([], v.validate({"kids": [{"kids": []}]}))
        self.assertTrue(v.validate({"kids": [1]}))

    def test_a_ref_alias_cycle_is_an_error(self):
        for defs in ({"a": {"$ref": "#/$defs/a"}},
                     {"a": {"$ref": "#/$defs/b"}, "b": {"$ref": "#/$defs/a"}},
                     {"a": {"$ref": "#/$defs/b"}, "b": {"$ref": "#/$defs/c"}, "c": {"$ref": "#/$defs/a"}}):
            with self.assertRaises(validate.SchemaError, msg=defs):
                validate.Validator({"$defs": defs, "$ref": "#/$defs/a"})
        # a chain that ends is fine
        validate.Validator({"$defs": {"a": {"$ref": "#/$defs/b"}, "b": {"type": "null"}}, "$ref": "#/$defs/a"})


class DemoSchemaDir(unittest.TestCase):
    """A tiny schema directory (scenario "demo"), no pragma cache."""

    SCHEMA = {"type": "object", "required": ["scenario"], "properties": {"scenario": {"const": "demo"},
                                                                          "n": {"type": "number"}}}

    def setUp(self):
        self.dir = tempfile.mkdtemp(prefix="ndc-strict-test-")
        self.addCleanup(shutil.rmtree, self.dir, True)
        self.schemas = os.path.join(self.dir, "schemas")
        os.makedirs(os.path.join(self.schemas, "demo"))
        with open(os.path.join(self.schemas, "demo", "schema.json"), "w") as f:
            json.dump(self.SCHEMA, f)

    def write(self, name, text):
        p = os.path.join(self.dir, name)
        with open(p, "w") as f:
            f.write(text)
        return p

    def errs(self, name, text):
        return validate.validate_file(self.write(name, text), self.schemas)


class StrictInput(DemoSchemaDir):
    """NDC-R4: NaN, Infinity, overflowing numbers and duplicate keys are errors."""

    def test_nan_and_infinity_are_rejected(self):
        for bad in ("NaN", "Infinity", "-Infinity"):
            errs = self.errs("demo.json", '{"scenario": "demo", "n": %s}' % bad)
            self.assertTrue(any("unreadable report" in m and bad.lstrip("-") in m for _, m in errs), (bad, errs))

    def test_numbers_overflowing_to_infinity_are_rejected(self):
        errs = self.errs("demo.json", '{"scenario": "demo", "n": 1e999}')
        self.assertTrue(any("overflows to infinity" in m for _, m in errs), errs)

    def test_ordinary_numbers_are_fine(self):
        self.assertEqual([], self.errs("demo.json", '{"scenario": "demo", "n": -1.5e300}'))
        self.assertEqual([], self.errs("demo.json", '{"scenario": "demo", "n": 12345678901234567890123}'))

    def test_duplicate_keys_are_rejected_at_any_depth(self):
        for text in ('{"scenario": "demo", "scenario": "demo"}',
                     '{"scenario": "demo", "n": 1, "n": 2}',
                     '{"scenario": "demo", "x": {"a": 1, "a": 2}}',
                     '{"scenario": "demo", "x": [{"a": 1, "b": 2, "a": 3}]}'):
            errs = self.errs("demo.json", text)
            self.assertTrue(any("duplicate object key" in m for _, m in errs), (text, errs))

    def test_a_schema_with_a_duplicate_key_is_a_schema_error(self):
        with open(os.path.join(self.schemas, "demo", "schema.json"), "w") as f:
            f.write('{"type": "object", "type": "array"}')
        self.write("demo.json", '{"scenario": "demo"}')
        with self.assertRaises(validate.SchemaError):
            validate.validate_file(os.path.join(self.dir, "demo.json"), self.schemas)
        self.assertEqual(1, validate.main(["--schemas", self.schemas, os.path.join(self.dir, "demo.json")]))

    def test_gz_reports_are_read_strictly_too(self):
        import gzip
        p = os.path.join(self.dir, "demo.json.gz")
        with gzip.open(p, "wb") as f:
            f.write(b'{"scenario": "demo", "n": NaN}')
        self.assertTrue(validate.validate_file(p, self.schemas))


class BasisAndSidecars(DemoSchemaDir):
    """Turbo bases: <scenario>.<basis>.json is a report for <scenario>; sidecars are never reports."""

    def test_basis_files_are_validated_as_their_scenario(self):
        good = '{"scenario": "demo", "n": 1}'
        for name in ("demo.as-shipped.json", "demo.current-thread.json", "demo.b2.json"):
            self.assertEqual([], self.errs(name, good), name)
            self.assertEqual("demo", validate.scenario_id_for(os.path.join(self.dir, name), self.schemas, None))

    def test_the_scenario_field_must_equal_the_id_prefix(self):
        errs = self.errs("demo.as-shipped.json", '{"scenario": "other", "n": 1}')
        self.assertTrue(any(p == "/scenario" and "'demo'" in m for p, m in errs), errs)
        errs = self.errs("demo.as-shipped.json", '{"n": 1}')
        self.assertTrue(errs)

    def test_a_basis_on_an_unknown_scenario_or_with_a_bad_basis_name_has_no_schema(self):
        for name in ("nothing.as-shipped.json", "demo.As_Shipped.json", "demo..json", "demo.-x.json"):
            errs = self.errs(name, '{"scenario": "demo"}')
            self.assertTrue(any("no schema for scenario" in m for _, m in errs), (name, errs))

    def test_a_directory_scan_skips_diagnostics_and_provenance_sidecars(self):
        self.write("demo.as-shipped.json", '{"scenario": "demo"}')
        self.write("demo.current-thread.json", '{"scenario": "demo"}')
        self.write("demo.diagnostics.json", "not json at all")
        self.write("demo.provenance.json", "{}")
        self.write("demo.json.diagnostics.json.gz", "x")
        found = [os.path.basename(f) for f in validate.find_reports([self.dir])]
        self.assertEqual(["demo.as-shipped.json", "demo.current-thread.json"], found)
        self.assertEqual(0, validate.main(["--schemas", self.schemas, self.dir]))

    def test_an_explicitly_named_diagnostics_file_is_not_silently_accepted(self):
        p = self.write("demo.diagnostics.json", '{"scenario": "demo"}')
        errs = validate.validate_file(p, self.schemas)
        self.assertTrue(any("sidecar, not a report" in m for _, m in errs), errs)
        self.assertEqual(1, validate.main(["--schemas", self.schemas, p]))


if __name__ == "__main__":
    unittest.main()
