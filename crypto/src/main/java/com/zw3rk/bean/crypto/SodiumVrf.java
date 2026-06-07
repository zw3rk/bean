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

import java.lang.foreign.Arena;
import java.lang.foreign.FunctionDescriptor;
import java.lang.foreign.Linker;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.SymbolLookup;
import java.lang.foreign.ValueLayout;
import java.lang.invoke.MethodHandle;
import java.util.Optional;

/**
 * The Praos VRF (ECVRF-ED25519-SHA512-Elligator2, IETF draft-13 batch-compatible) bound to the IOG
 * {@code libsodium-vrf} fork through the Foreign Function &amp; Memory API. This is the one
 * cryptographic primitive we cannot compose from BouncyCastle (rule 10). The proof
 * (batch-compatible) and 64-byte output sizes are queried from the library at load
 * (see {@link #PROOF_SIZE}), since the batch-compat proof is larger than the
 * standard 80-byte ietfdraft13 proof.
 *
 * <p>The native library is loaded and {@code sodium_init()} is run once in a static initializer;
 * the resolved downcall handles are process-global (loading the library per call would be absurd —
 * documented deliberate global state). Calls require {@code --enable-native-access} (set by the
 * build) and the library on the loader path ({@code DYLD_FALLBACK_LIBRARY_PATH} / {@code
 * LD_LIBRARY_PATH}, set by the nix dev shell).
 */
public final class SodiumVrf {

  // Sizes are queried from the library, not hardcoded: the batch-compatible
  // proof (crypto_vrf_ietfdraft13_bytes_batchcompat) is larger than the standard
  // 80-byte ietfdraft13 proof, so a hardcoded 80 would overflow on prove.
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
    SymbolLookup sodium =
        SymbolLookup.libraryLookup(System.mapLibraryName("sodium"), Arena.global());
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
    PROOF_SIZE = sizeOf(linker, sodium, "crypto_vrf_ietfdraft13_bytes_batchcompat");
    OUTPUT_SIZE = sizeOf(linker, sodium, "crypto_vrf_ietfdraft13_outputbytes");
    var ptr = ValueLayout.ADDRESS;
    var i32 = ValueLayout.JAVA_INT;
    var i64 = ValueLayout.JAVA_LONG;
    SEED_KEYPAIR =
        downcall(
            linker, sodium, "crypto_vrf_seed_keypair", FunctionDescriptor.of(i32, ptr, ptr, ptr));
    PROVE =
        downcall(
            linker,
            sodium,
            "crypto_vrf_ietfdraft13_prove_batchcompat",
            FunctionDescriptor.of(i32, ptr, ptr, ptr, i64));
    VERIFY =
        downcall(
            linker,
            sodium,
            "crypto_vrf_ietfdraft13_verify_batchcompat",
            FunctionDescriptor.of(i32, ptr, ptr, ptr, ptr, i64));
    PROOF_TO_HASH =
        downcall(
            linker,
            sodium,
            "crypto_vrf_ietfdraft13_proof_to_hash_batchcompat",
            FunctionDescriptor.of(i32, ptr, ptr));
  }

  private SodiumVrf() {}

  /** A VRF key pair: the 32-byte verification key and the 64-byte secret key. */
  public record KeyPair(byte[] verificationKey, byte[] secretKey) {}

  /** Deterministically derive a VRF key pair from a 32-byte seed. */
  public static KeyPair keypairFromSeed(byte[] seed) {
    require(seed.length == SEED_SIZE, "seed must be " + SEED_SIZE + " bytes");
    try (Arena arena = Arena.ofConfined()) {
      MemorySegment pk = arena.allocate(PUBLIC_KEY_SIZE);
      MemorySegment sk = arena.allocate(SECRET_KEY_SIZE);
      MemorySegment seedSeg = copyIn(arena, seed);
      int rc = (int) SEED_KEYPAIR.invoke(pk, sk, seedSeg);
      if (rc != 0) {
        throw new IllegalStateException("crypto_vrf_seed_keypair failed: " + rc);
      }
      return new KeyPair(pk.toArray(ValueLayout.JAVA_BYTE), sk.toArray(ValueLayout.JAVA_BYTE));
    } catch (Throwable t) {
      throw asUnchecked(t);
    }
  }

  /** Produce a VRF proof ({@link #PROOF_SIZE} bytes) of {@code message} under {@code secretKey} (deterministic). */
  public static byte[] prove(byte[] secretKey, byte[] message) {
    require(
        secretKey.length == SECRET_KEY_SIZE, "secret key must be " + SECRET_KEY_SIZE + " bytes");
    try (Arena arena = Arena.ofConfined()) {
      MemorySegment proof = arena.allocate(PROOF_SIZE);
      MemorySegment sk = copyIn(arena, secretKey);
      MemorySegment msg = copyIn(arena, message);
      int rc = (int) PROVE.invoke(proof, sk, msg, (long) message.length);
      if (rc != 0) {
        throw new IllegalStateException("VRF prove failed: " + rc);
      }
      return proof.toArray(ValueLayout.JAVA_BYTE);
    } catch (Throwable t) {
      throw asUnchecked(t);
    }
  }

  /**
   * Verify {@code proof} of {@code message} under {@code verificationKey}, returning the 64-byte
   * VRF output if (and only if) it is valid.
   */
  public static Optional<byte[]> verify(byte[] verificationKey, byte[] message, byte[] proof) {
    if (verificationKey.length != PUBLIC_KEY_SIZE || proof.length != PROOF_SIZE) {
      return Optional.empty();
    }
    try (Arena arena = Arena.ofConfined()) {
      MemorySegment output = arena.allocate(OUTPUT_SIZE);
      MemorySegment pk = copyIn(arena, verificationKey);
      MemorySegment proofSeg = copyIn(arena, proof);
      MemorySegment msg = copyIn(arena, message);
      int rc = (int) VERIFY.invoke(output, pk, proofSeg, msg, (long) message.length);
      return rc == 0 ? Optional.of(output.toArray(ValueLayout.JAVA_BYTE)) : Optional.empty();
    } catch (Throwable t) {
      throw asUnchecked(t);
    }
  }

  /** The 64-byte VRF output of a proof, without verification (used after a separate verify). */
  public static byte[] proofToHash(byte[] proof) {
    require(proof.length == PROOF_SIZE, "proof must be " + PROOF_SIZE + " bytes");
    try (Arena arena = Arena.ofConfined()) {
      MemorySegment output = arena.allocate(OUTPUT_SIZE);
      MemorySegment proofSeg = copyIn(arena, proof);
      int rc = (int) PROOF_TO_HASH.invoke(output, proofSeg);
      if (rc != 0) {
        throw new IllegalStateException("VRF proof_to_hash failed: " + rc);
      }
      return output.toArray(ValueLayout.JAVA_BYTE);
    } catch (Throwable t) {
      throw asUnchecked(t);
    }
  }

  /** Query a no-argument {@code size_t} constant function (e.g. {@code ..._bytes_batchcompat}). */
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
