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
package com.zw3rk.bean.crypto.sodium;

import com.zw3rk.bean.crypto.Vrf;
import java.lang.foreign.Arena;
import java.lang.foreign.FunctionDescriptor;
import java.lang.foreign.Linker;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.SymbolLookup;
import java.lang.foreign.ValueLayout;
import java.lang.invoke.MethodHandle;
import java.util.Objects;
import java.util.Optional;

/**
 * The Praos VRF (ECVRF-ED25519-SHA512-Elligator2, IETF <strong>draft-03</strong>) bound to the IOG
 * {@code libsodium-vrf} fork through the Foreign Function &amp; Memory API. This is the one
 * cryptographic primitive we cannot compose from BouncyCastle (rule 10). draft-03 is what
 * StandardCrypto's {@code PraosVRF} uses on the wire — {@code cardano-base}'s {@code
 * Cardano.Crypto.VRF.Praos} binds {@code crypto_vrf_ietfdraft03_*} and a Conway header's {@code
 * vrf_cert} carries an <strong>80-byte proof</strong> + 64-byte output (verified against a live
 * node, 2026-06; <em>not</em> the 128-byte batch-compat variant, which is a separate type). Sizes
 * are queried from the library at load.
 *
 * <p>This is the raw binding. Consensus does not call it directly — it goes through {@link Vrf},
 * whose {@link Vrf.Backend} this module implements in {@link SodiumVrfBackend} — so that a
 * VRF-dependent path can be exercised with a fake backend and no native library present.
 *
 * <p>The native library is loaded and {@code sodium_init()} is run once in a static initializer;
 * the resolved downcall handles are process-global (loading the library per call would be absurd —
 * documented deliberate global state). Calls require {@code --enable-native-access} (set by the
 * build) and the library on the loader path ({@code DYLD_FALLBACK_LIBRARY_PATH} / {@code
 * LD_LIBRARY_PATH}, set by the nix dev shell).
 */
public final class SodiumVrf {

  // Sizes are queried from the library, not hardcoded. draft-03: proof 80B, output 64B; the
  // public/secret/seed sizes are the shared Ed25519 sizes (32/64/32), queried via the draft-13
  // symbols since they are identical across variants.
  public static final int PUBLIC_KEY_SIZE;
  public static final int SECRET_KEY_SIZE;
  public static final int SEED_SIZE;
  public static final int PROOF_SIZE;
  public static final int OUTPUT_SIZE;

  private static final MethodHandle SEED_KEYPAIR;
  private static final MethodHandle PROVE;
  private static final MethodHandle VERIFY;
  private static final MethodHandle PROOF_TO_HASH;

