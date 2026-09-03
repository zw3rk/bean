#!/usr/bin/env python3
"""Extract a sample of the non-integral fixed-point golden corpus.

cardano-ledger ships a 100,000-case corpus for the fixed-point maths that gates
leader election, produced by the C reference implementation in
`libs/non-integral/reference/`. At 28 MB it is too large to vendor, so this
pulls a deterministic sample into a compact JSON a test can load.

Corpus format, both files line-aligned:

  golden_tests.txt         "x a b" — three integers, each a value scaled by 10^34
  golden_tests_result.txt  "exp'(x)  -ln'(a)  1-(1-f)***b  approx  VERDICT  iters"
                           the first four as decimals with 34 fractional digits,
                           and f fixed at 1/10

The third column is the leader-check threshold itself. VERDICT is the outcome of
the Taylor-bounded comparison, where LT means "is leader".

Note the verdict column is only ever LT or GT: the generator prints
`res.estimate == LT ? "LT" : "GT"` (non_integral_test.cpp:159-161), collapsing a
genuinely undecided comparison into GT. So this corpus gives no coverage of the
comparison's third state — see vectors/rewards/RWD-45.json.

Usage:
    python3 generators/extract_non_integral.py ../cardano-ledger/libs/non-integral/reference \
        --count 200 --out vectors/praos/non-integral-sample.json
"""
from __future__ import annotations

import argparse
import json
from decimal import Decimal, getcontext
from pathlib import Path

getcontext().prec = 80
SCALE = Decimal(10) ** 34


def parse_args() -> argparse.Namespace:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("reference_dir", type=Path)
    parser.add_argument("--count", type=int, default=200)
    parser.add_argument("--stride", type=int, default=499,
                        help="take every Nth line, so the sample spans the corpus")
    parser.add_argument("--out", type=Path, required=True)
    return parser.parse_args()


def main() -> int:
    args = parse_args()
    inputs = (args.reference_dir / "golden_tests.txt").read_text().splitlines()
    results = (args.reference_dir / "golden_tests_result.txt").read_text().splitlines()
    if len(inputs) != len(results):
        raise SystemExit(f"corpus files disagree: {len(inputs)} inputs, {len(results)} results")

    cases = []
    for index in range(0, len(inputs), args.stride):
        if len(cases) >= args.count:
            break
        x_s, a_s, b_s = inputs[index].split()
        fields = results[index].split()
        exp_x, neg_ln_a, threshold, approx, verdict, iterations = fields[:6]
        cases.append({
            "line": index,
            "input": {"x": x_s, "a": a_s, "b": b_s, "scale": "10^34"},
            "expect": {
                "expX": exp_x,
                "negLnA": neg_ln_a,
                "oneMinusOneMinusFPowB": threshold,
                "taylorApprox": approx,
                "comparison": verdict,
                "taylorIterations": iterations,
            },
        })

    # Quantify how far the fixed-point results sit from exact mathematics, using
    # the first sampled case. This is the whole reason the corpus matters: a
    # correct-by-mathematics implementation is wrong by consensus.
    first = cases[0]
    x = Decimal(first["input"]["x"]) / SCALE
    a = Decimal(first["input"]["a"]) / SCALE
    exact_exp = x.exp()
    exact_neg_ln = -a.ln()
    divergence = {
        "note": (
            "The corpus is the output of the fixed-point reference implementation, not of exact "
            "mathematics. An implementation that computes these functions exactly — or with "
            "doubles — disagrees with consensus."
        ),
        "sampleLine": first["line"],
        "expX": {
            "fixedPoint": first["expect"]["expX"],
            "exact": str(exact_exp),
            "absoluteDifference": str(abs(exact_exp - Decimal(first["expect"]["expX"]))),
        },
        "negLnA": {
            "fixedPoint": first["expect"]["negLnA"],
            "exact": str(exact_neg_ln),
            "absoluteDifference": str(abs(exact_neg_ln - Decimal(first["expect"]["negLnA"]))),
        },
    }

    document = {
        "source": "cardano-ledger/libs/non-integral/reference/golden_tests{,_result}.txt",
        "corpusSize": len(inputs),
        "sampled": len(cases),
        "stride": args.stride,
        "scale": "every input and output is a fixed-point value scaled by 10^34",
        "activeSlotCoefficient": "f = 1/10, hard-coded by the corpus generator",
        "provenance": (
            "Generated in 2022 by the C reference implementation at "
            "libs/non-integral/reference/non_integral_test.cpp. The Haskell "
            "Cardano.Ledger.NonIntegral mirrors that reference; no Haskell test consumes this "
            "corpus, so agreement between the two is itself worth asserting."
        ),
        "divergenceFromExactMathematics": divergence,
        "cases": cases,
    }
    args.out.parent.mkdir(parents=True, exist_ok=True)
    args.out.write_text(json.dumps(document, indent=2) + "\n", encoding="utf-8")
    print(f"wrote {args.out} — {len(cases)} of {len(inputs)} cases")
    print(f"  exp' differs from exact exp by {divergence['expX']['absoluteDifference']}")
    print(f"  ln'  differs from exact ln  by {divergence['negLnA']['absoluteDifference']}")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
