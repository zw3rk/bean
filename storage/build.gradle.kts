plugins {
    id("cardano-bean.java-conventions")
}

// On-disk storage. For M1 a minimal append-only VolatileDb for raw blocks; the
// full mmap/FFM ImmutableDB + LedgerDB land in M2. See lode/research/.
