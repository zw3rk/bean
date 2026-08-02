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
        "0.1.0-cut.${sourceSha.take(12)}"
    }
val exactZw3rkArtifactVersion =
    cutVersion
        ?: providers.environmentVariable("ZW3RK_ARTIFACT_VERSION").orNull?.takeIf(String::isNotBlank)
        ?: "0.0.0-unpublished"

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
