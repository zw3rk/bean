plugins {
    id("cardano-bean.java-conventions")
}

// bean-commons is a pure-JDK leaf: the shared trust-boundary utility libraries (G2 in the
// 2026-07-15 remediation handoff) — BoundedHttp, AtomicFiles, VerifiedArtifact, BoundedJson.
// It depends on NO other bean module (only the JDK), so every module can adopt it downward
// without introducing an upward or cyclic edge. Keep it that way (dep-direction gate).
