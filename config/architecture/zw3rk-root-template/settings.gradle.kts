rootProject.name = "cardano-bean"

// Exact CUT-05B owner inventory. Inclusion is unconditional; the root is not yet materialized.
include("bean-platform", "benchmark", "cbor", "consensus", "crypto", "crypto-ffi-sodium", "ledger-byron", "ledger-conway", "ledger-dijkstra", "network-mux", "network-protocols", "node-app", "node-diagnostics", "node-diffusion", "node-observability-api", "plutus-uplc", "storage", "testkit")
