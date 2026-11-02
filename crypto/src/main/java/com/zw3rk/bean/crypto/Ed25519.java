/*
 * Copyright 2026 zw3rk pte. ltd.
 * Copyright 2026 Moritz Angermann <moritz@zw3rk.com>
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package com.zw3rk.bean.crypto;

/**
 * Ed25519 signature verification (RFC 8032). Verification goes through a pluggable {@link Backend}
 * (CRY-1): the default is BouncyCastle (rule 10), but the node installs a libsodium-backed verifier
 * at startup so the <em>accept set matches cardano-node exactly</em>. This matters for consensus:
 * BouncyCastle 1.78 verifies <em>cofactored</em> and does not reject a small-order {@code R}, while
 * cardano-node's libsodium ({@code crypto_sign_verify_detached}) verifies <em>cofactorless</em> and
 * rejects small-order {@code R}; the two disagree on adversarially-crafted torsion signatures, so a
 * crafted transaction witness could otherwise split bean from the network (see CRY-1 in
 * lode/audit-2026-06-12-security.md). They agree on all honestly-produced signatures, so installing
 * the libsodium backend is a no-op for normal traffic and closes the divergence on the edge cases.
 *
 * <p>Signing ({@link #sign}, {@link #derivePublicKey}) stays on BouncyCastle — it is producer-side
 * and proven byte-exact against the network (M3.5).
 */
public final class Ed25519 {

  /** Public key length in bytes. */
  public static final int PUBLIC_KEY_SIZE = 32;

  /** Signature length in bytes. */
  public static final int SIGNATURE_SIZE = 64;

  /** Secret-key seed length in bytes. */
  public static final int SECRET_KEY_SIZE = 32;

  /**
   * A verification backend. Implementations receive length-checked inputs ({@code publicKey} = 32,
   * {@code signature} = 64 bytes) and return whether the signature is valid over {@code message}.
   */
  @FunctionalInterface
  public interface Backend {
    boolean verify(byte[] publicKey, byte[] message, byte[] signature);
  }

  /** The BouncyCastle (cofactored) backend — the rule-10 default when no native backend is set. */
  public static final Backend BOUNCY_CASTLE =
      (publicKey, message, signature) ->
          org.bouncycastle.math.ec.rfc8032.Ed25519.verify(
              signature, 0, publicKey, 0, message, 0, message.length);

  /**
   * The installed verification backend. <b>Static mutable state, deliberately:</b> this is the
   * standard "crypto provider" pattern — a process-wide verifier selected <em>once at startup</em>
   * (before any verification) and effectively immutable thereafter; {@code volatile} guarantees the
   * post-init value is visible to all threads. Defaults to {@link #BOUNCY_CASTLE} so tests and any
   * caller that does not install a native backend keep working.
   */
  private static volatile Backend backend = BOUNCY_CASTLE;

  /**
   * The currently installed verification backend (Wave 6: lets `:plutus-uplc` install native
   * libsodium only when the default BouncyCastle backend is still in place).
   */
  public static Backend backend() {
    return backend;
  }

  /**
   * Latch (LOWLVL-11 / CRY-1): set {@code true} the first time a signature is verified. Once the
   * verifier has been relied upon, {@link #setBackend} refuses to swap it for a <em>different</em>
   * implementation — BouncyCastle (cofactored) and libsodium (cofactorless) disagree on adversarial
   * torsion signatures, so a mid-run swap could split bean's accept set from the network's. The
   * contract stays "install once at startup, before any verification"; this just makes a violation
   * fail loudly instead of silently changing consensus behaviour. Written write-once behind a
   * volatile read so the hot verify path pays no repeated store.
   */
  private static final java.util.concurrent.atomic.AtomicBoolean verifierUsed =
      new java.util.concurrent.atomic.AtomicBoolean(false);

