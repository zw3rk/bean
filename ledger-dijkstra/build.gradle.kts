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

import com.zw3rk.bean.build.registerCborDatasetTest

plugins {
    id("cardano-bean.java-conventions")
    id("cardano-bean.local-publication")
}

dependencies {
    // Dijkstra transaction decoding (phase-1). Reuses Conway byte-exact: the body keys 0-22 are
    // identical, so the shared decode (ConwayTx/Transaction) is depended on, not copied.
    api(project(":cbor"))
    api(project(":ledger-conway"))
    implementation(project(":crypto"))
    // M5: Plutus phase-2 (Plutus V4 decode/skip is a later increment; the dependency mirrors
    // ledger-conway so the validator increment can reuse the UPLC CEK machine without a build change).
    implementation(project(":plutus-uplc"))
    // Shared test support (CddlSupport, fixtures).
    testImplementation(project(":testkit"))
}

// CBOR dataset conformance (tag `cbor-dataset`): a separate task, excluded from `test`.
registerCborDatasetTest()

// The CBOR dataset mappings reach the header and block decoders the follower uses.
dependencies {
    testImplementation(project(":network-protocols"))
    testImplementation(project(":consensus"))
}
