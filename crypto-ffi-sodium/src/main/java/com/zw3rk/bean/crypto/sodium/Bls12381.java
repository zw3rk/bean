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

import java.lang.foreign.Arena;
import java.lang.foreign.FunctionDescriptor;
import java.lang.foreign.Linker;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.SymbolLookup;
import java.lang.foreign.ValueLayout;
import java.lang.invoke.MethodHandle;
import java.math.BigInteger;
import java.util.List;

/**
 * BLS12-381 group + pairing operations for the Plutus {@code bls12_381_*} builtins, bound to
 * <b>supranational/blst</b> via the Foreign Function &amp; Memory API.
 *
 * <p>Rule 10 (crypto only from libraries, never roll our own): {@code blst} is the exact library
 * Cardano's {@code cardano-crypto-class} and the PluC reference evaluator use, so results are
 * byte-identical to the on-chain semantics by construction. This replaces the earlier hand-rolled
 * pure-Java tower-field implementation, which could never match the IETF hash-to-curve suite or the
 * optimal-ate pairing.
 *
 * <p>Native access is confined to {@code crypto-ffi-sodium} (ADR-0008), alongside {@link
 * com.zw3rk.bean.crypto.sodium.SodiumVrf}.
 *
 * <p>Encodings follow CIP-0381 / the Plutus value representation:
 *
 * <ul>
 *   <li>G1 element: 48-byte ZCash compressed form.
 *   <li>G2 element: 96-byte ZCash compressed form.
 *   <li>Miller-loop result: the opaque 576-byte {@code blst_fp12} struct (its internal Montgomery
 *       layout — only ever produced and consumed by blst, never serialized to a golden vector).
 * </ul>
 *
 * <p>Thread-safe: handles are immutable {@code static final}; every call uses its own confined
 * {@link Arena}.
 */
public final class Bls12381 {

  private Bls12381() {}

  // ---- BLS12-381 scalar field (group) order r -------------------------------

  /** Order of the prime-order subgroups G1, G2 (and the scalar field Fr). */
  static final BigInteger R =
      new BigInteger("73eda753299d7d483339d80809a1d80553bda402fffe5bfeffffffff00000001", 16);

  // ---- blst struct sizes (bytes), from blst.h -------------------------------

  private static final long FP = 48; // 384-bit field element
  private static final long P1_AFFINE = 2 * FP; // {fp x, y}            = 96
  private static final long P1 = 3 * FP; // {fp x, y, z}         = 144
  private static final long P2_AFFINE = 4 * FP; // {fp2 x, y}           = 192
  private static final long P2 = 6 * FP; // {fp2 x, y, z}        = 288
  private static final long FP12 = 12 * FP; // {fp6 c0, c1}         = 576
  private static final int COMP_G1 = 48;
  private static final int COMP_G2 = 96;
  private static final int UNCOMP_G1 = 96; // blst_p1_affine_serialize output
  private static final int UNCOMP_G2 = 192; // blst_p2_affine_serialize output
  private static final int ML_RESULT = (int) FP12;
  private static final long SCALAR = 32; // blst_scalar (256-bit secret key)

  // ---- blst BLST_ERROR codes ------------------------------------------------

  private static final int BLST_SUCCESS = 0;

  /** ZCash compressed-point encoding flag for the point at infinity (bit 6 of the first byte). */
  private static final int INFINITY_FLAG = 0x40;

  // ---- FFM binding ----------------------------------------------------------

  private static final Linker LINKER = Linker.nativeLinker();
  private static final SymbolLookup LOOKUP;

  private static final MethodHandle P1_UNCOMPRESS,
      P1_COMPRESS,
      P1_AFFINE_COMPRESS,
      P1_AFFINE_SERIALIZE,
      P1_AFFINE_UNSERIALIZE,
      P1_AFFINE_IS_INF,
      P1_FROM_AFFINE,
      P1_TO_AFFINE,
      P1_ADD,
      P1_MULT,
      P1_CNEG,
      P1_AFFINE_IS_EQUAL,
      P1_IN_G1,
      P1_AFFINE_IN_G1,
      P1_GENERATOR,
      HASH_TO_G1;
  private static final MethodHandle P2_UNCOMPRESS,
      P2_COMPRESS,
      P2_AFFINE_COMPRESS,
      P2_AFFINE_SERIALIZE,
      P2_AFFINE_UNSERIALIZE,
      P2_AFFINE_IS_INF,
      P2_FROM_AFFINE,
      P2_TO_AFFINE,
      P2_ADD,
      P2_MULT,
      P2_CNEG,
      P2_AFFINE_IS_EQUAL,
      P2_IN_G2,
      P2_AFFINE_IN_G2,
      HASH_TO_G2,
      P2_GENERATOR;
  private static final MethodHandle MILLER_LOOP, FP12_MUL, FP12_FINALVERIFY;

  // L-VFLOOD: the two halves of FP12_FINALVERIFY, so one pairing value can be compared against
  // many.
  private static final MethodHandle FINAL_EXP, FP12_IS_EQUAL;

  // ---- min_sig key generation (Mithril STM signer side) ---------------------
  // blst_keygen (draft-irtf-cfrg-bls-signature KeyGen) + the big-endian scalar serializer that
  // yields the canonical 32-byte secret key. This is the sole net-new native op for the signer.
  private static final MethodHandle KEYGEN, BENDIAN_FROM_SCALAR;

  static {
    // HC76: resolved like libsodium (absolute from the library-path env when found), not by the
    // bare leaf name a forked hardened-runtime JVM cannot dlopen.
    String lib = SodiumLibrary.resolvePath("cardano.bean.libblst.path", "blst", System::getenv);
    LOOKUP = SymbolLookup.libraryLookup(lib, Arena.global());
    try {
      // G1
      P1_UNCOMPRESS =
          bind(
              "blst_p1_uncompress",
              FunctionDescriptor.of(
                  ValueLayout.JAVA_INT, ValueLayout.ADDRESS, ValueLayout.ADDRESS));
      P1_COMPRESS = bindVoid("blst_p1_compress", ValueLayout.ADDRESS, ValueLayout.ADDRESS);
      P1_AFFINE_COMPRESS =
          bindVoid("blst_p1_affine_compress", ValueLayout.ADDRESS, ValueLayout.ADDRESS);
      P1_AFFINE_SERIALIZE =
          bindVoid("blst_p1_affine_serialize", ValueLayout.ADDRESS, ValueLayout.ADDRESS);
      P1_AFFINE_UNSERIALIZE =
          bind(
              "blst_p1_deserialize",
              FunctionDescriptor.of(
                  ValueLayout.JAVA_INT, ValueLayout.ADDRESS, ValueLayout.ADDRESS));
      P1_AFFINE_IS_INF =
          bind(
              "blst_p1_affine_is_inf",
              FunctionDescriptor.of(ValueLayout.JAVA_BOOLEAN, ValueLayout.ADDRESS));
      P1_FROM_AFFINE = bindVoid("blst_p1_from_affine", ValueLayout.ADDRESS, ValueLayout.ADDRESS);
      P1_TO_AFFINE = bindVoid("blst_p1_to_affine", ValueLayout.ADDRESS, ValueLayout.ADDRESS);
      P1_ADD =
          bindVoid(
              "blst_p1_add_or_double",
              ValueLayout.ADDRESS,
              ValueLayout.ADDRESS,
              ValueLayout.ADDRESS);
      P1_MULT =
          bindVoid(
              "blst_p1_mult",
              ValueLayout.ADDRESS,
              ValueLayout.ADDRESS,
              ValueLayout.ADDRESS,
              ValueLayout.JAVA_LONG);
      P1_CNEG = bindVoid("blst_p1_cneg", ValueLayout.ADDRESS, ValueLayout.JAVA_BOOLEAN);
      P1_AFFINE_IS_EQUAL =
          bind(
              "blst_p1_affine_is_equal",
              FunctionDescriptor.of(
                  ValueLayout.JAVA_BOOLEAN, ValueLayout.ADDRESS, ValueLayout.ADDRESS));
      P1_IN_G1 =
          bind(
              "blst_p1_in_g1",
              FunctionDescriptor.of(ValueLayout.JAVA_BOOLEAN, ValueLayout.ADDRESS));
      P1_AFFINE_IN_G1 =
          bind(
              "blst_p1_affine_in_g1",
              FunctionDescriptor.of(ValueLayout.JAVA_BOOLEAN, ValueLayout.ADDRESS));
      HASH_TO_G1 =
          bindVoid(
              "blst_hash_to_g1",
              ValueLayout.ADDRESS,
              ValueLayout.ADDRESS,
              ValueLayout.JAVA_LONG,
              ValueLayout.ADDRESS,
              ValueLayout.JAVA_LONG,
              ValueLayout.ADDRESS,
              ValueLayout.JAVA_LONG);
      // const blst_p1 *blst_p1_generator(void) — the G1 base point (min_sig PoP k2 = g1·sk).
      P1_GENERATOR = bind("blst_p1_generator", FunctionDescriptor.of(ValueLayout.ADDRESS));
      // G2
      P2_UNCOMPRESS =
          bind(
              "blst_p2_uncompress",
              FunctionDescriptor.of(
                  ValueLayout.JAVA_INT, ValueLayout.ADDRESS, ValueLayout.ADDRESS));
      P2_COMPRESS = bindVoid("blst_p2_compress", ValueLayout.ADDRESS, ValueLayout.ADDRESS);
      P2_AFFINE_COMPRESS =
          bindVoid("blst_p2_affine_compress", ValueLayout.ADDRESS, ValueLayout.ADDRESS);
      P2_AFFINE_SERIALIZE =
          bindVoid("blst_p2_affine_serialize", ValueLayout.ADDRESS, ValueLayout.ADDRESS);
      P2_AFFINE_UNSERIALIZE =
          bind(
              "blst_p2_deserialize",
              FunctionDescriptor.of(
                  ValueLayout.JAVA_INT, ValueLayout.ADDRESS, ValueLayout.ADDRESS));
      P2_AFFINE_IS_INF =
          bind(
              "blst_p2_affine_is_inf",
              FunctionDescriptor.of(ValueLayout.JAVA_BOOLEAN, ValueLayout.ADDRESS));
      P2_FROM_AFFINE = bindVoid("blst_p2_from_affine", ValueLayout.ADDRESS, ValueLayout.ADDRESS);
      P2_TO_AFFINE = bindVoid("blst_p2_to_affine", ValueLayout.ADDRESS, ValueLayout.ADDRESS);
      P2_ADD =
          bindVoid(
              "blst_p2_add_or_double",
              ValueLayout.ADDRESS,
              ValueLayout.ADDRESS,
              ValueLayout.ADDRESS);
      P2_MULT =
          bindVoid(
              "blst_p2_mult",
              ValueLayout.ADDRESS,
              ValueLayout.ADDRESS,
              ValueLayout.ADDRESS,
              ValueLayout.JAVA_LONG);
      P2_CNEG = bindVoid("blst_p2_cneg", ValueLayout.ADDRESS, ValueLayout.JAVA_BOOLEAN);
      P2_AFFINE_IS_EQUAL =
          bind(
              "blst_p2_affine_is_equal",
              FunctionDescriptor.of(
                  ValueLayout.JAVA_BOOLEAN, ValueLayout.ADDRESS, ValueLayout.ADDRESS));
      P2_IN_G2 =
          bind(
              "blst_p2_in_g2",
              FunctionDescriptor.of(ValueLayout.JAVA_BOOLEAN, ValueLayout.ADDRESS));
      P2_AFFINE_IN_G2 =
          bind(
              "blst_p2_affine_in_g2",
              FunctionDescriptor.of(ValueLayout.JAVA_BOOLEAN, ValueLayout.ADDRESS));
      HASH_TO_G2 =
          bindVoid(
              "blst_hash_to_g2",
              ValueLayout.ADDRESS,
              ValueLayout.ADDRESS,
              ValueLayout.JAVA_LONG,
              ValueLayout.ADDRESS,
              ValueLayout.JAVA_LONG,
              ValueLayout.ADDRESS,
              ValueLayout.JAVA_LONG);
      P2_GENERATOR = bind("blst_p2_generator", FunctionDescriptor.of(ValueLayout.ADDRESS));
      // Pairing
      MILLER_LOOP =
          bindVoid(
              "blst_miller_loop", ValueLayout.ADDRESS, ValueLayout.ADDRESS, ValueLayout.ADDRESS);
      FP12_MUL =
          bindVoid("blst_fp12_mul", ValueLayout.ADDRESS, ValueLayout.ADDRESS, ValueLayout.ADDRESS);
      FP12_FINALVERIFY =
          bind(
              "blst_fp12_finalverify",
              FunctionDescriptor.of(
                  ValueLayout.JAVA_BOOLEAN, ValueLayout.ADDRESS, ValueLayout.ADDRESS));
      //   void blst_final_exp(blst_fp12 *ret, const blst_fp12 *f)
      //   bool blst_fp12_is_equal(const blst_fp12 *a, const blst_fp12 *b)
      FINAL_EXP = bindVoid("blst_final_exp", ValueLayout.ADDRESS, ValueLayout.ADDRESS);
      FP12_IS_EQUAL =
          bind(
              "blst_fp12_is_equal",
              FunctionDescriptor.of(
                  ValueLayout.JAVA_BOOLEAN, ValueLayout.ADDRESS, ValueLayout.ADDRESS));
      // Key generation:
      //   void blst_keygen(blst_scalar *out, const byte *IKM, size_t, const byte *info, size_t)
      //   void blst_bendian_from_scalar(byte out[32], const blst_scalar *)
      KEYGEN =
          bindVoid(
              "blst_keygen",
              ValueLayout.ADDRESS,
              ValueLayout.ADDRESS,
              ValueLayout.JAVA_LONG,
              ValueLayout.ADDRESS,
              ValueLayout.JAVA_LONG);
      BENDIAN_FROM_SCALAR =
          bindVoid("blst_bendian_from_scalar", ValueLayout.ADDRESS, ValueLayout.ADDRESS);
    } catch (Throwable e) {
      throw new ExceptionInInitializerError("failed to bind libblst: " + e.getMessage());
    }
  }

