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

import org.gradle.api.artifacts.component.ModuleComponentIdentifier

plugins {
    java
}

val cutGroup = "com.zw3rk.bean"
val cutVersion = providers.gradleProperty("zw3rkCutVersion").get()

java {
    toolchain {
        languageVersion.set(JavaLanguageVersion.of(25))
    }
}

configurations.configureEach {
    resolutionStrategy {
        failOnDynamicVersions()
        failOnChangingVersions()
    }
}

dependencies {
    implementation("$cutGroup:node-diagnostics:$cutVersion")
}

tasks.register("verifyCompileClasspath") {
    val compileClasspath = configurations.compileClasspath
    inputs.files(compileClasspath)
    doLast {
        val modules =
            compileClasspath
                .get()
                .incoming
                .resolutionResult
                .allComponents
                .mapNotNull {
                    (it.id as? ModuleComponentIdentifier)?.let { module ->
                        "${module.group}:${module.module}:${module.version}"
                    }
                }
                .toSet()
        check(modules == setOf("$cutGroup:node-diagnostics:$cutVersion")) {
            "node-diagnostics leaked compile dependencies: $modules"
        }
    }
}

tasks.named("compileJava") {
    dependsOn("verifyCompileClasspath")
}
