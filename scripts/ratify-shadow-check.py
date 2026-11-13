#!/usr/bin/env python3
# Copyright 2026 zw3rk pte. ltd.; Copyright 2026 Moritz Angermann <moritz@zw3rk.com>
# Licensed under the Apache License, Version 2.0 (NOTICE).
"""Offline check of the RATIFY-enact shadow CSV against Koios.

Reads <db>/ratify-enact-shadow.csv (one row per closed epoch, written by RatifyEnactShadow) and,
for each epoch, compares every parameter column with Koios epoch_params for that epoch, the
treasury column with Koios totals, and the enacted ids with Koios proposal_list (enacted_epoch).

Koios is read over HTTPS (default per network), or from a directory of saved responses:
  <dir>/epoch_params-<E>.json, <dir>/totals-<E>.json, <dir>/proposal_list.json
(--koios-dir; each file is the JSON array Koios returns). The node never calls Koios.

The parameter columns are every CSV column between root_constitution and pparams_cbor. Each one
Koios does not return (or returns in a shape this script cannot order) is listed as unchecked;
it never counts as agreeing. Rationals (n/d) are compared against Koios's decimal to 1e-12
relative. Cost models are matched by language key (PlutusV1, PlutusScriptV1, plutus:v1, ... all
read as V1), never by dict order; a model given as a dict is ordered by numeric keys, and a dict
with named keys is unchecked.

Per epoch: DISAGREE when a compared column or the enacted ids differ; UNCHECKED when nothing
differs but a column the flip would change (flip_changes_columns) was not compared; AGREE
otherwise. The treasury is the boundary freeze's (after that boundary's withdrawals) and Koios
totals.treasury the pot at the start of the epoch: a difference is printed as a lead, it does not
decide the verdict.

Exit status: 0 every epoch AGREE, 1 a DISAGREE, 3 no DISAGREE but an UNCHECKED, 2 no usable data
or bad usage. Standard library only.
"""

import argparse
import csv
import json
import os
import re
import sys
import urllib.request
from fractions import Fraction

KOIOS = {
    "mainnet": "https://api.koios.rest/api/v1",
    "preprod": "https://preprod.koios.rest/api/v1",
    "preview": "https://preview.koios.rest/api/v1",
}

COST_MODEL_COLUMNS = {
    "cost_model_plutusv1": "v1",
    "cost_model_plutusv2": "v2",
    "cost_model_plutusv3": "v3",
}

FIRST_PARAM_AFTER = "root_constitution"
LAST_PARAM_BEFORE = "pparams_cbor"


def param_columns(header):
    """The parameter columns of a shadow CSV header."""
    try:
        start = header.index(FIRST_PARAM_AFTER) + 1
        end = header.index(LAST_PARAM_BEFORE)
    except ValueError:
        return []
    return header[start:end]


def language_of(key):
    """'PlutusV1', 'PlutusScriptV1', 'plutus:v1', 'plutusv1' -> 'v1'; None when not a language."""
    m = re.search(r"v(\d+)$", re.sub(r"[^a-z0-9]", "", str(key).lower()))
    return "v" + m.group(1) if m else None


def koios_model(cost_models, language):
    """The coefficient list Koios gives for a language: a list, or None (absent or unorderable)."""
    if not isinstance(cost_models, dict):
        return None
    for key, value in cost_models.items():
        if language_of(key) != language:
            continue
        if isinstance(value, list):
            return [int(v) for v in value]
        if isinstance(value, dict):
            # A map has no position of its own: it is ordered by its numeric keys, and only when
            # those keys are exactly 0..n-1 (no gap, no duplicate, no name). Anything else fails
            # closed (unchecked) with a message, never a guessed order.
            keys = [str(k) for k in value]
            if all(re.fullmatch(r"\d+", k) for k in keys):
                ordered = sorted(keys, key=int)
                if [int(k) for k in ordered] == list(range(len(ordered))):
                    return [int(value[k]) for k in ordered]
            print(
                "ratify-shadow-check: Koios cost model %s is a map whose keys are not exactly "
                "0..n-1; its order is unknown, so it is unchecked" % key,
                file=sys.stderr,
            )
            return None
        return None
    return None


def same(ours, theirs):
    """One CSV cell against one Koios value: True, False, or None (not comparable)."""
    if theirs is None or ours == "":
        return None
    if "/" in ours:
        n, d = ours.split("/", 1)
        x = Fraction(int(n), int(d))
        try:
            y = Fraction(str(theirs))
        except ValueError:
            return None
        return abs(x - y) <= Fraction(1, 10**12) * max(1, abs(y))
    try:
        return int(ours) == int(theirs)
    except (TypeError, ValueError):
        return str(ours) == str(theirs)


