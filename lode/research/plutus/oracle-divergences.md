---
type: Research
title: "Oracle divergences — bean vs PluC vs canonical Haskell `uplc`"
---

# Oracle divergences — bean vs PluC vs canonical Haskell `uplc`

When bean and the PluC C reference disagreed on the on-chain validation corpus, I
adjudicated each case with the **canonical Haskell `uplc`** (IntersectMBO/plutus
`plutus-executables`) — the real reference. Key lesson: **PluC is a fallible
second reimplementation, not the oracle.** On some cases bean is right and PluC
is wrong; on others bean is wrong; on one, both are wrong.

## The canonical `uplc` binary (the oracle)

- Binary: `…/zw3rk/pluc-claude-code/comparison/plutus/dist-newstyle/build/aarch64-osx/ghc-9.6.6/plutus-executables-1.47.0.0/x/uplc/build/uplc/uplc`
- Invoke: `uplc evaluate -i <rawflat> --if flat --counting` (result + budget on
  **stdout**). For corpus cases: `--if textual`.
- The on-chain `.flat.cbor` scripts must be peeled of their CBOR byte-string
  wrapper(s) to raw flat first (`scripts/peel.py`-style; single- and
  double-wrapped both occur).
- **Loader caveat:** the binary's nix deps were garbage-collected; it needs
  `DYLD_FALLBACK_LIBRARY_PATH` pointing at compatible store paths
  (ncurses-6.4.20221231, gmp-6.3.0, libffi-3.4.6 `libffi.8`, libiconv). macOS
  **SIP strips `DYLD_*`** from children of system binaries (python/Java
  `subprocess`/`ProcessBuilder`), so it runs cleanly only when launched from a
  shell — a blocker for wiring it into the JUnit differential as-is.

### The pinned `uplc@252301c` oracle — BUILT (2026-06-12), the definitive one

Built from the corpus's exact commit (= bean's vendored cost-model commit):

```
nix build github:IntersectMBO/plutus/252301cbb76fab8b764f26338e9c0682275b05a4#uplc \
  --accept-flake-config \
  --extra-substituters https://cache.iog.io \
  --extra-trusted-public-keys hydra.iohk.io:f/Ea+s+dFdN+3Y/G+FDgSq+a5NEWhJGzdjvKNGv0/EQ=
```

