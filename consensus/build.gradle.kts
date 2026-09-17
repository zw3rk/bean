plugins {
    id("cardano-bean.java-conventions")
    id("cardano-bean.local-publication")
}

dependencies {
    api(project(":ledger-conway"))
    implementation(project(":crypto"))
    // ADR-0008/T9: consensus compiles against the pure-JVM crypto seams (Vrf, BlsVote, Ed25519),
    // never against the native binding — so this edge is runtime-only. The libsodium/blst backends
    // are discovered through java.util.ServiceLoader at first use (or installed explicitly by the
    // composition root), which is what lets a VRF-dependent path be driven by a fake backend with
    // no native library present (VrfSeamWithoutNativeLibraryTest).
    runtimeOnly(project(":crypto-ffi-sodium"))
    // LeiosVoteBlsTest asserts bean's vote scheme against the raw Bls12381 primitives, so the
    // TEST sources — and only they — still name the native module.
    testImplementation(project(":crypto-ffi-sodium"))
    implementation(project(":storage"))
    implementation(project(":network-protocols"))
    testImplementation(project(":testkit"))
}
