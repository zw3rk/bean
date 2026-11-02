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

Verdicts per epoch: AGREE (every compared column equal), DISAGREE (a column differs), and the
columns Koios did not return are listed as unchecked (never counted as agreeing). Rationals are
compared exactly against Koios's decimal (to 1e-12 relative). The treasury is the boundary freeze's
(after that boundary's withdrawals); Koios totals.treasury is the pot at the start of the epoch.
Treat a treasury difference as a lead to investigate, not by itself as a flip blocker.

Exit status: 0 no disagreement, 1 a disagreement, 2 no usable data / bad usage. Standard library.
"""

import argparse
import csv
import json
import os
import sys
import urllib.request
from fractions import Fraction

KOIOS = {
    "mainnet": "https://api.koios.rest/api/v1",
    "preprod": "https://preprod.koios.rest/api/v1",
    "preview": "https://preview.koios.rest/api/v1",
}

COST_MODELS = {
    "cost_model_plutusv1": "PlutusV1",
    "cost_model_plutusv2": "PlutusV2",
    "cost_model_plutusv3": "PlutusV3",
}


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


def same(ours, theirs):
    """Compare one CSV cell with one Koios value. Returns True, False or None (not comparable)."""
    if theirs is None or ours == "":
        return None
    if "/" in ours:
        n, d = ours.split("/", 1)
        x = Fraction(int(n), int(d))
        y = Fraction(str(theirs))
        return abs(x - y) <= Fraction(1, 10**12) * max(1, abs(y))
    try:
        return int(ours) == int(theirs)
    except (TypeError, ValueError):
        return str(ours) == str(theirs)


def cost_model(ours, theirs):
    if theirs is None:
        return None
    if isinstance(theirs, dict):
        theirs = list(theirs.values())
    want = [int(v) for v in theirs]
    have = [int(v) for v in ours.split()] if ours else []
    return have == want


def main():
    ap = argparse.ArgumentParser(description=__doc__.splitlines()[0])
    ap.add_argument("--csv", required=True)
    ap.add_argument("--network", choices=sorted(KOIOS), required=True)
    ap.add_argument("--koios", help="Koios base URL (default per network)")
    ap.add_argument("--koios-dir", help="read saved Koios responses from this directory")
    ap.add_argument("--from-epoch", type=int, default=0)
    args = ap.parse_args()
    base = args.koios or KOIOS[args.network]

    with open(args.csv, newline="", encoding="utf-8") as f:
        rows = [r for r in csv.DictReader(f) if int(r["epoch"]) >= args.from_epoch]
    if not rows:
        print("no rows", file=sys.stderr)
        return 2

    proposals = fetch(base, args.koios_dir, "proposal_list.json", "proposal_list") or []
    enacted_by_epoch = {}
    for p in proposals:
        e = p.get("enacted_epoch")
        if e is not None:
            enacted_by_epoch.setdefault(int(e), set()).add(
                "%s#%d" % (p["proposal_tx_hash"], int(p["proposal_index"]))
            )

    bad = 0
    for r in rows:
        epoch = int(r["epoch"])
        params = fetch(
            base, args.koios_dir, "epoch_params-%d.json" % epoch, "epoch_params?_epoch_no=%d" % epoch
        )
        koios = params[0] if params else None
        if koios is None:
            print("epoch %d: no Koios epoch_params" % epoch)
            continue
        diffs, unchecked = [], []
        for col, value in r.items():
            if col in COST_MODELS:
                verdict = cost_model(value, (koios.get("cost_models") or {}).get(COST_MODELS[col]))
            elif col in koios:
                verdict = same(value, koios.get(col))
            else:
                continue
            if verdict is None:
                unchecked.append(col)
            elif not verdict:
                diffs.append(col)
        for col in ("min_fee_a",):  # a column Koios must return: a wrong name surfaces here
            if col not in koios:
                unchecked.append(col)
        totals = fetch(base, args.koios_dir, "totals-%d.json" % epoch, "totals?_epoch_no=%d" % epoch)
        treasury_note = ""
        if totals and r.get("treasury") not in (None, "", "unknown"):
            if int(totals[0]["treasury"]) != int(r["treasury"]):
                treasury_note = " treasury(ours=%s koios=%s)" % (r["treasury"], totals[0]["treasury"])
        ours_ids = set(i for i in r.get("enacted_ids", "").split("|") if i)
        theirs_ids = enacted_by_epoch.get(epoch, set())
        if proposals and ours_ids != theirs_ids:
            diffs.append("enacted_ids")
        verdict = "DISAGREE" if diffs else "AGREE"
        bad += 1 if diffs else 0
        print(
            "epoch %d: %s pparams=%s node_verdict=%s%s%s%s"
            % (
                epoch,
                verdict,
                r.get("pparams_blake2b256", "")[:16],
                r.get("verdict"),
                (" differs=" + ",".join(diffs)) if diffs else "",
                (" unchecked=" + ",".join(sorted(set(unchecked)))) if unchecked else "",
                treasury_note,
            )
        )
    return 1 if bad else 0


if __name__ == "__main__":
    sys.exit(main())
