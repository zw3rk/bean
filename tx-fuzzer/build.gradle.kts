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
    implementation(project(":cbor")) // CborWriter — emit adversarial CBOR shapes
    implementation(project(":crypto")) // Ed25519/Blake2b — build (then corrupt) real witnesses + ids
    implementation(project(":ledger-conway")) // Mempool, ConwayTx, Transaction — the in-process target
    implementation(project(":network-protocols")) // LocalTxSubmission client — blast a live N2C socket

    testImplementation(project(":testkit")) // jqwik + CDDL conformance

    // The over-the-wire integration test spins up the real N2C server in-process and blasts it.
    // node-app is a test-only dep here (the runnable blaster connects to an external socket and
    // needs only network-protocols); keeping it out of `implementation` keeps the tool lean.
    "integrationTestImplementation"(project(":node-app"))
}

application {
    mainClass.set("com.zw3rk.bean.fuzzer.FuzzerMain")
    applicationDefaultJvmArgs = listOf("--enable-native-access=ALL-UNNAMED")
}

// `gradle :tx-fuzzer:fuzz -PfuzzArgs="--socket <path> --count 100000"` blasts a running node's N2C
// socket with the adversarial corpus. Defaults blast the in-process loopback harness for a quick
// smoke run.
tasks.register<JavaExec>("fuzz") {
    group = "verification"
    description = "Blast a bean node's N2C/N2N tx-admission with adversarial transactions."
    mainClass.set("com.zw3rk.bean.fuzzer.FuzzerMain")
    classpath = sourceSets["main"].runtimeClasspath
    jvmArgs("--enable-native-access=ALL-UNNAMED")
    if (project.hasProperty("fuzzArgs")) {
        args((project.property("fuzzArgs") as String).split(" "))
    }
}
