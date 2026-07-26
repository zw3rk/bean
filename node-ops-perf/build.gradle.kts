plugins {
    id("cardano-bean.java-conventions")
}

dependencies {
    implementation(project(":node-observability-api"))
}

// Offline JFR analysis entrypoints. The java-conventions JavaExec block forwards bean.* system
// properties into these JVMs, preserving the established Make/script interface.
tasks.register<JavaExec>("perfAnalyse") {
    group = "benchmark"
    description = "Analyse a .jfr recording → blockprop / machperf CDFs (bean-perf)."
    mainClass.set("com.zw3rk.bean.benchmark.perf.BeanPerfMain")
    classpath = sourceSets["main"].runtimeClasspath
    jvmArgs("--enable-native-access=ALL-UNNAMED")
}

tasks.register<JavaExec>("perfCluster") {
    group = "benchmark"
    description = "Cross-host block-diffusion CDF from per-node .jfr recordings (bean-perf)."
    mainClass.set("com.zw3rk.bean.benchmark.perf.ClusterDiffusionMain")
    classpath = sourceSets["main"].runtimeClasspath
    jvmArgs("--enable-native-access=ALL-UNNAMED")
}
