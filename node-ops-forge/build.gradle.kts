import com.zw3rk.bean.build.zw3rkDependency

plugins {
    id("cardano-bean.java-conventions")
    application
}

dependencies {
    implementation(project(":bean-commons"))
    implementation(zw3rkDependency(":node-observability-api"))
    implementation(zw3rkDependency(":node-diffusion"))
    implementation(zw3rkDependency(":network-protocols"))
}

application {
    mainClass.set("com.zw3rk.bean.node.forge.ForgeOpsMain")
}

tasks.register<JavaExec>("forgeAdoptionAuthoritative") {
    group = "verification"
    description = "Generate the authoritative on-chain win-rate CSV from forge-metrics (#152)."
    mainClass.set("com.zw3rk.bean.node.forge.ForgeAdoptionAuthoritativeMain")
    classpath = sourceSets["main"].runtimeClasspath
    if (project.hasProperty("adoptionArgs")) {
        args((project.property("adoptionArgs") as String).split(" "))
    }
}

tasks.register<JavaExec>("forgeAdoptionSentry") {
    group = "verification"
    description = "Generate the SHADOW sentry-fork-oracle win-rate CSV from forge-metrics."
    mainClass.set("com.zw3rk.bean.node.forge.SentryAdoptionMain")
    classpath = sourceSets["main"].runtimeClasspath
    if (project.hasProperty("adoptionArgs")) {
        args((project.property("adoptionArgs") as String).split(" "))
    }
}

tasks.register<JavaExec>("forgeAdoptionN2n") {
    group = "verification"
    description = "Generate the SHADOW N2N-wire win-rate CSV from forge-metrics."
    mainClass.set("com.zw3rk.bean.node.forge.N2NAdoptionMain")
    classpath = sourceSets["main"].runtimeClasspath
    if (project.hasProperty("n2nArgs")) {
        args(
            (project.property("n2nArgs") as String)
                .trim()
                .split(Regex("\\s+"))
                .filter { it.isNotEmpty() })
    }
}

tasks.register<JavaExec>("networkFork") {
    group = "verification"
    description = "fork-scan / am-i-forked / diverge network-fork operations."
    mainClass.set("com.zw3rk.bean.node.relay.NetworkForkMain")
    classpath = sourceSets["main"].runtimeClasspath
    if (project.hasProperty("netArgs")) {
        args(
            (project.property("netArgs") as String)
                .trim()
                .split(Regex("\\s+"))
                .filter { it.isNotEmpty() })
    }
}
