---
type: Research
title: "Plutus phase-2 (M5) — research scaffold"
---

# Plutus phase-2 (M5) — research scaffold

> **Scaffold, deferred.** M5 is post-M4; this records the *spine* + a rough breakdown
> now — not a finished design. The detailed phase-2 rules need the rule-11 (≥2-pass)
> research when M5 starts, so it doesn't rot before M4 ships.

Phase-1 (M2) validates structure, value conservation, witnesses, and fees. **Phase-2**
runs the on-chain **Plutus scripts** (spending / minting / cert / reward / voting /
proposing purposes): build each script's `ScriptContext`, evaluate the UPLC program with
its datum + redeemer under an **execution-unit budget**, and accept iff every script
succeeds within budget — otherwise the tx is invalid and its **collateral** is consumed
(the path `LedgerValidator` already stubs structurally in M2).

## The spine: build our own CEK machine in Java; PluC is reference + oracle

We **implement the UPLC evaluator (CEK machine + builtins + cost model) ourselves, in
idiomatic Java.** It belongs in the "we build our own" column with the CBOR codec,
networking, and storage — *not* under rule-10's "never roll our own," which is about
cryptographic **primitives**; an interpreter is not one. This is the from-scratch,
idiomatic-Java node the project set out to build (CLAUDE.md §"Idiomatic modern Java —
study, don't transliterate").

**PluC** — the C UPLC/CEK evaluator at `~/Projects/zw3rk/pluc-claude-code` (`pluc`/`uplx`)
— serves **two roles, neither a runtime dependency**:

1. **Test / regression / validation oracle.** Differential testing: run the same UPLC
   (script + datum + redeemer + context) through PluC *and* through our Java CEK, and
   assert identical result **and execution units**. This is how we de-risk a
   consensus-critical from-scratch evaluator (ex-units must match the chain to the unit) —
   the same pattern as the M3.5 stock-node cross-check, applied to evaluation.
2. **Implementation reference (study, don't transliterate).** A close, working CEK to
   learn the machine shape, builtin semantics, and cost accounting from — then write the
   Java the Java way (records + sealed interfaces + exhaustive pattern matching), per
   rule 3 and the "study, don't transliterate" rule. **Not** a file-for-file C→Java port.

So: **no FFI, no native evaluator at runtime.** PluC stays on the bench — a local
reference impl alongside cardano-node / cardano-ledger — and in the test harness.

## Sub-milestone breakdown (rough)

- **M5.0 research** (rule 11, ≥2 passes): UPLC + the CEK machine; the builtin set +
  semantics; Plutus V1/V2/V3 language views; `ScriptContext` per script purpose (Conway
  adds voting/proposing); cost models + ex-unit budgets from protocol-parameters;
  script-data-hash; redeemer pointers; collateral + collateral-return rules. Study PluC's
  CEK and the Plutus core spec side by side.
- **M5.1 secp256k1 builtins** — ECDSA (BouncyCastle) + Schnorr/BIP340 (native
  libsecp256k1 via FFM). The *crypto* builtins still come from libs (rule 10) even though
  the machine around them is ours. Already "deferred" in CLAUDE.md §Crypto policy.
- **M5.2 the evaluator** — UPLC parser + **CEK machine + builtins + cost model in Java**
  (the bulk of M5). Non-crypto builtins (hashing, bytestring/integer ops, `Data`) over the
  JDK / BouncyCastle; crypto builtins per M5.1.
- **M5.3 ledger integration** — wire phase-2 into `LedgerValidator`: script-data-hash
  check, per-redeemer ex-unit budgets, language views, cost-model params, and the
  collateral-on-failure path (M2 already handles collateral structurally).
- **M5.4 differential oracle + adversarial corpus** — the PluC differential harness
  (result **and** ex-units) plus the phase-2 corpus already anticipated in
  [../test-fixtures/adversarial-contracts.md](../test-fixtures/adversarial-contracts.md):
  scripts that should succeed / fail / exhaust budget, and ex-unit boundary vectors.
- **M5.5 gate** — validate real Preview/mainnet Plutus txs; cross-check accept/reject
  **and ex-units** against a stock node (the M3.5 / M4.5-style interop gate).

## Why a stub now, deep research later

Recording the spine now is cheap and high-leverage: it settles "build vs. bind"
(**build** our own CEK, with PluC as oracle + reference) so M5.0 starts from the right
premise. Everything below — the exact rules, the builtin/cost-model detail — is
deliberately deferred to M5.0 so it doesn't go stale before M4 lands.

## Sources / references

- Plutus core spec + the `plutus` repo *(web; not in the local checkouts)*.
- `cardano-ledger` Alonzo/Conway `UTXOS` rules (phase-2 scope, collateral).
- **PluC** — `~/Projects/zw3rk/pluc-claude-code` (`pluc`/`uplx`): a **local reference
  impl** (study, don't transliterate) **and** the **differential test oracle**;
  `cabol-preprod.nb` shows it evaluating UPLC + deriving ex-units.
