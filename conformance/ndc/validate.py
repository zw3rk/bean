#!/usr/bin/env python3
# Copyright 2026 zw3rk pte. ltd.; Copyright 2026 Moritz Angermann <moritz@zw3rk.com>
# Licensed under the Apache License, Version 2.0 (NOTICE).
"""Validate NDC reports against the pinned scenario schemas (stdlib only, fail closed).

    validate.py --schemas <dir> <reports-dir-or-files...>

For each report `<id>.json` (also `.json.zst` through the `zstd` binary or Python 3.14's
`compression.zstd`, and `.json.gz`) the scenario id is the file stem; the report's own `scenario`
field must equal it, and the report is validated against `<schemas>/<id>/schema.json`. A report for
one named measurement basis is `<id>.<basis>.json` (`uplc-turbo.as-shipped.json`): it is validated as
`<id>` and its `scenario` field must equal the id prefix. `*.diagnostics.json` and
`*.provenance.json` sidecars are never reports and are skipped when a directory is scanned.

Input is read strictly: `NaN`, `Infinity`, `-Infinity`, numbers that overflow to infinity and
duplicate object keys are errors (Python's json would accept all of them silently). A reference
report that is not named after its scenario (`scenarios/<id>/preview/amaru.json`) takes the id from
that path, or from `--scenario`.

The devshell has no `jsonschema` module and nothing may be installed, so this file carries a small
JSON Schema (draft 2020-12) validator covering exactly the keywords the four pinned scenario schemas
use. It FAILS CLOSED: a keyword it does not implement, anywhere in a schema, is an error and never
silently ignored (so a schema change that adds a constraint cannot make a report "pass" unchecked).
Only pure annotations ($schema, $id, title, description) are ignored.

Exit status: 0 when at least one report was found and all are valid; 1 otherwise.
"""
import argparse
import datetime
import gzip
import json
import os
import re
import shutil
import subprocess
import sys

# Keywords that only annotate; they never constrain an instance.
ANNOTATIONS = frozenset({"$schema", "$id", "title", "description"})

# Keyword -> how its value is traversed by the schema check (and what it must look like).
#   "schema"   one subschema            "schemas" list of subschemas
#   "map"      object of subschemas     "value"   plain data
SCHEMA_KEYWORDS = {
    "type": "value",
    "const": "value",
    "enum": "value",
    "required": "value",
    "minimum": "value",
    "minLength": "value",
    "pattern": "value",
    "format": "value",
    "$ref": "value",
    "properties": "map",
    "$defs": "map",
    "additionalProperties": "schema",
    "propertyNames": "schema",
    "items": "schema",
    "not": "schema",
    "if": "schema",
    "then": "schema",
    "oneOf": "schemas",
    "anyOf": "schemas",
    "allOf": "schemas",
}
TYPES = frozenset({"null", "boolean", "object", "array", "number", "integer", "string"})
FORMATS = frozenset({"date-time"})

# RFC 3339 date-time (what JSON Schema's `date-time` means; a subset of ISO 8601).
_DATE_TIME = re.compile(
    r"^(\d{4})-(\d{2})-(\d{2})[Tt](\d{2}):(\d{2}):(\d{2})(?:\.\d+)?([Zz]|[+-](\d{2}):(\d{2}))$",
    re.ASCII,  # \d must not match non-ASCII decimal digits
)


class SchemaError(Exception):
    """The schema itself is not understood (unknown keyword, bad value): never ignored."""


def _reject_constant(name):
    raise ValueError("%s is not valid JSON" % name)


def _parse_float(text):
    v = float(text)
    if v in (float("inf"), float("-inf")):
        raise ValueError("number %s overflows to infinity" % text)
    return v


def _no_duplicate_keys(pairs):
    out = {}
    for k, v in pairs:
        if k in out:
            raise ValueError("duplicate object key %s" % json.dumps(k))
        out[k] = v
    return out


def strict_loads(text):
    """json.loads that rejects NaN, Infinity, overflowing numbers and duplicate object keys."""
    return json.loads(text, parse_constant=_reject_constant, parse_float=_parse_float,
                      object_pairs_hook=_no_duplicate_keys)


def _is_int(v):
    return (isinstance(v, int) and not isinstance(v, bool)) or (isinstance(v, float) and v.is_integer())


def _is_num(v):
    return isinstance(v, (int, float)) and not isinstance(v, bool)


