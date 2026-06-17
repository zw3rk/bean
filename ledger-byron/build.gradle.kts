plugins {
    id("cardano-bean.java-conventions")
}

// The Byron era — a separate (block, ledger, consensus) stack behind the HFC, per ADR-0013/0018
// and the genesis-sync plan (lode/plan/sync-from-genesis.md, M8.8). Starts as a leaf holding the
// Byron-specific encodings (Base58, and later the Blake2b224(SHA3-256) address codec); it will grow
// to depend on cbor/crypto/ledger-api as the OBFT consensus + UTxO rules land. Native-free.
