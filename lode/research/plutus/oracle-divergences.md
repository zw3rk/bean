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

## The 14 residual divergences (canonical `uplc` = ground truth)

All 14 scripts **succeed** under canonical `uplc`. Result column is the canonical
result; "who's wrong" is relative to it.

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

Summary: **PluC wrong on 2** (507, 520 — spurious `headList: empty list`); **bean
wrong on 11** (deep Data eval-path bugs — `Cannot apply value of type: Con`,
`mkCons`/`constrData` arg-type, an `error` term); **both wrong on 445** (bean and
PluC each ~24M and disagree; canonical 735.8M — the cost model is not the cause,
since 290 matches all three to the ex-unit). The 11+1 bean cases are the real
remaining work; the on-chain differential should be re-based on canonical `uplc`
(not PluC) so 507/520 score as bean-correct.
