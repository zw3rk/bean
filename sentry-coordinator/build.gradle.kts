plugins {
    id("cardano-bean.java-conventions")
    application
}

// bean-sentry-coordinator (JDK): the body-dedup + write broker — the portable twin of the
// Cloudflare Worker (cloud/coordinator-cf), serving the identical §1 wire (BloomFilter binary +
// ClaimCodec CBOR) over a local content-addressed body store. Pure JDK (HttpServer + javax.crypto
// HMAC), no native, no new deps. See lode/plan/bean-sentry-coordinator.md §3.
dependencies {
    implementation(project(":sentry-event"))

    // Test-only: drive the real server with the real edge client (sentry-protocol's
    // HttpCoordinatorClient + BodyCaptureCoordinator) for the full-stack GLOBAL_DEDUP integration
    // test — no stubs on either side. Not a runtime edge (testImplementation).
    testImplementation(project(":sentry-protocol"))
}

application {
    mainClass = "com.zw3rk.bean.sentry.coordinator.CoordinatorMain"
}