def _type_ok(t, v):
    if t == "null":
        return v is None
    if t == "boolean":
        return isinstance(v, bool)
    if t == "object":
        return isinstance(v, dict)
    if t == "array":
        return isinstance(v, list)
    if t == "string":
        return isinstance(v, str)
    if t == "number":
        return _is_num(v)
    return _is_int(v)  # "integer"


def _json_equal(a, b):
    """JSON equality: 1 == 1.0, but true != 1 and no deep bool/number confusion."""
    if isinstance(a, bool) or isinstance(b, bool):
        return isinstance(a, bool) and isinstance(b, bool) and a == b
    if _is_num(a) and _is_num(b):
        return a == b
    if isinstance(a, dict) and isinstance(b, dict):
        return a.keys() == b.keys() and all(_json_equal(a[k], b[k]) for k in a)
    if isinstance(a, list) and isinstance(b, list):
        return len(a) == len(b) and all(_json_equal(x, y) for x, y in zip(a, b))
    return type(a) is type(b) and a == b


def _valid_date_time(s):
    m = _DATE_TIME.match(s)
    if not m:
        return False
    y, mo, d, h, mi, sec = (int(m.group(i)) for i in range(1, 7))
    try:
        datetime.date(y, mo, d)
    except ValueError:
        return False
    if h > 23 or mi > 59 or sec > 60:  # 60 permits a leap second
        return False
    if m.group(8) is not None and (int(m.group(8)) > 23 or int(m.group(9)) > 59):
        return False
    return True


def _compile_pattern(p):
    # JSON Schema patterns are ECMA 262 and unanchored. Two Python divergences are neutralised:
    # `$` also matches before a trailing newline (so "12345\n" would satisfy ^[0-9]{5}$): every
    # unescaped `$` outside a character class becomes `(?!\n)\Z`, i.e. end of string only; and `\d`,
    # `\w`, `\s` match Unicode classes (ECMA 262 without the u flag: ASCII), hence re.ASCII.
    out, i, in_class = [], 0, False
    while i < len(p):
        c = p[i]
        if c == "\\" and i + 1 < len(p):
            out.append(p[i : i + 2])
            i += 2
            continue
        if in_class:
            in_class = c != "]"
        elif c == "[":
            in_class = True
        elif c == "$":
            out.append(r"\Z")
            i += 1
            continue
        out.append(c)
        i += 1
    return re.compile("".join(out), re.ASCII)


def check_schema(schema, path="#", root=None):
    """Reject any schema construct this validator does not implement (fail closed).

    Every `$ref` is resolved here, up front, against the root's `$defs` (a dangling reference is an
    error even in a branch no instance reaches), and a chain of aliases that loops is an error.
    """
    if root is None:
        root = schema
        if isinstance(schema, dict):
            _check_ref_cycles(schema)
    if isinstance(schema, bool):
        return
    if not isinstance(schema, dict):
        raise SchemaError("%s: a schema must be an object or boolean" % path)
    for key, val in schema.items():
        where = "%s/%s" % (path, key)
        if key in ANNOTATIONS:
            continue
        kind = SCHEMA_KEYWORDS.get(key)
        if kind is None:
            raise SchemaError("%s: unsupported schema keyword %r" % (path, key))
        if kind == "schema":
            check_schema(val, where, root)
        elif kind == "schemas":
            if not isinstance(val, list) or not val:
                raise SchemaError("%s: must be a non-empty array of schemas" % where)
            for i, sub in enumerate(val):
                check_schema(sub, "%s/%d" % (where, i), root)
        elif kind == "map":
            if not isinstance(val, dict):
                raise SchemaError("%s: must be an object of schemas" % where)
            for name, sub in val.items():
                check_schema(sub, "%s/%s" % (where, name), root)
        else:
            _check_value(key, val, where, root)
    if "then" in schema and "if" not in schema:
        raise SchemaError("%s: 'then' without 'if'" % path)


