/*
 * Copyright 2026 zw3rk pte. ltd.
 * Copyright 2026 Moritz Angermann <moritz@zw3rk.com>
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

plugins {
    id("cardano-bean.java-conventions")
    id("cardano-bean.local-publication")
    // S3 (fold-l0): the S1 LiveLedger contract kit moves to the testFixtures source set so the
    // node-app TrackerLiveLedger runs the same kit. Test-scope only (the N2 note below records
    // why the variants stay visible in the local staging metadata).
    `java-test-fixtures`
}

// S3 N2 (accepted, not skipped): the `java` component's module metadata lists the
// testFixtures variants (verified in consensus/build/publications/bean/module.json), because
// Gradle 9.4.1's MavenPublication has no variant-skip API (`withVariantsFromConfiguration`
// is gone — confirmed against the 9.4.1 API jar). This is harmless: the variants resolve
// only on an explicit testFixtures() request, the POM carries no testkit edge (testFixtures
// dependencies never map to a Maven scope), project dependencies resolve the configurations
// directly, and CUT-04 staging is a disposable local repository. Revisit if a skip API
// returns or a downstream consumer trips on the variants.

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
    // X6 (fold-l0): LedgerHandle appears in the public signatures of consensus.ledger (LedgerView,
    // BranchOverlay), and MultiForkUtxoSink (consensus.utxo) exposes storage types too.
    api(project(":storage"))
    implementation(project(":network-protocols"))
    testImplementation(project(":testkit"))
    // The contract kit's own deps (JUnit comes via testkit's api pin).
    testFixturesImplementation(project(":testkit"))
}
