plugins {
    `java-platform`
    id("cardano-bean.local-publication")
}

javaPlatform {
    allowDependencies()
}

data class PublishedFamilyRow(
    val project: String,
    val artifactId: String,
    val kind: String,
    val status: String,
    val acceptanceBasis: String,
)

val family =
    rootProject
        .file("config/architecture/zw3rk-artifact-family.tsv")
        .readLines()
        .drop(1)
        .filter(String::isNotBlank)
        .map { line ->
            val fields = line.split('\t')
            check(fields.size == 5) { "malformed artifact-family row: $line" }
            check(fields[3] == "accepted") {
                "artifact-family row is not accepted: ${fields[0]} (${fields[3]})"
            }
            check(fields[4].isNotBlank()) {
                "artifact-family row lacks an acceptance basis: ${fields[0]}"
            }
            PublishedFamilyRow(fields[0], fields[1], fields[2], fields[3], fields[4])
        }

dependencies {
    constraints {
        family
            .filter { library -> library.kind == "library" }
            .forEach { library ->
                api("${project.group}:${library.artifactId}:${project.version}")
            }
    }
}