  static {
    Linker linker = Linker.nativeLinker();
    // Resolve libsodium to an absolute path (CRY-1) — see SodiumLibrary: a bare leaf name fails to
    // dlopen in a hardened-runtime forked JVM on macOS even though the nix shell exports the path.
    SymbolLookup sodium = SodiumLibrary.load();
    MethodHandle init =
        downcall(linker, sodium, "sodium_init", FunctionDescriptor.of(ValueLayout.JAVA_INT));
    try {
      int rc = (int) init.invoke();
      if (rc < 0) {
        throw new IllegalStateException("sodium_init() failed: " + rc);
      }
    } catch (Throwable t) {
      throw new ExceptionInInitializerError(t);
    }
    PUBLIC_KEY_SIZE = sizeOf(linker, sodium, "crypto_vrf_ietfdraft13_publickeybytes");
    SECRET_KEY_SIZE = sizeOf(linker, sodium, "crypto_vrf_ietfdraft13_secretkeybytes");
    SEED_SIZE = sizeOf(linker, sodium, "crypto_vrf_ietfdraft13_seedbytes");
    PROOF_SIZE = sizeOf(linker, sodium, "crypto_vrf_ietfdraft03_bytes");
    OUTPUT_SIZE = sizeOf(linker, sodium, "crypto_vrf_ietfdraft03_outputbytes");
    // Fail fast on an ABI mismatch. The pk/sk/seed sizes are read from the draft-13 symbols
    // (equal to draft-03's today) while prove/verify below are draft-03; a libsodium-vrf whose
    // sizes differed would otherwise feed mis-sized buffers to the native ops. Pin the draft-03
    // contract (proof 80B / output 64B — the 128B draft-13 batch-compat is not on the wire).
    // Pinned against the facade's constants rather than against literals, so the sizes :crypto
    // publishes to consensus and the sizes this binding queries from libsodium cannot drift apart.
    requireSize("public key", PUBLIC_KEY_SIZE, Vrf.PUBLIC_KEY_SIZE);
    requireSize("secret key", SECRET_KEY_SIZE, Vrf.SECRET_KEY_SIZE);
    requireSize("seed", SEED_SIZE, Vrf.SEED_SIZE);
    requireSize("proof", PROOF_SIZE, Vrf.PROOF_SIZE);
    requireSize("output", OUTPUT_SIZE, Vrf.OUTPUT_SIZE);
    var ptr = ValueLayout.ADDRESS;
    var i32 = ValueLayout.JAVA_INT;
    var i64 = ValueLayout.JAVA_LONG;
    SEED_KEYPAIR =
        downcall(
            linker,
            sodium,
            "crypto_vrf_ietfdraft03_keypair_from_seed",
            FunctionDescriptor.of(i32, ptr, ptr, ptr));
    PROVE =
        downcall(
            linker,
            sodium,
            "crypto_vrf_ietfdraft03_prove",
            FunctionDescriptor.of(i32, ptr, ptr, ptr, i64));
    VERIFY =
        downcall(
            linker,
            sodium,
            "crypto_vrf_ietfdraft03_verify",
            FunctionDescriptor.of(i32, ptr, ptr, ptr, ptr, i64));
    PROOF_TO_HASH =
        downcall(
            linker,
            sodium,
            "crypto_vrf_ietfdraft03_proof_to_hash",
            FunctionDescriptor.of(i32, ptr, ptr));
  }

  private SodiumVrf() {}

  /**
   * Per-thread native scratch for the allocation-light path — the exact {@code
   * ThreadLocal<Scratch>} pattern from {@code SodiumEd25519}: pre-allocated {@code output}/{@code
   * pk}/{@code proof} segments in one automatic arena, plus a growable {@code msg} buffer in its
   * own automatic arena (so a grown buffer does not pin the ones it superseded for the thread's
   * life).
   *
   * <p>Used only on platform threads (the bounded pools); per-connection <em>virtual</em> threads
   * allocate a fresh confined arena per call so churning short-lived connections cannot accumulate
   * native scratch. Both paths run the identical copies + downcall, so results are byte-identical.
   */
  static final class Scratch {
    final Arena arena = Arena.ofAuto();
    final MemorySegment output = arena.allocate(OUTPUT_SIZE);
    final MemorySegment pk = arena.allocate(PUBLIC_KEY_SIZE);
    final MemorySegment proof = arena.allocate(PROOF_SIZE);
    MemorySegment msg = Arena.ofAuto().allocate(64);
    long msgCapacity = 64;

    MemorySegment message(int length) {
      int need = Math.max(1, length); // a valid pointer even for an empty message
      if (need > msgCapacity) {
        // T150: grow geometrically (matching SodiumBlake2b.Scratch.input) — exact-need growth
        // re-allocates on every new maximum, so a ramp of message sizes costs O(n²) copies.
        long cap = Math.max(need, msgCapacity * 2);
        msg = Arena.ofAuto().allocate(cap);
        msgCapacity = cap;
      }
      return msg;
    }
  }

  private static final ThreadLocal<Scratch> SCRATCH = ThreadLocal.withInitial(Scratch::new);

