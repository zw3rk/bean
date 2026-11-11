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
    // Typed mini-protocol state machines + CBOR codecs, driven over the mux.
    // Both are part of this module's API (protocol clients take a MuxChannel and
    // expose CborReader-based codecs). See lode/research/ouroboros-network/.
    api(project(":cbor"))
    api(project(":network-mux"))
    // Hashing for block/header identity and (M2) witness validation.
    implementation(project(":crypto"))
    testImplementation(project(":testkit"))
}
