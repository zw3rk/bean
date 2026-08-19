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
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;

/**
 * The Ed25519 <em>group</em> operations that BIP32-Ed25519 (CIP-1852 / Icarus) needs but standard
 * Ed25519 does not expose — scalar-base point multiplication of an <em>arbitrary</em> scalar and
 * mod-ℓ scalar arithmetic — backed by libsodium's {@code crypto_core_ed25519_scalar_*} /
 * {@code crypto_scalarmult_ed25519_*} API (rule 10: we never roll our own curve arithmetic; we
 * compose over a vetted library, exactly as KES composes over BouncyCastle Ed25519).
 *
 * <p><b>Why not BouncyCastle?</b> {@code rfc8032.Ed25519} only signs/derives from a 32-byte seed it
 * hashes internally; it exposes no public "[n]·B for a given scalar n" nor extended-key signing.
 * BIP32-Ed25519 works with a pre-expanded 64-byte extended key (kL‖kR) whose kL is a clamped scalar
 * that is <em>not</em> the SHA-512 of any seed — so BC cannot produce the point A = [kL]·B, the
 * non-hardened parent public key, nor a signature under it. libsodium's
 * {@code crypto_scalarmult_ed25519_base_noclamp} is precisely [n]·B for an externally supplied
 * scalar, which is what the scheme requires.
 *
 * <p>Native access is confined to this module (ADR-0008). This mirrors what cardano-crypto's C
 * extended-Ed25519 (input-output-hk/cardano-crypto, {@code cbits/ed25519/ed25519.c}) does with
 * {@code VARIANT_CODE}: for signing, {@code r = SHA512(kR ‖ m) mod ℓ}, {@code R = [r]·B},
 * {@code S = (r + SHA512(R ‖ A ‖ m)·kL) mod ℓ}, signature {@code = R ‖ S} — so signatures are
 * byte-identical to the reference and verify under A.
 *
 * @see com.zw3rk.bean.crypto.Ed25519 the standard (seed-based) Ed25519 used elsewhere
 */
public final class SodiumBip32Ed25519 {

  /** Ed25519 scalar / point / signature-half length in bytes. */
  private static final int SCALAR = 32;

  private static final MethodHandle SCALAR_REDUCE; // void (r[32], s[64]) : r = s mod ℓ
  private static final MethodHandle SCALARMULT_BASE_NOCLAMP; // int (q[32], n[32]) : q = [n]·B
  private static final MethodHandle SCALAR_MUL; // void (z[32], x[32], y[32]) : z = x·y mod ℓ
  private static final MethodHandle SCALAR_ADD; // void (z[32], x[32], y[32]) : z = x+y mod ℓ

  static {
    Linker linker = Linker.nativeLinker();
    SymbolLookup sodium = SodiumLibrary.load();
    var ptr = ValueLayout.ADDRESS;
    var i32 = ValueLayout.JAVA_INT;
    SCALAR_REDUCE =
        bind(
            linker, sodium, "crypto_core_ed25519_scalar_reduce", FunctionDescriptor.ofVoid(ptr, ptr));
    SCALARMULT_BASE_NOCLAMP =
        bind(
            linker,
            sodium,
            "crypto_scalarmult_ed25519_base_noclamp",
            FunctionDescriptor.of(i32, ptr, ptr));
    SCALAR_MUL =
        bind(
            linker, sodium, "crypto_core_ed25519_scalar_mul", FunctionDescriptor.ofVoid(ptr, ptr, ptr));
    SCALAR_ADD =
        bind(
            linker, sodium, "crypto_core_ed25519_scalar_add", FunctionDescriptor.ofVoid(ptr, ptr, ptr));
  }

  private static MethodHandle bind(
      Linker linker, SymbolLookup sodium, String name, FunctionDescriptor desc) {
    return linker.downcallHandle(
        sodium
            .find(name)
            .orElseThrow(() -> new IllegalStateException("libsodium is missing " + name)),
        desc);
  }

  private SodiumBip32Ed25519() {}

  /**
   * Derive the 32-byte Ed25519 public key {@code A = [kL]·B} from the 32-byte extended private-key
   * left half {@code kL}. This is the defining operation BIP32-Ed25519 needs: it is what a child's
   * address hashes and what non-hardened derivation folds in as the parent public key.
   *
   * @param kL the 32-byte left half of an extended key (a clamped/derived scalar, may be ≥ ℓ)
   * @return the 32-byte compressed Ed25519 public key
   */
  public static byte[] pointFromScalar(byte[] kL) {
    requireLen(kL, SCALAR, "kL");
    try (Arena arena = Arena.ofConfined()) {
      MemorySegment a = reducedScalar(arena, kL);
      try {
        MemorySegment q = arena.allocate(SCALAR);
        int rc = (int) SCALARMULT_BASE_NOCLAMP.invoke(q, a);
        if (rc != 0) {
          // rc != 0 means n was zero or the result was the identity — not a valid public key.
          throw new IllegalArgumentException("scalar does not yield a valid Ed25519 point");
        }
        return toBytes(q, SCALAR);
      } finally {
        a.fill((byte) 0); // the reduced private scalar (LOWLVL-10) — q is the public key
      }
    } catch (RuntimeException e) {
      throw e;
    } catch (Throwable t) {
      throw new IllegalStateException("libsodium scalarmult failed", t);
    }
  }

