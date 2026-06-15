# lode/ — living documentation

> *Lode*: a vein of ore. This is where we mine and refine knowledge about
> Cardano so the code can stay small and sharp. Everything we research, decide,
> or discover lands here (rule 2). Code comments link here; docs here link to
> source + upstream specs.

## Layout

- `glossary.md` — domain vocabulary (UTxO, KES, VRF, slot/epoch, mux, …).
- `research/` — digests of specs and reference implementations.
  - `reference-nodes/` — cardano-node (Haskell), Amaru (Rust), Dingo (Go).
  - `ouroboros-network/` — mux wire format, mini-protocols, handshake.
  - `cbor-cddl/` — the CBOR subset we implement; where the CDDL lives.
  - `crypto/` — VRF/KES/hashing notes (rule 10 reference trail).
  - `specs/` — third-party specs we cross-check against (Cardano Blueprint).
  - `test-fixtures/` — reusable golden/conformance corpora, licenses, provenance.
- `decisions/` — Architecture Decision Records (ADRs). Start at `0000` template.
- `runbooks/` — operational how-tos (connect to Preview, the tech-debt ritual).

## Conventions

- Multi-agent research is reconciled in a `REVIEW.md` per topic before coding (rule 11).
- Every non-obvious design choice gets an ADR.
- Mark open questions explicitly with **OPEN:** so they are easy to grep.

## Index

Run `make docs` to regenerate the block below.

<!-- INDEX:BEGIN -->

