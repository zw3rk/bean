---
type: Overview
title: "lode/ — living documentation"
---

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

## OKF conformance (ADR-0019)

`lode/` is an [Open Knowledge Format v0.1](https://github.com/GoogleCloudPlatform/knowledge-catalog/blob/main/okf/SPEC.md)
bundle — readable by humans, parseable by agents, diffable in git. Every concept
doc carries YAML frontmatter with a required `type` (`ADR`, `Research`, `Plan`,
`Runbook`, `Review`, `Audit`, `Overview`, …) and a `title`; the taxonomy and
rationale are in [decisions/0019](decisions/0019-adopt-okf-for-lode.md). Each
directory has a generated `index.md` for *progressive disclosure* (survey a
subtree without loading the global index below). `make docs` injects/refreshes
frontmatter and indices; `make docs-check` fails the build on any non-conformant
doc (a mechanical gate, like the 16 rules).

## Index

Run `make docs` to regenerate the block below. (Per-directory `index.md` files —
also generated — give an agent the same listing scoped to one subtree.)

<!-- INDEX:BEGIN -->

- [audit-2026-06-10.md](audit-2026-06-10.md) — Codebase Audit Report — cardano-bean
- [audit-2026-06-12-security.md](audit-2026-06-12-security.md) — Deep Security Audit — cardano-bean (2026-06-12)
- [audit-2026-06-13-security.md](audit-2026-06-13-security.md) — Deep Security Audit #2 — cardano-bean (2026-06-13)
- [audit-2026-06-19-network.md](audit-2026-06-19-network.md) — Network-Layer Adversarial Review — cardano-bean (2026-06-19)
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
- [decisions/0011-bean-index-component.md](decisions/0011-bean-index-component.md) — ADR-0011: `bean-index` — a tiered, rollback-aware indexer
- [decisions/0012-era-agnostic-architecture.md](decisions/0012-era-agnostic-architecture.md) — ADR-0012: Era-agnostic architecture (Conway → Dijkstra hard-fork readiness)
- [decisions/0013-genesis-sync-and-bootstrap-trust.md](decisions/0013-genesis-sync-and-bootstrap-trust.md) — ADR-0013: Genesis sync vs hardening snapshot-bootstrap trust
- [decisions/0014-in-node-mithril-download.md](decisions/0014-in-node-mithril-download.md) — ADR-0014: In-node Mithril snapshot download
- [decisions/0015-split-ledger-validator-utxo-utxow.md](decisions/0015-split-ledger-validator-utxo-utxow.md) — ADR-0015: Split `LedgerValidator` into UTXO and UTXOW sub-validators
- [decisions/0016-extract-data-cbor-from-builtins.md](decisions/0016-extract-data-cbor-from-builtins.md) — ADR-0016: Extract the Data-CBOR codec from `Builtins` into `DataCbor`
- [decisions/0017-unified-n2n-diffusion-layer.md](decisions/0017-unified-n2n-diffusion-layer.md) — ADR-0017: Unified N2N diffusion layer — the duplex `N2nDuplex` bundle
- [decisions/0018-genesis-sync-full-historical-validation.md](decisions/0018-genesis-sync-full-historical-validation.md) — ADR-0018: Sync from genesis — full historical validation
- [decisions/0019-adopt-okf-for-lode.md](decisions/0019-adopt-okf-for-lode.md) — ADR-0019 — Adopt the Open Knowledge Format (OKF) for `lode/`
- [decisions/0020-history-truncation.md](decisions/0020-history-truncation.md) — ADR-0020: Configurable history truncation (chunked block store + pruning)
- [decisions/0021-indexer-memory-rca.md](decisions/0021-indexer-memory-rca.md) — ADR-0021 — Indexer memory: RCA and the path to a lean index
- [decisions/0022-layered-utxo-storage-engine.md](decisions/0022-layered-utxo-storage-engine.md) — ADR-0022 — Layered UTxO/ledger storage engine (a minimal LSM over MemorySegment)
- [decisions/0023-l2-versioned-ledger-handles.md](decisions/0023-l2-versioned-ledger-handles.md) — ADR-0023 — L2: versioned ledger handles (CoW over shared runs)
- [decisions/0024-growable-off-heap-maps.md](decisions/0024-growable-off-heap-maps.md) — ADR-0024 — Growable off-heap maps (self-sizing tables + record arenas)
- [decisions/0025-sentry-dry-run-validator.md](decisions/0025-sentry-dry-run-validator.md) — ADR-0025: bean-sentry deep dry-run validator
- [decisions/0026-observatory-streaming-transport.md](decisions/0026-observatory-streaming-transport.md) — ADR-0026: Observatory streaming transport — SSE over a Durable Object hub
- [decisions/0027-from-genesis-phase2-soak.md](decisions/0027-from-genesis-phase2-soak.md) — ADR-0027: From-genesis phase-2 validation soak
- [decisions/0028-dex-cnt-analytics-architecture.md](decisions/0028-dex-cnt-analytics-architecture.md) — ADR-0028: DEX/CNT analytics architecture — bean-index authoritative, sentry public
- [decisions/0029-parallel-phase2-soak-evaluation.md](decisions/0029-parallel-phase2-soak-evaluation.md) — ADR-0029: Parallel phase-2 evaluation for the from-genesis soak
- [decisions/0030-analytics-index-lsm.md](decisions/0030-analytics-index-lsm.md) — ADR-0030 — Analytics-index LSM (sequential, HDD-capable, CPU-bound build)
- [decisions/0031-koios-parity-ledger-reward-state.md](decisions/0031-koios-parity-ledger-reward-state.md) — ADR-0031: Serving the Koios ledger / reward / epoch-boundary endpoints
- [decisions/0032-koios-shape-compat-facade.md](decisions/0032-koios-shape-compat-facade.md) — ADR-0032: Koios-shape compatibility facade — decision
- [glossary.md](glossary.md) — Glossary
- [plan/adoption-latency.md](plan/adoption-latency.md) — Producer adoption latency — keep the forge tip fresh
- [plan/bean-cnt-dex-analytics.md](plan/bean-cnt-dex-analytics.md) — bean-cnt-dex-analytics — CNT & DEX analytics from captured chain + mempool
- [plan/bean-index-from-genesis.md](plan/bean-index-from-genesis.md) — bean-index — full-era indexing
- [plan/bean-index-roadmap.md](plan/bean-index-roadmap.md) — bean-index — remaining-work roadmap
- [plan/bean-sentry-componentize.md](plan/bean-sentry-componentize.md) — bean-sentry — componentize onto master
- [plan/bean-sentry-coordinator.md](plan/bean-sentry-coordinator.md) — bean-sentry-coordinator — body-dedup + R2 write broker
- [plan/bean-sentry-deploy-handoff.md](plan/bean-sentry-deploy-handoff.md) — bean-sentry — deploy-agent handoff
- [plan/bean-sentry-deploy.md](plan/bean-sentry-deploy.md) — bean-sentry — full deploy to-do
- [plan/bean-sentry-design.md](plan/bean-sentry-design.md) — bean-sentry — lightweight Cardano network-capture agent
- [plan/bean-sentry-enrichment-design.md](plan/bean-sentry-enrichment-design.md) — bean-sentry — deep enrichment (Milestone III)
- [plan/bean-sentry-infrastructure.md](plan/bean-sentry-infrastructure.md) — bean-sentry — central collection & infrastructure
- [plan/bean-sentry-intelligence-platform.md](plan/bean-sentry-intelligence-platform.md) — bean-sentry — intelligence platform
- [plan/bean-sentry-live-chain-view.md](plan/bean-sentry-live-chain-view.md) — bean-sentry — live chain view
- [plan/bean-sentry-multi-network.md](plan/bean-sentry-multi-network.md) — bean-sentry — multi-network awareness (one process, many networks)
- [plan/bean-wallet.md](plan/bean-wallet.md) — bean-wallet — Implementation Plan
- [plan/block-producer-readiness.md](plan/block-producer-readiness.md) — Block-producer readiness — what's missing, and the plan to get there
- [plan/certstate.md](plan/certstate.md) — Authoritative live CertState (HE-B2)
- [plan/chain-selection-multi-peer.md](plan/chain-selection-multi-peer.md) — Phase 5 — Chain selection + multi-peer: step-by-step plan
- [plan/cluster-perf-harness.md](plan/cluster-perf-harness.md) — Local multi-node cluster perf harness (sketch)
- [plan/configurable-backend-bean-index-remaining.md](plan/configurable-backend-bean-index-remaining.md) — Configurable Backend Bean Index Remaining Work
- [plan/configurable-backend-bean-index-todos.md](plan/configurable-backend-bean-index-todos.md) — Configurable Backend Bean Index Todos
- [plan/configurable-backend-bean-index.md](plan/configurable-backend-bean-index.md) — Configurable Backend Plan For One Fully Capable Bean Index
- [plan/configurable-backend-rocksdb-follow-on.md](plan/configurable-backend-rocksdb-follow-on.md) — RocksDB Follow-On Backend Policy
- [plan/conway-governance-pparam-enactment.md](plan/conway-governance-pparam-enactment.md) — Plan — live protocol parameters via Conway governance enactment (the "(3)" fix)
- [plan/dijkstra-hardfork.md](plan/dijkstra-hardfork.md) — Conway → Dijkstra hard-fork readiness — implementation plan
- [plan/from-genesis-phase2-soak.md](plan/from-genesis-phase2-soak.md) — From-genesis phase-2 validation soak — increment plan
- [plan/from-genesis-sync-future-work.md](plan/from-genesis-sync-future-work.md) — From-genesis sync — deferred optimizations & future work
- [plan/hardening-implementation-plan.md](plan/hardening-implementation-plan.md) — Hardening implementation plan — for the engineers building it
- [plan/history-truncation.md](plan/history-truncation.md) — Configurable history truncation — implementation record
- [plan/honest-enforcing-node.md](plan/honest-enforcing-node.md) — Honest enforcing node — the umbrella plan
- [plan/increment-6-handoff.md](plan/increment-6-handoff.md) — Increment 6 (live pparams via governance) — session handoff & continuation
- [plan/kalxas-taptools-plus-roadmap.md](plan/kalxas-taptools-plus-roadmap.md) — Kalxas TapTools-plus comprehensive roadmap
- [plan/koios-parity-out-of-substrate-increments.md](plan/koios-parity-out-of-substrate-increments.md) — Koios parity — the 6 out-of-substrate endpoint increments
- [plan/koios-parity-roadmap.md](plan/koios-parity-roadmap.md) — Koios parity roadmap — bring Kalxas to full Koios API coverage
- [plan/light-relay-build-handoff.md](plan/light-relay-build-handoff.md) — Light bean-relay — build + deploy handoff (#58)
- [plan/live-performance-framework.md](plan/live-performance-framework.md) — Live performance & diffusion measurement framework (JFR-native)
- [plan/mithril-in-node-verification.md](plan/mithril-in-node-verification.md) — Plan — in-node Mithril snapshot verification (ADR-0013 track 1)
- [plan/module-boundaries-refactor.md](plan/module-boundaries-refactor.md) — Module-boundaries refactor — restore native confinement + consensus separation
- [plan/multi-fork-leios-handoff.md](plan/multi-fork-leios-handoff.md) — Handoff: multi-fork ledger (C1–C2) + Leios speculative handles (D0–D5)
- [plan/n2c-staking-queries.md](plan/n2c-staking-queries.md) — Expose the staking / pool / delegation / reward ledger state over N2C LSQ
- [plan/n2n-multipeer-diffusion.md](plan/n2n-multipeer-diffusion.md) — N2N multi-peer + block/mempool diffusion — scope, design, plan
- [plan/ogmios-conformance.md](plan/ogmios-conformance.md) — Ogmios conformance remediation
- [plan/p2p-node-wiring-handoff.md](plan/p2p-node-wiring-handoff.md) — P2P go-live handoff — ledger-peer source + node wiring
- [plan/parallel-phase2-soak.md](plan/parallel-phase2-soak.md) — Plan — parallel phase-2 soak evaluation
- [plan/peer-fast-eviction.md](plan/peer-fast-eviction.md) — Fast peer-quality eviction + scoring (where #76 left off)
- [plan/peer-generational-curation.md](plan/peer-generational-curation.md) — Generational peer curation (#135)
- [plan/peer-governor-rollout.md](plan/peer-governor-rollout.md) — Peer-selection-governor rollout (shadow → flag → flip)
- [plan/peer-stickiness-by-delivery.md](plan/peer-stickiness-by-delivery.md) — Peer stickiness by delivery speed — keep the fastest-serving peers across churn (#76)
- [plan/phase-2-enforcement.md](plan/phase-2-enforcement.md) — M5 phase-2 Plutus enforcement — staged plan
- [plan/sentry-observatory-ui-polish.md](plan/sentry-observatory-ui-polish.md) — bean-sentry observatory UI polish
- [plan/sentry-outbound-on-peerselection.md](plan/sentry-outbound-on-peerselection.md) — bean-sentry outbound on the peer-selection framework
- [plan/staking-ledger-from-genesis.md](plan/staking-ledger-from-genesis.md) — Staking ledger from genesis — to certify recurring RATIFY
- [plan/sync-from-genesis.md](plan/sync-from-genesis.md) — Sync from genesis — full historical validation (M8)
- [plan/sync-measurement-harness.md](plan/sync-measurement-harness.md) — Sync measurement harness — reliable, precise, comparable numbers for chain validation & block adoption
- [plan/turbo-p2p-sync.md](plan/turbo-p2p-sync.md) — Turbo sync over P2P — design
- [plan/utxo-lsm-engine.md](plan/utxo-lsm-engine.md) — UTxO LSM storage engine — implementation plan
- [plan/vanrossum-uplc-support.md](plan/vanrossum-uplc-support.md) — VanRossum (PV11) UPLC support — implementation plan
- [plan/wallet-next.md](plan/wallet-next.md) — bean-wallet — checkpoint & next design
- [postmortem/2026-06-12-node-restart-overlay-gap.md](postmortem/2026-06-12-node-restart-overlay-gap.md) — Postmortem: a node restart silently dropped post-snapshot UTxOs from `query utxo`
- [postmortem/2026-06-29-preview-follows-cross-network-chain.md](postmortem/2026-06-29-preview-follows-cross-network-chain.md) — Postmortem: a Preview producer followed the Preprod chain on catch-up (incident #52)
- [rca-tools/permit-ledger-wedge-diagnostics.md](rca-tools/permit-ledger-wedge-diagnostics.md) — RCA tool — permit-ledger diagnostics
- [reports/2026-06-16-oracle-match-validation.md](reports/2026-06-16-oracle-match-validation.md) — Oracle-match validation — phase-1, phase-2, and G1 cross-boundary
- [reports/2026-06-18-principles-architecture-review.md](reports/2026-06-18-principles-architecture-review.md) — Principles & architecture review — SOLID/CLEAN + the 4 core principles
- [reports/2026-06-23-header-enforce-genesis-vrf-catchup.md](reports/2026-06-23-header-enforce-genesis-vrf-catchup.md) — HE-A4 header-enforce catch-up (from-genesis VRF + nonce chain)
- [reports/2026-06-24-hec5-windowed-phase2-differential.md](reports/2026-06-24-hec5-windowed-phase2-differential.md) — HE-C5 — windowed phase-2 is_valid differential (A6)
- [reports/2026-06-24-hed6-reject-differential-live.md](reports/2026-06-24-hed6-reject-differential-live.md) — HE-D6 reject-side differential — live result
- [reports/2026-06-24-phase2-finish-offline-oracles.md](reports/2026-06-24-phase2-finish-offline-oracles.md) — Phase-2 finish (HE-C4/C5/C6) — what was provable offline, what is the live residue
- [reports/2026-06-25-cnt-dex-handoff.md](reports/2026-06-25-cnt-dex-handoff.md) — Hand-off — CNT/DEX analytics (2026-06-25)
- [reports/2026-06-25-from-genesis-phase2-soak-preprod.md](reports/2026-06-25-from-genesis-phase2-soak-preprod.md) — From-genesis phase-2 soak — preprod (ADR-0027 / G2)
- [reports/2026-06-25-kalxas-sentry-web-security-audit.md](reports/2026-06-25-kalxas-sentry-web-security-audit.md) — Kalxas sentry web interfaces security audit
- [reports/2026-06-25-observatory-enrichment-registry.md](reports/2026-06-25-observatory-enrichment-registry.md) — Sentry observatory — tx-detail intelligence, our own script registry, deep-validator verdict quality
- [reports/2026-06-25-session-report.md](reports/2026-06-25-session-report.md) — Session report — 2026-06-25
- [reports/2026-06-25-tech-debt-sweep.md](reports/2026-06-25-tech-debt-sweep.md) — Tech-debt sweep — baseline 1896
- [reports/2026-06-26-bean-index-lsm-infra.md](reports/2026-06-26-bean-index-lsm-infra.md) — bean-index LSM Infra Module Update
- [reports/2026-06-26-preview-lsm-smoke.md](reports/2026-06-26-preview-lsm-smoke.md) — Preview bean-index LSM Smoke
- [reports/2026-06-27-kalxas-market-api-baseline.md](reports/2026-06-27-kalxas-market-api-baseline.md) — Kalxas market API public baseline - 2026-06-27
- [reports/2026-06-27-phase2-enforce-flip-hec6.md](reports/2026-06-27-phase2-enforce-flip-hec6.md) — Phase-2 block-path enforce flip (HE-C6)
- [reports/2026-06-28-dex-palm-label-deploy.md](reports/2026-06-28-dex-palm-label-deploy.md) — DEX PALM Label Fix Deploy - 2026-06-28
- [reports/2026-06-28-geniusyield-live-reference-audit.md](reports/2026-06-28-geniusyield-live-reference-audit.md) — GeniusYield live reference audit
- [reports/2026-06-28-muesliswap-amm-swap-vector.md](reports/2026-06-28-muesliswap-amm-swap-vector.md) — MuesliSwap AMM old/new pool vectors
- [reports/2026-06-28-muesliswap-live-identifier-audit.md](reports/2026-06-28-muesliswap-live-identifier-audit.md) — MuesliSwap live identifier audit
- [reports/2026-06-28-muesliswap-oneside-search.md](reports/2026-06-28-muesliswap-oneside-search.md) — MuesliSwap AMM OneSideDeposit bounded search
- [reports/2026-06-28-orderbook-fills-route-deploy.md](reports/2026-06-28-orderbook-fills-route-deploy.md) — DEX Order-Book Fills Route Fail-Soft Deploy - 2026-06-28
- [reports/2026-06-28-sentry-api-status-deploy.md](reports/2026-06-28-sentry-api-status-deploy.md) — Sentry API status route deploy evidence - 2026-06-28
- [reports/2026-06-28-sentry-api-status-metadata-deploy.md](reports/2026-06-28-sentry-api-status-metadata-deploy.md) — bean-sentry-api status metadata deploy - 2026-06-28
- [reports/2026-06-28-sentry-api-worker-boundary-deploy.md](reports/2026-06-28-sentry-api-worker-boundary-deploy.md) — Sentry API Worker boundary hardening deploy
- [reports/2026-06-28-splash-spectrum-live-family-audit.md](reports/2026-06-28-splash-spectrum-live-family-audit.md) — Splash/Spectrum live-family audit
- [reports/2026-06-28-tech-debt-sweep-2198.md](reports/2026-06-28-tech-debt-sweep-2198.md) — Tech-debt sweep — baseline 2198
- [reports/2026-06-28-tech-debt-sweep.md](reports/2026-06-28-tech-debt-sweep.md) — Tech-debt sweep — baseline 2148
- [reports/2026-06-28-vyfinance-official-source-pass.md](reports/2026-06-28-vyfinance-official-source-pass.md) — VyFinance official-source pass
- [reports/2026-06-28-wingriders-live-identifier-audit.md](reports/2026-06-28-wingriders-live-identifier-audit.md) — WingRiders live identifier audit
- [reports/2026-06-29-cip26-registry-refresh-smoke.md](reports/2026-06-29-cip26-registry-refresh-smoke.md) — CIP-26 registry refresh smoke - 2026-06-29
- [reports/2026-06-29-cnt-dex-continuation-audit-index-gate.md](reports/2026-06-29-cnt-dex-continuation-audit-index-gate.md) — CNT/DEX continuation audit and lode index gate - 2026-06-29
- [reports/2026-06-29-cnt-dex-gate-preflight.md](reports/2026-06-29-cnt-dex-gate-preflight.md) — CNT/DEX gate preflight - 2026-06-29
- [reports/2026-06-29-dex-parallel-batch-plan.md](reports/2026-06-29-dex-parallel-batch-plan.md) — DEX parallel backlog batch - 2026-06-29
- [reports/2026-06-29-koios-kalxas-parity.md](reports/2026-06-29-koios-kalxas-parity.md) — Koios ↔ Kalxas API parity — coverage gap analysis + conformance suite
- [reports/2026-06-29-muesliswap-v1-order-datum-seed.md](reports/2026-06-29-muesliswap-v1-order-datum-seed.md) — MuesliSwap V1 open-order datum seed
- [reports/2026-06-29-public-dex-cnt-recheck.md](reports/2026-06-29-public-dex-cnt-recheck.md) — Public DEX/CNT route recheck - 2026-06-29
- [reports/2026-06-29-public-dex-filtered-aggregate-regression.md](reports/2026-06-29-public-dex-filtered-aggregate-regression.md) — Public DEX filtered aggregate regression - 2026-06-29
- [reports/2026-06-29-sentry-api-220462d-filtered-volume-deploy.md](reports/2026-06-29-sentry-api-220462d-filtered-volume-deploy.md) — Sentry API filtered volume deploy - 2026-06-29
- [reports/2026-06-29-sentry-api-db6014a-deploy-volume-regression.md](reports/2026-06-29-sentry-api-db6014a-deploy-volume-regression.md) — Sentry API db6014a deploy and filtered volume regression - 2026-06-29
- [reports/2026-06-29-sentry-api-ui-replay-deploy.md](reports/2026-06-29-sentry-api-ui-replay-deploy.md) — Sentry API pending-order UI replay deploy
- [reports/2026-06-29-source-authority-recheck.md](reports/2026-06-29-source-authority-recheck.md) — DEX source-authority recheck
- [reports/2026-06-29-splash-spectrum-authority-recheck.md](reports/2026-06-29-splash-spectrum-authority-recheck.md) — Splash/Spectrum authority recheck
- [reports/2026-06-29-sundae-official-oracle.md](reports/2026-06-29-sundae-official-oracle.md) — SundaeSwap official oracle comparison
- [reports/2026-06-29-tech-debt-sweep.md](reports/2026-06-29-tech-debt-sweep.md) — 2026-06-29 Rule 7 tech-debt sweep
- [reports/2026-06-29-vyfinance-authority-recheck.md](reports/2026-06-29-vyfinance-authority-recheck.md) — VyFinance authority recheck
- [reports/2026-06-29-vyfinance-official-source-recheck.md](reports/2026-06-29-vyfinance-official-source-recheck.md) — VyFinance official-source recheck
- [reports/2026-06-29-vyfinance-provisional-fixture-seed.md](reports/2026-06-29-vyfinance-provisional-fixture-seed.md) — VyFinance provisional fixture seed
- [reports/2026-06-29-wingriders-nonswap-state-oracle.md](reports/2026-06-29-wingriders-nonswap-state-oracle.md) — WingRiders non-swap oracle comparison
- [reports/2026-06-29-wingriders-official-oracle.md](reports/2026-06-29-wingriders-official-oracle.md) — WingRiders official oracle comparison
- [reports/2026-06-29-wingriders-treasury-reward-vectors.md](reports/2026-06-29-wingriders-treasury-reward-vectors.md) — WingRiders treasury and reward vectors
- [reports/2026-06-30-next-dex-worker-batch.md](reports/2026-06-30-next-dex-worker-batch.md) — Next DEX worker batch - 2026-06-30
- [reports/2026-06-30-parallel-worker-assignments.md](reports/2026-06-30-parallel-worker-assignments.md) — Parallel worker assignments - 2026-06-30
- [reports/2026-06-30-pending-order-local-evidence.md](reports/2026-06-30-pending-order-local-evidence.md) — Pending-order local evidence bundle - 2026-06-30
- [reports/2026-06-30-post-mempool-parallel-batch.md](reports/2026-06-30-post-mempool-parallel-batch.md) — Post-mempool parallel backlog batch - 2026-06-30
- [reports/2026-06-30-post-pending-worker-batch.md](reports/2026-06-30-post-pending-worker-batch.md) — Post-pending DEX worker batch - 2026-06-30
- [reports/2026-06-30-public-dex-cnt-recheck.md](reports/2026-06-30-public-dex-cnt-recheck.md) — Public DEX/CNT route recheck
- [reports/2026-06-30-public-mempool-recheck.md](reports/2026-06-30-public-mempool-recheck.md) — Public mempool route recheck
- [reports/2026-06-30-public-recheck-wrapper-fix.md](reports/2026-06-30-public-recheck-wrapper-fix.md) — Public DEX/CNT recheck wrapper fix
- [reports/2026-06-30-source-authority-refresh.md](reports/2026-06-30-source-authority-refresh.md) — DEX source-authority refresh - 2026-06-30
- [reports/2026-06-30-tech-debt-sweep-2610.md](reports/2026-06-30-tech-debt-sweep-2610.md) — 2026-06-30 Rule 7 tech-debt sweep
- [reports/pending-order-local-20260629T181421Z/production-evidence-checklist.md](reports/pending-order-local-20260629T181421Z/production-evidence-checklist.md) — Pending-Order Production Evidence Checklist
- [reports/preview-lsm-smoke/20260625T202241Z/README.md](reports/preview-lsm-smoke/20260625T202241Z/README.md) — Preview LSM Smoke Report
- [reports/preview-lsm-smoke/20260625T202241Z/lsm-after.remote-smoke.README.md](reports/preview-lsm-smoke/20260625T202241Z/lsm-after.remote-smoke.README.md) — Preview LSM Smoke Report
- [reports/preview-lsm-smoke/20260625T202241Z/public-cutover-preflight/README.md](reports/preview-lsm-smoke/20260625T202241Z/public-cutover-preflight/README.md) — Preview Public Cutover Preflight
- [reports/preview-lsm-smoke/20260625T202241Z/remote-generation/README.md](reports/preview-lsm-smoke/20260625T202241Z/remote-generation/README.md) — Preview Remote ImmutableDB Generation
- [reports/preview-lsm-smoke/20260625T202241Z/remote-lsm-generation/README.md](reports/preview-lsm-smoke/20260625T202241Z/remote-lsm-generation/README.md) — Preview Remote LSM Generation
- [reports/preview-lsm-smoke/20260625T202241Z/todo-evidence.md](reports/preview-lsm-smoke/20260625T202241Z/todo-evidence.md) — Preview LSM Todo Evidence
- [reports/preview-lsm-smoke/20260625T202241Z/todo-finalization.md](reports/preview-lsm-smoke/20260625T202241Z/todo-finalization.md) — Preview LSM Todo Finalization
- [reports/synthetic-lsm-rollback/20260625T223518Z/README.md](reports/synthetic-lsm-rollback/20260625T223518Z/README.md) — Synthetic LSM Rollback Evidence
- [research/bean-sentry/code-review.md](research/bean-sentry/code-review.md) — Sentry stack — critical code review
- [research/bean-sentry/connection-reset-rca.md](research/bean-sentry/connection-reset-rca.md) — RCA — sentry outbound connection resets
- [research/bean-sentry/coordinator-bloom-cost.md](research/bean-sentry/coordinator-bloom-cost.md) — Coordinator known-bodies bloom — rebuild cost & scaling
- [research/bean-sentry/dry-run-validator-remaining.md](research/bean-sentry/dry-run-validator-remaining.md) — Deep dry-run validator — remaining work
- [research/bean-sentry/mainnet-peer-discovery.md](research/bean-sentry/mainnet-peer-discovery.md) — Sentry mainnet peer discovery (seed expansion + IPv6 egress)
- [research/bean-sentry/memory-oom-rca.md](research/bean-sentry/memory-oom-rca.md) — RCA — sentry occasional OOM
- [research/bean-sentry/validity-labeling.md](research/bean-sentry/validity-labeling.md) — bean-sentry validity labeling (Phase 3.4 / #64)
- [research/cbor-cddl/cbor-notes.md](research/cbor-cddl/cbor-notes.md) — CBOR — the subset we implement
- [research/cbor-cddl/cddl-sources.md](research/cbor-cddl/cddl-sources.md) — Where the CDDL lives (our conformance oracle)
- [research/cbor/non-canonical-integer-leniency.md](research/cbor/non-canonical-integer-leniency.md) — CBOR integer decode leniency — bean accepts non-canonical integers (the chain does)
- [research/consensus/REVIEW.md](research/consensus/REVIEW.md) — REVIEW — Praos chain selection (rule 11 reconciliation)
- [research/consensus/block-producer-identity.md](research/consensus/block-producer-identity.md) — Block-producer identity — how a forged block reveals (or hides) its implementation
- [research/consensus/chain-order-tiebreak.md](research/consensus/chain-order-tiebreak.md) — Praos chain-order tiebreak — slot vs height battle
- [research/consensus/chain-selection.md](research/consensus/chain-selection.md) — Praos chain selection — the exact, source-grounded order
- [research/consensus/chainsync-stall-rca.md](research/consensus/chainsync-stall-rca.md) — The recurring 150s keepalive-masked ChainSync stall (#136)
- [research/consensus/event-driven-forge-veto.md](research/consensus/event-driven-forge-veto.md) — Event-driven forge — wall-clock veto + bounded late-spin
- [research/consensus/forge-fragility-rca.md](research/consensus/forge-fragility-rca.md) — Why bean keeps losing blocks (forge + peer fragility)
- [research/consensus/forge-missed-slots.md](research/consensus/forge-missed-slots.md) — Silently missed leader slots — the #101 adopt-before-forge regression (#104)
- [research/consensus/forge-on-fork-stall.md](research/consensus/forge-on-fork-stall.md) — Forge-on-fork orphans + deep reorgs — the fetch-under-lock stall (#125)
- [research/consensus/g1-nonce-soak-2026-06-15.md](research/consensus/g1-nonce-soak-2026-06-15.md) — G1/G3 soak result — header validation across the epoch boundary (2026-06-15)
- [research/consensus/g1c-rewards-block-count-seed.md](research/consensus/g1c-rewards-block-count-seed.md) — G1c-rewards-live — the σ-drift root cause: bootstrap discards `nesBcur` (2026-06-16)
- [research/consensus/header-and-forge.md](research/consensus/header-and-forge.md) — Praos header: forge & validation (M3.5)
- [research/consensus/leadership-settled-frontier.md](research/consensus/leadership-settled-frontier.md) — Multi-peer follow wedge: leadership false-reject + the σ-settled frontier (#149)
- [research/consensus/restart-refold-fork.md](research/consensus/restart-refold-fork.md) — Restart "stuck on a fork": TWO distinct hazards (stale ChainDb vs #37 nonce-resumption)
- [research/consensus/sigma-drift-saga.md](research/consensus/sigma-drift-saga.md) — The leadership-drift saga — one symptom, several distinct root causes
- [research/crypto/ecdsa-verify-zero-sig-rca.md](research/crypto/ecdsa-verify-zero-sig-rca.md) — RCA — `verifyEcdsaSecp256k1Signature` false-rejects an in-range non-verifying signature
- [research/crypto/hashing-signing.md](research/crypto/hashing-signing.md) — Hashing & signing (pure-JVM via BouncyCastle)
- [research/crypto/praos-nonce.md](research/crypto/praos-nonce.md) — Praos nonce evolution + snapshot headerState (source-verified)
- [research/crypto/vrf-kes.md](research/crypto/vrf-kes.md) — VRF & KES (rule 10 reference trail)
- [research/deployment/single-board-computer.md](research/deployment/single-board-computer.md) — Single-board-computer (Raspberry Pi / RockPi) feasibility
- [research/devnet/conway-devnet-and-crosscheck.md](research/devnet/conway-devnet-and-crosscheck.md) — Conway devnet & the M3 interop cross-check
- [research/dex/differential-harness.md](research/dex/differential-harness.md) — DEX decoder — golden vectors & differential oracle
- [research/dex/geniusyield.md](research/dex/geniusyield.md) — GeniusYield - decoder research checklist
- [research/dex/llm-protocol-discovery.md](research/dex/llm-protocol-discovery.md) — LLM-assisted DEX and protocol discovery
- [research/dex/minswap.md](research/dex/minswap.md) — Minswap — on-chain identifiers & datum schemas (mainnet)
- [research/dex/muesliswap.md](research/dex/muesliswap.md) — MuesliSwap - decoder research checklist
- [research/dex/oracle-fixtures/README.md](research/dex/oracle-fixtures/README.md) — DEX Oracle Fixture Format
- [research/dex/splash-spectrum.md](research/dex/splash-spectrum.md) — Splash/Spectrum - decoder research checklist
- [research/dex/sundaeswap.md](research/dex/sundaeswap.md) — SundaeSwap V3 - on-chain identifiers and active DEX decoder gaps
- [research/dex/taptools-plus-kalxas-comparison.md](research/dex/taptools-plus-kalxas-comparison.md) — TapTools-plus vs Kalxas capability comparison
- [research/dex/vyfinance.md](research/dex/vyfinance.md) — VyFinance - decoder research checklist
- [research/dex/wingriders.md](research/dex/wingriders.md) — WingRiders - decoder research checklist
- [research/dijkstra/block-body-formats.md](research/dijkstra/block-body-formats.md) — Dijkstra block-body — two wire formats, two body hashes
- [research/fuzzing/README.md](research/fuzzing/README.md) — Transaction fuzzing — hardening N2C/N2N tx admission
- [research/fuzzing/conway-tx-surface.md](research/fuzzing/conway-tx-surface.md) — Conway transaction construction surface — the fuzzer mutation catalog
- [research/fuzzing/uplc-attack-surface.md](research/fuzzing/uplc-attack-surface.md) — UPLC engine attack surface — DoS / robustness hardening + fuzzer
- [research/genesis-sync/README.md](research/genesis-sync/README.md) — Genesis sync — what it would take, and what it buys
- [research/genesis-sync/disconnect-rca.md](research/genesis-sync/disconnect-rca.md) — RCA — from-genesis disconnect churn
- [research/genesis-sync/index-build-performance.md](research/genesis-sync/index-build-performance.md) — From-genesis off-heap index — build performance & time estimates
- [research/genesis-sync/sync-and-fold-paths.md](research/genesis-sync/sync-and-fold-paths.md) — From-genesis: sync paths and fold paths
- [research/indexer/adapter-dsl.md](research/indexer/adapter-dsl.md) — DEX/NFT adapters — can they be data-driven?
- [research/indexer/bean-index.md](research/indexer/bean-index.md) — bean-index — research grounding
- [research/indexer/ogmios-conformance.md](research/indexer/ogmios-conformance.md) — Ogmios endpoint conformance review
- [research/ledger/genesis-replay-snapshot-crosscheck.md](research/ledger/genesis-replay-snapshot-crosscheck.md) — Genesis replay vs cardano-node ledger snapshot (UTxO domain cross-check)
- [research/ledger/poolrelays-followed-certs.md](research/ledger/poolrelays-followed-certs.md) — `poolRelays` stale: not updated from followed pool re-registration certs (#38)
- [research/ledger/reward-decentralization.md](research/ledger/reward-decentralization.md) — The decentralization parameter in the epoch reward η
- [research/ledger/rewards.md](research/ledger/rewards.md) — Conway epoch rewards (verified bit-exact)
- [research/ledger/sigma-undercount-158-rca.md](research/ledger/sigma-undercount-158-rca.md) — The σ under-count that false-rejects marginal canonical blocks (#158)
- [research/ledger/snapshot-format.md](research/ledger/snapshot-format.md) — Conway ledger snapshot — format, acquisition, decode (M2)
- [research/ledger/vanrossem-soak-result.md](research/ledger/vanrossem-soak-result.md) — van Rossem cross-fork soak — RESULT (2026-06-12): PASSED
- [research/mithril/native-mithril-support.md](research/mithril/native-mithril-support.md) — Native Mithril support for cardano-bean — research
- [research/mithril/stm-verification.md](research/mithril/stm-verification.md) — Mithril STM certificate verification — spec for Tier 2
- [research/networking/diffusion-reach-and-peer-selection.md](research/networking/diffusion-reach-and-peer-selection.md) — Diffusion reach — what peer-selection favours, and where bean stands
- [research/networking/light-relay-design.md](research/networking/light-relay-design.md) — Light fan-out relay for a NAT'd producer — design spec
- [research/ouroboros-network/REVIEW.md](research/ouroboros-network/REVIEW.md) — Review — Ouroboros network research (rule 11)
- [research/ouroboros-network/block-diffusion-and-pull-trigger.md](research/ouroboros-network/block-diffusion-and-pull-trigger.md) — Block diffusion: how a forged block reaches the network, and what *exactly* triggers a pull
- [research/ouroboros-network/handshake.md](research/ouroboros-network/handshake.md) — Handshake (N2N, mini-protocol 0)
- [research/ouroboros-network/localtxsubmission-reject-reason.md](research/ouroboros-network/localtxsubmission-reject-reason.md) — LocalTxSubmission: reject-reason encoding + a UTxO-view mismatch (#42)
- [research/ouroboros-network/mini-protocols.md](research/ouroboros-network/mini-protocols.md) — Mini-protocols (N2N)
- [research/ouroboros-network/mux-wire-format.md](research/ouroboros-network/mux-wire-format.md) — Mux wire format (SDU framing)
- [research/ouroboros-network/network-resilience-and-hardening.md](research/ouroboros-network/network-resilience-and-hardening.md) — Network resilience, adversarial tests & the P2P gap
- [research/ouroboros-network/node-to-client.md](research/ouroboros-network/node-to-client.md) — Node-to-client (N2C)
- [research/ouroboros-network/peer-selection-governor.md](research/ouroboros-network/peer-selection-governor.md) — Peer-selection governor + ledger peers (P2P slices 2–3)
- [research/ouroboros-network/peer-sharing.md](research/ouroboros-network/peer-sharing.md) — PeerSharing mini-protocol (N2N id 10)
- [research/ouroboros-network/spec-digest.md](research/ouroboros-network/spec-digest.md) — Ouroboros network — spec digest
- [research/ouroboros-network/tx-submission2.md](research/ouroboros-network/tx-submission2.md) — TxSubmission2 (N2N mini-protocol 4) — implementation digest
- [research/performance/baselines/README.md](research/performance/baselines/README.md) — Replay-benchmark baselines
- [research/performance/catchup-oom-rca.md](research/performance/catchup-oom-rca.md) — Catch-up OOM + fastForward walk-storm — RCA, fix, recovery (#174)
- [research/performance/cek-tuning-corpus.md](research/performance/cek-tuning-corpus.md) — Idea — real-world CEK tuning corpus + measurement harness
- [research/performance/chain-sync-and-block-adoption.md](research/performance/chain-sync-and-block-adoption.md) — Chain sync & block adoption — where the time goes, and how to get it back
- [research/performance/ed25519-batch-experiment/README.md](research/performance/ed25519-batch-experiment/README.md) — Ed25519 batch-verify experiment (curve25519-dalek)
- [research/performance/ed25519-batch.md](research/performance/ed25519-batch.md) — Ed25519 batch verification — settled-history replay only
- [research/performance/forge-adopt-latency.md](research/performance/forge-adopt-latency.md) — Forge → adopt latency — cutting a stake pool's block from ~123 ms to ~7 ms, and killing the orphan→wedge cascade
- [research/performance/forge-path.md](research/performance/forge-path.md) — Forge path: timing, block diffusion, and the mempool
- [research/performance/from-genesis-network-sync.md](research/performance/from-genesis-network-sync.md) — From-genesis network sync — turbo-over-P2P levers, results, and safety
- [research/performance/from-genesis-sync-timing.md](research/performance/from-genesis-sync-timing.md) — From-genesis sync + bean-index fold — hard timing (Preview & mainnet)
- [research/performance/from-genesis-tail-wedge-rca.md](research/performance/from-genesis-tail-wedge-rca.md) — RCA — from-genesis sync tail-wedge
- [research/performance/genesis-sync-profile.md](research/performance/genesis-sync-profile.md) — From-genesis validating sync — full-mainnet result, profile, and speed levers
- [research/performance/iog-perf-frameworks.md](research/performance/iog-perf-frameworks.md) — IOG node performance & diffusion testing frameworks — inventory
- [research/performance/peer-scaling-sweep.md](research/performance/peer-scaling-sweep.md) — Peer-scaling sweep — does adding BlockFetch peers raise from-genesis download speed?
- [research/plutus/builtin-flat-tags.md](research/plutus/builtin-flat-tags.md) — Builtin flat tags — the bug that real on-chain scripts caught (2026-06-12)
- [research/plutus/choosedata-bignum-misclassify.md](research/plutus/choosedata-bignum-misclassify.md) — RCA — V3 SPEND `unConstrData (tag 2)` is a `chooseData` bignum misclassification (NOT a ScriptContext bug)
- [research/plutus/cost-model-param-order.md](research/plutus/cost-model-param-order.md) — On-chain `cost_models` flat list ↔ named cost-model params
- [research/plutus/cost-model.md](research/plutus/cost-model.md) — Plutus UPLC cost model (execution budget)
- [research/plutus/historical-costmodel-sources.md](research/plutus/historical-costmodel-sources.md) — Authoritative non-koios sources for the 7 historical pre-vanRossem cost models
- [research/plutus/onchain-differential.md](research/plutus/onchain-differential.md) — On-chain script differential (real Plutus validators)
- [research/plutus/oracle-divergences.md](research/plutus/oracle-divergences.md) — Oracle divergences — bean vs PluC vs canonical Haskell `uplc`
- [research/plutus/phase-2.md](research/plutus/phase-2.md) — Plutus phase-2 (M5) — research scaffold
- [research/plutus/phase2-live-differential.md](research/plutus/phase2-live-differential.md) — Phase-2 live differential — first measurement (2026-06-14)
- [research/plutus/preconway-v1v2-budget-no-evaluator-drift.md](research/plutus/preconway-v1v2-budget-no-evaluator-drift.md) — Pre-Conway V1/V2 phase-2 budget over-count — RESOLVED (the `txInfoValidRange` upper-bound closure)
- [research/plutus/preconway-v1v2-budget-overcount.md](research/plutus/preconway-v1v2-budget-overcount.md) — Pre-Conway V1/V2 phase-2 budget over-count — RCA (SUPERSEDED)
- [research/plutus/scriptcontext-encoding.md](research/plutus/scriptcontext-encoding.md) — ScriptContext encoding — byte-exact reference (V1 / V2 / V3)
- [research/plutus/unconstrdata-word64-tag.md](research/plutus/unconstrdata-word64-tag.md) — RCA — phase-2 "Encountered error term" = `unConstrData` truncates a `Constr 2^64-1` index to `-1`
- [research/plutus/uplc-evaluator-resilience.md](research/plutus/uplc-evaluator-resilience.md) — UPLC/CEK evaluator — attack surface, resource runaway & test hardening
- [research/plutus/vanrossum-uplc.md](research/plutus/vanrossum-uplc.md) — VanRossum (PV11) — UPLC deliverables (source-verified)
- [research/pooltool/tip-notification.md](research/pooltool/tip-notification.md) — Native pooltool.io tip notification for cardano-bean — research
- [research/reference-nodes/amaru-rust.md](research/reference-nodes/amaru-rust.md) — Amaru (Rust, PRAGMA) — the snapshot-bootstrap model
- [research/reference-nodes/cardano-node-haskell.md](research/reference-nodes/cardano-node-haskell.md) — cardano-node (Haskell) — the canonical node
- [research/reference-nodes/client-diversity-and-ai-engineering.md](research/reference-nodes/client-diversity-and-ai-engineering.md) — Cardano client diversity & AI-assisted node engineering
- [research/reference-nodes/comparison.md](research/reference-nodes/comparison.md) — Reference node comparison
- [research/reference-nodes/dingo-gouroboros-go.md](research/reference-nodes/dingo-gouroboros-go.md) — Dingo / gouroboros (Go, Blink Labs)
- [research/specs/REVIEW.md](research/specs/REVIEW.md) — Review — external specs research (rule 11)
- [research/specs/cardano-blueprint.md](research/specs/cardano-blueprint.md) — Cardano Blueprint — spec digest
- [research/storage/chaindb-and-relay.md](research/storage/chaindb-and-relay.md) — ChainDB + relay (M2.7)
- [research/storage/lsm-utxo-live-verification.md](research/storage/lsm-utxo-live-verification.md) — Off-heap LSM UTxO — live verification (2026-06-23)
- [research/storage/utxo-offloading.md](research/storage/utxo-offloading.md) — UTxO offloading across Cardano nodes — why LSM, and what it means for bean
- [research/test-fixtures/SOURCES.md](research/test-fixtures/SOURCES.md) — SOURCES.md — Test Fixture Provenance
- [research/test-fixtures/adversarial-contracts.md](research/test-fixtures/adversarial-contracts.md) — Adversarial smart-contract corpus (phase-2)
- [research/test-fixtures/cross-client-test-inventory.md](research/test-fixtures/cross-client-test-inventory.md) — Cross-client test/golden/conformance inventory — what bean can port
- [research/test-fixtures/fixture-sources.md](research/test-fixtures/fixture-sources.md) — Reusable test fixtures — port, don't reinvent
- [research/tooling/java-hardening-toolchain.md](research/tooling/java-hardening-toolchain.md) — Java code-hardening toolchain — the ASan/UBSan analogues, and what to deploy
- [research/wallet/bean-wallet.md](research/wallet/bean-wallet.md) — Native bean-wallet — Java HD wallet for cardano-bean
- [review/2026-06-08_1_full-codebase-review.md](review/2026-06-08_1_full-codebase-review.md) — Full codebase review — cardano-bean (M3.5 state)
- [review/2026-06-09_2_full-codebase-review.md](review/2026-06-09_2_full-codebase-review.md) — Full codebase review — cardano-bean (M4.x state, follow-up)
- [review/2026-06-16_tech-debt-sweep-5.md](review/2026-06-16_tech-debt-sweep-5.md) — Tech-debt sweep #5 (2026-06-16)
- [roadmap.md](roadmap.md) — Roadmap — cardano-bean
- [runbooks/bean-sentry-central-deploy.md](runbooks/bean-sentry-central-deploy.md) — bean-sentry central box deployment
- [runbooks/bean-sentry-indexer-box.md](runbooks/bean-sentry-indexer-box.md) — bean-sentry indexer box (Box B)
- [runbooks/connect-to-preview.md](runbooks/connect-to-preview.md) — Runbook — connect to Preview
- [runbooks/enforcement-flips.md](runbooks/enforcement-flips.md) — Enforce-flip runbook
- [runbooks/fork-choice-differential.md](runbooks/fork-choice-differential.md) — Fork-choice differential (Stage F2)
- [runbooks/genesis-sync-fixtures.md](runbooks/genesis-sync-fixtures.md) — Genesis-sync fixtures (M8.0d) — how the gate artifacts are produced
- [runbooks/lsm-utxo-soak.md](runbooks/lsm-utxo-soak.md) — Runbook — off-heap UTxO (`--lsm-utxo`) byte-exact + footprint soak
- [runbooks/m6-soak-crosscheck.md](runbooks/m6-soak-crosscheck.md) — Runbook — M6 zero-divergence soak (`make soak`)
- [runbooks/observatory-streaming-deploy.md](runbooks/observatory-streaming-deploy.md) — Observatory streaming deploy
- [runbooks/perf-diff-parity.md](runbooks/perf-diff-parity.md) — Runbook — block-propagation parity (bean vs cardano-node + locli)
- [runbooks/phase2-divergence-forensics.md](runbooks/phase2-divergence-forensics.md) — Runbook — diagnosing a phase-2 (Plutus) divergence
- [runbooks/preprod-vanrossem-fork-soak.md](runbooks/preprod-vanrossem-fork-soak.md) — Runbook — cross-fork soak: bean through the van Rossem (PV10→11) hard fork on PreProd
- [runbooks/preview-lsm-rollback-driver.md](runbooks/preview-lsm-rollback-driver.md) — Preview LSM rollback driver
- [runbooks/preview-pool-registry.md](runbooks/preview-pool-registry.md) — Preview pool & wallet registry
- [runbooks/preview-spo-production.md](runbooks/preview-spo-production.md) — Runbook — register a Preview stake pool → hand off to the forge
- [runbooks/sbc-deployment.md](runbooks/sbc-deployment.md) — Runbook — deploy bean to a single-board computer (Raspberry Pi / RockPi)
- [runbooks/sentry-mempool-feed.md](runbooks/sentry-mempool-feed.md) — Feed the bean-sentry mempool
- [runbooks/staking-crosscheck.md](runbooks/staking-crosscheck.md) — N2C staking-query byte-exact cross-check (I6)
- [runbooks/sundae-v3-backfill.md](runbooks/sundae-v3-backfill.md) — SundaeSwap V3 DEX backfill
- [runbooks/tech-debt-ritual.md](runbooks/tech-debt-ritual.md) — Runbook — the 50-commit tech-debt ritual (rule 7)
- [session-report/2026-06-22-from-genesis-turbo-sync.md](session-report/2026-06-22-from-genesis-turbo-sync.md) — Session report — from-genesis turbo sync (2026-06-20 → 06-22)
- [session-report/2026-06-23-ledger-relay-harvest-and-disconnect-rca.md](session-report/2026-06-23-ledger-relay-harvest-and-disconnect-rca.md) — Session report — ledger-relay harvest + disconnect RCA (2026-06-22 → 06-23)

<!-- INDEX:END -->
