---
type: Plan
title: "Ogmios conformance remediation — lift every gap to ogmios.dev v7.0"
---

# Ogmios conformance remediation

**Date:** 2026-06-23 · **Status:** planned (no code yet) · **Owner:** bean-index / indexer
· **Backs:** [ADR-0011](../decisions/0011-bean-index-component.md) · **Findings:**
[ogmios-conformance review](../research/indexer/ogmios-conformance.md)

## Goal

Lift every discrepancy in the conformance review so a stock Ogmios client
(`@cardano-ogmios/client`, Mesh, kupo, ogmios-client) works against bean's endpoint —
and make "matches Ogmios v7.0" a **mechanical, schema-validated gate** that cannot regress.

## Approach — TDD, harness-first

Build the schema-conformance harness **first** (Phase 0). It turns every finding below
into a concrete failing test against the official Ogmios JSON schema; each fix then drives
one test red→green (rule 0). Order: harness → functional blockers → major → polish.
Each task: write the failing test, then the minimal fix, then refactor under green.

Severity legend: 🔴 BLOCKER (clients fail) · 🟠 MAJOR · 🟡 MINOR. IDs `H#`/`W#` reference
the [review](../research/indexer/ogmios-conformance.md) tables.

---

## Phase 0 — Conformance test harness (the gate + TDD substrate)

- [ ] **T0.1 Vendor the Ogmios v7.0 schemas.** Copy `ogmios.json` + `cardano.json` from
  `CardanoSolutions/ogmios@<pinned-sha>:docs/static/api/v7.0/` into
  `bean-index/src/test/resources/ogmios/v7.0/`. Record the pinned commit + Apache-2.0
  provenance in a sibling `PROVENANCE.md` (rule 2). *Accept:* files present, license noted.
- [ ] **T0.2 Add a test-only JSON-schema validator.** `testImplementation(
  "com.networknt:json-schema-validator:<v>")` in `bean-index/build.gradle.kts` (test-only,
  allowed like JUnit/jqwik — rule 10 is runtime-only). Resolve `$ref` against the vendored
  bundle. *Accept:* a trivial schema validates in a smoke test; `make dependency-direction`
  + `check-native-access` still green.
- [ ] **T0.3 `OgmiosConformanceTest` skeleton.** For each method, drive `OgmiosRpc`
  (and the WS server for `findIntersection`/`nextBlock`) with a fixture `QueryIndex` /
  `LedgerProjection` / `TxSubmitter`, extract the `result` **or** `error`, and validate it
  against the method's response `$ref` in the schema. Add positive fixtures + at least one
  negative per method. *Accept:* `tip` and `submitTransaction`-success validate GREEN
  immediately (they are already conformant — proves the harness works).
- [ ] **T0.4 Encode the known-broken methods as failing tests.** Add conformance cases for
  `governanceProposals`, `submitTransaction`-reject, `queryLedgerState/utxo` variants,
  and `nextBlock`/`findIntersection`. They start RED — these are the acceptance tests for
  Phases 1–2. Mark with the finding ID in the test name. *Accept:* the suite is red exactly
  on the open findings, green elsewhere.
- [ ] **T0.5 `make conformance-ogmios` target** (+ `.PHONY`, help line) running the
  conformance subset, and a one-line note in `bean-index/README.md`. *Accept:* `make
  conformance-ogmios` runs and reports the red/green split.

> Phase 0 is also the user's standing request: *"extend our test/conformance suite to match
> ogmios.dev's schemas."* Everything after this is "make a red test green."

---

## Phase 1 — Functional blockers (a real client fails without these)

### 1a. Chain-sync streaming (W1, W2, W3, W4) — the biggest item

