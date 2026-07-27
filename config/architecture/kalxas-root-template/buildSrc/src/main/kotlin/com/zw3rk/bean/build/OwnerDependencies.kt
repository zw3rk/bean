package com.zw3rk.bean.build

import org.gradle.api.GradleException
import org.gradle.api.Project
import org.gradle.api.artifacts.Dependency

private const val ZW3RK_GROUP = "com.zw3rk.bean"
private const val MONOREPO_ROOT = "cardano-bean"
private const val BITGONGJAKSO_ROOT = "bitgongjakso-cardano-operations"
private const val KALXAS_ROOT = "kalxas-cardano-data"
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
 * The full monorepo always uses its checked in-tree project. The two extracted downstream roots
 * always use one exact immutable coordinate. Project presence and environment variables never
 * select the mode, so a missing project or cut version fails instead of becoming a source or
 * repository fallback.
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
        BITGONGJAKSO_ROOT, KALXAS_ROOT -> {
            val version =
                providers.environmentVariable("ZW3RK_ARTIFACT_VERSION")
                    .orNull
                    ?.takeIf(String::isNotBlank)
                    ?: throw GradleException(
                        "ZW3RK_ARTIFACT_VERSION is required in an extracted owner root",
                    )
            check(immutableCutVersion.matches(version)) {
                "ZW3RK_ARTIFACT_VERSION must be one exact immutable 0.1.0-cut.<sha12> version"
            }
            dependencies.create("$ZW3RK_GROUP:$artifactId:$version")
        }
        else ->
            throw GradleException(
                "unrecognized repository root identity '${rootProject.name}'; " +
                    "refusing to select zw3rk dependency mode",
            )
    }
}
