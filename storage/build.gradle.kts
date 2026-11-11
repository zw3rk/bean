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
}

dependencies {
    // storage is a clean leaf: it depends on no ledger module (ADR-0010). The off-heap UTxO store
    // (RawUtxoStore) is byte-oriented and ledger-type-free; the old MmappedUtxo that needed
    // ledger-conway has been retired (STOR-9).
    testImplementation(project(":testkit"))
}

// storage maps UTxO index/data files off-heap via the Foreign Function & Memory API
// (RawUtxoStore). FFM mapping is a restricted method; grant native access on the test/exec JVMs
// (ADR-0010 anticipated this — storage is the second native-access module after crypto-ffi-sodium).
tasks.withType<Test>().configureEach {
    jvmArgs("--enable-native-access=ALL-UNNAMED")
    // EbTxStore keeps 10 GiB free by default (a producer's launch guard is 8 GB); tests must not
    // depend on the build host's free disk. The guard's own tests set it explicitly.
    systemProperty("cardano.bean.ebTxs.compactMinFreeBytes", "0")
}
