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
}

// DE-FACTO TEST BOM. Nine modules take `testImplementation(project(":testkit"))` — consensus,
// ledger-conway, ledger-dijkstra, network-protocols, node-app, node-diagnostics, node-diffusion,
// plutus-uplc, storage — and none of them declares JUnit or jqwik itself. The `api` lines below
// are therefore the single place the whole repository's test-library versions are pinned: change
// junit-bom or the jqwik version here and all nine move together. That is deliberate (one pin, no
// drift), but it is worth stating out loud, because a fixtures module is not where a reader
// expects to find the platform's version policy. If this ever needs to be a real BOM, it becomes a
// `java-platform` project that both testkit and the nine consumers depend on; until then, keep the
// `api` scope — dropping to `implementation` would strip JUnit off all nine test compile classpaths.
dependencies {
    // Shared test fixtures: CBOR/CDDL vector loaders, fake bearers, generators.
    // Test libraries are exposed via `api` so consumers' test code sees them.
    api(platform("org.junit:junit-bom:5.10.2"))
    api("org.junit.jupiter:junit-jupiter")
    api("net.jqwik:jqwik:1.8.5")
    implementation(project(":cbor"))
    // RUNTIME-ONLY, not `implementation`: nothing in testkit's main sources names a type from
    // node-observability-api (its only imports are cbor.CborReader, JUnit, and the JDK). The module
    // is here because it registers a `java.lang.System$LoggerFinder` service provider
    // (node-observability-api/src/main/resources/META-INF/services/), which has to be on the test
    // RUNTIME classpath for a consumer's test to see bean's logging and never on a compile
    // classpath. `runtimeOnly` says exactly that; consumers are unaffected either way, since both
    // scopes land in runtimeElements and neither reaches apiElements.
    runtimeOnly(project(":node-observability-api"))
}
