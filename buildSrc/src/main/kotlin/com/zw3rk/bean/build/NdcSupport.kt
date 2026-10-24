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
package com.zw3rk.bean.build

import org.gradle.api.Project
import org.gradle.api.tasks.SourceSetContainer
import org.gradle.api.tasks.testing.Test
import org.gradle.api.tasks.testing.junitplatform.JUnitPlatformOptions

/**
 * Wires one node-diversity-conformance report (conformance/ndc/README.md) into a module. The
 * report's tests carry the JUnit tags `ndc` and `ndc-<scenario>`; `test` excludes `ndc`, so nothing
 * in `gradle test`, `make check` or the full suite needs the fetched inputs, and the task
 * `ndc<Scenario>Report` runs only that scenario. It never reads from the network: `make ndc-fetch`
 * fills the gitignored cache, and a missing cache fails the run.
 *
 * System properties given to the tests:
 * - `ndc.cache`: the NDC cache (`.cache/ndc`, override with env `NDC_CACHE_DIR`);
 * - `ndc.cborDataset`: the CBOR dataset cache (`.cache/cbor-dataset`, env `CBOR_DATASET_DIR`);
 * - `ndc.conformance`: `conformance/ndc` (pins, ratchets);
 * - `ndc.reportDir`: where the report is written (`<module>/build/reports/ndc`);
 * - every `-Dndc.*` given to Gradle is forwarded.
 *
 * The module's own `test` JVM arguments, system properties and environment are copied, so a
 * module that needs native access (libblst, libsodium) behaves the same in the report task.
 */
fun Project.registerNdcTest(scenario: String, maxHeap: String = "3g") {
    require(scenario.matches(Regex("[a-z]+"))) { "scenario must be lower-case letters: $scenario" }
    val testSources = extensions.getByType(SourceSetContainer::class.java).getByName("test")
    val tag = "ndc-$scenario"
    val taskName = "ndc${scenario.replaceFirstChar { it.uppercase() }}Report"
    val unitTest = tasks.named("test", Test::class.java)
    unitTest.configure {
        useJUnitPlatform()
        (options as JUnitPlatformOptions).excludeTags("ndc")
    }
    val root = rootProject.layout.projectDirectory
    val cache = providers.environmentVariable("NDC_CACHE_DIR").orElse(root.dir(".cache/ndc").asFile.path)
    val cbor =
        providers.environmentVariable("CBOR_DATASET_DIR")
            .orElse(root.dir(".cache/cbor-dataset").asFile.path)
    tasks.register(taskName, Test::class.java) {
        group = "verification"
        description = "Writes bean's pragma `$scenario` NDC report (make ndc-$scenario). Needs make ndc-fetch."
        testClassesDirs = testSources.output.classesDirs
        classpath = testSources.runtimeClasspath
        useJUnitPlatform { includeTags(tag) }
        val base = unitTest.get()
        jvmArgs(base.jvmArgs)
        systemProperties(base.systemProperties)
        environment(base.environment)
        systemProperty("ndc.cache", cache.get())
        systemProperty("ndc.cborDataset", cbor.get())
        systemProperty("ndc.conformance", root.dir("conformance/ndc").asFile.path)
        systemProperty("ndc.reportDir", layout.buildDirectory.dir("reports/ndc").get().asFile.path)
        System.getProperties().stringPropertyNames()
            .filter { it.startsWith("ndc.") }
            .forEach { systemProperty(it, System.getProperty(it)) }
        // The run's own report is the point: never skip it as up to date or restore it from cache.
        outputs.upToDateWhen { false }
        outputs.cacheIf { false }
        testLogging { showStandardStreams = true }
        maxHeapSize = System.getProperty("zw3rk.test.maxHeap") ?: maxHeap
    }
}