- [ ] **T1.0 DESIGN DECISION (do first).** The firehose is backed by `InMemoryBlockStore`
  (bounded recent window, keyed by absolute height) — it physically cannot serve chain-sync
  from origin. Decide between:
  **(A)** back chain-sync with the persistent off-heap block store (#115) so it serves
  historical blocks (full Ogmios parity), or
  **(B)** scope chain-sync to the retained window and return honest `IntersectionNotFound`
  for points outside it (partial, but conformant).
  Capture the choice in an ADR or a note appended to the review. *Accept:* decision recorded;
  the rest of 1a follows it.
- [ ] **T1.1 `findIntersection` honors `params.points` (W2).** Parse `points` (`"origin"`
  | `{slot,id}`), resolve the highest one present in the chosen store to a cursor; return
  `{intersection,tip}` or `IntersectionNotFound`. *Red:* conformance + a unit test asserting
  a bogus point → `IntersectionNotFound`, a real point → that point. *File:*
  `OgmiosWebSocketServer.java:159-163`.
- [ ] **T1.2 Seed the cursor from the intersection, not height 0 (W1).** Cursor = the
  resolved intersection height (or lowest retained, per T1.0). *Red:* a streaming test that
  asserts ≥1 block is delivered. *File:* `:169-171`.
- [ ] **T1.3 RollBackward to the intersection, then forward (W3).** First `nextBlock` after
  `findIntersection` returns `{direction:"backward",point,tip}`; subsequent ones RollForward
  carrying the full `block`. Emit RollBackward on a detected reorg (`rollbackToHeight`).
  *Red:* test the backward-then-forward sequence + a reorg fixture. *File:* `:144-151`.
- [ ] **T1.4 Block/await at tip; never a blockless forward (W4).** At the tip, `nextBlock`
  awaits new ingest (condition var) instead of returning `{direction:forward,tip}` with no
  block. Every RollForward carries a `block`. *Red:* test that a caught-up `nextBlock`
  blocks until ingest, then delivers a block. *File:* `:182-185`.
- [ ] **T1.5 Validate the streamed `block` shape** against the Ogmios `Block` schema
  (`cardano.json`) in the conformance harness — era tag, header, transactions. *Accept:*
  a streamed Conway/Dijkstra block validates GREEN. *Live cross-check:* re-run the websocat
  drive against a local bean and confirm ≥1 block streams with a valid shape.

### 1b. submitTransaction rejection (H1, H2)

- [ ] **T1.6 Emit `{code,message,data}` with a typed `data` (H1).** Decode the
  `ApplyTxErr` and map to the Ogmios `SubmitTransactionFailure` variant; `message` becomes
  human text; the structured reason goes in `data` (never a hex blob in `message`).
  Where bean can't yet decode a variant, emit a documented generic with a `data` object
  (not a bare hex string). *Red:* conformance test that a rejection validates against
  `SubmitTransactionFailure`. *File:* `OgmiosRpc.java:194`.
- [ ] **T1.7 Stop reusing `3122` as a catch-all (H2).** `3122` = `TransactionFeeTooSmall`
  only; map known errors to their codes, use a non-colliding code otherwise. *Red:* unit
  test asserting a non-fee rejection does **not** carry `3122`.

### 1c. governanceProposals (H3)

- [ ] **T1.8 Return the array shape (H3).** Build `[GovernanceProposalState]` from
  `LedgerProjection`; if the projection lacks the data, return an explicit JSON-RPC error
  rather than the wrong-typed `{proposalCount}` object. *Red:* conformance test against the
  `GovernanceProposalState` array schema. *File:* `OgmiosRpc.java:171-174`.

---

## Phase 2 — Major (silent-mislead + robustness)

### 2a. queryLedgerState/utxo (H4, H5)

- [ ] **T2.1 Implement `outputReferences`; error on truly-unsupported (H4).** Honor
  `params.outputReferences` (look up by `{transaction.id,index}`); for whole-set on mainnet
  scale, return an explicit "unsupported" error rather than `[]`. *Red:* conformance + a
  test that an `outputReferences` query returns matching UTxOs and an unsupported variant
  returns an error (not `[]`). *File:* `OgmiosRpc.java:137`.
- [ ] **T2.2 Populate `datumHash`/`datum`/`script` when present (H5),** or document the
  subset in `bean-index/README.md` if the index does not track them. *Red:* conformance
  test over a fixture UTxO carrying an inline datum + reference script.

### 2b. WebSocket framing robustness (W5, W6, W7)

- [ ] **T2.3 Reject unmasked client frames → close 1002 (W5).** *File:*
  `WebSocketFraming.java:78`. *Red:* a framing unit test feeding an unmasked frame asserts a
  1002 close.
- [ ] **T2.4 Reassemble fragmented messages by FIN (W6).** Track the FIN bit; join
  `0x1`+`0x0…` fragments; reject a fragmented control frame. *File:* `WebSocketFraming.java`
  + `OgmiosWebSocketServer.java:118-120`. *Red:* a two-fragment text message decodes whole.
- [ ] **T2.5 Validate control frames (W7).** Reject PING/PONG/CLOSE with payload >125 bytes
  or FIN=0 with close 1002. *File:* `:114-117`. *Red:* a 200-byte ping is rejected.

### 2c. HTTP health (H9)

- [ ] **T2.6 Add a real `GET /health` (H9).** Serve a status JSON (`connectionStatus`,
  `lastKnownTip`, `currentEra`, sync %, version) on `/health`, separate from the JSON-RPC
  `/` route; optionally a `/` dashboard stub. *File:* `OgmiosServer.java:62`. *Red:* a test
  that `GET /health` returns valid health JSON, not a parse error.

---

## Phase 3 — Minor / polish

- [ ] **T3.1 Drop `method` from generic error envelopes (H6).** *File:* `OgmiosRpc.java:208-211`.
- [ ] **T3.2 Handle/clean-error batch (JSON array) bodies — `-32600`, never a leaked JVM
  string (H7).** *File:* `OgmiosRpc.java:69`.
- [ ] **T3.3 Split `-32700` (parse) vs `-32600` (invalid request/shape) (H8).**
- [ ] **T3.4 UTF-8-validate text frames → close 1007 (W8); echo a close status 1000 (W9);
  reject non-zero RSV → 1002 (W10).** *File:* `WebSocketFraming.java`.
- [ ] **T3.5 (optional) 405 on non-POST to `/` (H10).**

---

## Sequencing & dependencies

1. **Phase 0** before everything (the harness is the acceptance mechanism).
2. **T1.0 (design)** gates all of 1a; do it before T1.1–T1.5.
3. 1b, 1c, Phase 2, Phase 3 are independent and parallelizable once Phase 0 lands.
4. Streaming (1a) is the largest effort and the only item with a design fork — schedule it
   as its own worktree/PR; the rest are localized to `OgmiosRpc`/`OgmiosServer`/framing.

## Definition of done

- `make conformance-ogmios` is **all green**: every implemented method (and the streamed
  `block`) validates against the vendored Ogmios v7.0 schema.
- Live cross-check: a stock chain-sync client (or the websocat drive in the review) syncs
  ≥1 block from a real point, and `@cardano-ogmios/client` accepts bean's
  `submitTransaction` reject + `governanceProposals` responses.
- `make verify-rules` + `make lint` green; per fix a positive **and** negative test, plus a
  regression test for each defect (rule 9); the review doc's status updated to "remediated".

## Links

- Findings: [ogmios-conformance review](../research/indexer/ogmios-conformance.md)
- Component: [ADR-0011 bean-index](../decisions/0011-bean-index-component.md)
- Oracle: ogmios.dev/api · `CardanoSolutions/ogmios` `docs/static/api/v7.0/`
