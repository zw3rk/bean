plugins {
    id("cardano-bean.java-conventions")
}

dependencies {
    implementation(project(":ledger-conway"))
    testImplementation(project(":testkit"))
}

// storage maps UTxO index/data files off-heap via the Foreign Function & Memory API
// (RawUtxoStore). FFM mapping is a restricted method; grant native access on the test/exec JVMs
// (ADR-0010 anticipated this — storage is the second native-access module after crypto-ffi-sodium).
tasks.withType<Test>().configureEach {
    jvmArgs("--enable-native-access=ALL-UNNAMED")
}