  private static MethodHandle bind(String symbol, FunctionDescriptor fd) {
    return LINKER.downcallHandle(
        LOOKUP
            .find(symbol)
            .orElseThrow(() -> new IllegalStateException("libblst missing symbol: " + symbol)),
        fd);
  }

  private static MethodHandle bindVoid(String symbol, ValueLayout... args) {
    return bind(symbol, FunctionDescriptor.ofVoid(args));
  }

  // ===========================================================================
  // G1 operations
  // ===========================================================================

  public static byte[] g1Add(byte[] a, byte[] b) {
    try (Arena arena = Arena.ofConfined()) {
      MemorySegment out = arena.allocate(P1);
      add1(out, decodeG1Jac(arena, a), decodeG1Jac(arena, b));
      return compressG1(arena, out);
    } catch (Throwable t) {
      throw rethrow("bls12_381_G1_add", t);
    }
  }

  public static byte[] g1Neg(byte[] a) {
    try (Arena arena = Arena.ofConfined()) {
      MemorySegment p = decodeG1Jac(arena, a);
      P1_CNEG.invokeExact(p, true);
      return compressG1(arena, p);
    } catch (Throwable t) {
      throw rethrow("bls12_381_G1_neg", t);
    }
  }

  public static byte[] g1ScalarMul(byte[] a, BigInteger s) {
    try (Arena arena = Arena.ofConfined()) {
      MemorySegment p = decodeG1Jac(arena, a);
      MemorySegment scalar = arena.allocate(32);
      try {
        writeScalarLE(scalar, s);
        MemorySegment out = arena.allocate(P1);
        P1_MULT.invokeExact(out, p, scalar, 255L);
        return compressG1(arena, out);
      } finally {
        scalar.fill((byte) 0);
      }
    } catch (Throwable t) {
      throw rethrow("bls12_381_G1_scalarMul", t);
    }
  }

  /**
   * Multi-scalar multiplication (CIP-133): {@code Σ scalars[i]·points[i]}. The arrays are equal
   * length (the caller truncates to the shorter and bounds each scalar). An empty input yields the
   * identity (point at infinity), so the accumulator starts there. Computed as single scalar-mults
   * + additions — correct and reuses the bound blst primitives; Pippenger ({@code
   * blst_p1s_mult_pippenger}) is a later performance refinement.
   */
  public static byte[] g1MultiScalarMul(BigInteger[] scalars, byte[][] points) {
    try (Arena arena = Arena.ofConfined()) {
      MemorySegment acc = arena.allocate(P1); // zeroed blst_p1 == point at infinity (identity)
      int n = Math.min(scalars.length, points.length); // doc contract: truncate to the shorter
      MemorySegment term = n > 0 ? arena.allocate(P1) : null;
      MemorySegment next = n > 0 ? arena.allocate(P1) : null;
      MemorySegment scalarSeg = n > 0 ? arena.allocate(32) : null; // zeroed, reused per scalar
      try {
        // Decode scratch, allocated once: the per-point decode reuses it instead of allocating
        // input/affine/jacobian segments per element.
        MemorySegment in = n > 0 ? arena.allocate(COMP_G1) : null;
        MemorySegment affine = n > 0 ? arena.allocate(P1_AFFINE) : null;
        MemorySegment jac = n > 0 ? arena.allocate(P1) : null;
        for (int i = 0; i < n; i++) {
          scalarSeg.fill((byte) 0);
          writeScalarLE(scalarSeg, scalars[i]);
          decodeG1JacInto(in, affine, jac, points[i]);
          P1_MULT.invokeExact(term, jac, scalarSeg, 255L);
          P1_ADD.invokeExact(next, acc, term);
          MemorySegment tmp = acc;
          acc = next;
          next = tmp;
        }
        return compressG1(arena, acc);
      } finally {
        if (scalarSeg != null) {
          scalarSeg.fill((byte) 0);
        }
      }
    } catch (Throwable t) {
      throw rethrow("bls12_381_G1_multiScalarMul", t);
    }
  }

  public static boolean g1Equal(byte[] a, byte[] b) {
    try (Arena arena = Arena.ofConfined()) {
      return (boolean)
          P1_AFFINE_IS_EQUAL.invokeExact(decodeG1Affine(arena, a), decodeG1Affine(arena, b));
    } catch (Throwable t) {
      throw rethrow("bls12_381_G1_equal", t);
    }
  }

  public static byte[] g1Compress(byte[] elem) {
    try (Arena arena = Arena.ofConfined()) {
      MemorySegment out = arena.allocate(COMP_G1);
      P1_AFFINE_COMPRESS.invokeExact(out, decodeG1Affine(arena, elem));
      return out.toArray(ValueLayout.JAVA_BYTE);
    } catch (Throwable t) {
      throw rethrow("bls12_381_G1_compress", t);
    }
  }

  /**
   * Decode + validate (encoding, on-curve, subgroup) a 48-byte compressed G1 point, returning the
   * canonical compressed bytes. The subgroup check is the one the on-curve {@code uncompress} alone
   * does not perform.
   */
  public static byte[] g1Uncompress(byte[] bytes) {
    try (Arena arena = Arena.ofConfined()) {
      MemorySegment affine = uncompressG1Raw(arena, bytes);
      if (!(boolean) P1_AFFINE_IN_G1.invokeExact(affine)) {
        throw new IllegalArgumentException("bls12_381_G1_uncompress: point not in subgroup G1");
      }
      MemorySegment out = arena.allocate(COMP_G1);
      P1_AFFINE_COMPRESS.invokeExact(out, affine);
      byte[] compressed = out.toArray(ValueLayout.JAVA_BYTE);
      cacheG1Affine(compressed, affine);
      return compressed;
    } catch (Throwable t) {
      throw rethrow("bls12_381_G1_uncompress", t);
    }
  }

  /**
   * Compress a 96-byte uncompressed G1 point ({@code blst_p1_affine_serialize} output — {@code x ‖
   * y}, big-endian, the form the rc-2026w49 ledger carries pool proofs of possession in) to the
   * canonical 48-byte compressed point. Deserialization checks the encoding names an on-curve
   * point; the point at infinity is rejected and subgroup membership is then checked explicitly —
   * the decode half of cardano-base's {@code rawDecodeFixedSized} for {@code PossessionProofDSIGN}
   * (infinity rejection) plus the subgroup check verification performs.
   */
  public static byte[] g1CompressSerialized(byte[] bytes) {
    // One decoder for the W49 uncompressed forms: the fully-validating g1CompressUnserialized
    // (on-curve,
    // non-infinity, subgroup). Kept as the wire-side name.
    return g1CompressUnserialized(bytes);
  }

