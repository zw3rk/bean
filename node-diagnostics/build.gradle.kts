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
    implementation(project(":cbor"))
    implementation(project(":crypto"))
    implementation(project(":crypto-ffi-sodium"))
    implementation(project(":ledger-byron"))
    implementation(project(":ledger-conway"))
    implementation(project(":consensus"))
    implementation(project(":network-protocols"))
    implementation(project(":plutus-uplc"))
    implementation(project(":storage"))

    testImplementation(project(":testkit"))
}

tasks.test {
    // Mithril certificate verification exercises blst through crypto-ffi-sodium.
    jvmArgs("--enable-native-access=ALL-UNNAMED")
}
