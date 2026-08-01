import org.gradle.api.artifacts.dsl.LockMode

val exactZw3rkArtifactVersion =
    providers.environmentVariable("ZW3RK_ARTIFACT_VERSION").get()

allprojects {
    group = "kr.co.bitgongjakso.cardano"
    version = "0.0.0-structural"

    dependencyLocking {
        lockAllConfigurations()
        lockMode.set(LockMode.STRICT)
    }
}

subprojects {
    configurations.configureEach {
        resolutionStrategy {
            if (!gradle.startParameter.isWriteDependencyLocks) {
                failOnDynamicVersions()
                failOnChangingVersions()
            }
            eachDependency {
                if (requested.group == "com.zw3rk.bean") {
                    check(requested.version == exactZw3rkArtifactVersion) {
                        "zw3rk artifact ${requested.name} requested at ${requested.version}; " +
                            "expected $exactZw3rkArtifactVersion"
                    }
                }
            }
        }
    }
}

// Deployment remains blocked pending a real cold proof and cut authority.
