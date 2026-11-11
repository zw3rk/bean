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
    // The Byron address codec parses CBOR (tag-24 envelope) via the shared reader. Native-free,
    // downward-only: cbor (rank 0) ← ledger-byron (rank 3).
    implementation(project(":cbor"))
    // The Byron block hash is Blake2b-256 of the CBOR `[tag, header]` (BouncyCastle, pure-JVM).
    // crypto (rank 0) ← ledger-byron (rank 3): downward, native-free.
    implementation(project(":crypto"))
}

// The Byron era — a separate (block, ledger, consensus) stack behind the HFC, per ADR-0013/0018
// and the genesis-sync plan (lode/plan/sync-from-genesis.md, M8.8). Starts as a leaf holding the
// Byron-specific encodings (Base58, and later the Blake2b224(SHA3-256) address codec); it will grow
// behind capability-specific contracts only when real consumers require them. Native-free.
