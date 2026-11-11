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

import java.io.File
import org.gradle.api.initialization.resolve.RepositoriesMode

fun requiredCutProperty(name: String): String =
    providers.gradleProperty(name).orNull?.takeIf(String::isNotBlank)
        ?: throw GradleException("required standalone-consumer property is missing: -P$name")

val cutRepositoryArgument = requiredCutProperty("zw3rkCutRepository")
val cutRepository = File(cutRepositoryArgument)
check(cutRepository.isAbsolute) { "zw3rkCutRepository must be an absolute path" }
check(cutRepository.isDirectory) {
    "zw3rkCutRepository is not an existing directory: $cutRepositoryArgument"
}

val cutVersion = requiredCutProperty("zw3rkCutVersion")
check(cutVersion.matches(Regex("0[.]1[.]0-cut[.][0-9a-f]{12}"))) {
    "zw3rkCutVersion must be one exact immutable 0.1.0-cut.<sha12> version"
}
val provenance = cutRepository.resolve(".bean-evidence/provenance.properties")
check(provenance.isFile) { "producer provenance is missing: $provenance" }
check(provenance.readLines().contains("version=$cutVersion")) {
    "zw3rkCutVersion differs from producer provenance"
}

dependencyResolutionManagement {
    repositoriesMode.set(RepositoriesMode.FAIL_ON_PROJECT_REPOS)
    repositories {
        exclusiveContent {
            forRepository {
                maven {
                    name = "zw3rkCut"
                    url = uri(cutRepository)
                    metadataSources {
                        gradleMetadata()
                        mavenPom()
                        artifact()
                    }
                }
            }
            filter {
                includeGroup("com.zw3rk.bean")
            }
        }
    }
}

rootProject.name = "external-consumer-node-diagnostics"