  /** Deterministically derive a VRF key pair from a 32-byte seed. */
  public static Vrf.KeyPair keypairFromSeed(byte[] seed) {
    Objects.requireNonNull(seed, "seed must not be null");
    require(seed.length == SEED_SIZE, "seed must be " + SEED_SIZE + " bytes");
    try (Arena arena = Arena.ofConfined()) {
      MemorySegment pk = arena.allocate(PUBLIC_KEY_SIZE);
      MemorySegment sk = arena.allocate(SECRET_KEY_SIZE);
      MemorySegment seedSeg = copyIn(arena, seed);
      try {
        int rc = (int) SEED_KEYPAIR.invoke(pk, sk, seedSeg);
        if (rc != 0) {
          throw new IllegalStateException("crypto_vrf_ietfdraft03_keypair_from_seed failed: " + rc);
        }
        return new Vrf.KeyPair(
            pk.toArray(ValueLayout.JAVA_BYTE), sk.toArray(ValueLayout.JAVA_BYTE));
      } finally {
        // Wipe the native secret buffers (the 64-byte secret key + the copied-in 32-byte seed)
        // before the confined arena frees them, so freed native pages retain no live VRF key
        // material (LOWLVL-10). Runs on every path — the returned KeyPair holds independent heap
        // copies, so the result is byte-identical. pk is public and left as-is.
        seedSeg.fill((byte) 0);
        sk.fill((byte) 0);
      }
    } catch (Throwable t) {
      throw asUnchecked(t);
    }
  }

  /**
   * Produce a VRF proof ({@link #PROOF_SIZE} bytes) of {@code message} under {@code secretKey}
   * (deterministic).
   */
  public static byte[] prove(byte[] secretKey, byte[] message) {
    Objects.requireNonNull(secretKey, "secretKey must not be null");
    Objects.requireNonNull(message, "message must not be null");
    require(
        secretKey.length == SECRET_KEY_SIZE, "secret key must be " + SECRET_KEY_SIZE + " bytes");
    try (Arena arena = Arena.ofConfined()) {
      MemorySegment proof = arena.allocate(PROOF_SIZE);
      MemorySegment sk = copyIn(arena, secretKey);
      MemorySegment msg = copyIn(arena, message);
      try {
        int rc = (int) PROVE.invoke(proof, sk, msg, (long) message.length);
        if (rc != 0) {
          throw new IllegalStateException("VRF prove failed: " + rc);
        }
        return proof.toArray(ValueLayout.JAVA_BYTE);
      } finally {
        // Wipe the copied-in secret-key buffer before the confined arena frees it (LOWLVL-10). The
        // proof output and the (public) message are not secret; only the secret key is sensitive.
        // The returned proof is read out above, so the result is byte-identical.
        sk.fill((byte) 0);
      }
    } catch (Throwable t) {
      throw asUnchecked(t);
    }
  }

  /**
   * Verify {@code proof} of {@code message} under {@code verificationKey}, returning the 64-byte
   * VRF output if (and only if) it is valid.
   */
  public static Optional<byte[]> verify(byte[] verificationKey, byte[] message, byte[] proof) {
    if (verificationKey == null || message == null || proof == null) {
      return Optional.empty();
    }
    if (verificationKey.length != PUBLIC_KEY_SIZE || proof.length != PROOF_SIZE) {
      return Optional.empty();
    }
    try {
      if (Thread.currentThread().isVirtual()) {
        try (Arena arena = Arena.ofConfined()) {
          MemorySegment output = arena.allocate(OUTPUT_SIZE);
          MemorySegment pk = copyIn(arena, verificationKey);
          MemorySegment proofSeg = copyIn(arena, proof);
          MemorySegment msg = copyIn(arena, message);
          int rc = (int) VERIFY.invoke(output, pk, proofSeg, msg, (long) message.length);
          return rc == 0 ? Optional.of(output.toArray(ValueLayout.JAVA_BYTE)) : Optional.empty();
        }
      }
      Scratch s = SCRATCH.get();
      MemorySegment msgSeg = s.message(message.length);
      MemorySegment.copy(
          verificationKey, 0, s.pk, ValueLayout.JAVA_BYTE, 0, verificationKey.length);
      MemorySegment.copy(proof, 0, s.proof, ValueLayout.JAVA_BYTE, 0, proof.length);
      MemorySegment.copy(message, 0, msgSeg, ValueLayout.JAVA_BYTE, 0, message.length);
      int rc = (int) VERIFY.invoke(s.output, s.pk, s.proof, msgSeg, (long) message.length);
      return rc == 0 ? Optional.of(s.output.toArray(ValueLayout.JAVA_BYTE)) : Optional.empty();
    } catch (Throwable t) {
      return Optional.empty();
    }
  }

