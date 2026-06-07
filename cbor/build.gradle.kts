plugins {
    id("cardano-bean.java-conventions")
}

// The CBOR codec is a pure leaf: no Cardano types, no other modules. Everything
// else depends on it. See lode/research/cbor-cddl/.