  /**
   * Install the verification backend (e.g. the libsodium-backed one, to match cardano-node's accept
   * set — CRY-1). Call once at node startup, before any verification runs. Re-installing the same
   * backend implementation is an idempotent no-op; swapping to a different implementation after the
   * verifier has already been used throws {@link IllegalStateException} (the backend is latched).
   */
  // L-02: synchronized so two concurrent installs cannot interleave the read-verifierUsed /
  // read-backend / write-backend steps. The install-before-first-use contract still governs the
  // setBackend-vs-verify ordering (the verifier latches verifierUsed on first use), but this closes
  // the setBackend-vs-setBackend check-then-act race.
  public static synchronized void setBackend(Backend newBackend) {
    java.util.Objects.requireNonNull(newBackend, "backend must not be null");
    Backend current = backend;
    if (verifierUsed.get() && newBackend.getClass() != current.getClass()) {
      throw new IllegalStateException(
          "Ed25519 verification backend is latched after first use (CRY-1): the consensus verifier"
              + " must be installed once at startup, before any verification. Refusing to swap "
              + current.getClass().getName()
              + " for "
              + newBackend.getClass().getName()
              + " mid-run.");
    }
    backend = newBackend;
  }

  /**
   * Reset the backend to the {@link #BOUNCY_CASTLE} default and release the latch. Package-private:
   * for tests that legitimately swap the verifier; never call from production code.
   */
  static void resetBackendForTesting() {
    backend = BOUNCY_CASTLE;
    verifierUsed.set(false);
  }

  private Ed25519() {}

  /** Derive the 32-byte public key from a 32-byte secret-key seed. */
  public static byte[] derivePublicKey(byte[] secretKey) {
    java.util.Objects.requireNonNull(secretKey, "secretKey must not be null");
    if (secretKey.length != SECRET_KEY_SIZE) {
      throw new IllegalArgumentException("secret key must be " + SECRET_KEY_SIZE + " bytes");
    }
    byte[] publicKey = new byte[PUBLIC_KEY_SIZE];
    org.bouncycastle.math.ec.rfc8032.Ed25519.generatePublicKey(secretKey, 0, publicKey, 0);
    return publicKey;
  }

  /** Sign {@code message} with a 32-byte secret-key seed (used for tests and M3 forging). */
  public static byte[] sign(byte[] secretKey, byte[] message) {
    java.util.Objects.requireNonNull(secretKey, "secretKey must not be null");
    java.util.Objects.requireNonNull(message, "message must not be null");
    if (secretKey.length != SECRET_KEY_SIZE) {
      throw new IllegalArgumentException("secret key must be " + SECRET_KEY_SIZE + " bytes");
    }
    byte[] signature = new byte[SIGNATURE_SIZE];
    org.bouncycastle.math.ec.rfc8032.Ed25519.sign(
        secretKey, 0, message, 0, message.length, signature, 0);
    return signature;
  }

  /**
   * Verify {@code signature} of {@code message} under {@code publicKey}. Returns false (rather than
   * throwing) for malformed key/signature lengths or null inputs.
   */
  public static boolean verify(byte[] publicKey, byte[] message, byte[] signature) {
    if (publicKey == null || message == null || signature == null) {
      return false;
    }
    if (publicKey.length != PUBLIC_KEY_SIZE || signature.length != SIGNATURE_SIZE) {
      return false;
    }
    if (!verifierUsed.get()) {
      // latch: the verifier is now relied upon (LOWLVL-11); atomic compare-and-set closes the
      // check-then-set race with a concurrent setBackend (only the false->true transition writes).
      verifierUsed.compareAndSet(false, true);
    }
    return backend.verify(publicKey, message, signature);
  }

  /**
   * Verify with validation — throws on malformed inputs (matching PluC's behavior where invalid
   * crypto inputs cause evaluation failure).
   */
  public static boolean verifyOrThrow(byte[] publicKey, byte[] message, byte[] signature) {
    if (publicKey == null || publicKey.length != PUBLIC_KEY_SIZE) {
      throw new IllegalArgumentException(
          "Ed25519 public key must be "
              + PUBLIC_KEY_SIZE
              + " bytes, got "
              + (publicKey == null ? "null" : publicKey.length));
    }
    if (signature == null || signature.length != SIGNATURE_SIZE) {
      throw new IllegalArgumentException(
          "Ed25519 signature must be "
              + SIGNATURE_SIZE
              + " bytes, got "
              + (signature == null ? "null" : signature.length));
    }
    return verify(publicKey, message, signature);
  }
}
