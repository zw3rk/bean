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

import java.time.Duration

plugins {
    `java-library`
    `jvm-test-suite`
}

java {
    toolchain {
        languageVersion = JavaLanguageVersion.of(25)
    }
}

// Only 1 module carries src/propertyTest and only 3 carry src/integrationTest (out of many that
// apply this convention plugin), so both suites — and everything that wires or depends on them —
// are gated on the module actually having that source directory. Modules that DO have the
// sources register + wire exactly as before; modules that don't simply skip the suite entirely.
val hasPropertyTestSources = layout.projectDirectory.dir("src/propertyTest").asFile.exists()
val hasIntegrationTestSources = layout.projectDirectory.dir("src/integrationTest").asFile.exists()

testing {
    suites {
        withType<JvmTestSuite>().configureEach {
            useJUnitJupiter("5.10.2")
            // Forward the native-crypto library paths to every forked test JVM (CRY-1): macOS strips
            // DYLD_* on fork, so a `-D` on the gradle CLI is the reliable channel outside the nix dev
            // shell (node-app's run tasks + tasks.test already did this individually; this makes it
            // uniform — consensus's VRF/KES suites and plutus-uplc's BLS suites need it too). No-op
            // when unset: in-shell runs still resolve via DYLD as before.
            targets.configureEach {
                testTask.configure {
                    listOf("cardano.bean.libsodium.path", "cardano.bean.libblst.path").forEach { p ->
                        System.getProperty(p)?.let { systemProperty(p, it) }
                    }
                }
            }
        }
        if (hasPropertyTestSources) {
            register<JvmTestSuite>("propertyTest") {
                dependencies {
                    implementation(project())
                    implementation("net.jqwik:jqwik:1.8.5")
                }
            }
        }
        if (hasIntegrationTestSources) {
            register<JvmTestSuite>("integrationTest") {
                dependencies {
                    implementation(project())
                }
            }
        }
    }
}

if (hasPropertyTestSources) {
    configurations.named("propertyTestImplementation") {
        extendsFrom(configurations.implementation.get())
        configurations.findByName("api")?.let { extendsFrom(it) }
    }
    configurations.named("propertyTestRuntimeOnly") {
        extendsFrom(configurations.runtimeOnly.get())
    }
}
if (hasIntegrationTestSources) {
    configurations.named("integrationTestImplementation") {
        extendsFrom(configurations.implementation.get())
        configurations.findByName("api")?.let { extendsFrom(it) }
    }
    configurations.named("integrationTestRuntimeOnly") {
        extendsFrom(configurations.runtimeOnly.get())
    }
}

// Apache-2.0 section 4(a)/(d): every jar we build carries the License and NOTICE, once, here, for
// all modules that apply this convention plugin.
tasks.withType<Jar>().configureEach {
    metaInf {
        from(rootProject.layout.projectDirectory.file("LICENSE"))
        from(rootProject.layout.projectDirectory.file("NOTICE"))
    }
}

tasks.withType<Test>().configureEach {
    maxHeapSize = System.getProperty("zw3rk.test.maxHeap") ?: "2g"
    // Hang guard: CI run 43507521845 sat silent in :node-app:test for 3 h 40 min until the job
    // limit cancelled it, naming nothing. A default JUnit timeout turns a hung test (or lifecycle
    // method) into a failure that names it; an explicit @Timeout still wins. Generous on purpose:
    // the slowest legitimate test on a 2-vCPU runner is well under it. Override with
    // -Dzw3rk.test.timeout=<junit duration, e.g. 20m>.
    systemProperty(
        "junit.jupiter.execution.timeout.default",
        System.getProperty("zw3rk.test.timeout") ?: "10m")
    // Backstop for a hang JUnit cannot see (a stuck JVM exit, a wedged @TempDir cleanup): fail the
    // task, rather than eat the whole CI job. Override with -Dzw3rk.test.taskTimeoutMinutes=<n>.
    timeout = Duration.ofMinutes(
        (System.getProperty("zw3rk.test.taskTimeoutMinutes") ?: "150").toLong())
    // Extra test-JVM flags, e.g. -Dzw3rk.test.jvmArgs=-XX:ActiveProcessorCount=2 to reproduce a
    // 2-vCPU CI runner (the virtual-thread carrier pool is sized from the CPU count) on a big host.
    System.getProperty("zw3rk.test.jvmArgs")?.let { a ->
        jvmArgs(a.split(" ").filter { it.isNotBlank() })
    }
}

// Live-network integration tests (Preview, the Leios testnet, a local devnet, public DNS) are opt-in:
// they depend on a third party's availability and state, so they must not gate a merge. The test
// class side is LiveNetwork (an ExecutionCondition reading `cardano.bean.it.live`). Enable with
// BEAN_IT_LIVE=1 in the environment (what `make integration-check-live` does) or with
// -Dcardano.bean.it.live=true on the gradle CLI. Declared as a task input, so flipping it reruns.
if (hasIntegrationTestSources) {
    tasks.named<Test>("integrationTest") {
        val live = providers.environmentVariable("BEAN_IT_LIVE").map { it == "1" || it == "true" }
            .orElse(System.getProperty("cardano.bean.it.live", "false").toBoolean())
        systemProperty("cardano.bean.it.live", live.get().toString())
    }
}

if (hasPropertyTestSources) {
    tasks.named("check") {
        dependsOn(testing.suites.named("propertyTest"))
    }
}
