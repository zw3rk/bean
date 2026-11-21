#!/usr/bin/env python3
#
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
"""Walkthrough notebook tooling for notebooks/<name>.nb/ (standard library only).

  strip [NB.ipynb ...]      remove outputs, execution counts and run metadata in place; with no
                            file, filter stdin to stdout (the git `nbstrip` clean filter)
  check-clean NB.ipynb ...  fail if a notebook carries any output or execution count
  verify EXECUTED.ipynb [--title T] [--marker S]... [--marker-re RE]... [--summary FILE]
                            fail unless every code cell ran, none produced an error, and every
                            marker occurs in the cells' OUTPUT streams (never their source); write
                            the walkthrough (prose, commands, outputs) as Markdown to --summary
                            (default $GITHUB_STEP_SUMMARY)

Generators (notebook.py) build their notebook with `write_notebook`, which writes the same
canonical form `strip` produces, so a generated notebook is already clean and a run-then-stripped
one is byte-identical to it.
"""
import argparse
import json
import os
import re
import sys

KERNELSPEC = {"display_name": "Bash", "language": "bash", "name": "bash"}
LANGUAGE_INFO = {"name": "bash"}
ANSI = re.compile(r"\x1b\[[0-9;?]*[A-Za-z]|\r(?!\n)")


def _lines(text):
    text = text.strip("\n")
    parts = text.split("\n")
    return [line + "\n" for line in parts[:-1]] + [parts[-1]]


def canonical(nb):
    """The never-run form of a notebook: sources, ids and tags only."""
    cells = []
    for cell in nb.get("cells", []):
        source = cell.get("source", [])
        if isinstance(source, str):
            source = _lines(source)
        tags = cell.get("metadata", {}).get("tags")
        metadata = {"tags": tags} if tags else {}
        out = {"cell_type": cell["cell_type"], "id": cell.get("id"), "metadata": metadata,
               "source": source}
        if cell["cell_type"] == "code":
            out["execution_count"] = None
            out["outputs"] = []
        cells.append(out)
    return {
        "cells": cells,
        "metadata": {"kernelspec": KERNELSPEC, "language_info": LANGUAGE_INFO},
        "nbformat": 4,
        "nbformat_minor": 5,
    }


def dumps(nb):
    return json.dumps(nb, indent=1, ensure_ascii=False, sort_keys=True) + "\n"


def write_notebook(cells, path):
    """Write [(cell_type, id, text), ...] as a canonical notebook (used by each notebook.py)."""
    nb = {"cells": [{"cell_type": kind, "id": cid, "source": _lines(text)} for kind, cid, text in cells]}
    ids = [cid for _, cid, _ in cells]
    if len(ids) != len(set(ids)):
        raise SystemExit("duplicate cell ids")
    with open(path, "w", encoding="utf-8") as handle:
        handle.write(dumps(canonical(nb)))


def cmd_strip(paths):
    if not paths:
        data = sys.stdin.read()
        if data.strip():
            sys.stdout.write(dumps(canonical(json.loads(data))))
        return 0
    for path in paths:
        with open(path, encoding="utf-8") as handle:
            nb = json.load(handle)
        with open(path, "w", encoding="utf-8") as handle:
            handle.write(dumps(canonical(nb)))
    return 0


def cmd_check_clean(paths):
    bad = 0
    for path in paths:
        with open(path, encoding="utf-8") as handle:
            nb = json.load(handle)
        for cell in nb.get("cells", []):
            if cell.get("cell_type") == "code" and (cell.get("outputs") or cell.get("execution_count")):
                print(f"✗ {path}: cell {cell.get('id')} carries outputs", file=sys.stderr)
                bad += 1
                break
    return 1 if bad else 0


def streams(cell):
    """(text of all stream/result outputs, [error strings]) of one executed code cell."""
    text, errors = [], []
    for out in cell.get("outputs", []):
        kind = out.get("output_type")
        if kind == "stream":
            text.append("".join(out.get("text", [])))
        elif kind in ("execute_result", "display_data"):
            text.append("".join(out.get("data", {}).get("text/plain", [])))
        elif kind == "error":
            errors.append(f"{out.get('ename', 'Error')}: {out.get('evalue', '')}")
    return ANSI.sub("", "".join(text)), errors


def clip(text, head=25, tail=40):
    lines = text.rstrip("\n").split("\n")
    if len(lines) <= head + tail + 5:
        return "\n".join(lines)
    return "\n".join(lines[:head] + [f"… {len(lines) - head - tail} lines omitted …"] + lines[-tail:])


