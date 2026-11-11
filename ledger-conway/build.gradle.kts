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

import com.zw3rk.bean.build.forwardSystemProperties
import com.zw3rk.bean.build.registerCborDatasetTest
import com.zw3rk.bean.build.registerNdcTest

plugins {
    id("cardano-bean.java-conventions")
    id("cardano-bean.local-publication")
}

dependencies {
    // Conway transaction/witness decoding + (M2) phase-1 validation rules.
    api(project(":cbor"))
    implementation(project(":crypto"))
    // M5: Plutus phase-2 script evaluation (UPLC CEK machine)
    implementation(project(":plutus-uplc"))
    // Independent equivalence/replay oracle for the ledger-owned Byron genesis seed. The production
    // modules are same-layer siblings and must remain independent.
    testImplementation(project(":ledger-byron"))
    // Shared test support, incl. CddlSupport (CDDL conformance gate for the ledger wire format).
    testImplementation(project(":testkit"))
    // A-ERA: the accounting provider's protocol-major table is checked against the canonical era
    // registry (network-protocols Era) for every major. Test scope only; production stays
    // independent of network protocols (LedgerConwayDependencyBoundaryTest).
    testImplementation(project(":network-protocols"))
    // Existing block-vector integration harnesses decode network BlockView values. Keep that
    // dependency test-only; ledger production remains independent of network protocols.
    "integrationTestImplementation"(project(":network-protocols"))
}

// Forward the snapshot-fixture overrides from the Gradle JVM to the test JVM. Without this the
// -D form documented by SnapshotFixtures silently does nothing through Gradle — only the
// BEAN_SNAPSHOT_DIR environment variable would reach the suites — so the first-listed mechanism
// would be a documented lie. Same forwarding pattern plutus-uplc uses for its corpus overrides.
tasks.named<Test>("integrationTest") {
    forwardSystemProperties(
        "bean.snapshot.dir",
        "snapshot.state",
        "snapshot.utxo",
        "snapshot.rawutxo",
        "snapshot.dir",
    )
}

// CBOR dataset conformance (tag `cbor-dataset`): a separate task, excluded from `test`.
registerCborDatasetTest()

// Node-diversity-conformance reports (tags `ndc-cbor`, `ndc-ledger`; conformance/ndc/README.md):
// separate tasks `ndcCborReport` and `ndcLedgerReport`, excluded from `test`.
registerNdcTest("cbor")
registerNdcTest("ledger")
