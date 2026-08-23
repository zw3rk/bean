import com.zw3rk.bean.build.parseArtifactFamilies

plugins {
    `java-platform`
    id("cardano-bean.local-publication")
}

javaPlatform {
    allowDependencies()
}

val family = parseArtifactFamilies(rootProject.file("config/architecture/zw3rk-artifact-family.tsv"))

dependencies {
    constraints {
        family
            .filter { library -> library.kind == "library" }
            .forEach { library ->
                api("${project.group}:${library.artifactId}:${project.version}")
            }
    }
}