  /**
   * Produce a 64-byte Ed25519 signature over {@code message} using the extended key {@code kL‖kR},
   * following the cardano-crypto extended (VARIANT_CODE) construction so the result is byte-identical
   * to the reference and verifies under {@code A = [kL]·B}.
   *
   * @param kL the 32-byte left half (scalar) of the extended private key
   * @param kR the 32-byte right half (nonce seed / "prefix") of the extended private key
   * @param message the message to sign
   * @return the 64-byte signature {@code R ‖ S}
   */
  public static byte[] signExtended(byte[] kL, byte[] kR, byte[] message) {
    requireLen(kL, SCALAR, "kL");
    requireLen(kR, SCALAR, "kR");
    if (message == null) {
      throw new IllegalArgumentException("message must not be null");
    }
    try (Arena arena = Arena.ofConfined()) {
      // a = kL mod ℓ, and A = [a]·B (the public key used in the challenge hash).
      MemorySegment a = reducedScalar(arena, kL);
      // r = SHA512(kR ‖ m) mod ℓ, allocated up front so the finally can wipe it on every path.
      MemorySegment r = arena.allocate(SCALAR);
      byte[] rHash = null;
      try {
        MemorySegment aPoint = arena.allocate(SCALAR);
        if ((int) SCALARMULT_BASE_NOCLAMP.invoke(aPoint, a) != 0) {
          throw new IllegalArgumentException("kL does not yield a valid Ed25519 point");
        }
        byte[] pubKey = toBytes(aPoint, SCALAR);

        // R = [r]·B.
        rHash = sha512(kR, message);
        reduceWideInto(arena, rHash, r);
        MemorySegment bigR = arena.allocate(SCALAR);
        if ((int) SCALARMULT_BASE_NOCLAMP.invoke(bigR, r) != 0) {
          throw new IllegalStateException("nonce scalar yields the identity point");
        }
        byte[] rBytes = toBytes(bigR, SCALAR);

        // hram = SHA512(R ‖ A ‖ m) mod ℓ — public (it is a hash of public values).
        MemorySegment hram = arena.allocate(SCALAR);
        reduceWideInto(arena, sha512(rBytes, pubKey, message), hram);

        // S = (hram · a + r) mod ℓ.
        MemorySegment s = arena.allocate(SCALAR);
        SCALAR_MUL.invoke(s, hram, a);
        SCALAR_ADD.invoke(s, s, r);
        byte[] sBytes = toBytes(s, SCALAR);

        byte[] signature = new byte[2 * SCALAR];
        System.arraycopy(rBytes, 0, signature, 0, SCALAR);
        System.arraycopy(sBytes, 0, signature, SCALAR, SCALAR);
        return signature;
      } finally {
        // Wipe the private scalar and the per-signature nonce before the confined arena frees them
        // (LOWLVL-10, the SodiumVrf discipline): `a` is kL mod ℓ (the signing key) and `r` is the
        // deterministic nonce, which leaks kL if it is ever recovered alongside a signature. The
        // signature halves R and S are public and stay as-is. `rHash` is the heap SHA-512 the nonce
        // came from — scrubbed for the same reason Sum6Kes scrubs spent seed arrays.
        a.fill((byte) 0);
        r.fill((byte) 0);
        if (rHash != null) {
          java.util.Arrays.fill(rHash, (byte) 0);
        }
      }
    } catch (RuntimeException e) {
      throw e;
    } catch (Throwable t) {
      throw new IllegalStateException("libsodium extended-Ed25519 sign failed", t);
    }
  }

  /**
   * {@code kL mod ℓ} as a native 32-byte scalar segment (kL zero-extended to 64 then reduced). The
   * 64-byte staging buffer holds a verbatim copy of the private kL, so it is wiped before it goes
   * out of scope (LOWLVL-10); the caller owns wiping the returned scalar.
   */
  private static MemorySegment reducedScalar(Arena arena, byte[] kL) throws Throwable {
    MemorySegment wide = arena.allocate(2 * SCALAR); // zero-initialised
    try {
      MemorySegment.copy(kL, 0, wide, ValueLayout.JAVA_BYTE, 0, SCALAR);
      MemorySegment out = arena.allocate(SCALAR);
      SCALAR_REDUCE.invoke(out, wide);
      return out;
    } finally {
      wide.fill((byte) 0);
    }
  }

  /**
   * Reduce a 64-byte hash into the caller's 32-byte scalar segment {@code mod ℓ}. The staging buffer
   * carries the whole hash — the signing nonce, for {@code r} — and is wiped before it goes out of
   * scope (LOWLVL-10); the caller owns wiping {@code out}.
   */
  private static void reduceWideInto(Arena arena, byte[] hash64, MemorySegment out)
      throws Throwable {
    MemorySegment wide = arena.allocate(2 * SCALAR);
    try {
      MemorySegment.copy(hash64, 0, wide, ValueLayout.JAVA_BYTE, 0, 2 * SCALAR);
      SCALAR_REDUCE.invoke(out, wide);
    } finally {
      wide.fill((byte) 0);
    }
  }

  private static byte[] toBytes(MemorySegment seg, int len) {
    byte[] out = new byte[len];
    MemorySegment.copy(seg, ValueLayout.JAVA_BYTE, 0, out, 0, len);
    return out;
  }

  private static byte[] sha512(byte[]... parts) {
    MessageDigest md = newSha512();
    for (byte[] p : parts) {
      md.update(p);
    }
    return md.digest();
  }

  private static MessageDigest newSha512() {
    try {
      return MessageDigest.getInstance("SHA-512");
    } catch (NoSuchAlgorithmException e) {
      throw new IllegalStateException("SHA-512 not available", e);
    }
  }

  private static void requireLen(byte[] b, int len, String name) {
    if (b == null || b.length != len) {
      throw new IllegalArgumentException(name + " must be " + len + " bytes");
    }
  }
}
