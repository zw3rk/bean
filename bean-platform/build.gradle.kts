plugins {
    `java-platform`
    id("cardano-bean.local-publication")
}

javaPlatform {
    allowDependencies()
}

data class PublishedLibrary(
    val project: String,
    val artifactId: String,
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
            PublishedLibrary(fields[0], fields[1]) to fields[2]
        }

dependencies {
    constraints {
        family
            .filter { (_, kind) -> kind == "library" }
            .forEach { (library, _) ->
                api("${project.group}:${library.artifactId}:${project.version}")
            }
    }
}
