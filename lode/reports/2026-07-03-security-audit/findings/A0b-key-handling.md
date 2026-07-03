---
type: Report
title: "Orchestrator manual findings — key handling (bean-wallet + forge/PoolKeys, no agent assigned)"
---

# Orchestrator manual findings — key handling (bean-wallet + forge/PoolKeys, no agent assigned)

Scope read directly: bean-wallet/vault/WalletVault.java, node-app/forge/PoolKeys.java.

### [MEDIUM] PoolKeys record holds hot KES/VRF secret keys without defensive copy
- **ID:** KEYS-1
- **Location:** node-app/src/main/java/com/zw3rk/bean/node/forge/PoolKeys.java:43-48 (record decl), loadFrom:53-69
- **Category:** crypto / logic-bug (rule violation)
- **Confidence:** high
- **Description:** `PoolKeys` is a record with `byte[] vrfSecretKey`, `byte[] vrfVerificationKey`, `byte[] coldVerificationKey` (and the KES SignKey) but has **no compact constructor** cloning the arrays, and its accessors return the live references. This violates the project's own CLAUDE.md invariant ("byte[] fields in records must be defensively copied in the compact constructor"), and here the fields are the producer's **hot KES + VRF secret key material**. Any holder of a `PoolKeys` accessor result shares a mutable reference to secret bytes — no isolation, and the array can be mutated/cleared out from under the signer.
- **Impact:** Aliasing/mutation of live signing-key material; inconsistent with the rest of the codebase (RelayAuthCert clones). Not remotely exploitable, but a correctness/robustness and key-hygiene defect on the most sensitive material in the node.
- **Recommendation:** Add a compact constructor that clones each `byte[]`, and have accessors return clones (or document the reference-return contract via Javadoc, as CborReader does). Consider zeroing on shutdown.

### [LOW] Wallet passphrase copied into a non-zeroable String during key derivation
- **ID:** KEYS-2
- **Location:** bean-wallet/src/main/java/com/zw3rk/bean/wallet/vault/WalletVault.java:157 (`new String(passphrase)`)
- **Category:** crypto
- **Confidence:** high
- **Description:** `deriveKey(char[] passphrase, …)` does `new String(passphrase).getBytes(UTF_8)`. The whole design passes the passphrase as a `char[]` precisely so it can be zeroed, but this creates an immutable `String` copy that cannot be wiped and lingers in the heap until GC (and may be captured in a heap dump). The derived `pw` byte[] is zeroed, but the String is not.
- **Impact:** Passphrase recoverable from a heap dump / swap after use. Low (local attacker with memory access).
- **Recommendation:** Encode the `char[]` to UTF-8 bytes directly (e.g. via `StandardCharsets.UTF_8.encode(CharBuffer.wrap(passphrase))`) without an intermediate String, then zero the CharBuffer/byte[].

### [LOW] Wallet vault file written with default (umask) permissions, not owner-only
- **ID:** KEYS-3
- **Location:** bean-wallet/src/main/java/com/zw3rk/bean/wallet/vault/WalletVault.java:100-119 (save)
- **Category:** auth/trust-boundary
- **Confidence:** medium
- **Description:** `save()` writes the vault via `Files.newOutputStream(...)` with process-umask permissions (commonly 0644, world-readable). Contents are AES-256-GCM encrypted so only ciphertext leaks, but combined with interactive-class scrypt params (N=2^15) a local attacker who can read the file can mount an offline passphrase brute-force. NodeToClientServer already sets `rw-------` on its socket, so the pattern exists in-repo.
- **Impact:** Offline brute-force exposure of the wallet passphrase/secret to any local user. Defense-in-depth gap.
- **Recommendation:** `Files.setPosixFilePermissions(file, fromString("rw-------"))` after create (create with those perms), mirroring NodeToClientServer:141 / LeiosVotingKey:201-203.

### Notes / OK
- WalletVault crypto construction is sound: AES-256-GCM (JDK) + scrypt (BouncyCastle, rule-10 clean), fresh random salt+IV per save, GCM tag authenticates (wrong pass / tamper → GeneralSecurityException), derived key + plaintext zeroed in finally, wallet-count bounded (≤10 000) on deserialize. No nonce-reuse (random 12-byte IV per save).
- No `Runtime.exec`/`ProcessBuilder` injection surface (hits are shutdown hooks + fixed-arg `git rev-parse`). No TLS/hostname-verification bypass anywhere. No Java native `ObjectInputStream` deserialization.
- LeiosVotingKey and NodeToClientServer correctly set owner-only file/socket permissions.
