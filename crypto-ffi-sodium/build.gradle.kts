plugins {
    id("cardano-bean.java-conventions")
    id("cardano-bean.local-publication")
}

dependencies {
    // Blake2b via BouncyCastle — needed for the VRF message hashing used in leader election.
    implementation(project(":crypto"))
}

tasks.test {
    jvmArgs("--enable-native-access=ALL-UNNAMED")
}
