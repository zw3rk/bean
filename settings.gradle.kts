rootProject.name = "cardano-bean"

// Modules are added as each milestone reaches them (keeps the build minimal).
// M1 (talk & follow): the CBOR codec, the mux, the mini-protocols, test support.
include(
    "bean-platform",
    "cbor",
    "crypto",
    // Shared trust-boundary utility libraries (G2): outbound-HTTP SSRF policy, atomic file
    // writes, versioned-artifact reads, and a constrained streaming JSON parser. A pure-JDK
    // leaf — depends on NO other bean module — so any module may adopt it downward. See
    // lode/handoff/2026-07-15-remediation-implementation-handoff.md §G2.
    "bean-commons",
    // Kalxas-owned immutable Cardano value identifiers. A pure-JDK leaf: owner adapters convert
    // provider DTOs here rather than exposing the zw3rk ledger's private value model.
    "kalxas-chain-model",
    // Kalxas-owned repository-boundary adapter from the owner-neutral ledger projection DTOs into
    // kalxas-chain-model. It never consumes the zw3rk ledger's private AssetId/MultiAsset types.
    "kalxas-chain-adapter",
    "crypto-ffi-sodium",
    "network-mux",
    "network-protocols",
    "node-diffusion",
    "relay-runtime",
    "relay-app",
    "ledger-byron",
    "ledger-conway",
    // Dijkstra-era transaction codec + (later) phase-1 validator. Depends downward on ledger-conway
    // (body keys 0-22 are identical; reuse, do not copy). See lode/plan/ledger-dijkstra-plan.md.
    "ledger-dijkstra",
    "consensus",
    "storage",
    "node-observability-api",
    "node-diagnostics",
    "node-ops-tools",
    "node-app",
    "testkit",
    "bean-wallet",
    "dex-pending",
    "plutus-uplc",
    "benchmark",
    "node-ops-perf",
    "node-ops-forge",
    // Standalone history/analytics indexer (ADR-0011): tiered, rollback-aware, native-asset aware.
    // Optional leaf consumer — the node never depends on it.
    "bean-index",
    // Adversarial transaction fuzzer: blasts the N2C/N2N tx-admission paths to prove a strict
    // mempool never admits a fundamentally invalid tx and the node never misbehaves. Leaf module.
    "tx-fuzzer",
    // bean-sentry — a lightweight, non-validating N2N network-capture agent (mempool diffusion /
    // block propagation / fork intelligence). Edge-only modules: event model, local spool, the
    // capture protocol layer, and the executable agent. See lode/plan/bean-sentry-design.md.
    // The four-type, pure-JDK sentry contract/domain leaf: injected body retrieval plus passive
    // fork-DAG values/logic shared by enricher, forktracker, and validator (ADR-0041 / PKG-15).
    "sentry-domain",
    "sentry-event",
    "sentry-spool",
    "sentry-protocol",
    "sentry-agent",
    // bean-sentry-ingest: the central collector — receives batched observations from edge agents,
    // dedupes, and writes raw CBOR + decoded metadata to pluggable sinks. Runs on the central box.
    "sentry-ingest",
    // bean-sentry-enricher: the central structural decoder — reads the ingest's captured raw block
    // and tx CBOR (via the ledger codec the lightweight edge does not link) and emits tx-ids per
    // block + each tx's real Cardano txid. The enrichment the edge deferred (§2/§11.4).
    "sentry-enricher",
    // bean-sentry-forktracker: replays the ingest's event feed into a block DAG to surface competing
    // tips / chain splits and observed rollbacks — one of the four core intelligence goals (§9/§11.6).
    "sentry-forktracker",
    // bean-sentry-coordinator: the JDK body-dedup + write broker (the CF Worker's portable twin) —
    // serves the bloom + claim contract over a local body store (R2-sink-swappable). See
    // lode/plan/bean-sentry-coordinator.md §3.
    "sentry-coordinator",
    // bean-sentry-validator: the DEEP dry-run validator (ADR-0023). Judges captured txs with the
    // full Conway rules against a real, live UTxO + protocol params (Mithril snapshot bootstrap,
    // evolved by the winning chain). Quarantined: a read-only ledger view, never the live node.
    "sentry-validator",
)
