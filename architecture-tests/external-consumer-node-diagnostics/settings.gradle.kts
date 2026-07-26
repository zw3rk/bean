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
