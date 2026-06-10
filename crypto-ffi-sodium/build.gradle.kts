plugins {
    id("cardano-bean.java-conventions")
}

dependencies {
    // Blake2b via BouncyCastle — needed for the VRF message hashing used in leader election.
    implementation(project(":crypto"))
}

tasks.test {
    jvmArgs("--enable-native-access=ALL-UNNAMED")
}
