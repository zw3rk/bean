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
)
