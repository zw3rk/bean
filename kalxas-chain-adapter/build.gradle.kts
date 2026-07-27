plugins {
    id("cardano-bean.java-conventions")
    `java-library`
}

// Kalxas owns this repository-boundary conversion. Its public API accepts only the zw3rk ledger's
// owner-neutral projection DTOs and returns only Kalxas-owned chain values.
dependencies {
    api(project(":kalxas-chain-model"))
    api(project(":ledger-conway"))
}
