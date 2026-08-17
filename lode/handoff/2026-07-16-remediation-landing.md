---
type: Report
title: "Remediation landing handoff — the 84-commit remediation/priority-2 branch"
date: 2026-07-16
---

# Remediation landing handoff — `remediation/priority-2`

> **Historical landing record.** The branch described below was subsequently integrated. Paths,
> branch state, and “next move” language are preserved as landing evidence, not as current operating
> instructions.

Pickup + landing note for the integrated remediation of the 2026-07-15 code+security reviews. Artifact-led;
no capability claims beyond what the cited checks prove.

## Landing state

- **Branch:** `remediation/priority-2`, tip `2e0ac3bf1`, **84 commits**.
- **Base:** `8c579d4de`. **Current master has drifted to ~`6bd51083a`** (ops/leios/relay work landed during the
  remediation). A **rebase-at-land onto current master is required**; every cherry-pick stayed clean, and the
  drift is ops/leios/relay while these fixes are ledger/node/wallet/plutus/storage/crypto/cbor/bean-index/
  bean-commons — expect a clean rebase, re-run the touched-module checks after (semantic re-verify rule).
- **Integration worktree:** `/Users/angerman/Projects/iohk/bean-remediation-integrate`.
- **NOT pushed, NOT merged to master.** No production deploy performed.
- **Owner decisions captured (2026-07-16):** B7 = approve + cross-check; B1-B6 = build harness first; D4 =
  full re-implementation; G2 = whole library set up front; D-cloud = capture-all forensics (verify-and-flag).

## Read first

1. [2026-07-15 remediation implementation handoff](2026-07-15-remediation-implementation-handoff.md) — the
   merged finding registry (workstreams A-G), fix approaches, acceptance tests. Authoritative.
2. [2026-07-15 code-security review](../reports/2026-07-15-code-security-review.md) +
   [2026-07-15 deep review](../reports/2026-07-15-deep-code-security-review.md) — the two source reviews.
3. The enforcement-flips runbook (not retained in this repository) — the gate for flipping any B-strict check
   from monitor to reject.
4. Memory: `deep-review-2026-07-15-excluded-modules`, `b1-b6-reject-differential-harness-and-input-index-unsound`,
   `sentry-forensic-capture-all-verify-flag-not-reject`.

## What landed (all module-`check` green; each red-first / verified against source)

**priority-1 + Workstreams A/C/E/F/G4 — the 57 safe fixes** (`8d905b57e`..`494d86ae3`): D1 key-leak, INDEX-1
WS-OOM, C1 Plutus alloc; A1 block-apply atomicity, A2 mempool validate-before-evict, A3 cert-order σ; B9/B10/
B11 safe correctness; C2 mempool-exUnits DoS, C3 readBit, C5 index loopback+pagination, C6 Mithril budgets+
SSRF, C7 depth caps; E1 corrupt-metadata, E3 backend latch, E4 Arena leak, E5 settler-race, E6 dead-code,
E7 close/spin, E8 secp256k1-canonical+zeroize, E-tail (LOWLVL-5 fd-leak + LOWLVL-14 fsync); F2-F6 wallet;
G4 dead-code + CborDiagnostic escape.

**B7** (`84ddec00d`,`5c724dae7`) — rewards/refunds for deregistered accounts → treasury (verified vs
cardano-ledger `applyRUpd`/`returnProposalDepositsUMap`; modifies `Regression_158` + 2 tests, owner-approved).

**G2 library set** — StrictCbor (`1c0e25fca`,`5938806a3`, `cbor`), ContentIdentity (`ed70aaa21`, `crypto`),
bean-commons scaffold + BoundedHttp/AtomicFiles/VerifiedArtifact/BoundedJson (`d262aef84`..`92b0fbf96`, new
pure-JDK leaf module). **Phase-1 only: consumers NOT yet retrofitted.**

**D4** (`be23afc30`..`d8f978870` + integration fixup `ed9cc6a4d`) — full CIP-1852/BIP32-Ed25519, byte-exact
vs the cardano-addresses goldens, rule-10 libsodium native leaf (`SodiumBip32Ed25519`), migration (WalletVault
v2 + `LEGACY_BESPOKE` so existing wallets keep addresses). The agent corrected the spec against
`input-output-hk/cardano-crypto` source (Icarus PBKDF2 `salt=entropy`; force-3rd-bit `&0x1F` clamp).
`ed9cc6a4d` re-points D1's `toString` redaction at D4's `Bip32Ed25519.derivePublicKey` (D1×D4 break).

