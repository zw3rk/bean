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

import org.gradle.api.artifacts.dsl.LockMode
import org.gradle.api.tasks.bundling.AbstractArchiveTask

val committedSourceSha =
    providers.exec {
        commandLine("git", "rev-parse", "--verify", "HEAD^{commit}")
    }.standardOutput.asText.map(String::trim)
val sourceSha = providers.gradleProperty("beanCutSha").orNull
val cutVersion =
    sourceSha?.let {
        check(it.matches(Regex("[0-9a-f]{40}"))) {
            "beanCutSha must be one exact lowercase 40-hex commit"
        }
        check(it == committedSourceSha.get()) {
            "beanCutSha must equal the checked-out commit ${committedSourceSha.get()}"
        }
        // `-PbeanVersion` (release workflow, tag push) names the jars after the release tag instead
        // of the cut form. It is accepted ONLY together with the HEAD-bound -PbeanCutSha above, so a
        // bare version can never masquerade as an unbound producer coordinate.
        providers.gradleProperty("beanVersion").orNull?.also { v ->
            check(v.matches(Regex("[0-9]+[.][0-9]+[.][0-9]+(-[0-9A-Za-z.]+)?"))) {
                "beanVersion must look like X.Y.Z or X.Y.Z-suffix"
            }
        } ?: "0.1.0-cut.${sourceSha.take(12)}"
    }
// Deliberately does NOT fall back to $ZW3RK_ARTIFACT_VERSION here (RG-04, re-confirmed by the
// 2026-08-17 pre-publication review). `ZW3RK_ARTIFACT_VERSION` is a COLD-CONSUMER input: it is
// re-verified at dependency-RESOLUTION time in gradle/zw3rk-cut-repository.settings.gradle.kts,
// which cryptographically binds it to a `source_sha` recorded in the external artifact
// repository's own `.bean-evidence/provenance.properties` before trusting it. This project's
// OWN `version` (what THIS checkout would publish itself as) has no such external evidence to
// bind against, so the only input that may legitimately produce a `0.1.0-cut.<sha12>`-shaped
// PRODUCER version is `-PbeanCutSha`, which is cryptographically checked against
// `committedSourceSha` above. Accepting `ZW3RK_ARTIFACT_VERSION` verbatim here — as the code
// used to — let a well-formed-but-unbound cut version masquerade as this checkout's own
// immutable coordinate: the publish plugin's `PublishToMavenRepository` guard
// (cardano-bean.local-publication.gradle.kts) only re-checks the STRING SHAPE, never
// provenance, so nothing downstream of `version = exactZw3rkArtifactVersion` would have caught
// it. Any checkout without a HEAD-bound `-PbeanCutSha` is `0.0.0-unpublished`, full stop —
// including under `make cut-cold-preflight`/`cut-cold-check`, which never pass `-PbeanCutSha`
// and don't need to: those targets prove *dependency resolution* against an externally
// verified `com.zw3rk.bean` artifact repository, not what this checkout's own artifacts
// would be named.
val exactZw3rkArtifactVersion = cutVersion ?: "0.0.0-unpublished"

allprojects {
    group = "com.zw3rk.bean"
    version = exactZw3rkArtifactVersion

    dependencyLocking {
        lockAllConfigurations()
        lockMode.set(LockMode.STRICT)
    }
}

subprojects {
    tasks.withType<AbstractArchiveTask>().configureEach {
        isPreserveFileTimestamps = false
        isReproducibleFileOrder = true
    }
}

val cut04FamilyProjects =
    file("config/architecture/zw3rk-artifact-family.tsv")
        .readLines()
        .drop(1)
        .filter(String::isNotBlank)
        .map { line ->
            val fields = line.split('\t')
            require(fields.size == 5) { "malformed CUT-04 artifact-family row: $line" }
            fields[0]
        }
val cleanCut04LocalArtifactStaging by tasks.registering(Delete::class) {
    delete(layout.buildDirectory.dir("cut04/maven-staging"))
}
val cut04PublishLocalArtifacts by tasks.registering {
    group = "publishing"
    description = "Publish the checked accepted family to build/cut04/maven-staging only."
}
gradle.projectsEvaluated {
    val publicationTasks =
        cut04FamilyProjects.map { projectName ->
            project(":$projectName")
                .tasks
                .named("publishBeanPublicationToCut04StagingRepository")
        }
    publicationTasks.forEach { publicationTask ->
        publicationTask.configure {
            mustRunAfter(cleanCut04LocalArtifactStaging)
        }
    }
    cut04PublishLocalArtifacts.configure {
        dependsOn(cleanCut04LocalArtifactStaging)
        dependsOn(publicationTasks)
    }
}

// Publication and deployment remain blocked pending a real cold proof and cut authority.
