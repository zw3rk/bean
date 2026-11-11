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
import java.net.URI
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.security.MessageDigest
import org.gradle.api.Action
import org.gradle.api.Project
import org.gradle.api.artifacts.Configuration
import org.gradle.api.artifacts.DependencySubstitution
import org.gradle.api.artifacts.component.ModuleComponentSelector
import org.gradle.api.initialization.resolve.RepositoriesMode

// Called only through verifiedCutRepositoryAtResolution after an external zw3rk selector is observed.
fun requiredCutEnvironmentAtResolution(name: String): String =
    providers
        .environmentVariable(name)
        .orNull
        ?.takeIf(String::isNotBlank)
        ?: throw GradleException("required cold-owner environment variable is missing: $name")

data class VerifiedCutRepository(
    val uri: URI,
    val version: String,
)

fun sha256(file: File): String =
    MessageDigest
        .getInstance("SHA-256")
        .digest(file.readBytes())
        .joinToString("") { byte -> "%02x".format(byte.toInt() and 0xff) }

fun requireCanonicalRegularFile(
    file: File,
    containmentRoot: Path,
    label: String,
): File {
    val declaredPath = file.toPath().toAbsolutePath().normalize()
    check(Files.isRegularFile(declaredPath, LinkOption.NOFOLLOW_LINKS)) {
        "$label must be one existing non-symlink regular file"
    }
    val realPath = declaredPath.toRealPath()
    check(declaredPath == realPath && realPath.startsWith(containmentRoot)) {
        "$label must be canonical and confined to ${containmentRoot.toUri()}"
    }
    return realPath.toFile()
}

