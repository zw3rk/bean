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

// The -D system-property namespaces forwarded from the Gradle invocation into forked test +
// JavaExec JVMs (which do not inherit them). A prefix sweep — so a new -Dcardano.bean.* / -Dbean.*
// / opt-in (devnet./pluc./onchain./preview.) property works without extending a per-key allow-list.
// Consumed by the Test + JavaExec configureEach blocks below.
val FORWARDED_PROPERTY_PREFIXES =
    listOf(
        "cardano.bean.", "bean.", "devnet.", "pluc.", "onchain.", "preview.", "sentry.",
        // staking.crosscheck.{state,goldens,networkId} — the N2C staking-query byte-exact gate
        // (StakingQueryGoldenCrossCheckIT, #98 I6). Without forwarding, the IT silently skips.
        "staking.",
        // soak.immutabledb/snapshot/network/… — the #157 offline real-db VERIFY soak opt-in
        // (Regression_157_realdb_verify_soak). Without forwarding, the gated IT silently skips.
        "soak.")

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
    // Headroom for loading a snapshot UTxO set into memory (integration tests). Overridable for the
    // memory-heavy from-genesis replays (e.g. -Dcardano.bean.test.maxHeap=8g for the full mainnet
    // Byron UTxO replay, which holds millions of live outputs).
    maxHeapSize = System.getProperty("cardano.bean.test.maxHeap") ?: "2g"
    jvmArgs(
        // Harden: deny native access unless explicitly enabled per-module (ADR-0008).
        // Crash on OOM rather than limping with partial state.
        // Stack size for virtual threads carrying mini-protocols.
    )
    // Forward every -D system property under a cardano-bean namespace from the Gradle invocation
    // into the forked test JVM (which does not inherit them). A PREFIX SWEEP, not a per-key
    // allow-list — adding a new -Dcardano.bean.foo / -Dbean.foo / opt-in (devnet./pluc./onchain./
    // preview.) override then just works, instead of silently doing nothing until someone extends a
    // list. Covers the integration-test overrides (devnet/relay host/port, epoch nonce), the PluC
    // differential opt-ins, and the live soak opt-ins.
    System.getProperties().stringPropertyNames()
        .filter { name -> FORWARDED_PROPERTY_PREFIXES.any { name.startsWith(it) } }
        .forEach { systemProperty(it, System.getProperty(it)) }
}

// Same forwarding for forked JavaExec JVMs (the node via :node-app:fullNode/forgeServe/localNode,
// benches, etc.). Gradle does not pass -D to a forked JavaExec either, and the per-property
// allow-list on fullNode kept biting (libsodium.path, then forge.protocol-major). The prefix sweep
// means any -Dcardano.bean.foo=bar reaches the node — e.g. the producer's protocol major.
tasks.withType<JavaExec>().configureEach {
    System.getProperties().stringPropertyNames()
        .filter { name -> FORWARDED_PROPERTY_PREFIXES.any { name.startsWith(it) } }
        .forEach { systemProperty(it, System.getProperty(it)) }
}

// `check` runs unit + property tests (rule 0/4). Integration stays opt-in so
// offline CI and `make test` never require the network.
tasks.named("check") {
    dependsOn(testing.suites.named("propertyTest"))
}