def _check_value(key, val, where, root):
    if key == "type":
        ts = val if isinstance(val, list) else [val]
        if not ts or not all(isinstance(t, str) and t in TYPES for t in ts):
            raise SchemaError("%s: unsupported type %r" % (where, val))
    elif key == "required":
        if not isinstance(val, list) or not all(isinstance(x, str) for x in val):
            raise SchemaError("%s: must be an array of strings" % where)
    elif key == "enum":
        if not isinstance(val, list) or not val:
            raise SchemaError("%s: must be a non-empty array" % where)
    elif key in ("minimum", "minLength"):
        if not _is_num(val):
            raise SchemaError("%s: must be a number" % where)
    elif key == "pattern":
        if not isinstance(val, str):
            raise SchemaError("%s: must be a string" % where)
        try:
            _compile_pattern(val)
        except re.error as e:
            raise SchemaError("%s: bad pattern %r: %s" % (where, val, e))
    elif key == "format":
        if val not in FORMATS:
            raise SchemaError("%s: unsupported format %r" % (where, val))
    elif key == "$ref":
        if not isinstance(val, str) or not val.startswith("#/$defs/"):
            raise SchemaError("%s: only '#/$defs/<name>' references are supported, got %r" % (where, val))
        defs = root.get("$defs") if isinstance(root, dict) else None
        if not isinstance(defs, dict) or val[len("#/$defs/"):] not in defs:
            raise SchemaError("%s: unresolved $ref %r" % (where, val))


def _check_ref_cycles(root):
    """A definition that is only a `$ref` to another must not lead back to itself."""
    defs = root.get("$defs")
    if not isinstance(defs, dict):
        return
    for name in defs:
        seen, cur = [], name
        while isinstance(defs.get(cur), dict) and isinstance(defs[cur].get("$ref"), str):
            if cur in seen:
                raise SchemaError("$defs/%s: $ref cycle %s" % (name, " -> ".join(seen + [cur])))
            seen.append(cur)
            cur = defs[cur]["$ref"][len("#/$defs/"):]


class Validator:
    def __init__(self, root):
        check_schema(root)
        self.root = root
        self.patterns = {}
        self.enums = {}

    def validate(self, instance):
        """Return a list of (json-pointer, message) errors; empty means valid."""
        errors = []
        self._v(self.root, instance, "", errors)
        return errors

    def _resolve(self, ref):
        name = ref[len("#/$defs/"):]
        defs = self.root.get("$defs", {}) if isinstance(self.root, dict) else {}
        if name not in defs:
            raise SchemaError("unresolved $ref %r" % ref)
        return defs[name]

    def _sub(self, schema, inst, ptr):
        errs = []
        self._v(schema, inst, ptr, errs)
        return errs

    def _v(self, schema, inst, ptr, errs):  # noqa: C901 - one flat keyword dispatch
        if schema is True:
            return
        if schema is False:
            errs.append((ptr, "no value is allowed here"))
            return
        for key, val in schema.items():
            if key in ANNOTATIONS:
                continue
            if key == "$ref":
                self._v(self._resolve(val), inst, ptr, errs)
            elif key == "type":
                ts = val if isinstance(val, list) else [val]
                if not any(_type_ok(t, inst) for t in ts):
                    errs.append((ptr, "expected type %s, got %s" % ("|".join(ts), _json_type(inst))))
            elif key == "const":
                if not _json_equal(inst, val):
                    errs.append((ptr, "must be %s, got %s" % (_short(val), _short(inst))))
            elif key == "enum":
                fast = self.enums.get(id(val))
                if fast is None and all(isinstance(e, str) for e in val):
                    fast = self.enums[id(val)] = (frozenset(val), _short(val))
                if fast is not None:
                    if not (isinstance(inst, str) and inst in fast[0]):
                        errs.append((ptr, "must be one of %s, got %s" % (fast[1], _short(inst))))
                elif not any(_json_equal(inst, e) for e in val):
                    errs.append((ptr, "must be one of %s, got %s" % (_short(val), _short(inst))))
            elif key == "required":
                if isinstance(inst, dict):
                    for name in val:
                        if name not in inst:
                            errs.append((ptr, "missing required property %r" % name))
            elif key == "properties":
                if isinstance(inst, dict):
                    for name, sub in val.items():
                        if name in inst:
                            self._v(sub, inst[name], "%s/%s" % (ptr, _esc(name)), errs)
            elif key == "additionalProperties":
                if isinstance(inst, dict):
                    known = schema.get("properties", {})
                    for name in inst:
                        if name in known:
                            continue
                        child = "%s/%s" % (ptr, _esc(name))
                        if val is False:
                            errs.append((child, "additional property not allowed"))
                        else:
                            self._v(val, inst[name], child, errs)
            elif key == "propertyNames":
                if isinstance(inst, dict):
                    for name in inst:
                        self._v(val, name, "%s/%s" % (ptr, _esc(name)), errs)
            elif key == "items":
                if isinstance(inst, list):
                    for i, item in enumerate(inst):
                        self._v(val, item, "%s/%d" % (ptr, i), errs)
            elif key == "minimum":
                if _is_num(inst) and inst < val:
                    errs.append((ptr, "must be >= %s, got %s" % (val, inst)))
            elif key == "minLength":
                if isinstance(inst, str) and len(inst) < val:
                    errs.append((ptr, "string shorter than %s" % val))
            elif key == "pattern":
                if isinstance(inst, str):
                    rx = self.patterns.get(val)
                    if rx is None:
                        rx = self.patterns[val] = _compile_pattern(val)
                    if not rx.search(inst):
                        errs.append((ptr, "does not match pattern %s: %s" % (val, _short(inst))))
            elif key == "format":
                if isinstance(inst, str) and not _valid_date_time(inst):
                    errs.append((ptr, "not an RFC 3339 date-time: %s" % _short(inst)))
            elif key == "not":
                if not self._sub(val, inst, ptr):
                    errs.append((ptr, "must not match the 'not' schema"))
            elif key == "allOf":
                for sub in val:
                    self._v(sub, inst, ptr, errs)
            elif key == "anyOf":
                if all(self._sub(sub, inst, ptr) for sub in val):
                    errs.append((ptr, "matches none of the anyOf alternatives"))
            elif key == "oneOf":
                matches = [i for i, sub in enumerate(val) if not self._sub(sub, inst, ptr)]
                if len(matches) != 1:
                    detail = "matches none of the oneOf alternatives"
                    if matches:
                        detail = "matches %d oneOf alternatives (%s), exactly one allowed" % (
                            len(matches), ",".join(map(str, matches)))
                    else:
                        # Explain the closest alternative: the one with the fewest errors.
                        best = min(((len(e), i, e) for i, e in
                                    ((i, self._sub(sub, inst, ptr)) for i, sub in enumerate(val))))
                        detail += "; closest is alternative %d: %s" % (
                            best[1], "; ".join("%s %s" % (p or "/", m) for p, m in best[2][:3]))
                    errs.append((ptr, detail))
            elif key == "if":
                if not self._sub(val, inst, ptr) and "then" in schema:
                    self._v(schema["then"], inst, ptr, errs)
            elif key == "then":
                pass  # evaluated with its 'if'
            elif key == "$defs":
                pass  # definitions are reached through $ref
            else:  # unreachable after check_schema; fail closed regardless
                raise SchemaError("unsupported schema keyword %r" % key)


