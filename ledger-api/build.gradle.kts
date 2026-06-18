plugins {
    id("cardano-bean.java-conventions")
}

// A placeholder for the forthcoming era-abstraction seam (ADR-0012/0018). It currently holds only
// the BootstrapMode vocabulary; the EraCodec / LedgerRules facades — and the per-era dependency
// edges (ledger-byron … ledger-conway implementing them, the node consuming them) — land with the
// genesis-sync stages (lode/plan/sync-from-genesis.md). A pure, native-free leaf; NOTHING depends
// on it yet, so it is not yet the load-bearing seam its name suggests.
