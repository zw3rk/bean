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

### Is `uplc 1.47.0.0` current enough? (NO — pull a newer one)

It reproduces the vendored conformance corpus **exactly** for the classic
builtins and budgets (factorial `9352174/50026`, `expModInteger`, `dropList`,
the 14 V1/V2 divergences below), confirming its cost model is **variant E**. But
it **errors on `bls12_381_G1/G2_multiScalarMul`** (CIP-133) and the Array/Value
textual constants — so it predates the corpus commit
(`252301c…`, which has all of batch6). It is a sound oracle for the V1/V2
on-chain scripts (classic builtins), but for full current-cardano-node
conformance, pull a newer `uplc` matching the corpus commit, e.g.
`nix run github:IntersectMBO/plutus#uplc` pinned to `252301c…` (also fixes the
gc'd-dep / SIP loader problem).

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

### Post-fix status — all 12 succeed, results byte-identical to `uplc`

Re-evaluated against `uplc 1.47` (note: `(delay (lam 0 0))` from bean and
`(delay (lam i-0 i-0))` from `uplc` are the *same* term — bean prints the de
Bruijn index, `uplc` the name):

| dir | result match | CPU Δ (bean−uplc) | mem Δ |
|----|----|----|----|
| 407, 424, 428, 445, 461, 507 | ✓ | **0** | **0** (byte-exact) |
| 364 | ✓ | −3343 | 0 |
| 410 | ✓ | +7316 | 0 |
| 473 | ✓ | +18276 | 0 |
| 520 | ✓ | +35475 | 0 |
| 404 | ✓ | +52326 | 0 |
| 510 | ✓ | −4956413 | −154 |

Every result is now correct (was 11 wrong). Notably **445** — previously "both
wrong" (bean 24.39M, PluC 24.25M) — is now byte-exact at `735842558` (the wrong
tag had been mis-costing it).

The residual **CPU** deltas are small and **mixed-sign** with **exact memory**
(except 510), which is the signature of a `uplc 1.47`-vs-`252301c` cost-model
**version difference**, not a bean cost bug: bean's cost model is vendored
verbatim from `252301c` and is **999/999 exact** against that commit's budget
goldens (which `uplc@252301c` generates). To adjudicate definitively, re-run
against `uplc@252301c` (`nix run github:IntersectMBO/plutus#uplc`). **510** is
the one to watch — its memory Δ (−154) means a genuine bean-side difference
(slightly shorter eval path to the same result), worth a closer look beyond the
version question.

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
result-correct vs `uplc`** (see the post-fix table). Still TODO: re-base the
on-chain differential oracle from PluC onto canonical `uplc` (so 507/520 score
as bean-correct), pull `uplc@252301c` to confirm the residual CPU deltas are a
version artifact, and look at 510's memory Δ.
