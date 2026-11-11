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

import org.gradle.api.GradleException
import org.gradle.api.Project
import org.gradle.api.artifacts.Dependency

private const val ZW3RK_GROUP = "com.zw3rk.bean"
private const val MONOREPO_ROOT = "cardano-bean"
private val immutableCutVersion = Regex("0[.]1[.]0-cut[.][0-9a-f]{12}")
private val projectPathSyntax = Regex(":[a-z][a-z0-9-]*")
private val publishedArtifactIds =
    setOf(
        "cbor",
        "consensus",
        "crypto",
        "crypto-ffi-sodium",
        "ledger-byron",
        "ledger-conway",
        "ledger-dijkstra",
        "network-mux",
        "network-protocols",
        "node-diagnostics",
        "node-diffusion",
        "node-observability-api",
        "plutus-uplc",
        "storage",
    )

/**
 * Selects one zw3rk dependency from the exact committed build context.
 *
 * This repository always uses its checked in-tree project. Any other root is a consumer and always
 * uses one exact immutable coordinate. Project presence and environment variables never select the
 * mode — root identity does — so a missing project or cut version fails instead of becoming a source
 * or repository fallback.
 */
fun Project.zw3rkDependency(projectPath: String): Dependency {
    require(projectPathSyntax.matches(projectPath)) {
        "zw3rk dependency must be one canonical root project path: $projectPath"
    }
    val artifactId = projectPath.removePrefix(":")
    require(artifactId in publishedArtifactIds) {
        "zw3rk dependency is absent from the checked publication family: $artifactId"
    }

    return when (rootProject.name) {
        MONOREPO_ROOT -> {
            check(rootProject.findProject(projectPath) != null) {
                "full monorepo is missing required zw3rk project $projectPath"
            }
            dependencies.project(mapOf("path" to projectPath))
        }
        // Any other root is a downstream consumer and must name one exact immutable coordinate.
        //
        // This used to enumerate the two known consumer repositories by name and throw for anything
        // else. Both took this identical branch, so the names carried no behaviour — they only
        // published, from the node's own build logic, which private repositories consume it. The
        // safety property is unchanged and does not depend on knowing who the consumer is: mode is
        // still selected by root identity rather than by environment or project presence, an in-tree
        // source fallback remains impossible outside the monorepo, and a repository fallback is
        // impossible without an exact 0.1.0-cut.<sha12> version. An unknown root still fails — now
        // for the accurate reason (no immutable version supplied) rather than for its name.
        else -> {
            val version =
                providers.environmentVariable("ZW3RK_ARTIFACT_VERSION")
                    .orNull
                    ?.takeIf(String::isNotBlank)
                    ?: throw GradleException(
                        "ZW3RK_ARTIFACT_VERSION is required outside the '$MONOREPO_ROOT' root " +
                            "(root is '${rootProject.name}'): a consumer must resolve one exact " +
                            "immutable artifact, never a source or repository fallback",
                    )
            check(immutableCutVersion.matches(version)) {
                "ZW3RK_ARTIFACT_VERSION must be one exact immutable 0.1.0-cut.<sha12> version"
            }
            dependencies.create("$ZW3RK_GROUP:$artifactId:$version")
        }
    }
}
