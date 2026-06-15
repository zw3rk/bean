// Shared Java conventions for every cardano-bean module.
//
// - JDK 25 toolchain (provided by nix, discovered via the JDK25 env var).
// - JUnit 5 unit tests + dedicated `propertyTest` (jqwik) and `integrationTest`
//   source sets, so `make test` / `test-property` / `test-integration` map to
//   first-class Gradle tasks (rules 0, 4, 8).
// - FFM native access enabled for all test/exec JVMs (used from M3).

plugins {
    `java-library`
    `jvm-test-suite`
}

repositories {
    mavenCentral()
}

java {
    toolchain {
        // Match any JDK 25 the nix shell exposes (vendor left unconstrained on
        // purpose, so the Temurin build from nix is accepted).
        languageVersion = JavaLanguageVersion.of(25)
    }
}

testing {
    suites {
        // JUnit 5 platform for every suite (jqwik registers its own engine).
        withType<JvmTestSuite>().configureEach {
            useJUnitJupiter("5.10.2")
        }
        // Property-based tests (src/propertyTest).
        register<JvmTestSuite>("propertyTest") {
            dependencies {
                implementation(project())
                implementation("net.jqwik:jqwik:1.8.5")
            }
        }
        // Integration tests (src/integrationTest) — may talk to a live relay.
        register<JvmTestSuite>("integrationTest") {
            dependencies {
                implementation(project())
            }
        }
    }
}

// The custom suites must see the production (api + implementation) classpath,
// which jvm-test-suite does not wire up for them automatically.
listOf("propertyTest", "integrationTest").forEach { suite ->
    configurations.named("${suite}Implementation") {
        extendsFrom(configurations.implementation.get())
        configurations.findByName("api")?.let { extendsFrom(it) }
    }
    configurations.named("${suite}RuntimeOnly") {
        extendsFrom(configurations.runtimeOnly.get())
    }
}

// FFM (Panama) is finalized in JDK 25; enabling native access pre-empts the
// runtime restriction warnings for the modules that call libsodium-vrf.
tasks.withType<Test>().configureEach {
    // Headroom for loading a snapshot UTxO set into memory (integration tests).
    maxHeapSize = "2g"
    jvmArgs(
        // Harden: deny native access unless explicitly enabled per-module (ADR-0008).
        // Crash on OOM rather than limping with partial state.
        // Stack size for virtual threads carrying mini-protocols.
    )
    // Forward opt-in integration-test overrides (host / magic / epoch nonce) from the Gradle CLI
    // (-Dkey=value) into the forked test JVM, which otherwise does not inherit them.
    for (key in listOf(
        "devnet.host", "devnet.port", "devnet.magic", "devnet.epoch.nonce",
        "preview.relay.host", "preview.relay.port",
        // PluC differential-test opt-in + binary/corpus overrides (test + propertyTest).
        "pluc.differential", "pluc.bin", "onchain.corpus", "onchain.sample",
        // Live network soak opt-in (hits an external relay; default-skipped).
        "bean.soak", "bean.soak.network", "bean.soak.minutes")) {
        System.getProperty(key)?.let { systemProperty(key, it) }
    }
}

// `check` runs unit + property tests (rule 0/4). Integration stays opt-in so
// offline CI and `make test` never require the network.
tasks.named("check") {
    dependsOn(testing.suites.named("propertyTest"))
}
