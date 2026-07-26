plugins {
    id("cardano-bean.java-conventions")
}

// PKG-15's exact four-type, pure-JDK leaf. Keep this dependency-free: applications share only the
// injected body-fetch port/JDK adapter and passive fork-DAG domain, never each other's lifecycle.
