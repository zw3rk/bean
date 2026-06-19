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
    // Adversarial transaction fuzzer: blasts the N2C/N2N tx-admission paths to prove a strict
    // mempool never admits a fundamentally invalid tx and the node never misbehaves. Leaf module.
    "tx-fuzzer",
)