  /**
   * Whether {@code bytes} is a 48-byte compressed G1 point in the prime-order subgroup: exactly
   * cardano-base's {@code blsUncompress} for a signature ({@code blst_p1_uncompress}, then {@code
   * blst_p1_affine_in_g1}; {@code EllipticCurve/BLS12_381/Internal.hs:949-960} at c1e1ed8d7, the
   * revision ouroboros-consensus d91b35575 pins), which is what upstream's {@code
   * rawDecodeFixedSized} for {@code SigDSIGN} runs. The identity is accepted, as there. No
   * compression round-trip, no cache entry, no exception on the reject path: a relay calls it once
   * per vote it forwards.
   */
  public static boolean g1IsSubgroupPoint(byte[] bytes) {
    if (bytes == null || bytes.length != COMP_G1) {
      return false;
    }
    try (Arena arena = Arena.ofConfined()) {
      MemorySegment in = arena.allocate(COMP_G1);
      MemorySegment.copy(bytes, 0, in, ValueLayout.JAVA_BYTE, 0, COMP_G1);
      MemorySegment affine = arena.allocate(P1_AFFINE);
      if ((int) P1_UNCOMPRESS.invokeExact(affine, in) != BLST_SUCCESS) {
        return false;
      }
      return (boolean) P1_AFFINE_IN_G1.invokeExact(affine);
    } catch (Throwable t) {
      throw rethrow("bls12_381_G1_isSubgroupPoint", t);
    }
  }

  /**
   * Validate a 48-byte compressed G1 signature (length, non-identity, on-curve, subgroup — {@link
   * #checkedG1Affine}) and return its 96-byte uncompressed serialization in a single arena — the
   * fused validate-then-serialize behind {@code hashSigs}, without the intermediate compressed
   * round-trip.
   */
  static byte[] g1SerializeValidated(byte[] sig) {
    if (sig.length != COMP_G1) {
      throw new IllegalArgumentException("G1 point must be " + COMP_G1 + " bytes");
    }
    if ((sig[0] & INFINITY_FLAG) != 0) {
      throw new IllegalArgumentException("G1 point is the identity (point at infinity)");
    }
    try (Arena arena = Arena.ofConfined()) {
      MemorySegment affine = uncompressG1(arena, sig);
      if (!(boolean) P1_AFFINE_IN_G1.invokeExact(affine)) {
        throw new IllegalArgumentException("bls12_381_G1_uncompress: point not in subgroup G1");
      }
      MemorySegment out = arena.allocate(UNCOMP_G1);
      P1_AFFINE_SERIALIZE.invokeExact(out, affine);
      return out.toArray(ValueLayout.JAVA_BYTE);
    } catch (Throwable t) {
      throw rethrow("bls12_381_G1_serialize", t);
    }
  }

  /**
   * Serialize a G1 element to its <b>96-byte uncompressed</b> form ({@code
   * blst_p1_affine_serialize} — {@code x ‖ y}, big-endian). Input is the canonical 48-byte
   * compressed point. This is the {@code Signature::serialize()} blst-rust produces; Leios
   * certificate hashing ({@code hash_sigs}) is defined over these uncompressed bytes, so a
   * byte-exact certificate needs this form, not the compressed wire bytes.
   */
  public static byte[] g1Serialize(byte[] elem) {
    try (Arena arena = Arena.ofConfined()) {
      MemorySegment out = arena.allocate(UNCOMP_G1);
      P1_AFFINE_SERIALIZE.invokeExact(out, decodeG1Affine(arena, elem));
      return out.toArray(ValueLayout.JAVA_BYTE);
    } catch (Throwable t) {
      throw rethrow("bls12_381_G1_serialize", t);
    }
  }

  public static byte[] g1HashToGroup(byte[] msg, byte[] dst) {
    return g1HashToGroup(msg, dst, null);
  }

  /**
   * As {@link #g1HashToGroup(byte[], byte[])}, with blst's {@code aug} augmentation passed straight
   * to hash-to-curve instead of concatenating it onto the message first. A {@code null}
   * augmentation hashes exactly as the 2-arg form.
   */
  public static byte[] g1HashToGroup(byte[] msg, byte[] dst, byte[] aug) {
    try (Arena arena = Arena.ofConfined()) {
      MemorySegment out = arena.allocate(P1);
      MemorySegment m = optBytes(arena, msg);
      MemorySegment d = optBytes(arena, dst);
      MemorySegment a = optBytes(arena, aug);
      HASH_TO_G1.invokeExact(out, m, (long) len(msg), d, (long) len(dst), a, (long) len(aug));
      return compressG1(arena, out);
    } catch (Throwable t) {
      throw rethrow("bls12_381_G1_hashToGroup", t);
    }
  }

  public static byte[] g1HashToGroup(byte[] msg) {
    return g1HashToGroup(msg, new byte[0]);
  }

  /**
   * Compressed (48-byte) G1 generator. Mithril's min_sig proof-of-possession needs {@code k2 =
   * g1_generator · sk} ({@code scalar_to_pk_in_g1}); this exposes the base point the same way
   * {@link #g2Generator()} exposes the G2 generator.
   */
  /**
   * Whether {@code bytes} is a 96-byte compressed G2 point in the prime-order subgroup: the G2
   * twin of {@link #g1IsSubgroupPoint}. The identity is accepted, as there; callers that must refuse
   * it check the infinity flag first. No exception on the reject path.
   */
  public static boolean g2IsSubgroupPoint(byte[] bytes) {
    if (bytes == null || bytes.length != COMP_G2) {
      return false;
    }
    try (Arena arena = Arena.ofConfined()) {
      MemorySegment in = arena.allocate(COMP_G2);
      MemorySegment.copy(bytes, 0, in, ValueLayout.JAVA_BYTE, 0, COMP_G2);
      MemorySegment affine = arena.allocate(P2_AFFINE);
      if ((int) P2_UNCOMPRESS.invokeExact(affine, in) != BLST_SUCCESS) {
        return false;
      }
      return (boolean) P2_AFFINE_IN_G2.invokeExact(affine);
    } catch (Throwable t) {
      throw rethrow("bls12_381_G2_isSubgroupPoint", t);
    }
  }

  public static byte[] g1Generator() {
    try (Arena arena = Arena.ofConfined()) {
      MemorySegment gen = (MemorySegment) P1_GENERATOR.invokeExact();
      MemorySegment out = arena.allocate(COMP_G1);
      P1_COMPRESS.invokeExact(out, gen);
      return out.toArray(ValueLayout.JAVA_BYTE);
    } catch (Throwable t) {
      throw rethrow("bls12_381_G1_generator", t);
    }
  }

  // ===========================================================================
  // G2 operations
  // ===========================================================================

  public static byte[] g2Add(byte[] a, byte[] b) {
    try (Arena arena = Arena.ofConfined()) {
      MemorySegment out = arena.allocate(P2);
      add2(out, decodeG2Jac(arena, a), decodeG2Jac(arena, b));
      return compressG2(arena, out);
    } catch (Throwable t) {
      throw rethrow("bls12_381_G2_add", t);
    }
  }

  public static byte[] g2Neg(byte[] a) {
    try (Arena arena = Arena.ofConfined()) {
      MemorySegment p = decodeG2Jac(arena, a);
      P2_CNEG.invokeExact(p, true);
      return compressG2(arena, p);
    } catch (Throwable t) {
      throw rethrow("bls12_381_G2_neg", t);
    }
  }

  public static byte[] g2ScalarMul(byte[] a, BigInteger s) {
    try (Arena arena = Arena.ofConfined()) {
      MemorySegment p = decodeG2Jac(arena, a);
      MemorySegment scalar = arena.allocate(32);
      try {
        writeScalarLE(scalar, s);
        MemorySegment out = arena.allocate(P2);
        P2_MULT.invokeExact(out, p, scalar, 255L);
        return compressG2(arena, out);
      } finally {
        scalar.fill((byte) 0);
      }
    } catch (Throwable t) {
      throw rethrow("bls12_381_G2_scalarMul", t);
    }
  }

  /** Multi-scalar multiplication over G2 (CIP-133); see {@link #g1MultiScalarMul}. */
  public static byte[] g2MultiScalarMul(BigInteger[] scalars, byte[][] points) {
    try (Arena arena = Arena.ofConfined()) {
      MemorySegment acc = arena.allocate(P2); // zeroed blst_p2 == point at infinity (identity)
      int n = Math.min(scalars.length, points.length); // doc contract: truncate to the shorter
      MemorySegment term = n > 0 ? arena.allocate(P2) : null;
      MemorySegment next = n > 0 ? arena.allocate(P2) : null;
      MemorySegment scalarSeg = n > 0 ? arena.allocate(32) : null; // zeroed, reused per scalar
      try {
        // Decode scratch, allocated once: the per-point decode reuses it instead of allocating
        // input/affine/jacobian segments per element.
        MemorySegment in = n > 0 ? arena.allocate(COMP_G2) : null;
        MemorySegment affine = n > 0 ? arena.allocate(P2_AFFINE) : null;
        MemorySegment jac = n > 0 ? arena.allocate(P2) : null;
        for (int i = 0; i < n; i++) {
          scalarSeg.fill((byte) 0);
          writeScalarLE(scalarSeg, scalars[i]);
          decodeG2JacInto(in, affine, jac, points[i]);
          P2_MULT.invokeExact(term, jac, scalarSeg, 255L);
          P2_ADD.invokeExact(next, acc, term);
          MemorySegment tmp = acc;
          acc = next;
          next = tmp;
        }
        return compressG2(arena, acc);
      } finally {
        if (scalarSeg != null) {
          scalarSeg.fill((byte) 0);
        }
      }
    } catch (Throwable t) {
      throw rethrow("bls12_381_G2_multiScalarMul", t);
    }
  }

  public static boolean g2Equal(byte[] a, byte[] b) {
    try (Arena arena = Arena.ofConfined()) {
      return (boolean)
          P2_AFFINE_IS_EQUAL.invokeExact(decodeG2Affine(arena, a), decodeG2Affine(arena, b));
    } catch (Throwable t) {
      throw rethrow("bls12_381_G2_equal", t);
    }
  }