  /**
   * The 64-byte VRF output of a proof, without verification (used after a separate verify), or
   * empty when the proof does not decode to one. HC78: upstream's {@code outputFromProof :: Proof
   * -> Maybe Output} (cardano-base fbfb3f05 cardano-crypto-praos Cardano/Crypto/VRF/Praos.hs:514-
   * 522); a malformed proof used to throw {@link IllegalStateException}. A native-call failure
   * still throws: that is not a verdict on the proof.
   */
  public static Optional<byte[]> proofToHash(byte[] proof) {
    Objects.requireNonNull(proof, "proof must not be null");
    require(proof.length == PROOF_SIZE, "proof must be " + PROOF_SIZE + " bytes");
    try {
      if (Thread.currentThread().isVirtual()) {
        try (Arena arena = Arena.ofConfined()) {
          MemorySegment output = arena.allocate(OUTPUT_SIZE);
          MemorySegment proofSeg = copyIn(arena, proof);
          int rc = (int) PROOF_TO_HASH.invoke(output, proofSeg);
          return rc == 0 ? Optional.of(output.toArray(ValueLayout.JAVA_BYTE)) : Optional.empty();
        }
      }
      Scratch s = SCRATCH.get();
      MemorySegment.copy(proof, 0, s.proof, ValueLayout.JAVA_BYTE, 0, proof.length);
      int rc = (int) PROOF_TO_HASH.invoke(s.output, s.proof);
      return rc == 0 ? Optional.of(s.output.toArray(ValueLayout.JAVA_BYTE)) : Optional.empty();
    } catch (Throwable t) {
      throw asUnchecked(t);
    }
  }

  /**
   * Fail fast at class init if a queried native size does not match the expected draft-03 value.
   */
  private static void requireSize(String what, int actual, int expected) {
    if (actual != expected) {
      throw new ExceptionInInitializerError(
          "libsodium VRF "
              + what
              + " size "
              + actual
              + " != expected draft-03 "
              + expected
              + " (wrong libsodium-vrf ABI?)");
    }
  }

  private static int sizeOf(Linker linker, SymbolLookup lookup, String name) {
    try {
      long size =
          (long)
              downcall(linker, lookup, name, FunctionDescriptor.of(ValueLayout.JAVA_LONG)).invoke();
      return Math.toIntExact(size);
    } catch (Throwable t) {
      throw new ExceptionInInitializerError(t);
    }
  }

  private static MethodHandle downcall(
      Linker linker, SymbolLookup lookup, String name, FunctionDescriptor descriptor) {
    MemorySegment symbol =
        lookup
            .find(name)
            .orElseThrow(() -> new IllegalStateException("missing libsodium symbol: " + name));
    return linker.downcallHandle(symbol, descriptor);
  }

  /**
   * Copy {@code bytes} into an arena-allocated {@link MemorySegment}. Uses {@code Math.max(1,
   * bytes.length)} because the FFM API on some JDK versions rejects {@code arena.allocate(0)}, so
   * zero-length arrays get a 1-byte allocation whose first byte is never read — the {@code
   * MemorySegment.copy} length is {@code bytes.length} (0).
   */
  private static MemorySegment copyIn(Arena arena, byte[] bytes) {
    MemorySegment segment = arena.allocate(Math.max(1, bytes.length));
    MemorySegment.copy(bytes, 0, segment, ValueLayout.JAVA_BYTE, 0, bytes.length);
    return segment;
  }

  private static void require(boolean condition, String message) {
    if (!condition) {
      throw new IllegalArgumentException(message);
    }
  }

  private static RuntimeException asUnchecked(Throwable t) {
    return t instanceof RuntimeException re
        ? re
        : new IllegalStateException("VRF native call failed", t);
  }
}
