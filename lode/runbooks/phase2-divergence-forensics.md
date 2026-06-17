---
type: Runbook
title: "Runbook — diagnosing a phase-2 (Plutus) divergence"
---

# Runbook — diagnosing a phase-2 (Plutus) divergence

**When to use:** the live monitor logs `⚠ block phase-2 divergence … bean phase-2 INVALID but
is_valid=true` (or the reverse), i.e. bean's phase-2 verdict disagrees with the chain. A bean
false-reject of a valid tx is a self-inflicted chain split — these must go to zero before the
phase-2 enforce-flip. This is the exact method that cracked the multi-policy-mint script-pairing bug
([lode/research/plutus/phase2-live-differential.md](../research/plutus/phase2-live-differential.md)).

**The principle:** never speculate about the cause. The oracle is *cardano-ledger's own* translation
(`toPlutusTxInfo`) and the *canonical* `plutus-ledger-api` evaluator — run them on the failing tx and
diff against bean. The node accepted the tx, so its scripts are the ground truth.

## Tools

- **`ctxdump`** — a small haskell tool over cardano-ledger + plutus-ledger-api. Build/modes/caveats:
  [[ctxdump-haskell-ledger-tool]] (memory) and `~/Projects/iohk/ctxdump`. It (a) builds the NODE's V3
  `TxInfo` via `toPlutusTxInfo` and field-by-field diffs it against bean's; (b) `eval`/`evalser` runs a
  real script against any ScriptContext (the canonical evaluator); (c) `scripts` dumps every witness
  script's hash + serialised binary.
- **Koios** (preprod, no auth) — `POST https://preprod.koios.rest/api/v1/tx_cbor {"_tx_hashes":[…]}`
  returns the on-chain tx CBOR **and `tx_timestamp`** (the real block wall-clock — the authoritative
  slot→POSIX cross-check). Feed ctxdump the failing tx + each *producing* tx (the ledger derives the
  UTxO from them, zero re-encode risk).
- **Live capture** — `-Dcardano.bean.phase2.capture=<dir>` makes the first erroring script of the
  gated purpose dump its peeled flat script + built ScriptContext (Data CBOR) + redeemer (one-shot,
  off by default). Gate is per-purpose in `Phase2Validator.maybeCapture`.
- **The soak monitor** — `/var/root/cardano-bean-gov` on `aarch64-darwin-1.lan` (root) follows preprod
  and logs every divergence; logs `/tmp/bean-gov-preprod*.log`. Note: phase-2 is **not gated** by the
  soak (M5 not yet wired into validation), so divergences are *logged, not blocking* — you measure
  them from the monitor log.

## The flow

1. **Pick a representative failing tx** from the monitor log. Prefer one with a *single* erroring
   redeemer (cleaner isolation). Note its txid, the failing redeemer index, purpose (SPEND/MINT/…),
   and the builtin error (`unBData`, `unConstrData`, `HEAD_LIST`, `Encountered error term`, budget…).

2. **Pull the tx + producers from Koios.** Fetch the failing tx's CBOR, then the CBOR of each tx that
   produced an input it spends / a reference input it reads (the input txids are visible in the
   monitor's redeemer pointers or in bean's built context). Write the failing tx to `tx.hex` and the
   producers (one per line) to `producers.txt`.

3. **`ctxdump <tx.hex> <producers.txt> [bean-ctx.hex]`** — prints the tx's **isValid** flag and a
   field-by-field diff of the NODE's V3 `TxInfo` against bean's (the first child of bean's captured
   ScriptContext). `validRange` is **excluded** — see the caveat below.
   - **isValid=true** ⇒ the node ran *every* script and they all succeeded ⇒ a bean script-failure is
     always a bean bug. **isValid=false** ⇒ the tx is an expected phase-2 failure (collateral
     forfeit); bean should agree — if bean passes it, that's the (rarer, dangerous) reverse bug.

