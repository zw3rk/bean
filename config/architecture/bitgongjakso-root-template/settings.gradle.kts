rootProject.name = "bitgongjakso-cardano-operations"

// These are the only current whole-project Bitgongjakso roots. Their project dependencies are not
// yet converted to immutable zw3rk coordinates, so this provisional template is not build-ready.
include("bean-wallet", "tx-fuzzer")

// LEAN-01 and LEAN-05 must add accepted relay/tool module names only after their seams and source
// extractions land. Conditional modules are never guessed or conditionally auto-included here.
