plugins {
    id("cardano-bean.java-conventions")
}

// Kalxas-owned, pure-JDK immutable Cardano value identifiers. This leaf deliberately has no
// dependency on the zw3rk ledger implementation; owner adapters convert at repository boundaries.