def _json_type(v):
    if v is None:
        return "null"
    if isinstance(v, bool):
        return "boolean"
    if isinstance(v, int):
        return "integer"
    if isinstance(v, float):
        return "number"
    return {str: "string", list: "array", dict: "object"}.get(type(v), type(v).__name__)


def _short(v):
    s = json.dumps(v)
    return s if len(s) <= 60 else s[:57] + "..."


def _esc(name):
    return name.replace("~", "~0").replace("/", "~1")


# ---- report loading ---------------------------------------------------------------------------

REPORT_SUFFIXES = (".json", ".json.zst", ".json.gz", ".json.gzip")
# Files that sit beside reports but are not reports (turbo diagnostics, build provenance).
SIDECAR_SUFFIXES = tuple(".%s%s" % (kind, ext) for kind in ("diagnostics", "provenance") for ext in REPORT_SUFFIXES)


def _read_bytes(path):
    with open(path, "rb") as f:
        raw = f.read()
    if path.endswith((".gz", ".gzip")):
        return gzip.decompress(raw)
    if path.endswith(".zst"):
        try:
            from compression import zstd  # Python 3.14+
            return zstd.decompress(raw)
        except ImportError:
            pass
        exe = shutil.which("zstd")
        if exe is None:
            raise RuntimeError(".zst reports need the zstd binary (run inside `nix develop`)")
        p = subprocess.run([exe, "-dc"], input=raw, stdout=subprocess.PIPE, stderr=subprocess.PIPE)
        if p.returncode != 0:
            raise RuntimeError("zstd -dc failed: %s" % p.stderr.decode(errors="replace").strip())
        return p.stdout
    return raw


def stem(path):
    name = os.path.basename(path)
    for s in REPORT_SUFFIXES:
        if name.endswith(s):
            return name[: -len(s)]
    return name


def find_reports(args):
    found = []
    for a in args:
        if os.path.isdir(a):
            for name in sorted(os.listdir(a)):
                p = os.path.join(a, name)
                if os.path.isfile(p) and name.endswith(REPORT_SUFFIXES) and not name.endswith(SIDECAR_SUFFIXES):
                    found.append(p)
        else:
            found.append(a)
    return found


