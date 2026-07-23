plugins {
    `java-library`
    `jvm-test-suite`
}

repositories {
    mavenCentral()
}

java {
    toolchain {
        languageVersion = JavaLanguageVersion.of(25)
    }
}

testing {
    suites {
        withType<JvmTestSuite>().configureEach {
            useJUnitJupiter("5.10.2")
        }
        register<JvmTestSuite>("propertyTest") {
            dependencies {
                implementation(project())
                implementation("net.jqwik:jqwik:1.8.5")
            }
        }
        register<JvmTestSuite>("integrationTest") {
            dependencies {
                implementation(project())
            }
        }
    }
}

listOf("propertyTest", "integrationTest").forEach { suite ->
    configurations.named("${suite}Implementation") {
        extendsFrom(configurations.implementation.get())
        configurations.findByName("api")?.let { extendsFrom(it) }
    }
    configurations.named("${suite}RuntimeOnly") {
        extendsFrom(configurations.runtimeOnly.get())
    }
}

tasks.withType<Test>().configureEach {
    maxHeapSize = System.getProperty("bitgongjakso.test.maxHeap") ?: "2g"
}

tasks.named("check") {
    dependsOn(testing.suites.named("propertyTest"))
}