- [audit-2026-06-10.md](audit-2026-06-10.md) — Codebase Audit Report — cardano-bean
- [audit-2026-06-12-security.md](audit-2026-06-12-security.md) — Deep Security Audit — cardano-bean (2026-06-12)
- [audit-2026-06-13-security.md](audit-2026-06-13-security.md) — Deep Security Audit #2 — cardano-bean (2026-06-13)
- [decisions/0000-adr-template.md](decisions/0000-adr-template.md) — ADR-0000: <short title>
- [decisions/0001-default-branch-master.md](decisions/0001-default-branch-master.md) — ADR-0001: Default branch is `master`
- [decisions/0002-build-own-cbor-network-storage.md](decisions/0002-build-own-cbor-network-storage.md) — ADR-0002: Build our own CBOR, networking, and storage
- [decisions/0003-ffm-for-libsodium-vrf.md](decisions/0003-ffm-for-libsodium-vrf.md) — ADR-0003: VRF via the IOG libsodium fork through Java FFM
- [decisions/0004-conway-snapshot-bootstrap.md](decisions/0004-conway-snapshot-bootstrap.md) — ADR-0004: Bootstrap from a Conway ledger snapshot (skip Byron)
- [decisions/0005-java25-gradle-toolchain.md](decisions/0005-java25-gradle-toolchain.md) — ADR-0005: Java 25 LTS + Gradle 9, provisioned by nix
- [decisions/0006-off-heap-storage.md](decisions/0006-off-heap-storage.md) — ADR-0006 — Off-heap storage: implement, or rescope the claim
- [decisions/0007-node-to-client-interface.md](decisions/0007-node-to-client-interface.md) — ADR-0007 — Node-to-client (N2C): be the node `cardano-cli` talks to
- [decisions/0008-confine-native-access.md](decisions/0008-confine-native-access.md) — ADR-0008: Confine native access to a `crypto-ffi-sodium` leaf module
- [decisions/0009-extract-consensus-module.md](decisions/0009-extract-consensus-module.md) — ADR-0009: Extract a `consensus` module from `ledger-conway`
- [decisions/0010-off-heap-ledger-storage.md](decisions/0010-off-heap-ledger-storage.md) — ADR-0010 — UTxO/LedgerDb off-heap store via MemorySegment (FFM)
- [decisions/0011-bean-index-component.md](decisions/0011-bean-index-component.md) — ADR-0011: A separate `bean-index` component for transaction history
- [decisions/0012-era-agnostic-architecture.md](decisions/0012-era-agnostic-architecture.md) — ADR-0012: Era-agnostic architecture (Conway → Dijkstra hard-fork readiness)
- [decisions/0013-genesis-sync-and-bootstrap-trust.md](decisions/0013-genesis-sync-and-bootstrap-trust.md) — ADR-0013: Genesis sync vs hardening snapshot-bootstrap trust
- [glossary.md](glossary.md) — Glossary
- [plan/bean-wallet.md](plan/bean-wallet.md) — bean-wallet — Implementation Plan
- [plan/conway-governance-pparam-enactment.md](plan/conway-governance-pparam-enactment.md) — Plan — live protocol parameters via Conway governance enactment (the "(3)" fix)
- [plan/dijkstra-hardfork.md](plan/dijkstra-hardfork.md) — Conway → Dijkstra hard-fork readiness — implementation plan
- [plan/hardening-implementation-plan.md](plan/hardening-implementation-plan.md) — Hardening implementation plan — for the engineers building it
- [plan/increment-6-handoff.md](plan/increment-6-handoff.md) — Increment 6 (live pparams via governance) — session handoff & continuation
- [plan/mithril-in-node-verification.md](plan/mithril-in-node-verification.md) — In-node Mithril snapshot verification (ADR-0013 track 1) — harden snapshot-bootstrap trust
- [plan/module-boundaries-refactor.md](plan/module-boundaries-refactor.md) — Module-boundaries refactor — restore native confinement + consensus separation
- [plan/sync-measurement-harness.md](plan/sync-measurement-harness.md) — Sync measurement harness — reliable, precise, comparable numbers for chain validation & block adoption
- [plan/vanrossum-uplc-support.md](plan/vanrossum-uplc-support.md) — VanRossum (PV11) UPLC support — implementation plan
- [plan/wallet-next.md](plan/wallet-next.md) — bean-wallet — checkpoint & next design
- [postmortem/2026-06-12-node-restart-overlay-gap.md](postmortem/2026-06-12-node-restart-overlay-gap.md) — Postmortem: a node restart silently dropped post-snapshot UTxOs from `query utxo`
- [research/cbor-cddl/cbor-notes.md](research/cbor-cddl/cbor-notes.md) — CBOR — the subset we implement
- [research/cbor-cddl/cddl-sources.md](research/cbor-cddl/cddl-sources.md) — Where the CDDL lives (our conformance oracle)
- [research/cbor/non-canonical-integer-leniency.md](research/cbor/non-canonical-integer-leniency.md) — CBOR integer decode leniency — bean accepts non-canonical integers (the chain does)
- [research/consensus/header-and-forge.md](research/consensus/header-and-forge.md) — Praos header: forge & validation (M3.5)
- [research/crypto/hashing-signing.md](research/crypto/hashing-signing.md) — Hashing & signing (pure-JVM via BouncyCastle)
- [research/crypto/praos-nonce.md](research/crypto/praos-nonce.md) — Praos nonce evolution + snapshot headerState (source-verified)
- [research/crypto/vrf-kes.md](research/crypto/vrf-kes.md) — VRF & KES (rule 10 reference trail)
- [research/devnet/conway-devnet-and-crosscheck.md](research/devnet/conway-devnet-and-crosscheck.md) — Conway devnet & the M3 interop cross-check
- [research/genesis-sync/README.md](research/genesis-sync/README.md) — Genesis sync — what it would take (Byron + TPraos + eras), and what it buys vs snapshot-bootstrap
- [research/ledger/rewards.md](research/ledger/rewards.md) — Conway epoch rewards (verified bit-exact)
- [research/ledger/snapshot-format.md](research/ledger/snapshot-format.md) — Conway ledger snapshot — format, acquisition, decode (M2)
- [research/ledger/vanrossem-soak-result.md](research/ledger/vanrossem-soak-result.md) — van Rossem cross-fork soak — RESULT (2026-06-12): PASSED
- [research/mithril/native-mithril-support.md](research/mithril/native-mithril-support.md) — Native Mithril support for cardano-bean — research
- [research/mithril/stm-verification.md](research/mithril/stm-verification.md) — Mithril STM certificate verification — spec for Tier 2 (concatenation BLS+Merkle)
- [research/ouroboros-network/handshake.md](research/ouroboros-network/handshake.md) — Handshake (N2N, mini-protocol 0)
- [research/ouroboros-network/mini-protocols.md](research/ouroboros-network/mini-protocols.md) — Mini-protocols (N2N)
- [research/ouroboros-network/mux-wire-format.md](research/ouroboros-network/mux-wire-format.md) — Mux wire format (SDU framing)
- [research/ouroboros-network/network-resilience-and-hardening.md](research/ouroboros-network/network-resilience-and-hardening.md) — Network resilience, adversarial tests & the P2P gap
- [research/ouroboros-network/node-to-client.md](research/ouroboros-network/node-to-client.md) — Node-to-client (N2C)
- [research/ouroboros-network/REVIEW.md](research/ouroboros-network/REVIEW.md) — Review — Ouroboros network research (rule 11)
- [research/ouroboros-network/spec-digest.md](research/ouroboros-network/spec-digest.md) — Ouroboros network — spec digest
- [research/ouroboros-network/tx-submission2.md](research/ouroboros-network/tx-submission2.md) — TxSubmission2 (N2N mini-protocol 4) — implementation digest
- [research/performance/baselines/README.md](research/performance/baselines/README.md) — Replay-benchmark baselines
- [research/performance/chain-sync-and-block-adoption.md](research/performance/chain-sync-and-block-adoption.md) — Chain sync & block adoption — where the time goes, and how to get it back
- [research/plutus/builtin-flat-tags.md](research/plutus/builtin-flat-tags.md) — Builtin flat tags — the bug that real on-chain scripts caught (2026-06-12)
- [research/plutus/cost-model.md](research/plutus/cost-model.md) — Plutus UPLC cost model (execution budget)
- [research/plutus/onchain-differential.md](research/plutus/onchain-differential.md) — On-chain script differential (real Plutus validators)
- [research/plutus/oracle-divergences.md](research/plutus/oracle-divergences.md) — Oracle divergences — bean vs PluC vs canonical Haskell `uplc`
- [research/plutus/phase-2.md](research/plutus/phase-2.md) — Plutus phase-2 (M5) — research scaffold
- [research/plutus/uplc-evaluator-resilience.md](research/plutus/uplc-evaluator-resilience.md) — UPLC/CEK evaluator — attack surface, resource runaway & test hardening
- [research/plutus/vanrossum-uplc.md](research/plutus/vanrossum-uplc.md) — VanRossum (PV11) — UPLC deliverables (source-verified)
- [research/pooltool/tip-notification.md](research/pooltool/tip-notification.md) — Native pooltool.io tip notification for cardano-bean — research
- [research/reference-nodes/amaru-rust.md](research/reference-nodes/amaru-rust.md) — Amaru (Rust, PRAGMA) — the snapshot-bootstrap model
- [research/reference-nodes/cardano-node-haskell.md](research/reference-nodes/cardano-node-haskell.md) — cardano-node (Haskell) — the canonical node
- [research/reference-nodes/client-diversity-and-ai-engineering.md](research/reference-nodes/client-diversity-and-ai-engineering.md) — Cardano client diversity & AI-assisted node engineering
- [research/reference-nodes/comparison.md](research/reference-nodes/comparison.md) — Reference node comparison
- [research/reference-nodes/dingo-gouroboros-go.md](research/reference-nodes/dingo-gouroboros-go.md) — Dingo / gouroboros (Go, Blink Labs)
- [research/specs/cardano-blueprint.md](research/specs/cardano-blueprint.md) — Cardano Blueprint — spec digest
- [research/specs/REVIEW.md](research/specs/REVIEW.md) — Review — external specs research (rule 11)
- [research/storage/chaindb-and-relay.md](research/storage/chaindb-and-relay.md) — ChainDB + relay (M2.7)
- [research/test-fixtures/adversarial-contracts.md](research/test-fixtures/adversarial-contracts.md) — Adversarial smart-contract corpus (phase-2)
- [research/test-fixtures/cross-client-test-inventory.md](research/test-fixtures/cross-client-test-inventory.md) — Cross-client test/golden/conformance inventory — what bean can port
- [research/test-fixtures/fixture-sources.md](research/test-fixtures/fixture-sources.md) — Reusable test fixtures — port, don't reinvent
- [research/test-fixtures/SOURCES.md](research/test-fixtures/SOURCES.md) — SOURCES.md — Test Fixture Provenance
- [research/tooling/java-hardening-toolchain.md](research/tooling/java-hardening-toolchain.md) — Java code-hardening toolchain — the ASan/UBSan analogues, and what to deploy
- [research/wallet/bean-wallet.md](research/wallet/bean-wallet.md) — Native bean-wallet — Java HD wallet for cardano-bean
- [review/2026-06-08_1_full-codebase-review.md](review/2026-06-08_1_full-codebase-review.md) — Full codebase review — cardano-bean (M3.5 state)
- [review/2026-06-09_2_full-codebase-review.md](review/2026-06-09_2_full-codebase-review.md) — Full codebase review — cardano-bean (M4.x state, follow-up)
- [roadmap.md](roadmap.md) — Roadmap — cardano-bean
- [runbooks/connect-to-preview.md](runbooks/connect-to-preview.md) — Runbook — connect to Preview
- [runbooks/m6-soak-crosscheck.md](runbooks/m6-soak-crosscheck.md) — Runbook — M6 zero-divergence soak (`make soak`)
- [runbooks/preprod-vanrossem-fork-soak.md](runbooks/preprod-vanrossem-fork-soak.md) — Runbook — cross-fork soak: bean through the van Rossem (PV10→11) hard fork on PreProd
- [runbooks/preview-spo-production.md](runbooks/preview-spo-production.md) — Runbook — register a Preview stake pool → hand off to the forge
- [runbooks/tech-debt-ritual.md](runbooks/tech-debt-ritual.md) — Runbook — the 50-commit tech-debt ritual (rule 7)

<!-- INDEX:END -->