  public static byte[] g2Compress(byte[] elem) {
    try (Arena arena = Arena.ofConfined()) {
      MemorySegment out = arena.allocate(COMP_G2);
      P2_AFFINE_COMPRESS.invokeExact(out, decodeG2Affine(arena, elem));
      return out.toArray(ValueLayout.JAVA_BYTE);
    } catch (Throwable t) {
      throw rethrow("bls12_381_G2_compress", t);
    }
  }

  public static byte[] g2Uncompress(byte[] bytes) {
    try (Arena arena = Arena.ofConfined()) {
      MemorySegment affine = uncompressG2Raw(arena, bytes);
      if (!(boolean) P2_AFFINE_IN_G2.invokeExact(affine)) {
        throw new IllegalArgumentException("bls12_381_G2_uncompress: point not in subgroup G2");
      }
      MemorySegment out = arena.allocate(COMP_G2);
      P2_AFFINE_COMPRESS.invokeExact(out, affine);
      byte[] compressed = out.toArray(ValueLayout.JAVA_BYTE);
      cacheG2Affine(compressed, affine);
      return compressed;
    } catch (Throwable t) {
      throw rethrow("bls12_381_G2_uncompress", t);
    }
  }

  /**
   * Compress a 192-byte uncompressed G2 point ({@code blst_p2_affine_serialize} output — {@code x ‖
   * y} over Fp2, big-endian, the form the rc-2026w49 ledger carries pool keys in) to the canonical
   * 96-byte compressed point. Deserialization checks the encoding names an on-curve point; subgroup
   * membership is then checked explicitly, exactly as {@link #g2Uncompress} validates the 96-byte
   * form.
   */
  public static byte[] g2CompressSerialized(byte[] bytes) {
    // One decoder for the W49 uncompressed forms: the fully-validating g2CompressUnserialized
    // (on-curve,
    // non-infinity, subgroup). Kept as the wire-side name; it now also refuses the point
    // at infinity, as cardano-base's 192-byte verkey decode does (BLS12_381/Internal.hs:467-479).
    return g2CompressUnserialized(bytes);
  }

  /**
   * Serialize a G2 element to its <b>192-byte uncompressed</b> form ({@code
   * blst_p2_affine_serialize} — {@code x ‖ y} over Fp2, big-endian). Input is the canonical 96-byte
   * compressed point. This is the {@code PublicKey::serialize()} blst-rust produces; the Leios
   * proof of possession ({@code make_pop}/{@code check_pop}) signs over these 192 uncompressed
   * bytes.
   */
  public static byte[] g2Serialize(byte[] elem) {
    try (Arena arena = Arena.ofConfined()) {
      MemorySegment out = arena.allocate(UNCOMP_G2);
      P2_AFFINE_SERIALIZE.invokeExact(out, decodeG2Affine(arena, elem));
      return out.toArray(ValueLayout.JAVA_BYTE);
    } catch (Throwable t) {
      throw rethrow("bls12_381_G2_serialize", t);
    }
  }

  /**
   * Decode a 192-byte <b>uncompressed</b> G2 point (cardano-ledger <a
   * href="https://github.com/IntersectMBO/cardano-ledger/pull/6290">#6290</a> {@code
   * decodeUncheckedPoint}): the point must be on the curve and must not be infinity; subgroup
   * membership is NOT checked here — verification checks it (the W49 pool-registration rule runs
   * the proof of possession before the key is ever used). Returns the canonical 192-byte
   * serialization.
   */
  public static byte[] g2UnserializeUnchecked(byte[] bytes) {
    try (Arena arena = Arena.ofConfined()) {
      MemorySegment affine = unserializeG2Raw(arena, bytes);
      if ((boolean) P2_AFFINE_IS_INF.invokeExact(affine)) {
        throw new IllegalArgumentException(
            "bls12_381_G2_unserialize: point is the identity (point at infinity)");
      }
      MemorySegment out = arena.allocate(UNCOMP_G2);
      P2_AFFINE_SERIALIZE.invokeExact(out, affine);
      return out.toArray(ValueLayout.JAVA_BYTE);
    } catch (Throwable t) {
      throw rethrow("bls12_381_G2_unserialize", t);
    }
  }

  /**
   * Decode a 96-byte <b>uncompressed</b> G1 point (the W49 {@code bls_possession_proof}): on-curve
   * and non-infinity, no subgroup check — the W49 counterpart of {@link #g2UnserializeUnchecked}.
   * Returns the canonical 96-byte serialization.
   */
  public static byte[] g1UnserializeUnchecked(byte[] bytes) {
    try (Arena arena = Arena.ofConfined()) {
      MemorySegment affine = unserializeG1Raw(arena, bytes);
      if ((boolean) P1_AFFINE_IS_INF.invokeExact(affine)) {
        throw new IllegalArgumentException(
            "bls12_381_G1_unserialize: point is the identity (point at infinity)");
      }
      MemorySegment out = arena.allocate(UNCOMP_G1);
      P1_AFFINE_SERIALIZE.invokeExact(out, affine);
      return out.toArray(ValueLayout.JAVA_BYTE);
    } catch (Throwable t) {
      throw rethrow("bls12_381_G1_unserialize", t);
    }
  }

  /**
   * Compress a 192-byte uncompressed G2 point to its canonical 96-byte form, checking on-curve,
   * non-infinity AND subgroup membership — the fully-validating bridge the W49 proof-of-possession
   * verification uses before running the existing compressed pairing path.
   */
  public static byte[] g2CompressUnserialized(byte[] bytes) {
    try (Arena arena = Arena.ofConfined()) {
      MemorySegment affine = unserializeG2Raw(arena, bytes);
      if ((boolean) P2_AFFINE_IS_INF.invokeExact(affine)) {
        throw new IllegalArgumentException(
            "bls12_381_G2_unserialize: point is the identity (point at infinity)");
      }
      if (!(boolean) P2_AFFINE_IN_G2.invokeExact(affine)) {
        throw new IllegalArgumentException("bls12_381_G2_unserialize: point not in subgroup G2");
      }
      MemorySegment out = arena.allocate(COMP_G2);
      P2_AFFINE_COMPRESS.invokeExact(out, affine);
      return out.toArray(ValueLayout.JAVA_BYTE);
    } catch (Throwable t) {
      throw rethrow("bls12_381_G2_unserialize", t);
    }
  }

  /**
   * Compress a 96-byte uncompressed G1 point to its canonical 48-byte form, checking on-curve,
   * non-infinity AND subgroup membership — the W49 counterpart of {@link #g2CompressUnserialized},
   * for {@code bls_possession_proof} values.
   */
  public static byte[] g1CompressUnserialized(byte[] bytes) {
    try (Arena arena = Arena.ofConfined()) {
      MemorySegment affine = unserializeG1Raw(arena, bytes);
      if ((boolean) P1_AFFINE_IS_INF.invokeExact(affine)) {
        throw new IllegalArgumentException(
            "bls12_381_G1_unserialize: point is the identity (point at infinity)");
      }
      if (!(boolean) P1_AFFINE_IN_G1.invokeExact(affine)) {
        throw new IllegalArgumentException("bls12_381_G1_unserialize: point not in subgroup G1");
      }
      MemorySegment out = arena.allocate(COMP_G1);
      P1_AFFINE_COMPRESS.invokeExact(out, affine);
      return out.toArray(ValueLayout.JAVA_BYTE);
    } catch (Throwable t) {
      throw rethrow("bls12_381_G1_unserialize", t);
    }
  }

  public static byte[] g2HashToGroup(byte[] msg, byte[] dst) {
    try (Arena arena = Arena.ofConfined()) {
      MemorySegment out = arena.allocate(P2);
      MemorySegment m = optBytes(arena, msg);
      MemorySegment d = optBytes(arena, dst);
      HASH_TO_G2.invokeExact(out, m, (long) len(msg), d, (long) len(dst), MemorySegment.NULL, 0L);
      return compressG2(arena, out);
    } catch (Throwable t) {
      throw rethrow("bls12_381_G2_hashToGroup", t);
    }
  }

  public static byte[] g2HashToGroup(byte[] msg) {
    return g2HashToGroup(msg, new byte[0]);
  }

  /** Compressed (96-byte) G2 generator — used by tests. */
  public static byte[] g2Generator() {
    try (Arena arena = Arena.ofConfined()) {
      MemorySegment gen = (MemorySegment) P2_GENERATOR.invokeExact();
      MemorySegment out = arena.allocate(COMP_G2);
      P2_COMPRESS.invokeExact(out, gen);
      return out.toArray(ValueLayout.JAVA_BYTE);
    } catch (Throwable t) {
      throw rethrow("bls12_381_G2_generator", t);
    }
  }

  // ===========================================================================
  // Pairing
  // ===========================================================================

  /**
   * Optimal-ate Miller loop of a G1 and G2 element; returns the opaque {@code blst_fp12} (576
   * bytes). blst takes (Q=G2, P=G1) — note the swap.
   */
  public static byte[] millerLoop(byte[] g1, byte[] g2) {
    try (Arena arena = Arena.ofConfined()) {
      MemorySegment p = decodeG1Affine(arena, g1);
      MemorySegment q = decodeG2Affine(arena, g2);
      MemorySegment out = arena.allocate(FP12);
      MILLER_LOOP.invokeExact(out, q, p);
      return out.toArray(ValueLayout.JAVA_BYTE);
    } catch (Throwable t) {
      throw rethrow("bls12_381_millerLoop", t);
    }
  }

  public static byte[] mulMlResult(byte[] a, byte[] b) {
    try (Arena arena = Arena.ofConfined()) {
      MemorySegment out = arena.allocate(FP12);
      FP12_MUL.invokeExact(out, fp12(arena, a), fp12(arena, b));
      return out.toArray(ValueLayout.JAVA_BYTE);
    } catch (Throwable t) {
      throw rethrow("bls12_381_mulMlResult", t);
    }
  }

  /**
   * Whether the final exponentiations of the two Miller-loop results agree — the pairing equality
   * check {@code e(...) == e(...)}.
   */
  public static boolean finalVerify(byte[] a, byte[] b) {
    try (Arena arena = Arena.ofConfined()) {
      return (boolean) FP12_FINALVERIFY.invokeExact(fp12(arena, a), fp12(arena, b));
    } catch (Throwable t) {
      throw rethrow("bls12_381_finalVerify", t);
    }
  }