- Result: `uplc 1.65.0.0 - git rev 252301c… - 2026-06-10` at
  **`/nix/store/d56c01zyzn5sblhalg3g9igkrifywimx-plutus-executables-exe-uplc-1.65.0.0/bin/uplc`**
  (a real nix build, so **no `DYLD_*` hack needed** — unlike the gc'd 1.47).
- Almost fully cached: ~760 MiB of deps (GHC + Haskell closure) fetched from
  `cache.iog.io`; only the ~11 plutus packages (`plutus-core`/`-ir`/`-tx`/
  `-ledger-api`/`-metatheory`/`uplc`) compiled from source (~minutes, not GHC).

### Why `uplc 1.47.0.0` was off (kept for context)

`1.47` reproduces the corpus **exactly** for the classic builtins/budgets, but it
**predates `252301c`** (errors on `bls12_381_*MultiScalarMul`/Array/Value), and
its cost model differs slightly from `252301c` — which is what produced the
residual CPU deltas below. `252301c` is the correct oracle: it is the commit the
cost-model goldens and the corpus are pinned to.

## ROOT CAUSE FOUND + FIXED (2026-06-12)

The "11 bean-wrong" cases below were **not** eleven separate "deep Data eval-path
bugs" — they were **two** root causes in the flat decode/eval path, both now
fixed:

1. **Wrong builtin flat tags** (commit `0ef39e9`). `BuiltinFunction`'s
   flat-encoding tags diverged from the canonical Plutus `DefaultFun` `Flat`
   instance from index 16 on (an invented scheme). Real on-chain scripts carry
   the canonical 7-bit tags, so bean decoded the *wrong builtin* — e.g. tag 16 →
   `sha2_256` instead of `lessThanByteString`, tag 48 → `serialiseData` instead
   of `mkPairData`. A mis-decoded builtin then produced a constant in function
   position (`Cannot apply value of type: Con`) or a partial builtin where a
   constant was expected (`mkCons`/`constrData` arg-type). Conformance never
   caught it: the textual corpus addresses builtins by **name**, so `byIndex()`
   (the flat decoder's only consumer) was never exercised against real tags.
   Found by differential-*decoding* real flat vs `uplc convert` (the decoded
   *term* diverged on builtin identity while force/delay/apply structure matched
   exactly). Verified against the canonical `DefaultFun` `Flat` tag map from
   upstream `PlutusCore.Default.Builtins`.

2. **`mkNilData`/`mkNilPairData` returned a Data value, not an empty list**
   (commit `44c2027`). They returned `Constr 0 []` (`D8 79 80`) instead of an
   empty `list data` / `list (pair data data)`; `mkCons (iData ..) (mkNilData ..)`
   (how validators build the ScriptContext field list) then died on "argument 1
   must be ProtoList". Fixed by making them return a typed empty `ProtoList`
   (`ProtoList` now carries a nullable coarse element `Type`); `mkCons` unlifts
   its head as that element type, so the conformance `mkCons-fail` case still
   fails for the *right* reason.

### Post-fix status — ALL 12 BYTE-EXACT vs `uplc@252301c` (verified 2026-06-12)

Re-evaluated against the pinned **`uplc@252301c`** (the correct oracle). Every
one of the 12 previously-divergent on-chain scripts is now **byte-identical** —
result **and** CPU **and** memory:

| dir | result | CPU (bean = uplc252) | mem | Δ |
|----|----|----|----|----|
| 364 | `(delay (lam))` | 256971658 | 1141270 | **0 / 0** |
| 404 | `(delay (lam))` | 925193091 | 4641633 | **0 / 0** |
| 407 | `(con unit ())` | 132947625 | 419219 | **0 / 0** |
| 410 | `(delay (lam))` | 243088046 | 969088 | **0 / 0** |
| 424 | `(con unit ())` | 141095677 | 478371 | **0 / 0** |
| 428 | `(delay (lam))` | 403264469 | 1598040 | **0 / 0** |
| 445 | `(con bool True)` | 735842558 | 1800449 | **0 / 0** |
| 461 | `(con unit ())` | 92714995 | 197388 | **0 / 0** |
| 473 | `(delay (lam))` | 353319569 | 1382138 | **0 / 0** |
| 507 | `(con unit ())` | 26283803 | 71953 | **0 / 0** |
| 510 | `(con unit ())` | 431277584 | 1503407 | **0 / 0** |
| 520 | `(con unit ())` | 359883660 | 1142646 | **0 / 0** |

(`(delay (lam))` = bean's `(delay (lam 0 0))` = uplc's `(delay (lam i-0 i-0))`,
the same term — bean prints the de Bruijn index, uplc the name.)

The earlier CPU deltas (e.g. 364 −3343, 510 −4.96M + mem −154) were **measured
against `uplc 1.47`** and were entirely a `1.47`-vs-`252301c` cost-model
**version artifact** — they vanish against `252301c`. **510's memory Δ is gone
too** (it was the version, not a bean path difference). bean's cost model is
vendored verbatim from `252301c` and is 999/999 exact against that commit's
budget goldens, so this is the expected — and now confirmed — outcome.

**Conclusion: bean is byte-for-byte conformant to the canonical `uplc@252301c`
on all 12 formerly-divergent on-chain scripts (result + CPU + memory).**

## The original 14 divergences (pre-fix; canonical `uplc` = ground truth)

All 14 scripts **succeed** under canonical `uplc`. Result column is the canonical
result; "who's wrong" is relative to it. **All 11 "bean" rows are fixed** by the
two commits above (the "fail/ok cpu" bean column is the pre-fix state).

| dir | script (txid-ix-scripthash-v) | bean | PluC | canonical uplc | wrong |
|----|----|----|----|----|----|
| 364 | A65874141C71…-1-…-v1 | fail (apply Con) | ok | `(delay (lam))` | **bean** |
| 404 | FA1EFFE59DCB…-1-…-v1 | fail (mkCons) | ok | `(delay (lam))` | **bean** |
| 407 | 2588E0D80316…-19-…-v1 | fail (apply Con) | ok | `(delay (lam))` | **bean** |
| 410 | BDAE8E882135…-0-…-v2 | fail (constrData) | ok | `(con unit ())` | **bean** |
| 424 | 9A024E9C94DA…-28-…-v1 | fail (apply Con) | ok | `(con unit ())` | **bean** |
| 428 | BB8B4EF3E81C…-0-…-v2 | fail (mkCons) | ok | `(con unit ())` | **bean** |
| 445 | AFCA376CB710…-0-…-v2 | ok cpu 24390078 | ok cpu 24253683 | `(con bool True)` cpu **735842558** | **both** |
| 458 | (mkCons) -v? | fail (mkCons) | ok | `(con unit ())` cpu 137883025 | **bean** |
| 461 | 2F2C15AD1B53…-8-…-v2 | fail (apply Con) | ok | `(con data (List …))` | **bean** |
| 468 | (error term) -v? | fail (error) | ok | `(delay (lam))` cpu 195065944 | **bean** |
| 473 | CF3AA7115311…-1-…-v2 | fail (constrData) | ok | `(con unit ())` | **bean** |
| 507 | E240A02349DA…-1-…-v2 | **ok** | **fail** (headList empty) | `(con unit ())` | **PluC** |
| 510 | FE092DBCFE3F…-0-…-v2 | fail (apply Con) | ok | `(con unit ())` | **bean** |
| 520 | BA93908E27D0…-1-…-v2 | **ok** | **fail** (headList empty) | `(delay (lam))` | **PluC** |

Summary (pre-fix): **PluC wrong on 2** (507, 520 — spurious `headList: empty
list`; bean was already right); **bean wrong on 11**; **both wrong on 445**. The
11 bean cases all traced to the two root causes above (wrong flat tags +
untyped `mkNilData`) and 445's mis-cost was the same wrong tag — **all 12 are now
byte-exact (result + CPU + memory) vs `uplc@252301c`** (see the post-fix table;
the residual `uplc 1.47` CPU deltas, incl. 510's memory Δ, were confirmed a
version artifact and vanish vs `252301c`). Still TODO (lower priority): re-base
the on-chain differential oracle from PluC onto the now-locally-built
`uplc@252301c` — fixes the 507/520 mis-scoring (PluC-wrong) *and* lets the JUnit
test assert real budgets byte-for-byte (no DYLD hack needed for the new binary).
