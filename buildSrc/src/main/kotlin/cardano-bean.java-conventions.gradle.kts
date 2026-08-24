plugins {
    `java-library`
    `jvm-test-suite`
}

java {
    toolchain {
        languageVersion = JavaLanguageVersion.of(25)
    }
}

// Only 1 module carries src/propertyTest and only 3 carry src/integrationTest (out of many that
// apply this convention plugin), so both suites — and everything that wires or depends on them —
// are gated on the module actually having that source directory. Modules that DO have the
// sources register + wire exactly as before; modules that don't simply skip the suite entirely.
val hasPropertyTestSources = layout.projectDirectory.dir("src/propertyTest").asFile.exists()
val hasIntegrationTestSources = layout.projectDirectory.dir("src/integrationTest").asFile.exists()

testing {
    suites {
        withType<JvmTestSuite>().configureEach {
            useJUnitJupiter("5.10.2")
            // Forward the native-crypto library paths to every forked test JVM (CRY-1): macOS strips
            // DYLD_* on fork, so a `-D` on the gradle CLI is the reliable channel outside the nix dev
            // shell (node-app's run tasks + tasks.test already did this individually; this makes it
            // uniform — consensus's VRF/KES suites and plutus-uplc's BLS suites need it too). No-op
            // when unset: in-shell runs still resolve via DYLD as before.
            targets.configureEach {
                testTask.configure {
                    listOf("cardano.bean.libsodium.path", "cardano.bean.libblst.path").forEach { p ->
                        System.getProperty(p)?.let { systemProperty(p, it) }
                    }
                }
            }
        }
        if (hasPropertyTestSources) {
            register<JvmTestSuite>("propertyTest") {
                dependencies {
                    implementation(project())
                    implementation("net.jqwik:jqwik:1.8.5")
                }
            }
        }
        if (hasIntegrationTestSources) {
            register<JvmTestSuite>("integrationTest") {
                dependencies {
                    implementation(project())
                }
            }
        }
    }
}

if (hasPropertyTestSources) {
    configurations.named("propertyTestImplementation") {
        extendsFrom(configurations.implementation.get())
        configurations.findByName("api")?.let { extendsFrom(it) }
    }
    configurations.named("propertyTestRuntimeOnly") {
        extendsFrom(configurations.runtimeOnly.get())
    }
}
if (hasIntegrationTestSources) {
    configurations.named("integrationTestImplementation") {
        extendsFrom(configurations.implementation.get())
        configurations.findByName("api")?.let { extendsFrom(it) }
    }
    configurations.named("integrationTestRuntimeOnly") {
        extendsFrom(configurations.runtimeOnly.get())
    }
}

tasks.withType<Test>().configureEach {
    maxHeapSize = System.getProperty("zw3rk.test.maxHeap") ?: "2g"
}

if (hasPropertyTestSources) {
    tasks.named("check") {
        dependsOn(testing.suites.named("propertyTest"))
    }
}