def cmd_verify(args):
    with open(args.notebook, encoding="utf-8") as handle:
        nb = json.load(handle)
    failures, outputs, rows, body = [], [], [], []
    number = 0
    for cell in nb.get("cells", []):
        source = "".join(cell.get("source", []))
        if cell.get("cell_type") == "markdown":
            body.append(source + "\n")
            continue
        if cell.get("cell_type") != "code":
            continue
        number += 1
        text, errors = streams(cell)
        outputs.append(text)
        ran = cell.get("execution_count") is not None
        ok = ran and not errors
        if not ok:
            reason = errors[0] if errors else "not executed"
            failures.append((cell.get("id"), reason, text))
        rows.append((number, cell.get("id"), "✅" if ok else "❌"))
        body.append(f"<details><summary>{'✅' if ok else '❌'} <code>[{number}] {cell.get('id')}</code></summary>\n\n"
                    f"```bash\n{source}\n```\n</details>\n")
        if text.strip() or errors:
            body.append("```text\n" + clip(text + ("\n" + "\n".join(errors) if errors else "")) + "\n```\n")
    produced = "\n".join(outputs)
    found = []
    for marker in args.marker:
        line = next((l for l in produced.split("\n") if marker in l), None)
        found.append((marker, line))
    for pattern in args.marker_re:
        line = next((l for l in produced.split("\n") if re.search(pattern, l)), None)
        found.append((pattern, line))
    missing = [m for m, line in found if line is None]

    ok = not failures and not missing and number > 0
    head = [f"## {'✅' if ok else '❌'} {args.title}", "",
            f"Code cells: {number - len(failures)}/{number} ran without error · "
            f"markers: {len(found) - len(missing)}/{len(found)} found in the outputs", ""]
    if found:
        head += ["| Marker | Output line |", "|---|---|"]
        for marker, line in found:
            shown = (line or "**missing**").strip().replace("|", "\\|")[:160]
            head.append(f"| `{marker}` | {shown} |")
        head.append("")
    for cid, reason, text in failures:
        head += [f"### ❌ cell `{cid}`: {reason}", "```text", clip(text, 5, 40), "```", ""]
        print(f"::error title=notebook cell {cid}::{reason}", file=sys.stderr)
    for marker in missing:
        print(f"::error title=missing marker::{marker} is not in any cell output", file=sys.stderr)
    summary = "\n".join(head + ["<details><summary>Walkthrough</summary>", ""] + body + ["</details>", ""])
    if len(summary.encode()) > 900_000:
        summary = summary[:900_000] + "\n… (truncated; see the executed notebook artifact)\n"
    if args.summary:
        with open(args.summary, "a", encoding="utf-8") as handle:
            handle.write(summary)
    if args.markdown:
        with open(args.markdown, "w", encoding="utf-8") as handle:
            handle.write(summary)
    if not ok:
        print(f"✗ {args.title}: {len(failures)} failed cell(s), {len(missing)} missing marker(s)", file=sys.stderr)
        return 1
    print(f"PASS: {args.title}: {number} code cells ran, {len(found)} markers found in the outputs")
    return 0


def main():
    parser = argparse.ArgumentParser(description=__doc__.split("\n", 1)[0])
    sub = parser.add_subparsers(dest="command", required=True)
    strip = sub.add_parser("strip")
    strip.add_argument("paths", nargs="*")
    clean = sub.add_parser("check-clean")
    clean.add_argument("paths", nargs="+")
    verify = sub.add_parser("verify")
    verify.add_argument("notebook")
    verify.add_argument("--title", default="notebook walkthrough")
    verify.add_argument("--marker", action="append", default=[])
    verify.add_argument("--marker-re", action="append", default=[])
    verify.add_argument("--summary", default=os.environ.get("GITHUB_STEP_SUMMARY", ""))
    verify.add_argument("--markdown", default="", help="also write the rendered walkthrough here")
    verify.add_argument("--markers-file", default="",
                        help="markers, one per line: `re:<regex>` or a literal; # comments")
    args = parser.parse_args()
    if args.command == "strip":
        return cmd_strip(args.paths)
    if args.command == "check-clean":
        return cmd_check_clean(args.paths)
    if args.markers_file:
        with open(args.markers_file, encoding="utf-8") as handle:
            for line in handle:
                line = line.rstrip("\n")
                if not line.strip() or line.startswith("#"):
                    continue
                if line.startswith("re:"):
                    args.marker_re.append(line[3:])
                else:
                    args.marker.append(line)
    return cmd_verify(args)


if __name__ == "__main__":
    sys.exit(main())
