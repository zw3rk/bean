plugins {
    id("cardano-bean.java-conventions")
    application
}

// bean-sentry executable edge agent: config, peer set, the capture wiring across all mini-protocols,
// and a pluggable event uploader. The lightweight binary deployed on many edge nodes.
// See lode/plan/bean-sentry-design.md §0, §8.
dependencies {
    implementation(project(":sentry-protocol"))
}

application {
    mainClass = "com.zw3rk.bean.sentry.agent.SentryMain"
}