  /**
   * The final exponentiation of a Miller-loop result — the GT element {@code e(P, Q)} itself (blst
   * {@code blst_final_exp}). {@link #finalVerify}{@code (a, b)} holds exactly when {@code
   * fp12Equal(finalExp(a), finalExp(b))}; computing the two halves separately lets one pairing
   * value be compared against many (L-VFLOOD).
   */
  public static byte[] finalExp(byte[] mlResult) {
    try (Arena arena = Arena.ofConfined()) {
      MemorySegment out = arena.allocate(FP12);
      FINAL_EXP.invokeExact(out, fp12(arena, mlResult));
      return out.toArray(ValueLayout.JAVA_BYTE);
    } catch (Throwable t) {
      throw rethrow("bls12_381_finalExp", t);
    }
  }

  /** Equality of two {@code blst_fp12} values (blst {@code blst_fp12_is_equal}). */
  public static boolean fp12Equal(byte[] a, byte[] b) {
    try (Arena arena = Arena.ofConfined()) {
      return (boolean) FP12_IS_EQUAL.invokeExact(fp12(arena, a), fp12(arena, b));
    } catch (Throwable t) {
      throw rethrow("bls12_381_fp12Equal", t);
    }
  }

  // ===========================================================================
  // Fused single-Arena vote/certificate helpers (perf)
  // ===========================================================================
  //
  // The vote/certificate composites in SodiumBlsVote used to be spelled as chains of the
  // single-op primitives above — each opening its own confined arena and round-tripping every
  // intermediate point through its compressed encoding (validate → compress → uncompress →
  // operate → compress, per point per op). These helpers perform each composite in ONE
  // Arena.ofConfined() over native structs. Package-private: only SodiumBlsVote calls them.
  //
  // <p>Validation is exactly the single-op path's: the compressed-length checks (with the same
  // messages and the NullPointerException on a null point), the {@code (pt[0] & INFINITY_FLAG)
  // == 0} identity checks, the uncompress {@code == BLST_SUCCESS} checks, and the
  // affine-in-subgroup checks. Only the ALLOCATION pattern changes: what the behaviour was
  // (bytes, verdicts, thrown vs returned outcomes) is what it stays.

  /**
   * Uncompress and subgroup-check a compressed G1 point, returning its affine struct. Throws on a
   * null point (NullPointerException), a wrong length, an identity point, an undecodable point, or
   * a point outside the subgroup; the subgroup-failure message duplicates {@link #g1Uncompress}'s
   * and must stay in sync with it.
   */
  private static MemorySegment checkedG1Affine(Arena arena, byte[] pt) {
    MemorySegment in = arena.allocate(COMP_G1);
    MemorySegment affine = arena.allocate(P1_AFFINE);
    checkedG1AffineInto(in, affine, pt);
    return affine;
  }

  /**
   * {@link #checkedG1Affine} into caller-owned segments: validates {@code pt} (length, non-identity
   * — a {@code null} point fails with a NullPointerException, as before), copies it into the
   * pre-allocated {@code in}, and uncompresses + subgroup-checks into the pre-allocated {@code
   * affine}. Lets multi-point loops reuse one segment pair instead of allocating per element.
   * Throws exactly as {@link #checkedG1Affine} does, including the rethrow operation.
   */
  private static void checkedG1AffineInto(MemorySegment in, MemorySegment affine, byte[] pt) {
    if (pt.length != COMP_G1) {
      throw new IllegalArgumentException("G1 point must be " + COMP_G1 + " bytes");
    }
    if ((pt[0] & INFINITY_FLAG) != 0) {
      throw new IllegalArgumentException("G1 point is the identity (point at infinity)");
    }
    try {
      MemorySegment.copy(pt, 0, in, ValueLayout.JAVA_BYTE, 0, COMP_G1);
      int err = (int) P1_UNCOMPRESS.invokeExact(affine, in);
      if (err != BLST_SUCCESS) {
        throw new IllegalArgumentException(
            "bls12_381 G1 uncompress failed (blst error " + err + ")");
      }
      if (!(boolean) P1_AFFINE_IN_G1.invokeExact(affine)) {
        throw new IllegalArgumentException("bls12_381_G1_uncompress: point not in subgroup G1");
      }
    } catch (Throwable t) {
      throw rethrow("bls12_381_G1_uncompress", t);
    }
  }

  /**
   * Uncompress and subgroup-check a compressed G2 point, returning its affine struct. Throws on a
   * null point (NullPointerException), a wrong length, an identity point, an undecodable point, or
   * a point outside the subgroup; the subgroup-failure message duplicates {@link #g2Uncompress}'s
   * and must stay in sync with it.
   */
  private static MemorySegment checkedG2Affine(Arena arena, byte[] pt) {
    MemorySegment in = arena.allocate(COMP_G2);
    MemorySegment affine = arena.allocate(P2_AFFINE);
    checkedG2AffineInto(in, affine, pt);
    return affine;
  }

  /**
   * {@link #checkedG2Affine} into caller-owned segments: validates {@code pt} (length, non-identity
   * — a {@code null} point fails with a NullPointerException, as before), copies it into the
   * pre-allocated {@code in}, and uncompresses + subgroup-checks into the pre-allocated {@code
   * affine}. Lets multi-point loops reuse one segment pair instead of allocating per element.
   * Throws exactly as {@link #checkedG2Affine} does, including the rethrow operation.
   */
  private static void checkedG2AffineInto(MemorySegment in, MemorySegment affine, byte[] pt) {
    if (pt.length != COMP_G2) {
      throw new IllegalArgumentException("G2 point must be " + COMP_G2 + " bytes");
    }
    if ((pt[0] & INFINITY_FLAG) != 0) {
      throw new IllegalArgumentException("G2 point is the identity (point at infinity)");
    }
    try {
      MemorySegment.copy(pt, 0, in, ValueLayout.JAVA_BYTE, 0, COMP_G2);
      int err = (int) P2_UNCOMPRESS.invokeExact(affine, in);
      if (err != BLST_SUCCESS) {
        throw new IllegalArgumentException(
            "bls12_381 G2 uncompress failed (blst error " + err + ")");
      }
      if (!(boolean) P2_AFFINE_IN_G2.invokeExact(affine)) {
        throw new IllegalArgumentException("bls12_381_G2_uncompress: point not in subgroup G2");
      }
    } catch (Throwable t) {
      throw rethrow("bls12_381_G2_uncompress", t);
    }
  }

  /**
   * The pairing equality {@code e(H_dst(msg), pk) == e(sig, g2)} in a single arena: uncompress and
   * subgroup-check {@code pkG2} and {@code sigG1}, hash {@code msg} under {@code dst}, run the two
   * Miller loops and the final verification. Returns {@code false} on any malformed input, exactly
   * as the old validate + hash + millerLoop + finalVerify chain did behind its {@code catch
   * (RuntimeException) → false}; unexpected native failures propagate as unchecked, as {@link
   * #rethrow} surfaces them on the single-op path.
   *
   * @param g2Generator the compressed G2 generator (uncompressed once, in-arena, with no subgroup
   *     check — exactly how the chained {@code millerLoop(sig, G2_GENERATOR)} treated it)
   */
  static boolean verifyPairingUnderDst(
      byte[] pkG2, byte[] msg, byte[] dst, byte[] sigG1, byte[] g2Generator) {
    return verifyPairingUnderDst(pkG2, msg, dst, null, sigG1, g2Generator);
  }

  /**
   * As {@link #verifyPairingUnderDst(byte[], byte[], byte[], byte[], byte[])}, with blst's {@code
   * aug} augmentation passed straight to hash-to-curve instead of concatenating it onto the message
   * first. A {@code null} augmentation verifies exactly as the 5-arg form.
   */
  static boolean verifyPairingUnderDst(
      byte[] pkG2, byte[] msg, byte[] dst, byte[] aug, byte[] sigG1, byte[] g2Generator) {
    try (Arena arena = Arena.ofConfined()) {
      MemorySegment pkAff;
      try {
        pkAff = checkedG2Affine(arena, pkG2);
      } catch (RuntimeException invalid) {
        return false;
      }
      MemorySegment sigAff;
      try {
        sigAff = checkedG1Affine(arena, sigG1);
      } catch (RuntimeException invalid) {
        return false;
      }
      try {
        MemorySegment m = optBytes(arena, msg);
        MemorySegment d = optBytes(arena, dst);
        MemorySegment a = optBytes(arena, aug);
        MemorySegment hProj = arena.allocate(P1);
        HASH_TO_G1.invokeExact(hProj, m, (long) len(msg), d, (long) len(dst), a, (long) len(aug));
        // The hashed point converts straight from projective to affine (no subgroup check —
        // there was none on the chained g1HashToGroup + millerLoop path either).
        MemorySegment hAff = arena.allocate(P1_AFFINE);
        P1_TO_AFFINE.invokeExact(hAff, hProj);
        MemorySegment genAff = decodeG2Affine(arena, g2Generator);
        MemorySegment ml1 = arena.allocate(FP12);
        MemorySegment ml2 = arena.allocate(FP12);
        MILLER_LOOP.invokeExact(ml1, pkAff, hAff);
        MILLER_LOOP.invokeExact(ml2, genAff, sigAff);
        return (boolean) FP12_FINALVERIFY.invokeExact(ml1, ml2);
      } catch (Throwable t) {
        throw rethrow("bls12_381_finalVerify", t);
      }
    }
  }

  /**
   * Plain G1 sum of validated compressed points in one arena — the fused {@code foldG1}: every
   * input carries the {@link #checkedG1Affine} validation above, and {@code null} is returned when
   * the inputs cancel to the identity (CRY33-1), exactly as the chained adds did. The input must be
   * non-empty (callers reject the empty set before delegating, as before).
   */
  static byte[] foldValidG1(List<byte[]> points) {
    try (Arena arena = Arena.ofConfined()) {
      MemorySegment in = arena.allocate(COMP_G1);
      MemorySegment aff = arena.allocate(P1_AFFINE);
      MemorySegment acc = arena.allocate(P1);
      MemorySegment proj = arena.allocate(P1);
      for (int i = 0; i < points.size(); i++) {
        checkedG1AffineInto(in, aff, points.get(i));
        if (i == 0) {
          P1_FROM_AFFINE.invokeExact(acc, aff);
        } else {
          P1_FROM_AFFINE.invokeExact(proj, aff);
          P1_ADD.invokeExact(acc, acc, proj);
        }
      }
      byte[] out = compressG1(arena, acc);
      return (out[0] & INFINITY_FLAG) != 0 ? null : out;
    } catch (Throwable t) {
      throw rethrow("bls12_381_G1_add", t);
    }
  }