fun verifyCutRepository(): VerifiedCutRepository {
val repositoryArgument = requiredCutEnvironmentAtResolution("ZW3RK_ARTIFACT_REPOSITORY_URI")
val repositoryUri =
    runCatching { URI(repositoryArgument) }
        .getOrElse { throw GradleException("ZW3RK_ARTIFACT_REPOSITORY_URI is not a URI", it) }
check(
    repositoryUri.scheme == "file" &&
        repositoryUri.userInfo == null &&
        repositoryUri.host.orEmpty().isEmpty() &&
        repositoryUri.port == -1 &&
        repositoryUri.rawQuery == null &&
        repositoryUri.rawFragment == null
) {
    "ZW3RK_ARTIFACT_REPOSITORY_URI must be one local file URI without authority, query, or fragment"
}
val cutRepository =
    runCatching { File(repositoryUri) }
        .getOrElse { throw GradleException("ZW3RK_ARTIFACT_REPOSITORY_URI is not a local file URI", it) }
check(cutRepository.isAbsolute && cutRepository.isDirectory) {
    "ZW3RK_ARTIFACT_REPOSITORY_URI must name an existing absolute directory"
}
val repositoryPath = cutRepository.toPath().toAbsolutePath().normalize()
val repositoryRealPath = cutRepository.toPath().toRealPath()
check(repositoryPath == repositoryRealPath) {
    "ZW3RK_ARTIFACT_REPOSITORY_URI must not traverse a symlink or non-canonical path"
}

val cutVersion = requiredCutEnvironmentAtResolution("ZW3RK_ARTIFACT_VERSION")
check(cutVersion.matches(Regex("0[.]1[.]0-cut[.][0-9a-f]{12}"))) {
    "ZW3RK_ARTIFACT_VERSION must be one exact immutable 0.1.0-cut.<sha12> version"
}
val expectedLedgerSha = requiredCutEnvironmentAtResolution("ZW3RK_ARTIFACT_LEDGER_SHA256")
check(expectedLedgerSha.matches(Regex("[0-9a-f]{64}"))) {
    "ZW3RK_ARTIFACT_LEDGER_SHA256 must be one exact lowercase SHA-256"
}

val evidenceDirectory = cutRepository.resolve(".bean-evidence")
val evidencePath = evidenceDirectory.toPath().toAbsolutePath().normalize()
check(Files.isDirectory(evidencePath, LinkOption.NOFOLLOW_LINKS)) {
    "zw3rk artifact repository lacks a non-symlink .bean-evidence directory"
}
val evidenceRealPath = evidencePath.toRealPath()
check(evidencePath == evidenceRealPath && evidenceRealPath.startsWith(repositoryRealPath)) {
    "zw3rk artifact evidence directory must be canonical and confined to the repository"
}
val provenanceFile = evidenceDirectory.resolve("provenance.properties")
val ledgerFile = evidenceDirectory.resolve("sha256sums.tsv")
val verifiedProvenanceFile =
    requireCanonicalRegularFile(provenanceFile, evidenceRealPath, "zw3rk artifact provenance")
val verifiedLedgerFile =
    requireCanonicalRegularFile(ledgerFile, evidenceRealPath, "zw3rk artifact checksum ledger")
check(sha256(verifiedLedgerFile) == expectedLedgerSha) {
    "zw3rk artifact checksum ledger differs from ZW3RK_ARTIFACT_LEDGER_SHA256"
}

fun strictProperties(file: File): Map<String, String> {
    val bytes = file.readText(Charsets.UTF_8)
    check(bytes.endsWith("\n") && !bytes.contains('\r') && !bytes.contains('\u0000')) {
        "${file.name} must be newline-terminated UTF-8 without CR or NUL"
    }
    val result = linkedMapOf<String, String>()
    bytes.dropLast(1).split('\n').forEach { line ->
        check(line.isNotEmpty() && line.count { it == '=' } == 1) {
            "malformed ${file.name} row"
        }
        val (key, value) = line.split('=', limit = 2)
        check(key.matches(Regex("[a-z][a-z0-9_]*")) && value.isNotEmpty()) {
            "malformed ${file.name} property"
        }
        check(result.put(key, value) == null) {
            "duplicate ${file.name} property: $key"
        }
    }
    return result
}

val provenance = strictProperties(verifiedProvenanceFile)
val sourceSha = provenance["source_sha"].orEmpty()
check(sourceSha.matches(Regex("[0-9a-f]{40}"))) {
    "producer provenance source_sha is malformed"
}
check(provenance["version"] == cutVersion && cutVersion == "0.1.0-cut.${sourceSha.take(12)}") {
    "producer provenance does not bind the exact cut version to its source SHA"
}
check(provenance["authority"] == "LOCAL_TEST_ONLY_NOT_D01B_NOT_D02B_NOT_D06_NOT_D08") {
    "producer local-only authority marker is absent"
}

val ledgerText = verifiedLedgerFile.readText(Charsets.UTF_8)
check(ledgerText.endsWith("\n") && !ledgerText.contains('\r') && !ledgerText.contains('\u0000')) {
    "producer checksum ledger must be newline-terminated UTF-8 without CR or NUL"
}
val ledgerLines = ledgerText.dropLast(1).split('\n')
check(ledgerLines.firstOrNull() == "path\tsha256") {
    "producer checksum ledger has the wrong header"
}
val ledgerHashes = linkedMapOf<String, String>()
var previousLedgerPath: String? = null
ledgerLines.drop(1).forEach { line ->
    val fields = line.split('\t')
    check(fields.size == 2) { "malformed producer checksum-ledger row" }
    val (relative, expectedSha) = fields
    check(
        relative.matches(Regex("[A-Za-z0-9._/-]+")) &&
            !relative.startsWith("/") &&
            relative.split('/').none { it.isEmpty() || it == "." || it == ".." }
    ) {
        "unsafe producer checksum-ledger path"
    }
    check(expectedSha.matches(Regex("[0-9a-f]{64}"))) {
        "malformed producer checksum"
    }
    check(previousLedgerPath == null || previousLedgerPath!! < relative) {
        "producer checksum ledger is not strictly path-sorted"
    }
    previousLedgerPath = relative
    check(ledgerHashes.put(relative, expectedSha) == null) {
        "duplicate producer checksum-ledger path: $relative"
    }
    val artifact = cutRepository.resolve(relative)
    val artifactLabel = "producer checksum-ledger path $relative"
    val verifiedArtifact =
        requireCanonicalRegularFile(artifact, repositoryRealPath, artifactLabel)
    check(sha256(verifiedArtifact) == expectedSha) {
        "producer artifact checksum mismatch: $relative"
    }
}
check(ledgerHashes.isNotEmpty()) { "producer checksum ledger has no rows" }

val requiredArtifactIds =
    setOf(
        "bean-platform",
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
val groupDirectory = cutRepository.resolve("com/zw3rk/bean")
check(groupDirectory.isDirectory) { "zw3rk artifact group directory is absent" }
val actualArtifactIds =
    groupDirectory.listFiles()
        ?.filter(File::isDirectory)
        ?.map(File::getName)
        ?.toSet()
        .orEmpty()
check(actualArtifactIds == requiredArtifactIds) {
    "zw3rk artifact repository coordinate set differs from the checked family"
}
requiredArtifactIds.forEach { artifactId ->
    val prefix = "com/zw3rk/bean/$artifactId/$cutVersion/$artifactId-$cutVersion"
    listOf("$prefix.pom", "$prefix.module").forEach { relative ->
        check(ledgerHashes.containsKey(relative)) {
            "producer checksum ledger omits required metadata: $relative"
        }
    }
    if (artifactId != "bean-platform") {
        val jar = "$prefix.jar"
        check(ledgerHashes.containsKey(jar)) {
            "producer checksum ledger omits required library: $jar"
        }
    }
}

return VerifiedCutRepository(repositoryUri, cutVersion)
}

val cutGroup = "com.zw3rk.bean"
val repositoryArgument =
    providers.environmentVariable("ZW3RK_ARTIFACT_REPOSITORY_URI").orNull?.takeIf(String::isNotBlank)
val unconfiguredRepositoryUri =
    settingsDir.resolve(".gradle/unconfigured-zw3rk-cut-repository").toURI()
val configuredRepositoryUri =
    repositoryArgument
        ?.let { argument -> runCatching { URI(argument) }.getOrNull() }
        ?.takeIf { candidate -> candidate.scheme == "file" }
        ?: unconfiguredRepositoryUri
val verifiedCutRepositoryAtResolution =
    lazy(LazyThreadSafetyMode.SYNCHRONIZED) { verifyCutRepository() }

gradle.beforeProject(
    Action<Project> {
        configurations.configureEach(
            Action<Configuration> {
                resolutionStrategy.dependencySubstitution.all(
                    Action<DependencySubstitution> {
                        val selector = requested
                        if (selector is ModuleComponentSelector && selector.group == cutGroup) {
                            val verified = verifiedCutRepositoryAtResolution.value
                            check(selector.version == verified.version) {
                                "zw3rk artifact ${selector.module} requested at " +
                                    "${selector.version}; expected ${verified.version}"
                            }
                        }
                    }
                )
            }
        )
    }
)

dependencyResolutionManagement {
    repositoriesMode.set(RepositoriesMode.FAIL_ON_PROJECT_REPOS)
    repositories {
        exclusiveContent {
            forRepository {
                maven {
                    name = "zw3rkCut"
                    url = configuredRepositoryUri
                    metadataSources {
                        gradleMetadata()
                        mavenPom()
                        artifact()
                    }
                }
            }
            filter {
                includeGroup(cutGroup)
            }
        }
        mavenCentral {
            content {
                excludeGroup(cutGroup)
                // Both previous live groups (io.iohk until 2026-08, io.iog until the zw3rk move):
                // Maven Central must never satisfy either old coordinate.
                excludeGroup("io.iohk.cardano.bean")
                excludeGroup("io.iog.cardano.bean")
            }
        }
    }
}
