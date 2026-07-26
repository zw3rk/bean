import java.io.File
import java.security.MessageDigest
import org.gradle.api.initialization.resolve.RepositoriesMode

fun requiredCutProperty(name: String): String =
    providers.gradleProperty(name).orNull?.takeIf(String::isNotBlank)
        ?: throw GradleException("required standalone-consumer property is missing: -P$name")

fun sha256(file: File): String =
    MessageDigest.getInstance("SHA-256")
        .digest(file.readBytes())
        .joinToString("") { byte -> "%02x".format(byte.toInt() and 0xff) }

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

val expectedLedgerSha = requiredCutProperty("zw3rkCutLedgerSha256")
check(expectedLedgerSha.matches(Regex("[0-9a-f]{64}"))) {
    "zw3rkCutLedgerSha256 must be one exact lowercase SHA-256"
}
val ledger = cutRepository.resolve(".bean-evidence/sha256sums.tsv")
check(ledger.isFile) { "producer checksum ledger is missing: $ledger" }
check(sha256(ledger) == expectedLedgerSha) { "producer checksum ledger SHA-256 mismatch" }

val provenance = cutRepository.resolve(".bean-evidence/provenance.properties")
check(provenance.isFile) { "producer provenance is missing: $provenance" }
check(provenance.readLines().contains("version=$cutVersion")) {
    "zw3rkCutVersion differs from producer provenance"
}
check(
    provenance
        .readLines()
        .contains("authority=LOCAL_TEST_ONLY_NOT_D01B_NOT_D02B_NOT_D06_NOT_D08")
) {
    "producer local-only authority marker is missing"
}
check(
    cutRepository
        .resolve("com/zw3rk/bean/bean-platform/$cutVersion/bean-platform-$cutVersion.module")
        .isFile
) {
    "exact bean-platform coordinate is absent from zw3rkCutRepository"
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
        mavenCentral {
            content {
                excludeGroup("io.iohk.cardano.bean")
            }
        }
    }
}

rootProject.name = "external-consumer-bitgongjakso"
include("consensus-only")
