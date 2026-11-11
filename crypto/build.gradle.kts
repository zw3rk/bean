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
    // rule 10: cryptography comes only from vetted libraries, never hand-rolled.
    // BouncyCastle (MIT) covers Blake2b + Ed25519 + secp256k1 in pure Java.
    // The Praos VRF (libsodium fork via FFM) and KES arrive as separate modules
    // at M3. See lode/research/crypto/.
    api("org.bouncycastle:bcprov-jdk18on:1.78.1")
}
