// Root build. Cross-module coordinates live here; all real configuration is in
// the `cardano-bean.java-conventions` precompiled plugin (buildSrc/).

val committedSourceSha =
    providers.exec {
        commandLine("git", "rev-parse", "--verify", "HEAD^{commit}")
    }.standardOutput.asText.map(String::trim)
val requestedSourceSha = providers.gradleProperty("beanCutSha").orElse(committedSourceSha)
val sourceSha = requestedSourceSha.get()

require(sourceSha.matches(Regex("[0-9a-f]{40}"))) {
    "beanCutSha must be one exact lowercase 40-hex commit"
}
require(sourceSha == committedSourceSha.get()) {
    "beanCutSha must equal the checked-out commit ${committedSourceSha.get()}"
}
val cutVersion = "0.1.0-cut.${sourceSha.take(12)}"

allprojects {
    group = "com.zw3rk.bean"
    version = cutVersion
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
    description = "Publish the checked provisional family to build/cut04/maven-staging only."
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
