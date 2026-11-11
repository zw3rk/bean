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
import com.zw3rk.bean.build.registerNdcTest

plugins {
    id("cardano-bean.java-conventions")
    id("cardano-bean.local-publication")
}

dependencies {
    // UPLC programs are CBOR/flat-encoded — reuse the existing CBOR codec.
    implementation(project(":cbor"))
    // Non-crypto builtins use Blake2b from BouncyCastle.
    implementation(project(":crypto"))
    // Native Schnorr BIP340 via libsecp256k1 FFM (production verification).
    implementation(project(":crypto-ffi-sodium"))
    testImplementation(project(":testkit"))
    testImplementation("org.bouncycastle:bcprov-jdk18on:1.78.1")
}

tasks.test {
    maxHeapSize = "16g"
    maxParallelForks = 1
    jvmArgs("--enable-native-access=ALL-UNNAMED")
    // Conformance corpus. Defaults to the vendored current upstream
    // plutus-conformance corpus (plutus-uplc/conformance/, see its README);
    // override with -Dpluc.conformance.dir=<path> to run against another copy
    // (e.g. a freshly-fetched upstream tree or the legacy PluC snapshot).
    systemProperty("pluc.conformance.dir", System.getProperty("pluc.conformance.dir")
        ?: layout.projectDirectory.dir("conformance/uplc/evaluation").asFile.absolutePath)
    // The plutus 1.71.0.0 corpus and its variant-E cost parameters (Plutus V4 step E4), run by
    // PlutusConformance171Test under the W41 profile beside the corpus above; see
    // conformance/plutus-1.71.0.0/README.md.
    systemProperty("pluc.conformance171.dir", System.getProperty("pluc.conformance171.dir")
        ?: layout.projectDirectory.dir("conformance/plutus-1.71.0.0").asFile.absolutePath)
    // Forward subset property from Gradle JVM to test JVM
    val subset = System.getProperty("pluc.conformance.subset")
    if (subset != null) {
        systemProperty("pluc.conformance.subset", subset)
    }
    // Wave 9 Phase 1 profiling flags: forwarded so a `-Dcardano.bean.uplc.profile=true`
    // (and optional `-Dcardano.bean.uplc.profile.mode=counts|timing`) Gradle invocation reaches
    // the test JVM and its instrumented hooks.
    forwardSystemProperties("cardano.bean.uplc.profile", "cardano.bean.uplc.profile.mode")
    // BLS12-381 builtins load libblst via FFM. The nix dev shell puts libblst on
    // the loader path (DYLD/LD); allow an explicit absolute override from -D too.
    System.getProperty("cardano.bean.libblst.path")?.let {
        systemProperty("cardano.bean.libblst.path", it)
    }
    // Differential-test overrides (PluC binary + on-chain corpus / sample size).
    forwardSystemProperties("pluc.bin", "onchain.corpus", "onchain.sample")
}

// Node-diversity-conformance reports (tags `ndc-uplc`, `ndc-turbo`; conformance/ndc/README.md):
// separate tasks `ndcUplcReport` and `ndcTurboReport`, excluded from `test`. Both stay far below
// the unit-test heap so they also run on the 16 GB build hosts.
registerNdcTest("uplc")
registerNdcTest("turbo", maxHeap = "6g")
// The turbo probe (allocation sites, cost-model rebuild cost; not a pragma report): task
// `ndcTurboprobeReport`, run with -Dndc.turbo.probeIds=<id prefixes>.
registerNdcTest("turboprobe", maxHeap = "6g")
