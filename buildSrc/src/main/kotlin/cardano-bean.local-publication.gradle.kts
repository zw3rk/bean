// CUT-04: publish only accepted, table-allowlisted zw3rk libraries into disposable local staging.
// The atomic wrapper is the sole path from this directory to a caller-selected repository target.
plugins {
    `maven-publish`
}

data class ArtifactFamilyRow(
    val project: String,
    val artifactId: String,
    val kind: String,
    val status: String,
    val acceptanceBasis: String,
)

val familyFile = rootProject.file("config/architecture/zw3rk-artifact-family.tsv")
check(familyFile.isFile) { "missing checked artifact family: $familyFile" }
val familyRows =
    familyFile
        .readLines()
        .drop(1)
        .filter(String::isNotBlank)
        .associate { line ->
            val fields = line.split('\t')
            check(fields.size == 5) { "malformed artifact-family row: $line" }
            check(fields[3] == "accepted") {
                "artifact-family row is not accepted: ${fields[0]} (${fields[3]})"
            }
            check(fields[4].isNotBlank()) {
                "artifact-family row lacks an acceptance basis: ${fields[0]}"
            }
            fields[0] to ArtifactFamilyRow(fields[0], fields[1], fields[2], fields[3], fields[4])
        }
val familyRow =
    familyRows[project.name]
        ?: error("project ${project.path} is not allowlisted for local artifact publication")
check(familyRow.kind == "library" || familyRow.kind == "platform") {
    "unsupported artifact-family kind for ${project.path}: ${familyRow.kind}"
}

plugins.withId("java") {
    extensions.configure<JavaPluginExtension> {
        withSourcesJar()
        withJavadocJar()
    }
}

val beanPublication =
    publishing.publications.register<MavenPublication>("bean") {
        artifactId = familyRow.artifactId
        pom {
            name.set("Cardano Bean ${familyRow.project}")
            description.set("Accepted CUT-04 local-test artifact; not a durable publication.")
            // The project and SCM coordinate fields are deliberately absent. Whatever is set
            // here is baked into every POM this plugin writes, so only an accepted coordinate
            // may appear. Two independent reasons it stays empty: (1) this plugin's own header
            // says CUT-04 publication writes only a disposable LOCAL staging repository
            // (`cut04Staging` below) — these POMs never leave this machine, so an origin
            // coordinate serves no purpose here; (2) the public artifact coordinate does not
            // exist yet and has not been accepted (ADR-0040 boundary; publication authority is
            // separate from this repository's local build/test authority). Inventing a
            // plausible-looking public location now would let a POM silently misattribute
            // provenance to a coordinate nobody has approved. Fail closed instead of guessing:
            // set these fields explicitly once a public artifact coordinate is accepted.
            licenses {
                license {
                    name.set("Apache License, Version 2.0")
                    url.set("https://www.apache.org/licenses/LICENSE-2.0.txt")
                    distribution.set("repo")
                }
            }
            scm {
                // `tag` alone: the exact commit this artifact was built from. That is
                // legitimate, non-identifying provenance (see build.gradle.kts'
                // `exactZw3rkArtifactVersion` binding) — unlike `connection` / `url` above, it
                // names no repository host or account.
                tag.set(
                    providers.gradleProperty("beanCutSha").orElse(
                        providers.exec {
                            commandLine("git", "rev-parse", "--verify", "HEAD^{commit}")
                        }.standardOutput.asText.map(String::trim)
                    )
                )
            }
        }
    }

afterEvaluate {
    beanPublication.configure {
        val componentName = if (familyRow.kind == "platform") "javaPlatform" else "java"
        from(components[componentName])
    }
}

publishing.repositories.maven {
    name = "cut04Staging"
    url = rootProject.layout.buildDirectory.dir("cut04/maven-staging").get().asFile.toURI()
}

tasks.withType<PublishToMavenRepository>().configureEach {
    doFirst {
        check(version.toString().matches(Regex("0[.]1[.]0-cut[.][0-9a-f]{12}"))) {
            "CUT-04 publication requires an immutable 0.1.0-cut.<sha12> version"
        }
        check(repository.name == "cut04Staging") {
            "CUT-04 publication may write only the fixed build-local staging repository"
        }
    }
}
