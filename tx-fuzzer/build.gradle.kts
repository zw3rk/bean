import com.zw3rk.bean.build.zw3rkDependency

plugins {
    id("cardano-bean.java-conventions")
    application
}

// The adversarial transaction fuzzer (lode/research/fuzzing/). Generates structurally-malformed and
// semantically-invalid Conway transactions and blasts the mempool / N2C LocalTxSubmission / N2N
// TxSubmission2 paths, asserting a strict mempool never admits a fundamentally-invalid tx and the
// node never misbehaves (crash / hang / OOM / wedge / accept-invalid). A leaf tooling module — like
// `benchmark`, nothing depends on it — so its many downward deps never widen another module's
// classpath.
dependencies {
    implementation(zw3rkDependency(":cbor")) // CborWriter — emit adversarial CBOR shapes
    implementation(zw3rkDependency(":crypto")) // Ed25519/Blake2b — build (then corrupt) real witnesses + ids
    implementation(zw3rkDependency(":ledger-conway")) // Mempool, ConwayTx, Transaction — the in-process target
    implementation(zw3rkDependency(":network-protocols")) // LocalTxSubmission client — blast a live N2C socket
}

// CUT-04 / PKG-07C2: the wire-level system proof consumes a verified, extracted node distribution
// as an external process. It deliberately has no node-app project/source dependency; its compile
// classpath is the fuzzer plus the same public N2C/protocol artifacts used by the shipped tool.
val mainOutput = sourceSets.main.get().output
testing {
    suites {
        register<JvmTestSuite>("distributionTest") {
            dependencies {
                implementation(mainOutput)
            }
        }
    }
}
configurations.named("distributionTestImplementation") {
    extendsFrom(configurations.implementation.get())
    configurations.findByName("api")?.let { extendsFrom(it) }
}
configurations.named("distributionTestRuntimeOnly") {
    extendsFrom(configurations.runtimeOnly.get())
}
tasks.named<Test>("distributionTest") {
    val nodeDistribution = providers.gradleProperty("nodeDistribution")
    doFirst {
        require(nodeDistribution.isPresent) {
            "distributionTest requires -PnodeDistribution=/verified/extracted/node"
        }
        val root = file(nodeDistribution.get())
        require(root.isDirectory) { "nodeDistribution is not a directory: $root" }
        require(root.resolve("bin/cardano-bean").isFile) {
            "nodeDistribution lacks bin/cardano-bean: $root"
        }
        systemProperty("cardano.bean.node.distribution", root.absolutePath)
    }
}

// Pure-JVM: the generator, the in-process mempool target, and the N2C client (mux + BouncyCastle
// crypto) make no native (FFM) calls, so this module is NOT granted native access (ADR-0008 — it
// is not on the allow-list).
application {
    mainClass.set("com.zw3rk.bean.fuzzer.FuzzerMain")
}

// `gradle :tx-fuzzer:fuzz -PfuzzArgs="--socket <path> --count 100000"` blasts a running node's N2C
// socket with the adversarial corpus. With no --socket it dry-runs (prints the corpus).
tasks.register<JavaExec>("fuzz") {
    group = "verification"
    description = "Blast a bean node's N2C tx-admission with adversarial transactions."
    mainClass.set("com.zw3rk.bean.fuzzer.FuzzerMain")
    classpath = sourceSets["main"].runtimeClasspath
    if (project.hasProperty("fuzzArgs")) {
        args((project.property("fuzzArgs") as String).split(" "))
    }
}
