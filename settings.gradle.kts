rootProject.name = "cardano-bean"

// Modules are added as each milestone reaches them (keeps the build minimal).
// M1 (talk & follow): the CBOR codec, the mux, the mini-protocols, test support.
include(
    "cbor",
    "crypto",
    "crypto-ffi-sodium",
    "network-mux",
    "network-protocols",
    "ledger-api",
    "ledger-byron",
    "ledger-conway",
    "consensus",
    "storage",
    "node-app",
    "testkit",
    "bean-wallet",
    "plutus-uplc",
    "benchmark",
    // Standalone history/analytics indexer (ADR-0011): tiered, rollback-aware, native-asset aware.
    // Optional leaf consumer — the node never depends on it.
    "bean-index",
    // Adversarial transaction fuzzer: blasts the N2C/N2N tx-admission paths to prove a strict
    // mempool never admits a fundamentally invalid tx and the node never misbehaves. Leaf module.
    "tx-fuzzer",
    // bean-sentry — a lightweight, non-validating N2N network-capture agent (mempool diffusion /
    // block propagation / fork intelligence). Edge-only modules: event model, local spool, the
    // capture protocol layer, and the executable agent. See lode/plan/bean-sentry-design.md.
    "sentry-event",
    "sentry-spool",
    "sentry-protocol",
    "sentry-agent",
)
