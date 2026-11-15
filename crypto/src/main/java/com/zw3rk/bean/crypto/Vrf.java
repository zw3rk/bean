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

import java.util.Objects;
import java.util.Optional;
import java.util.ServiceLoader;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * The Praos VRF (ECVRF-ED25519-SHA512-Elligator2, IETF <strong>draft-03</strong>) behind a
 * pluggable {@link Backend} — the same latched "crypto provider" seam {@link Ed25519} and {@link
 * Blake2b} already use, so that <em>consensus compiles and tests against an interface, not against
 * the native binding</em>.
 *
 * <p><b>Why the seam exists.</b> VRF-from-libsodium is policy (ADR-0003/ADR-0008): there is no
 * pure-JVM ECVRF and rule 10 forbids hand-rolling one, so the implementation necessarily lives in
 * {@code crypto-ffi-sodium}. The defect this closes is narrower than "wrong layering": before this
 * type existed, every VRF-dependent consensus path — leader election, header validation, forging —
 * named {@code SodiumVrf} directly and could therefore not be exercised at all without the native
 * library on the loader path. With the seam, a test installs a deterministic fake and drives the
 * real consensus code with no libsodium present (see {@code VrfSeamWithoutNativeLibraryTest} in
 * {@code :consensus}).
 *
 * <p><b>How the default differs from {@link Ed25519}'s.</b> Ed25519 and Blake2b default to a
 * BouncyCastle <em>implementation</em>. This module has no VRF implementation to default to, so the
 * default is a <em>discovery</em> instead: the first use resolves a {@link Backend} provider from
 * the classpath with {@link ServiceLoader} ({@code crypto-ffi-sodium} registers the libsodium one).
 * Everything else about the contract is unchanged — install once at startup, before first use; a
 * mid-run swap for a different implementation is refused. An explicit {@link #setBackend} always
 * pre-empts discovery, which is what lets a test install a fake in a classloader where the native
 * module is not present at all.
 *
 * <p>If no provider is found, every operation throws with an actionable message rather than
 * degrading: unlike Blake2b there is no second implementation that would agree, and unlike Ed25519
 * there is no safe fallback — a node that cannot compute a VRF cannot take part in consensus.
 */
public final class Vrf {

  /** Verification-key length in bytes (the Ed25519 public-key size). */
  public static final int PUBLIC_KEY_SIZE = 32;

  /** Secret-key length in bytes: {@code seed(32) ‖ publicKey(32)}. */
  public static final int SECRET_KEY_SIZE = 64;

  /** Key-derivation seed length in bytes. */
  public static final int SEED_SIZE = 32;

  /** Proof length in bytes — draft-03, as carried by a Cardano header's {@code vrf_cert}. */
  public static final int PROOF_SIZE = 80;

  /** VRF output (hash) length in bytes. */
  public static final int OUTPUT_SIZE = 64;

  /** A VRF key pair: the 32-byte verification key and the 64-byte secret key. */
  public record KeyPair(byte[] verificationKey, byte[] secretKey) {}

  /**
   * A VRF implementation. Implementations are responsible for their own input validation; the
   * facade only forwards. {@link #verify} returns the VRF output if and only if the proof is valid,
   * and must return {@link Optional#empty()} — never throw — for a malformed or invalid proof, so
   * that an adversarial header cannot crash the validator.
   */
  public interface Backend {

    /** Deterministically derive a key pair from a {@link #SEED_SIZE}-byte seed. */
    KeyPair keypairFromSeed(byte[] seed);

    /** Produce a {@link #PROOF_SIZE}-byte proof of {@code message} under {@code secretKey}. */
    byte[] prove(byte[] secretKey, byte[] message);

    /** Verify {@code proof}, yielding the {@link #OUTPUT_SIZE}-byte output when it is valid. */
    Optional<byte[]> verify(byte[] verificationKey, byte[] message, byte[] proof);

    /**
     * The VRF output of a proof, without verification (used after a separate verify), or empty when
     * the proof does not decode to one (upstream's {@code outputFromProof}, HC78).
     */
    Optional<byte[]> proofToHash(byte[] proof);
  }

  /**
   * The backend in force when no provider could be resolved: every operation fails loudly. Kept as
   * a distinct implementation class (rather than a null {@link #backend}) so the latch below can
   * treat "nothing has been relied upon" and "a real backend has been relied upon" uniformly.
   */
  private record Unavailable(Throwable cause) implements Backend {

    @Override
    public KeyPair keypairFromSeed(byte[] seed) {
      throw missing();
    }

    @Override
    public byte[] prove(byte[] secretKey, byte[] message) {
      throw missing();
    }

    @Override
    public Optional<byte[]> verify(byte[] verificationKey, byte[] message, byte[] proof) {
      throw missing();
    }

    @Override
    public Optional<byte[]> proofToHash(byte[] proof) {
      throw missing();
    }

    private IllegalStateException missing() {
      return new IllegalStateException(
          "no VRF backend is installed. The :crypto module is pure-JVM (ADR-0008) and has no ECVRF"
              + " implementation to fall back on; put the crypto-ffi-sodium module on the"
              + " classpath (its SodiumVrfBackend registers itself as a ServiceLoader provider),"
              + " or install one explicitly with Vrf.setBackend(...) before first use.",
          cause);
    }
  }

  /**
   * The installed backend. <b>Static mutable state, deliberately:</b> the same process-wide "crypto
   * provider" pattern as {@link Ed25519#setBackend}, selected <em>once at startup</em> (before any
   * VRF operation) and effectively immutable thereafter; {@code volatile} makes the post-init value
   * visible to all threads. {@code null} means "not resolved yet" — the first use runs {@link
   * #discover()}.
   */
  private static volatile Backend backend;

  /**
   * Latch, mirroring {@link Ed25519}: set the first time a <em>real</em> backend serves a call.
   * Once the VRF has been relied upon, {@link #setBackend} refuses to swap it for a different
   * implementation — two VRF implementations that disagreed on a single proof would split bean's
   * accept set from the network's, and a mid-run swap would make that divergence invisible. A
   * failed discovery does not latch, so a fake can still be installed after an unavailable backend
   * has thrown.
   */
  private static final AtomicBoolean vrfUsed = new AtomicBoolean(false);

  private Vrf() {}

  /**
   * Install the VRF backend. Call once at startup, before any VRF operation. Re-installing the same
   * implementation is an idempotent no-op; swapping to a different implementation after the VRF has
   * already been used throws {@link IllegalStateException} (the backend is latched).
   */
  // synchronized (parity with Ed25519.setBackend, LOWLVL-11): closes the setBackend-vs-setBackend
  // check-then-act race. The install-before-first-use contract still governs setBackend-vs-use.
  public static synchronized void setBackend(Backend newBackend) {
    Objects.requireNonNull(newBackend, "backend must not be null");
    Backend current = backend;
    boolean relied = vrfUsed.get() && current != null && !(current instanceof Unavailable);
    if (relied && newBackend.getClass() != current.getClass()) {
      throw new IllegalStateException(
          "VRF backend is latched after first use: the consensus VRF must be installed once at"
              + " startup, before any proof is produced or verified. Refusing to swap "
              + current.getClass().getName()
              + " for "
              + newBackend.getClass().getName()
              + " mid-run.");
    }
    backend = newBackend;
  }

  /**
   * Reset to "not resolved" and release the latch. Package-private: for tests that legitimately
   * swap the backend; never call from production code.
   */
  static void resetBackendForTesting() {
    backend = null;
    vrfUsed.set(false);
  }

  /** The class name of the backend currently in force — for diagnostics and seam assertions. */
  public static String backendName() {
    return resolve().getClass().getName();
  }

  /** Deterministically derive a VRF key pair from a {@link #SEED_SIZE}-byte seed. */
  public static KeyPair keypairFromSeed(byte[] seed) {
    return use().keypairFromSeed(seed);
  }

  /** Produce a VRF proof ({@link #PROOF_SIZE} bytes) of {@code message} (deterministic). */
  public static byte[] prove(byte[] secretKey, byte[] message) {
    return use().prove(secretKey, message);
  }

  /**
   * Verify {@code proof} of {@code message} under {@code verificationKey}, returning the {@link
   * #OUTPUT_SIZE}-byte output if (and only if) it is valid.
   */
  public static Optional<byte[]> verify(byte[] verificationKey, byte[] message, byte[] proof) {
    return use().verify(verificationKey, message, proof);
  }

  /**
   * The VRF output of a proof, without verification (used after a separate verify), or empty when
   * the proof does not decode to one — upstream's {@code outputFromProof :: Proof -> Maybe Output}
   * (HC78). It used to throw, a trap for a caller deriving an output from a wire proof.
   */
  public static Optional<byte[]> proofToHash(byte[] proof) {
    return use().proofToHash(proof);
  }

  /** The backend for an actual operation: resolves if needed, then latches. */
  private static Backend use() {
    Backend b = resolve();
    // Only a real backend latches; an unavailable one is about to throw, and latching it would
    // block the very setBackend call that would fix the situation.
    if (!(b instanceof Unavailable) && !vrfUsed.get()) {
      vrfUsed.compareAndSet(false, true);
    }
    return b;
  }

  private static Backend resolve() {
    Backend b = backend;
    return b != null ? b : discover();
  }

  /**
   * Resolve a provider from the classpath. Loaded through {@code Vrf}'s own classloader rather than
   * the thread context one so the result is deterministic — and so a test that loads {@code Vrf} in
   * a classloader without {@code crypto-ffi-sodium} genuinely finds nothing.
   */
  private static synchronized Backend discover() {
    Backend already = backend;
    if (already != null) {
      return already;
    }
    Backend found;
    try {
      found =
          ServiceLoader.load(Backend.class, Vrf.class.getClassLoader())
              .findFirst()
              .orElseGet(() -> new Unavailable(null));
    } catch (Throwable t) {
      // A provider that cannot initialise (no libsodium on the loader path) must not surface as a
      // ServiceConfigurationError from an unrelated call site; carry it as the cause instead.
      found = new Unavailable(t);
    }
    backend = found;
    return found;
  }
}
