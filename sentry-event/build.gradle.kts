import com.zw3rk.bean.build.zw3rkDependency

plugins {
    id("cardano-bean.java-conventions")
}

// bean-sentry event model + codec. A leaf with one dependency: bean's own CBOR codec.
// We deliberately use CBOR (not protobuf) for the event envelope — it keeps the edge to
// the four modules the design promises (cbor + crypto + network-mux + network-protocols),
// reuses a codec the rest of bean already speaks, and adds no new runtime dependency.
// See lode/plan/bean-sentry-design.md §6.
dependencies {
    api(zw3rkDependency(":cbor"))
}
