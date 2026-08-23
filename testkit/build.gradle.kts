plugins {
    id("cardano-bean.java-conventions")
}

dependencies {
    // Shared test fixtures: CBOR/CDDL vector loaders, fake bearers, generators.
    // Test libraries are exposed via `api` so consumers' test code sees them.
    api(platform("org.junit:junit-bom:5.10.2"))
    api("org.junit.jupiter:junit-jupiter")
    api("net.jqwik:jqwik:1.8.5")
    implementation(project(":cbor"))
    implementation(project(":node-observability-api"))
}
