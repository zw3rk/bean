#!/usr/bin/env python3
"""Reproduce the Conway tiered reference-script fee.

Faithful port of `tierRefScriptFee`
(cardano-ledger/eras/conway/impl/src/Cardano/Ledger/Conway/Tx.hs:133-145).

The price per byte is constant within a tier of `sizeIncrement` bytes and is
multiplied by `multiplier` at every tier boundary. Two details decide whether a
reimplementation agrees:

  * the accumulator is exact rational arithmetic throughout, and `floor` is
    applied ONCE at the end — not per tier, and never as floating point;
  * the byte at offset `sizeIncrement` is priced at the NEXT tier, so crossing
    the boundary by a single byte costs the higher price.

Self-checks against the golden test in
cardano-ledger/eras/conway/impl/test/Main.hs:60-63.
"""
from __future__ import annotations

import math
from fractions import Fraction


def tier_ref_script_fee(
    multiplier: Fraction, size_increment: int, base_fee: Fraction, size: int
) -> int:
    if multiplier <= 0 or size_increment <= 0:
        raise ValueError("Size increment and multiplier must be positive")
    acc = Fraction(0)
    price = Fraction(base_fee)
    remaining = size
    while remaining >= size_increment:
        acc += Fraction(size_increment) * price
        price *= multiplier
        remaining -= size_increment
    return math.floor(acc + Fraction(remaining) * price)


def _floor_per_tier(
    multiplier: Fraction, size_increment: int, base_fee: Fraction, size: int
) -> int:
    """The wrong implementation, kept so the discriminating case stays honest.

    Flooring each tier before accumulating is the natural mistake. With the
    ledger's own golden parameters it gives identical answers, because every
    tier contribution there is a whole number — which is exactly why the golden
    alone is not enough to catch it.
    """
    total = 0
    price = Fraction(base_fee)
    remaining = size
    while remaining >= size_increment:
        total += math.floor(Fraction(size_increment) * price)
        price *= multiplier
        remaining -= size_increment
    return total + math.floor(Fraction(remaining) * price)


def main() -> int:
    step = 25600
    golden = [0, 384000, 960000, 1824000, 3120000, 5064000, 7980000, 12354000, 18915000]
    sizes = list(range(0, 204801, step))
    computed = [tier_ref_script_fee(Fraction(3, 2), step, Fraction(15), s) for s in sizes]
    ok = computed == golden
    print(f"golden test (multiplier 3/2, stride {step}, base 15): {'ok' if ok else 'FAILED'}")
    if not ok:
        print(f"  expected {golden}")
        print(f"  computed {computed}")

    print()
    print("tier boundary (multiplier 6/5, stride 25600, base 15):")
    for size in (25599, 25600, 25601, 51200, 80000):
        print(f"  size {size:>6} -> {tier_ref_script_fee(Fraction(6, 5), 25600, Fraction(15), size)}")

    print()
    print("floor applies once at the end, not per tier:")
    once = tier_ref_script_fee(Fraction(6, 5), 25600, Fraction(15), 153600)
    per_tier = _floor_per_tier(Fraction(6, 5), 25600, Fraction(15), 153600)
    print(f"  multiplier 6/5, stride 25600, base 15, size 153600 -> {once}")
    print(f"  the same, flooring each tier instead          -> {per_tier}")
    rounding_ok = once == 3813089 and per_tier == 3813088
    print(f"  discriminator holds: {rounding_ok}")
    return 0 if (ok and rounding_ok) else 1


if __name__ == "__main__":
    raise SystemExit(main())
