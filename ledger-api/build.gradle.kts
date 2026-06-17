plugins {
    id("cardano-bean.java-conventions")
}

// The era-abstraction seam (ADR-0012/0018): shared vocabulary + interfaces that the per-era ledger
// modules (ledger-byron, ledger-shelley, …, ledger-conway) and the node implement — bootstrap modes
// now; the EraCodec / LedgerRules facades as the genesis-sync stages land
// (lode/plan/sync-from-genesis.md). A pure, native-free leaf; everything era-shaped depends on it.