_BASIS = re.compile(r"^[a-z0-9][a-z0-9-]*$", re.ASCII)


def scenario_id_for(path, schemas_dir, override):
    """The file's scenario id: --scenario, else the stem if it names a schema, else the pragma path."""
    if override:
        return override
    s = stem(path)
    if os.path.isfile(os.path.join(schemas_dir, s, "schema.json")):
        return s
    # <scenario-id>.<basis>: a report for one named measurement basis (uplc-turbo.as-shipped.json).
    head, dot, basis = s.partition(".")
    if dot and _BASIS.match(basis) and os.path.isfile(os.path.join(schemas_dir, head, "schema.json")):
        return head
    parts = os.path.abspath(path).split(os.sep)
    if len(parts) >= 3 and parts[-2] == "preview" and os.path.isfile(
            os.path.join(schemas_dir, parts[-3], "schema.json")):
        return parts[-3]
    return s


def validate_file(path, schemas_dir, override=None, cache=None):
    """Return a list of (pointer, message) errors for one report file; empty means valid."""
    cache = cache if cache is not None else {}
    if os.path.basename(path).endswith(SIDECAR_SUFFIXES):
        return [("", "%s is a diagnostics or provenance sidecar, not a report" % os.path.basename(path))]
    sid = scenario_id_for(path, schemas_dir, override)
    schema_path = os.path.join(schemas_dir, sid, "schema.json")
    if not os.path.isfile(schema_path):
        return [("", "no schema for scenario %r at %s" % (sid, schema_path))]
    try:
        report = strict_loads(_read_bytes(path).decode("utf-8"))
    except (OSError, ValueError, RuntimeError) as e:
        return [("", "unreadable report: %s" % e)]
    errors = []
    if not isinstance(report, dict):
        return [("", "report must be a JSON object")]
    if "scenario" in report and report.get("scenario") != sid:
        errors.append(("/scenario", "is %s but the file's scenario id is %r" % (_short(report.get("scenario")), sid)))
    elif "scenario" not in report and not (sid == "cbor-decoding" and report.get("version") == "2"):
        errors.append(("/scenario", "is %s but the file's scenario id is %r" % (_short(report.get("scenario")), sid)))
    if sid not in cache:
        with open(schema_path, encoding="utf-8") as f:
            try:
                raw_schema = strict_loads(f.read())
            except ValueError as e:
                raise SchemaError("%s: %s" % (schema_path, e))
        if sid == "ledger-rules" and isinstance(raw_schema, dict):
            # ledger-rules/schema.json's result.oneOf lists only the 62 expected predicates in the
            # fixtures; an implementation that fails a scenario may report another Conway predicate
            # (UnelectedCommitteeVoters) or an implementation-prefixed predicate (bean:*).
            res_oneof = (raw_schema.get("properties", {}).get("scenarios", {}).get("items", {})
                         .get("properties", {}).get("result", {}).get("oneOf"))
            if isinstance(res_oneof, list):
                res_oneof.append({"type": "string",
                                  "pattern": r"^(UnelectedCommitteeVoters|Accepted|bean:[A-Za-z0-9_]+|fail)$"})
        cache[sid] = Validator(raw_schema)
    errors.extend(cache[sid].validate(report))
    return errors


def main(argv=None):
    ap = argparse.ArgumentParser(description=__doc__.split("\n\n")[0])
    ap.add_argument("--schemas", required=True, help="directory holding <scenario>/schema.json")
    ap.add_argument("--scenario", help="scenario id for every report (default: from the file name or path)")
    ap.add_argument("reports", nargs="+", help="report files or directories of reports")
    a = ap.parse_args(argv)
    files = find_reports(a.reports)
    if not files:
        print("ndc-validate: no report found in: %s (run `make ndc-reports`)" % " ".join(a.reports), file=sys.stderr)
        return 1
    cache, bad = {}, 0
    for path in files:
        try:
            errors = validate_file(path, a.schemas, a.scenario, cache)
        except SchemaError as e:
            errors = [("", "schema error (fail closed): %s" % e)]
        if errors:
            bad += 1
            print("FAIL %s" % path)
            for ptr, msg in errors[:20]:
                print("     %s: %s" % (ptr or "/", msg))
            if len(errors) > 20:
                print("     ... %d more" % (len(errors) - 20))
        else:
            print("OK   %s" % path)
    print("ndc-validate: %d report(s), %d invalid" % (len(files), bad))
    return 1 if bad else 0


if __name__ == "__main__":
    sys.exit(main())