4. **If `TxInfo` matches** (it usually does), the bug is *not* TxInfo. Isolate with two cheap checks:
   - **Hash check (resolution/pairing):** does the script bean ran hash to the *expected* validator?
     The expected hash is the **mint policy id** (MINT), the **spent output's payment credential**
     (SPEND), or the cert/reward/voter script credential. `ctxdump scripts <tx.hex>` lists every
     witness script with its hash; compare to bean's captured `scriptFlat` hash
     (`blake2b224(0x03 ‖ CBOR-bstr(flat))` for V3). A mismatch ⇒ a `findScript` resolution bug — bean
     ran the wrong script (this was the multi-mint root cause: the MINT branch ignored
     `redeemer.index()`).
   - **Decisive eval:** `ctxdump evalser <real-script-serialised.hex> <bean-ctx.hex>` — run the *real*
     expected script against *bean's* captured context.
     - **SUCCESS** ⇒ bean's context is fine; bean ran the **wrong script** ⇒ fix `findScript`.
     - **FAIL** (same builtin error) ⇒ bean's **context** is wrong (the purpose-specific scriptInfo /
       spending datum, or a TxInfo field the script reads). Diff the offending child against the
       node's; for SPEND that is the `SpendingScript` scriptInfo (`Constr 1 [TxOutRef, Maybe Datum]`)
       and the resolved spending datum.

5. **Fix → TDD → validate.** Write a *failing* regression test first (`…/regression/Regression_<slug>`)
   that reproduces the mispairing/miscontext with synthetic scripts (one that succeeds, one that
   fails, so the wrong choice is observable), commit it, then the minimal fix (greens it). Re-verify
   offline with `ctxdump eval`.

6. **Live re-soak (the proof) — and its trap.** Cherry-pick the fix onto the *exact baseline build* the
   monitor runs (`git -c user.name=… -c user.email=… cherry-pick …` — root's git has no identity),
   `compileJava`, stop the monitor + babysitter, **wipe the ChainDb** (`rm -rf …/node-app/db/preprod`),
   and relaunch re-syncing from a snapshot. Compare divergence/error-term counts over the **identical
   slot range** before vs after.
   - **TRAP — re-soak from a snapshot AT/near the measured range, not a deep one.** A long (~33k-block)
     catch-up from a *deep* snapshot drifts bean's per-tx state (validRange / UTxO) and produces a flood
     of false-positive phase-2 divergences that swamp the signal: measured ~33 divergences over a range
     when starting from a *fresh* snapshot AT the range, but **~450 over the SAME range when catching up
     from a snapshot ~700k slots earlier — with OR without the fix under test.** The same tx can clear in
     one run and error in the next (run-to-run non-determinism = drift). So: keep the original baseline
     snapshot, or `make snapshot` a fresh one near the range; never trust a deep-catch-up aggregate.
   - **Prefer the per-tx check** (does the specific captured tx still diverge?) and the offline eval
     (real script × bean's context vs the node's) over the aggregate count, which the drift corrupts.
   - **Don't append builds/passes to one log**, and don't let a re-syncing babysitter re-pollute it.
     A restart-on-stall babysitter must RESUME (not re-snapshot); if bean re-loads the snapshot on
     restart, every restart re-processes the range and the log multiplies.

## Lessons (paid for)

- **Cross-check slot→POSIX against the real block wall-clock**, never the tool's own output.
  `ctxdump` uses `fixedEpochInfo (mkSlotLength 1)` (1 s slots throughout), which **ignores a network's
  Byron prefix** — on Preprod that is 86,400 Byron slots × 20 s = exactly **19 days**. This produced a
  false "bean validRange is 19 days off" alarm; in fact bean's `SlotTime` is correct (its validRange
  brackets the Koios `tx_timestamp`, the tool's does not). **Always skip `ctxdump`'s validRange.**
- **isValid=true is a hard fact:** every script in the tx succeeded under the node. If bean fails one,
  bean is wrong — full stop. Don't entertain "maybe the tx is bad."
- **The TxInfo is shared across all of a tx's redeemers;** if it matches the node, every redeemer gets
  a correct TxInfo, so a per-redeemer failure is in that redeemer's *script resolution* or its
  purpose-specific scriptInfo/datum — not TxInfo.
- **Distinguish the script-resolution class from the context class early** (hash check + eval real
  script on bean's context). The multi-mint bug *looked* like a ScriptContext/CEK bug for weeks; it
  was a one-line `findScript` mispairing. The two-line eval settled it in minutes.
