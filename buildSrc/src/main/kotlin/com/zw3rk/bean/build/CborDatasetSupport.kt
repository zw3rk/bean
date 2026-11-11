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

/**
 * Wires the CBOR dataset conformance run (conformance/cbor-dataset/README.md) into a module that
 * owns an era decoder. The tests are tagged `cbor-dataset`; `test` excludes the tag, so nothing in
 * `gradle test`, `make check` or the full suite needs the fetched corpus or the network, and the
 * separate `cborDatasetTest` task runs only them. It never reads from the network: the corpus is
 * fetched by `make cbor-dataset-fetch` into the gitignored cache, and a missing cache fails the
 * run (CBD rules 2 and 3).
 */
fun Project.registerCborDatasetTest() {
    val testSources = extensions.getByType(SourceSetContainer::class.java).getByName("test")
    tasks.named("test", Test::class.java) {
        useJUnitPlatform { excludeTags("cbor-dataset") }
    }
    val dataset = rootProject.layout.projectDirectory.dir("conformance/cbor-dataset")
    val cache =
        providers.environmentVariable("CBOR_DATASET_DIR")
            .orElse(rootProject.layout.projectDirectory.dir(".cache/cbor-dataset").asFile.path)
    tasks.register("cborDatasetTest", Test::class.java) {
        group = "verification"
        description =
            "Runs this era's decoders against the fetched CBOR conformance dataset " +
                "(make cbor-dataset-check). Needs make cbor-dataset-fetch first."
        testClassesDirs = testSources.output.classesDirs
        classpath = testSources.runtimeClasspath
        useJUnitPlatform { includeTags("cbor-dataset") }
        systemProperty("cbor.dataset.root", cache.get())
        systemProperty("cbor.dataset.pin", dataset.file("pin").asFile.path)
        systemProperty("cbor.dataset.acknowledged", dataset.dir("acknowledged").asFile.path)
        systemProperty(
            "cbor.dataset.reports",
            layout.buildDirectory.dir("reports/cbor-dataset").get().asFile.path,
        )
        forwardSystemProperties("cbor.dataset.writeBaseline", "cbor.dataset.timeoutMillis")
        // The run's own verdict is the point: never skip it as up to date or restore it from cache.
        outputs.upToDateWhen { false }
        outputs.cacheIf { false }
        testLogging { showStandardStreams = true }
        maxHeapSize = System.getProperty("zw3rk.test.maxHeap") ?: "3g"
    }
}