def check_row(row, header, koios, totals, enacted_ids):
    """Judge one CSV row. Returns (verdict, differs, unchecked, treasury_note)."""
    differs, unchecked = [], []
    cost_models = koios.get("cost_models")
    if isinstance(cost_models, str):
        try:
            cost_models = json.loads(cost_models)
        except ValueError:
            cost_models = None
    for col in param_columns(header):
        ours = row.get(col, "")
        if col in COST_MODEL_COLUMNS:
            theirs = koios_model(cost_models, COST_MODEL_COLUMNS[col])
            if theirs is None:
                verdict = None
            else:
                verdict = ([int(v) for v in ours.split()] if ours else []) == theirs
        else:
            verdict = same(ours, koios.get(col)) if col in koios else None
        if verdict is None:
            unchecked.append(col)
        elif not verdict:
            differs.append(col)
    if enacted_ids is not None:
        ours_ids = set(i for i in row.get("enacted_ids", "").split("|") if i)
        if ours_ids != enacted_ids:
            differs.append("enacted_ids")
    flip = [c for c in row.get("flip_changes_columns", "").split("|") if c and c not in ("none", "n/a", "unknown")]
    treasury_note = ""
    if totals and row.get("treasury") not in (None, "", "unknown"):
        if int(totals[0]["treasury"]) != int(row["treasury"]):
            treasury_note = "treasury(ours=%s koios=%s)" % (row["treasury"], totals[0]["treasury"])
    if differs:
        verdict = "DISAGREE"
    elif any(c in unchecked or c not in param_columns(header) for c in flip):
        verdict = "UNCHECKED"
    else:
        verdict = "AGREE"
    return verdict, differs, unchecked, treasury_note


def fetch(base, koios_dir, name, query):
    if koios_dir:
        path = os.path.join(koios_dir, name)
        if not os.path.exists(path):
            return None
        with open(path, encoding="utf-8") as f:
            return json.load(f)
    req = urllib.request.Request(base + "/" + query, headers={"accept": "application/json"})
    with urllib.request.urlopen(req, timeout=30) as resp:
        return json.load(resp)


def main(argv=None):
    ap = argparse.ArgumentParser(description=__doc__.splitlines()[0])
    ap.add_argument("--csv", required=True)
    ap.add_argument("--network", choices=sorted(KOIOS), required=True)
    ap.add_argument("--koios", help="Koios base URL (default per network)")
    ap.add_argument("--koios-dir", help="read saved Koios responses from this directory")
    ap.add_argument("--from-epoch", type=int, default=0)
    args = ap.parse_args(argv)
    base = args.koios or KOIOS[args.network]

    with open(args.csv, newline="", encoding="utf-8") as f:
        reader = csv.DictReader(f)
        header = reader.fieldnames or []
        rows = [r for r in reader if int(r["epoch"]) >= args.from_epoch]
    if not rows or not param_columns(header):
        print("no rows (or not a shadow CSV)", file=sys.stderr)
        return 2

    proposals = fetch(base, args.koios_dir, "proposal_list.json", "proposal_list")
    enacted_by_epoch = None
    if proposals is not None:
        enacted_by_epoch = {}
        for p in proposals:
            e = p.get("enacted_epoch")
            if e is not None:
                enacted_by_epoch.setdefault(int(e), set()).add(
                    "%s#%d" % (p["proposal_tx_hash"], int(p["proposal_index"]))
                )

    worst = 0
    for r in rows:
        epoch = int(r["epoch"])
        params = fetch(
            base, args.koios_dir, "epoch_params-%d.json" % epoch, "epoch_params?_epoch_no=%d" % epoch
        )
        if not params:
            print("epoch %d: UNCHECKED no Koios epoch_params" % epoch)
            worst = max(worst, 3)
            continue
        totals = fetch(base, args.koios_dir, "totals-%d.json" % epoch, "totals?_epoch_no=%d" % epoch)
        enacted = None if enacted_by_epoch is None else enacted_by_epoch.get(epoch, set())
        verdict, differs, unchecked, note = check_row(r, header, params[0], totals, enacted)
        worst = max(worst, {"AGREE": 0, "UNCHECKED": 3, "DISAGREE": 4}[verdict])
        print(
            "epoch %d: %s pparams=%s node_verdict=%s%s%s%s"
            % (
                epoch,
                verdict,
                r.get("pparams_blake2b256", "")[:16],
                r.get("verdict"),
                (" differs=" + ",".join(differs)) if differs else "",
                (" unchecked=" + ",".join(unchecked)) if unchecked else "",
                (" " + note) if note else "",
            )
        )
    return {0: 0, 3: 3, 4: 1}[worst]


if __name__ == "__main__":
    sys.exit(main())
