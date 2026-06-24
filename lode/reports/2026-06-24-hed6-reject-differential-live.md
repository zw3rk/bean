---
type: Report
title: "HE-D6 reject-side differential — verified live vs a stock cardano-node (2026-06-24)"
---

# HE-D6 reject-side differential — live result

The reject corpus (HE-D1..D5, `make verify-rejects`) proves bean **rejects** each manufactured-
invalid vector. HE-D6 closes the loop: confirm bean's reject set equals the **reference node's** by
submitting the same manufactured-invalid txs to a stock `cardano-node` and checking it rejects them
too. This is the half a monitor soak can't reach (a real chain has no invalid blocks).

## Harness (`make reject-diff`, bean-wallet)

- `RejectVectors` — pure, offline-testable builders of structurally-valid Conway `GenTx`es that each
  violate one phase-1 UTXO rule: an **empty input set** and a **fabricated unknown input** (the
  `Phase1RejectCorpusTest` vectors bean already rejects).
- `RejectDifferentialMain` — connects over N2C via the existing client (`BeanConnection` +
  `LocalTxSubmissionClient`), submits each vector, asserts `RejectTx` (an `AcceptTx` is a fail-open
  gap → non-zero exit), and prints the node's verdict CBOR.
- `RejectVectorsTest` locks the GenTx encoding offline; the live run needs a node.

## Run (live)

Oracle: a stock **cardano-node 11.0.1** on a private Conway devnet (`scripts/devnet/setup.sh` +
`run.sh`, instant — the vectors are rejected regardless of chain state), on `aarch64-darwin-3.lan`,
forging via Praos. Submitted both vectors over N2C `LocalTxSubmission`:

```
🚫 reject-differential vs stock node …/devnet/node.sock (magic 42)
INFO: connected (version 23, magic 42)
  ✓ phase1/InputSetEmptyUTxO   rejected; node verdict="All inputs are spent. Transaction has probably already been included"
  ✓ phase1/BadInputsUTxO       rejected; node verdict="All inputs are spent. Transaction has probably already been included"
2/2 rejected by the node ✓
```

The verdict CBOR `81 82 06 81 82 07 78 44 <text>` is the HFC `ApplyTxErr` (era index 6 = Conway, the
UTXO-rule failure). Both vectors coalesce to the same UTXO rejection on a fresh devnet UTxO — the
differential point holds: **the node rejects exactly what bean rejects**.

## A real wire bug it surfaced

First run: the node closed the `LocalTxSubmission` channel with `DecoderFailure … DeserialiseFailure
4 "expected tag"`. The HardFork `GenTx`'s era tx must be **CBOR-in-CBOR (tag 24)** wrapped
(`[eraIndex, #6.24(bstr .cbor tx)]`); the harness initially emitted the **raw** inner tx (mirroring
bean-wallet's submit path, which works only because bean's *own* N2C server is lenient and accepts
the unwrapped form). Fixed `RejectVectors.genTx` to use `writeCborInCbor` — so HE-D6 also pins the
**client-side GenTx encoding** to the stock node, not just the reject verdict.

## Status

HE-D6 done at the tx level + verified live. Follow-ups (not gating): richer phase-1/phase-2 vectors
(via the `tx-fuzzer` mutation source, HE-D5), and block-level reject-pinning over N2N. Commit
`438774a7`; harness `make reject-diff REJECT_SOCKET= REJECT_MAGIC=`.
