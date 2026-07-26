plugins {
    id("cardano-bean.java-conventions")
    id("cardano-bean.local-publication")
}

dependencies {
    // rule 10: cryptography comes only from vetted libraries, never hand-rolled.
    // BouncyCastle (MIT) covers Blake2b + Ed25519 + secp256k1 in pure Java.
    // The Praos VRF (libsodium fork via FFM) and KES arrive as separate modules
    // at M3. See lode/research/crypto/.
    api("org.bouncycastle:bcprov-jdk18on:1.78.1")
}
