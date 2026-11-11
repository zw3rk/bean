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

import com.zw3rk.bean.build.parseArtifactFamilies

plugins {
    `java-platform`
    id("cardano-bean.local-publication")
}

javaPlatform {
    allowDependencies()
}

val family = parseArtifactFamilies(rootProject.file("config/architecture/zw3rk-artifact-family.tsv"))

dependencies {
    constraints {
        family
            .filter { library -> library.kind == "library" }
            .forEach { library ->
                api("${project.group}:${library.artifactId}:${project.version}")
            }
    }
}