**B1-B6 reject-differential harness + 7 monitor-mode strict checks** (`d8c280443`..`2e0ac3bf1`): the harness
replays real settled Conway tx bodies through the production lenient decode and runs strict checks alongside
(NEVER alters accept), asserting ZERO divergences over settled history. Checks (all verified vs cardano-ledger
primary source that the rule is node-enforced): B1 block-vectors (`TxSeq.hs:198-247`), B2 mint (`decodeIntegerBounded64`)
+ donation (`decodePositiveCoin`) + redeemer-tag (`word8ToTag` enum), B3 multiasset dup-keys
(`decodeMapEnforceNoDuplicates` v9+), B4 ref-scripts (`decodeCIC`/`AlonzoScript` Summands), B5 tx-arity
(`enforceSize`). **All monitor-mode — no live decoder flipped to reject.**

## Verification run

- Per touched-module `nix develop -c gradle :<module>:check` — GREEN for cbor, crypto, crypto-ffi-sodium,
  storage, ledger-conway, node-app, plutus-uplc, bean-wallet, bean-index (targeted), bean-commons.
- `:ledger-conway:integrationTest --tests '*Strict*' '*RejectDifferential*'` — all 7 harness ITs GREEN
  (each: fires on a crafted malformed vector; ZERO divergences over the vendored settled Conway block).
- **The default `make verify-rules` / `make test` gate stays RED for UNRELATED reasons** (G1/TEST-01: a stale
  `N2nConsumerFuzzTest` contract, a core-topology-sensitive `ConcurrentReadBenchmark`, and the 473-commit
  tech-debt sweep) — validate via touched-module checks, per the handoff.

## Blockers / pickup points (deferred, owner-gated, or need input — do NOT auto-proceed)

- **Enforce-flip for the 7 B-strict checks** — OWNER-GATED. Each ships monitor-mode. Before flipping any to
  reject: run its zero-false-reject soak over a REAL settled ImmutableDB
  (`-Dcardano.bean.strictdiff.immutable=<dir>`), then flip per `enforcement-flips.md`. NEVER flip on the
  CI-corpus alone. **The review's own CBOR-02 input-index-`uint16` check was found SPEC-UNSOUND** (TxIn index
  is `Word64`) and rejected — treat every proposed strict rule the same way (verify node-enforcement first).
- **B7 byte-exact cross-check** — blocked on the archived Preview **epoch-646** snapshot
  (`snapshots/preview/55900798.fa9a65c8…/state`), not on disk; a fresh `make snapshot` is a different epoch.
  Options: supply the archived snapshot, or validate against a fresh snapshot via `SnapshotLoaderIT` (any
  epoch). B7 is otherwise validated by synthetic ground truth + source.
- **B6 (Byron auth)** — NOT a decode-monitor; needs a bootstrap-witness VERIFICATION implementation (fail-closed
  on Byron spends until it exists). Larger; from-genesis-mainnet only. Deliberate.
- **G2 phase-2 retrofit** — wire consumers onto the new libs (Mithril→BoundedHttp, WalletVault→AtomicFiles,
  Manifest→VerifiedArtifact, JsonParser/MithrilJson→BoundedJson, `Transaction.Input`/`AssetId`→ContentIdentity).
  Entangled: retrofits depend on BOTH the new libs and the already-landed C6/D5/E1 changes, so do them ON this
  branch, module-by-module, behind characterization tests. `Transaction.Input`→ContentIdentity is hot-path —
  perf-check it.
- **D-cloud deploy** — the verify-and-flag DESIGN is recorded (memory/runbook/handoff D2/D3), but implementing
  + deploying it touches the LIVE Cloudflare/R2 edge and needs the owner's env greenlight + the decision on
  where the tx-id/block-header hash is computed in the Worker. NOT autonomous.
- **Doc follow-ups:** E6 left stale `SchnorrBip340Native` refs in `CLAUDE.md`/ADR-0008/`lode/`;
  `StrictCborReader.readUInt16Exact` Javadoc still says "transaction-input index" (misleading — input-index is
  Word64); B3 noted `ConwayCbor.forEachMapEntryNoDuplicateKeys` Javadoc is stale for Conway multiasset.

## Next safe move

Rebase `remediation/priority-2` onto current master, re-run the touched-module checks (semantic re-verify),
and review for landing. The monitor-mode B-checks are safe to land as-is (they change no accept/reject
outcome). Hold the enforce-flip, B6, the G2 retrofit, and D-cloud for the owner. C5 changes a default
(index HTTP surfaces now bind loopback — deployments relying on wildcard must add `--public-bind`); D4 changes
derived addresses for NEW wallets (existing wallets recover via the `LEGACY_BESPOKE` shim) — both are
operator-visible, call them out in the release notes.