  /**
   * Plain G2 sum of validated compressed points in one arena — the fused {@code foldG2}; see {@link
   * #foldValidG1}.
   */
  static byte[] foldValidG2(List<byte[]> points) {
    try (Arena arena = Arena.ofConfined()) {
      MemorySegment in = arena.allocate(COMP_G2);
      MemorySegment aff = arena.allocate(P2_AFFINE);
      MemorySegment acc = arena.allocate(P2);
      MemorySegment proj = arena.allocate(P2);
      for (int i = 0; i < points.size(); i++) {
        checkedG2AffineInto(in, aff, points.get(i));
        if (i == 0) {
          P2_FROM_AFFINE.invokeExact(acc, aff);
        } else {
          P2_FROM_AFFINE.invokeExact(proj, aff);
          P2_ADD.invokeExact(acc, acc, proj);
        }
      }
      byte[] out = compressG2(arena, acc);
      return (out[0] & INFINITY_FLAG) != 0 ? null : out;
    } catch (Throwable t) {
      throw rethrow("bls12_381_G2_add", t);
    }
  }

  /**
   * {@code Σ scalars[i] · points[i]} in G1 in one arena — the fused {@code transformedSumG1}: every
   * point carries the {@link #checkedG1Affine} validation above, each scalar is reduced mod r into
   * 32 little-endian bytes exactly as {@code g1ScalarMul} does (a scalar of one skips the mult,
   * which is the identity — byte-identical), and an empty input returns {@code null}, exactly as
   * the chained scalar-mults and adds did.
   */
  static byte[] transformedSumValidG1(List<byte[]> points, BigInteger[] scalars) {
    if (points.isEmpty()) {
      return null;
    }
    try (Arena arena = Arena.ofConfined()) {
      MemorySegment in = arena.allocate(COMP_G1);
      MemorySegment aff = arena.allocate(P1_AFFINE);
      MemorySegment acc = arena.allocate(P1);
      MemorySegment proj = arena.allocate(P1);
      MemorySegment scalarSeg = arena.allocate(32); // zeroed, reused per scalar
      try {
        for (int i = 0; i < points.size(); i++) {
          checkedG1AffineInto(in, aff, points.get(i));
          P1_FROM_AFFINE.invokeExact(proj, aff);
          if (!BigInteger.ONE.equals(scalars[i])) {
            scalarSeg.fill((byte) 0);
            writeScalarLE(scalarSeg, scalars[i]);
            P1_MULT.invokeExact(proj, proj, scalarSeg, 255L);
          }
          if (i == 0) {
            MemorySegment.copy(proj, 0, acc, 0, P1);
          } else {
            P1_ADD.invokeExact(acc, acc, proj);
          }
        }
        // T131: like foldValidG1 — inputs that cancel to the identity must surface as null, never
        // as the compressed infinity (a certificate must never embed the point at infinity).
        byte[] out = compressG1(arena, acc);
        return (out[0] & INFINITY_FLAG) != 0 ? null : out;
      } finally {
        scalarSeg.fill((byte) 0);
      }
    } catch (Throwable t) {
      throw rethrow("bls12_381_G1_multiScalarMul", t);
    }
  }

  /**
   * {@code Σ scalars[i] · points[i]} in G2 in one arena — the fused {@code transformedSumG2}; see
   * {@link #transformedSumValidG1}.
   */
  static byte[] transformedSumValidG2(List<byte[]> points, BigInteger[] scalars) {
    if (points.isEmpty()) {
      return null;
    }
    try (Arena arena = Arena.ofConfined()) {
      MemorySegment in = arena.allocate(COMP_G2);
      MemorySegment aff = arena.allocate(P2_AFFINE);
      MemorySegment acc = arena.allocate(P2);
      MemorySegment proj = arena.allocate(P2);
      MemorySegment scalarSeg = arena.allocate(32); // zeroed, reused per scalar
      try {
        for (int i = 0; i < points.size(); i++) {
          checkedG2AffineInto(in, aff, points.get(i));
          P2_FROM_AFFINE.invokeExact(proj, aff);
          if (!BigInteger.ONE.equals(scalars[i])) {
            scalarSeg.fill((byte) 0);
            writeScalarLE(scalarSeg, scalars[i]);
            P2_MULT.invokeExact(proj, proj, scalarSeg, 255L);
          }
          if (i == 0) {
            MemorySegment.copy(proj, 0, acc, 0, P2);
          } else {
            P2_ADD.invokeExact(acc, acc, proj);
          }
        }
        // T131: like foldValidG2 — inputs that cancel to the identity must surface as null, never
        // as the compressed infinity (a certificate must never embed the point at infinity).
        byte[] out = compressG2(arena, acc);
        return (out[0] & INFINITY_FLAG) != 0 ? null : out;
      } finally {
        scalarSeg.fill((byte) 0);
      }
    } catch (Throwable t) {
      throw rethrow("bls12_381_G2_multiScalarMul", t);
    }
  }

  /**
   * {@code finalExp(millerLoop(sigG1, g2Generator))} in a single arena: the validated-G1 signature
   * is uncompressed and subgroup-checked once, the G2 generator uncompressed without a subgroup
   * check (exactly as the chained {@code millerLoop} treated it), then one Miller loop and one
   * final exponentiation. Package-private: only SodiumBlsVote calls it.
   */
  static byte[] finalExpMillerLoopValidG1(byte[] sigG1, byte[] g2Generator) {
    try (Arena arena = Arena.ofConfined()) {
      MemorySegment sigAff = checkedG1Affine(arena, sigG1);
      MemorySegment genAff = decodeG2Affine(arena, g2Generator);
      MemorySegment ml = arena.allocate(FP12);
      MemorySegment out = arena.allocate(FP12);
      MILLER_LOOP.invokeExact(ml, genAff, sigAff);
      FINAL_EXP.invokeExact(out, ml);
      return out.toArray(ValueLayout.JAVA_BYTE);
    } catch (Throwable t) {
      throw rethrow("bls12_381_finalExp", t);
    }
  }

  /**
   * {@code finalExp(millerLoop(hG1, pkG2))} in a single arena: the validated-G2 key is uncompressed
   * and subgroup-checked once, {@code hG1} uncompressed without a subgroup check (exactly as the
   * chained {@code millerLoop} treated it), then one Miller loop and one final exponentiation.
   * Package-private: only SodiumBlsVote calls it.
   */
  static byte[] finalExpMillerLoopValidG2(byte[] hG1, byte[] pkG2) {
    try (Arena arena = Arena.ofConfined()) {
      MemorySegment pkAff = checkedG2Affine(arena, pkG2);
      MemorySegment hAff = decodeG1Affine(arena, hG1);
      MemorySegment ml = arena.allocate(FP12);
      MemorySegment out = arena.allocate(FP12);
      MILLER_LOOP.invokeExact(ml, pkAff, hAff);
      FINAL_EXP.invokeExact(out, ml);
      return out.toArray(ValueLayout.JAVA_BYTE);
    } catch (Throwable t) {
      throw rethrow("bls12_381_finalExp", t);
    }
  }

  /**
   * Hash validated G1 signatures in their 96-byte uncompressed form into {@code sha} in a single
   * arena — the fused {@code hashSigs}: every signature carries the {@link #checkedG1Affine}
   * validation above, and an empty input hashes nothing (as the chained per-signature loop did).
   * Package-private: only SodiumBlsVote calls it.
   */
  static void hashValidatedG1Sigs(List<byte[]> sigs, java.security.MessageDigest sha) {
    if (sigs.isEmpty()) {
      return;
    }
    try (Arena arena = Arena.ofConfined()) {
      MemorySegment in = arena.allocate(COMP_G1);
      MemorySegment affine = arena.allocate(P1_AFFINE);
      MemorySegment out = arena.allocate(UNCOMP_G1);
      byte[] buf = new byte[UNCOMP_G1];
      for (int i = 0, n = sigs.size(); i < n; i++) {
        checkedG1AffineInto(in, affine, sigs.get(i));
        P1_AFFINE_SERIALIZE.invokeExact(out, affine);
        MemorySegment.copy(out, ValueLayout.JAVA_BYTE, 0, buf, 0, UNCOMP_G1);
        sha.update(buf, 0, UNCOMP_G1);
      }
    } catch (Throwable t) {
      throw rethrow("bls12_381_g1_serialize", t);
    }
  }

  /**
   * The fused {@code hashSigs + transformedSumValidG1} result (T130): the {@code hash_sigs} digest
   * the per-signer scalars derive from, and the transformed sum itself ({@code null} when it
   * cancels to the identity — T131).
   */
  record HashedSum(byte[] hash, byte[] sum) {}

