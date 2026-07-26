import org.gradle.api.artifacts.component.ModuleComponentIdentifier

plugins {
    java
}

val cutGroup = "com.zw3rk.bean"
val cutVersion = providers.gradleProperty("zw3rkCutVersion").get()

java {
    toolchain {
        languageVersion.set(JavaLanguageVersion.of(25))
    }
}

configurations.configureEach {
    resolutionStrategy {
        failOnDynamicVersions()
        failOnChangingVersions()
    }
}

dependencies {
    implementation("$cutGroup:node-diagnostics:$cutVersion")
}

tasks.register("verifyCompileClasspath") {
    val compileClasspath = configurations.compileClasspath
    inputs.files(compileClasspath)
    doLast {
        val modules =
            compileClasspath
                .get()
                .incoming
                .resolutionResult
                .allComponents
                .mapNotNull {
                    (it.id as? ModuleComponentIdentifier)?.let { module ->
                        "${module.group}:${module.module}:${module.version}"
                    }
                }
                .toSet()
        check(modules == setOf("$cutGroup:node-diagnostics:$cutVersion")) {
            "node-diagnostics leaked compile dependencies: $modules"
        }
    }
}

tasks.named("compileJava") {
    dependsOn("verifyCompileClasspath")
}
