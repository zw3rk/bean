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
        val junitVersion = "5.10.2"
        val jqwikVersion = "1.8.5"

        // Fast JUnit 5 unit tests (src/test).
        val test by getting(JvmTestSuite::class) {
            useJUnitJupiter(junitVersion)
        }

        // Property-based tests (src/propertyTest) — jqwik on the JUnit Platform.
        register<JvmTestSuite>("propertyTest") {
            useJUnitJupiter(junitVersion)
            dependencies {
                implementation(project())
                implementation("net.jqwik:jqwik:$jqwikVersion")
            }
        }

        // Integration tests (src/integrationTest) — may talk to a live relay.
        register<JvmTestSuite>("integrationTest") {
            useJUnitJupiter(junitVersion)
            dependencies {
                implementation(project())
            }
        }
    }
}

// FFM (Panama) is finalized in JDK 25; enabling native access pre-empts the
// runtime restriction warnings for the modules that call libsodium-vrf.
tasks.withType<Test>().configureEach {
    jvmArgs("--enable-native-access=ALL-UNNAMED")
}

// `check` runs unit + property tests (rule 0/4). Integration stays opt-in so
// offline CI and `make test` never require the network.
tasks.named("check") {
    dependsOn(testing.suites.named("propertyTest"))
}