  /**
   * T130: fused {@code hashSigs + transformedSumValidG1} for one certificate's non-persistent
   * eligibility signatures. Each signature is uncompressed and subgroup-checked exactly ONCE: the
   * first pass validates every point, feeds its 96-byte uncompressed form to {@code sha}, and
   * stashes the validated affine on the heap; after the digest the caller's {@code scalarsOfHash}
   * derives the per-signer scalars from it (exactly as the two-call path did), and the second pass
   * multiplies and accumulates from the stashed affines — no second uncompress/subgroup check.
   * Package-private: only SodiumBlsVote calls it.
   */
  static HashedSum hashAndTransformedSumValidG1(
      List<byte[]> sigs,
      java.security.MessageDigest sha,
      java.util.function.Function<byte[], BigInteger[]> scalarsOfHash) {
    if (sigs.isEmpty()) {
      return new HashedSum(sha.digest(), null);
    }
    try (Arena arena = Arena.ofConfined()) {
      MemorySegment in = arena.allocate(COMP_G1);
      MemorySegment affine = arena.allocate(P1_AFFINE);
      MemorySegment ser = arena.allocate(UNCOMP_G1);
      byte[] buf = new byte[UNCOMP_G1];
      byte[][] validated = new byte[sigs.size()][];
      for (int i = 0, n = sigs.size(); i < n; i++) {
        checkedG1AffineInto(in, affine, sigs.get(i));
        P1_AFFINE_SERIALIZE.invokeExact(ser, affine);
        MemorySegment.copy(ser, ValueLayout.JAVA_BYTE, 0, buf, 0, UNCOMP_G1);
        sha.update(buf, 0, UNCOMP_G1);
        validated[i] = affine.toArray(ValueLayout.JAVA_BYTE);
      }
      byte[] h = sha.digest();
      BigInteger[] scalars = scalarsOfHash.apply(h);
      MemorySegment acc = arena.allocate(P1);
      MemorySegment proj = arena.allocate(P1);
      MemorySegment affSeg = arena.allocate(P1_AFFINE);
      MemorySegment scalarSeg = arena.allocate(32); // zeroed, reused per scalar
      try {
        for (int i = 0, n = sigs.size(); i < n; i++) {
          MemorySegment.copy(validated[i], 0, affSeg, ValueLayout.JAVA_BYTE, 0, (int) P1_AFFINE);
          P1_FROM_AFFINE.invokeExact(proj, affSeg);
          if (!BigInteger.ONE.equals(scalars[i])) {
            scalarSeg.fill((byte) 0);
            writeScalarLE(scalarSeg, scalars[i]);
            P1_MULT.invokeExact(proj, proj, scalarSeg, 255L);
          }
          if (i == 0) {
            MemorySegment.copy(proj, 0, acc, 0, P1);
          } else {
            P1_ADD.invokeExact(acc, acc, proj);
          }
        }
        byte[] out = compressG1(arena, acc);
        return new HashedSum(h, (out[0] & INFINITY_FLAG) != 0 ? null : out);
      } finally {
        scalarSeg.fill((byte) 0);
      }
    } catch (Throwable t) {
      throw rethrow("bls12_381_G1_multiScalarMul", t);
    }
  }

  // ===========================================================================
  // Key generation (Mithril STM signer side)
  // ===========================================================================

  /**
   * BLS12-381 <b>min_sig</b> key generation — blst {@code blst_keygen} (the
   * draft-irtf-cfrg-bls-signature {@code KeyGen}, HKDF-SHA256 with salt {@code
   * "BLS-SIG-KEYGEN-SALT-"}, then reduce mod {@code r}). Derives a 32-byte big-endian secret scalar
   * from {@code >= 32} bytes of input keying material with an <b>empty</b> {@code key_info},
   * exactly as mithril-stm's {@code BlsSigningKey::generate} (blst-rust {@code
   * SecretKey::key_gen(&ikm, &[])}). The result is the canonical {@code sk.to_bytes()}: a 32-byte
   * big-endian scalar in {@code [0, r)}, suitable as the scalar for {@link #g1ScalarMul}/{@link
   * #g2ScalarMul} via {@code new BigInteger(1, sk)}.
   *
   * <p>Rule 10: this is a single blst downcall — no re-derivation of the HKDF/salt/expand, which is
   * blst-internal — so the derived key is byte-identical to what the stock mithril-signer produces
   * from the same IKM.
   *
   * @param ikm input keying material; blst requires at least 32 bytes (mithril feeds 32 random
   *     bytes). blst zero-fills the key for shorter IKM, so we reject it loudly instead.
   * @return the 32-byte big-endian secret key scalar
   */
  public static byte[] blstKeygen(byte[] ikm) {
    if (ikm == null || ikm.length < 32) {
      throw new IllegalArgumentException(
          "blst_keygen requires IKM of at least 32 bytes, got "
              + (ikm == null ? "null" : ikm.length));
    }
    try (Arena arena = Arena.ofConfined()) {
      MemorySegment ikmSeg = arena.allocate(ikm.length);
      MemorySegment scalar = arena.allocate(SCALAR); // blst_scalar out_SK
      MemorySegment out = arena.allocate(SCALAR);
      try {
        MemorySegment.copy(ikm, 0, ikmSeg, ValueLayout.JAVA_BYTE, 0, ikm.length);
        KEYGEN.invokeExact(scalar, ikmSeg, (long) ikm.length, MemorySegment.NULL, 0L);
        BENDIAN_FROM_SCALAR.invokeExact(out, scalar); // canonical sk.to_bytes() (big-endian)
        return out.toArray(ValueLayout.JAVA_BYTE);
      } finally {
        // Wipe every native buffer that held key material — the input keying material, blst's
        // internal scalar, and the serialised secret key — before the confined arena frees them, so
        // freed native pages retain no live BLS key (LOWLVL-10; the same discipline SodiumVrf
        // applies to the VRF seed/secret key). The returned array is an independent heap copy read
        // out above, so the result is byte-identical.
        ikmSeg.fill((byte) 0);
        scalar.fill((byte) 0);
        out.fill((byte) 0);
      }
    } catch (Throwable t) {
      throw rethrow("bls12_381_keygen", t);
    }
  }

  // ===========================================================================
  // Aggregate helpers — not Plutus builtins (no conformance coverage);
  // retained only so the speculative dispatch arms in Builtins compile.
  // ===========================================================================

  public static byte[] g1AddAggregate(byte[] a, byte[] b) {
    return g1Add(a, b);
  }

  public static byte[] g2AddAggregate(byte[] a, byte[] b) {
    return g2Add(a, b);
  }

  public static boolean g1VerifyAggregate(byte[] ml, byte[] unused) {
    throw new UnsupportedOperationException(
        "BLS12-381 G1 aggregate verification not a Plutus builtin");
  }

  public static boolean g2VerifyAggregate(byte[] ml, byte[] unused) {
    throw new UnsupportedOperationException(
        "BLS12-381 G2 aggregate verification not a Plutus builtin");
  }

  public static boolean ggVerifyAggregate(byte[] ml, byte[] unused) {
    throw new UnsupportedOperationException(
        "BLS12-381 GG aggregate verification not a Plutus builtin");
  }

  // ===========================================================================
  // Internal decode / encode helpers
  // ===========================================================================

  private static final int AFFINE_CACHE_CAPACITY = 128;

  private static final ThreadLocal<java.util.Map<java.nio.ByteBuffer, byte[]>> G1_AFFINE_CACHE =
      ThreadLocal.withInitial(
          () ->
              new java.util.LinkedHashMap<>(AFFINE_CACHE_CAPACITY * 2, 0.75f, true) {
                @Override
                protected boolean removeEldestEntry(
                    java.util.Map.Entry<java.nio.ByteBuffer, byte[]> eldest) {
                  return size() > AFFINE_CACHE_CAPACITY;
                }
              });

  private static final ThreadLocal<java.util.Map<java.nio.ByteBuffer, byte[]>> G2_AFFINE_CACHE =
      ThreadLocal.withInitial(
          () ->
              new java.util.LinkedHashMap<>(AFFINE_CACHE_CAPACITY * 2, 0.75f, true) {
                @Override
                protected boolean removeEldestEntry(
                    java.util.Map.Entry<java.nio.ByteBuffer, byte[]> eldest) {
                  return size() > AFFINE_CACHE_CAPACITY;
                }
              });

  private static void cacheG1Affine(byte[] compressed, MemorySegment affine) {
    // The key owns its backing array: several write sites hand back the same array they return
    // to the caller, and a caller-side mutation would otherwise corrupt the cached key in place.
    G1_AFFINE_CACHE
        .get()
        .put(java.nio.ByteBuffer.wrap(compressed.clone()), affine.toArray(ValueLayout.JAVA_BYTE));
  }

  private static void cacheG2Affine(byte[] compressed, MemorySegment affine) {
    // As above: the cached key must not alias an array that escapes to the caller.
    G2_AFFINE_CACHE
        .get()
        .put(java.nio.ByteBuffer.wrap(compressed.clone()), affine.toArray(ValueLayout.JAVA_BYTE));
  }

  private static MemorySegment uncompressG1Raw(Arena arena, byte[] bytes) throws Throwable {
    MemorySegment in = bytesIn(arena, bytes, COMP_G1, "G1");
    MemorySegment affine = arena.allocate(P1_AFFINE);
    int err = (int) P1_UNCOMPRESS.invokeExact(affine, in);
    if (err != BLST_SUCCESS)
      throw new IllegalArgumentException("bls12_381 G1 uncompress failed (blst error " + err + ")");
    return affine;
  }

  private static MemorySegment uncompressG2Raw(Arena arena, byte[] bytes) throws Throwable {
    MemorySegment in = bytesIn(arena, bytes, COMP_G2, "G2");
    MemorySegment affine = arena.allocate(P2_AFFINE);
    int err = (int) P2_UNCOMPRESS.invokeExact(affine, in);
    if (err != BLST_SUCCESS)
      throw new IllegalArgumentException("bls12_381 G2 uncompress failed (blst error " + err + ")");
    return affine;
  }

  private static MemorySegment unserializeG1Raw(Arena arena, byte[] bytes) throws Throwable {
    MemorySegment in = bytesIn(arena, bytes, UNCOMP_G1, "G1");
    MemorySegment affine = arena.allocate(P1_AFFINE);
    int err = (int) P1_AFFINE_UNSERIALIZE.invokeExact(affine, in);
    if (err != BLST_SUCCESS)
      throw new IllegalArgumentException(
          "bls12_381 G1 unserialize failed (blst error " + err + ")");
    return affine;
  }

  private static MemorySegment unserializeG2Raw(Arena arena, byte[] bytes) throws Throwable {
    MemorySegment in = bytesIn(arena, bytes, UNCOMP_G2, "G2");
    MemorySegment affine = arena.allocate(P2_AFFINE);
    int err = (int) P2_AFFINE_UNSERIALIZE.invokeExact(affine, in);
    if (err != BLST_SUCCESS)
      throw new IllegalArgumentException(
          "bls12_381 G2 unserialize failed (blst error " + err + ")");
    return affine;
  }

  private static MemorySegment uncompressG1(Arena arena, byte[] bytes) throws Throwable {
    if (bytes != null && bytes.length == COMP_G1) {
      byte[] cached = G1_AFFINE_CACHE.get().get(java.nio.ByteBuffer.wrap(bytes));
      if (cached != null) {
        MemorySegment affine = arena.allocate(P1_AFFINE);
        MemorySegment.copy(cached, 0, affine, ValueLayout.JAVA_BYTE, 0, (int) P1_AFFINE);
        return affine;
      }
    }
    MemorySegment affine = uncompressG1Raw(arena, bytes);
    cacheG1Affine(bytes, affine);
    return affine;
  }

  private static MemorySegment uncompressG2(Arena arena, byte[] bytes) throws Throwable {
    if (bytes != null && bytes.length == COMP_G2) {
      byte[] cached = G2_AFFINE_CACHE.get().get(java.nio.ByteBuffer.wrap(bytes));
      if (cached != null) {
        MemorySegment affine = arena.allocate(P2_AFFINE);
        MemorySegment.copy(cached, 0, affine, ValueLayout.JAVA_BYTE, 0, (int) P2_AFFINE);
        return affine;
      }
    }
    MemorySegment affine = uncompressG2Raw(arena, bytes);
    cacheG2Affine(bytes, affine);
    return affine;
  }

  /**
   * Affine point for the closed group ops (inputs are already valid elements, so the cheap
   * on-curve/encoding check from uncompress suffices).
   */
  private static MemorySegment decodeG1Affine(Arena arena, byte[] bytes) throws Throwable {
    return uncompressG1(arena, bytes);
  }

  private static MemorySegment decodeG2Affine(Arena arena, byte[] bytes) throws Throwable {
    return uncompressG2(arena, bytes);
  }

  private static MemorySegment decodeG1Jac(Arena arena, byte[] bytes) throws Throwable {
    MemorySegment jac = arena.allocate(P1);
    P1_FROM_AFFINE.invokeExact(jac, decodeG1Affine(arena, bytes));
    return jac;
  }

  private static MemorySegment decodeG2Jac(Arena arena, byte[] bytes) throws Throwable {
    MemorySegment jac = arena.allocate(P2);
    P2_FROM_AFFINE.invokeExact(jac, decodeG2Affine(arena, bytes));
    return jac;
  }

  /**
   * {@link #decodeG1Jac} into caller-owned segments: the same uncompress (no subgroup check — MSM
   * callers rely on it), with the input, affine, and jacobian scratch allocated once outside the
   * loop instead of per element.
   */
  private static void decodeG1JacInto(
      MemorySegment in, MemorySegment affine, MemorySegment jac, byte[] compressed)
      throws Throwable {
    checkLength(compressed, COMP_G1, "G1");
    byte[] cached = G1_AFFINE_CACHE.get().get(java.nio.ByteBuffer.wrap(compressed));
    if (cached != null) {
      MemorySegment.copy(cached, 0, affine, ValueLayout.JAVA_BYTE, 0, (int) P1_AFFINE);
    } else {
      MemorySegment.copy(compressed, 0, in, ValueLayout.JAVA_BYTE, 0, COMP_G1);
      int err = (int) P1_UNCOMPRESS.invokeExact(affine, in);
      if (err != BLST_SUCCESS) {
        throw new IllegalArgumentException(
            "bls12_381 G1 uncompress failed (blst error " + err + ")");
      }
      cacheG1Affine(compressed, affine);
    }
    P1_FROM_AFFINE.invokeExact(jac, affine);
  }

  /**
   * {@link #decodeG2Jac} into caller-owned segments: the same uncompress (no subgroup check — MSM
   * callers rely on it), with the input, affine, and jacobian scratch allocated once outside the
   * loop instead of per element.
   */
  private static void decodeG2JacInto(
      MemorySegment in, MemorySegment affine, MemorySegment jac, byte[] compressed)
      throws Throwable {
    checkLength(compressed, COMP_G2, "G2");
    byte[] cached = G2_AFFINE_CACHE.get().get(java.nio.ByteBuffer.wrap(compressed));
    if (cached != null) {
      MemorySegment.copy(cached, 0, affine, ValueLayout.JAVA_BYTE, 0, (int) P2_AFFINE);
    } else {
      MemorySegment.copy(compressed, 0, in, ValueLayout.JAVA_BYTE, 0, COMP_G2);
      int err = (int) P2_UNCOMPRESS.invokeExact(affine, in);
      if (err != BLST_SUCCESS) {
        throw new IllegalArgumentException(
            "bls12_381 G2 uncompress failed (blst error " + err + ")");
      }
      cacheG2Affine(compressed, affine);
    }
    P2_FROM_AFFINE.invokeExact(jac, affine);
  }

  private static void add1(MemorySegment out, MemorySegment a, MemorySegment b) throws Throwable {
    P1_ADD.invokeExact(out, a, b);
  }

  private static void add2(MemorySegment out, MemorySegment a, MemorySegment b) throws Throwable {
    P2_ADD.invokeExact(out, a, b);
  }

  private static byte[] compressG1(Arena arena, MemorySegment jac) throws Throwable {
    MemorySegment affine = arena.allocate(P1_AFFINE);
    P1_TO_AFFINE.invokeExact(affine, jac);
    MemorySegment out = arena.allocate(COMP_G1);
    P1_AFFINE_COMPRESS.invokeExact(out, affine);
    byte[] compressed = out.toArray(ValueLayout.JAVA_BYTE);
    cacheG1Affine(compressed, affine);
    return compressed;
  }

  private static byte[] compressG2(Arena arena, MemorySegment jac) throws Throwable {
    MemorySegment affine = arena.allocate(P2_AFFINE);
    P2_TO_AFFINE.invokeExact(affine, jac);
    MemorySegment out = arena.allocate(COMP_G2);
    P2_AFFINE_COMPRESS.invokeExact(out, affine);
    byte[] compressed = out.toArray(ValueLayout.JAVA_BYTE);
    cacheG2Affine(compressed, affine);
    return compressed;
  }

  private static MemorySegment fp12(Arena arena, byte[] bytes) {
    if (bytes == null || bytes.length != ML_RESULT) {
      throw new IllegalArgumentException(
          "bls12_381 MlResult must be "
              + ML_RESULT
              + " bytes, got "
              + (bytes == null ? "null" : bytes.length));
    }
    MemorySegment seg = arena.allocate(FP12);
    MemorySegment.copy(bytes, 0, seg, ValueLayout.JAVA_BYTE, 0, ML_RESULT);
    return seg;
  }

  /**
   * Write {@code s} mod r into {@code seg} as a non-negative little-endian 32-byte scalar. The
   * segment must already be zeroed (a fresh {@link Arena} allocation is); only the significant
   * bytes are written. A canonical scalar (already in {@code [0, r)}) skips the {@code mod} copy.
   */
  private static void writeScalarLE(MemorySegment seg, BigInteger s) {
    BigInteger m = (s.signum() >= 0 && s.compareTo(R) < 0) ? s : s.mod(R);
    byte[] be = m.toByteArray(); // big-endian, possibly with a leading sign byte
    try {
      int n = Math.min(be.length, 32);
      for (int i = 0; i < n; i++) {
        seg.set(ValueLayout.JAVA_BYTE, i, be[be.length - 1 - i]); // reverse to little-endian
      }
    } finally {
      java.util.Arrays.fill(be, (byte) 0);
    }
  }

  private static MemorySegment bytesIn(Arena arena, byte[] bytes, int expected, String which) {
    checkLength(bytes, expected, which);
    MemorySegment seg = arena.allocate(expected);
    MemorySegment.copy(bytes, 0, seg, ValueLayout.JAVA_BYTE, 0, expected);
    return seg;
  }

  /** Length validation shared by {@link #bytesIn} and the {@code *Into} scratch decodes. */
  private static void checkLength(byte[] bytes, int expected, String which) {
    if (bytes == null || bytes.length != expected) {
      throw new IllegalArgumentException(
          "bls12_381 "
              + which
              + " element must be "
              + expected
              + " bytes, got "
              + (bytes == null ? "null" : bytes.length));
    }
  }

  private static int len(byte[] b) {
    return b == null ? 0 : b.length;
  }

  /**
   * Copy a (possibly empty/null) byte array into native memory; empty maps to a NULL pointer,
   * matching blst's {@code DEFNULL} parameters.
   *
   * <p>BEAN-AR-20260818-33 — <b>REFUTED.</b> This collapses "absent" and "present but empty" into a
   * NULL pointer, and the finding reads that as an explicitly-empty DST being "replaced by the
   * ciphersuite default". blst has no such substitution, and the distinction is not observable.
   *
   * <p>Settled in blst's own source ({@code src/hash_to_field.c}, {@code expand_message_xmd}). DST
   * is consumed only as:
   *
   * <pre>
   *   for (i = 0; i &lt; DST_len; i++)
   *       p[i] = DST[i];
   *   p[i++] = (unsigned char)DST_len;
   * </pre>
   *
   * <p>With {@code DST_len == 0} the loop body never runs, so the pointer is never dereferenced,
   * and the length byte written is {@code 0} either way. {@code (NULL, 0)} and {@code (non-NULL,
   * 0)} therefore produce byte-identical output, and nothing in blst substitutes a default DST.
   *
   * <p>Upstream agrees on the surrounding rules too: Plutus's {@code hashToGroup} passes {@code
   * Just dst} unconditionally and rejects a DST above 255 bytes ({@code HashToCurveDstTooBig},
   * plutus 252301cbb7, {@code PlutusCore.Crypto.BLS12_381.G1}), and {@code BuiltinBls} already
   * enforces the same 255-byte bound on both curves. An empty DST is a legitimate, exercised input
   * — plutus's own BLS benchmarks pass one.
   *
   * <p>Pinned by {@code Regression_ar33_empty_dst_is_not_a_default}.
   */
  private static MemorySegment optBytes(Arena arena, byte[] b) {
    if (b == null || b.length == 0) return MemorySegment.NULL;
    MemorySegment seg = arena.allocate(b.length);
    MemorySegment.copy(b, 0, seg, ValueLayout.JAVA_BYTE, 0, b.length);
    return seg;
  }

  /** Surface a clean unchecked exception from the {@code invokeExact} throws. */
  private static RuntimeException rethrow(String op, Throwable t) {
    if (t instanceof RuntimeException re) return re;
    return new IllegalStateException(op + ": " + t.getMessage(), t);
  }
}
