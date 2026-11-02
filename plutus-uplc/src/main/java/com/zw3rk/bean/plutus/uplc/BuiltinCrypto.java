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
package com.zw3rk.bean.plutus.uplc;

import com.zw3rk.bean.crypto.Blake2b;
import com.zw3rk.bean.crypto.Ed25519;
import com.zw3rk.bean.crypto.sodium.SodiumBlake2b;
import com.zw3rk.bean.crypto.sodium.SodiumEd25519;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.List;
import org.bouncycastle.crypto.digests.KeccakDigest;
import org.bouncycastle.crypto.digests.RIPEMD160Digest;

/**
 * Cryptographic-hash and signature-verification builtins (sha2_256, sha3_256, blake2b_256/224,
 * ripemd_160, keccak_256, verifyEd25519Signature, verifyEcdsaSecp256k1Signature,
 * verifySchnorrSecp256k1Signature) — a behaviour-preserving split out of {@link Builtins} to keep
 * that file under the size limit.
 *
 * <p>Per the crypto policy (rule 10) every primitive comes from a vetted library: Blake2b/Ed25519
 * from {@code crypto}, RIPEMD-160/Keccak-256 from BouncyCastle, secp256k1 ECDSA/Schnorr from the
 * {@code crypto} compositions. The ECDSA failure semantics (script-error only on malformed input; a
 * well-formed non-verifying sig — incl. r==0/s==0 — yields boolean false; high-S rejected) are
 * preserved verbatim. Methods are package-private and dispatched from {@link
 * Builtins#evaluateBuiltin}; argument validation reuses the shared {@code Builtins.*} helpers.
 */
final class BuiltinCrypto {

  /**
   * Pre-resolved libsodium backends. Constructing them is the availability probe: the static
   * initializers load libsodium and fail (caught below) when it is unavailable, leaving nulls that
   * the helpers treat as "use the installed backend". Keeping them here — rather than only
   * installing them globally — guarantees libsodium is used even if {@link Ed25519}/{@link Blake2b}
   * was already latched to BouncyCastle before this class loaded, while still honoring any
   * non-default (e.g. test) backend the helpers defer to below.
   */
  private static final Ed25519.Backend SODIUM_ED25519;

  private static final Blake2b.Backend SODIUM_BLAKE2B;

  static {
    Ed25519.Backend ed = null;
    try {
      ed = new SodiumEd25519();
    } catch (Throwable ignored) {
      // Native libsodium unavailable on this host; keep default backend.
    }
    Blake2b.Backend b2 = null;
    try {
      b2 = new SodiumBlake2b();
    } catch (Throwable ignored) {
      // Native libsodium unavailable on this host; keep default backend.
    }
    SODIUM_ED25519 = ed;
    SODIUM_BLAKE2B = b2;
    try {
      if (ed != null && Ed25519.backend() == Ed25519.BOUNCY_CASTLE) {
        Ed25519.setBackend(ed);
      }
    } catch (Throwable ignored) {
      // Backend already latched by earlier use; the helpers still prefer SODIUM_ED25519 directly.
    }
    try {
      if (b2 != null && Blake2b.backend() == Blake2b.BOUNCY_CASTLE) {
        Blake2b.setBackend(b2);
      }
    } catch (Throwable ignored) {
      // Backend already latched by earlier use; the helpers still prefer SODIUM_BLAKE2B directly.
    }
  }

  private BuiltinCrypto() {}

  private static final ThreadLocal<MessageDigest> SHA256 =
      ThreadLocal.withInitial(() -> newDigest("SHA-256"));
  private static final ThreadLocal<MessageDigest> SHA3_256 =
      ThreadLocal.withInitial(() -> newDigest("SHA3-256"));
  private static final ThreadLocal<RIPEMD160Digest> RIPEMD160_DIGEST =
      ThreadLocal.withInitial(RIPEMD160Digest::new);
  private static final ThreadLocal<KeccakDigest> KECCAK_256_DIGEST =
      ThreadLocal.withInitial(() -> new KeccakDigest(256));

  private static MessageDigest newDigest(String algorithm) {
    try {
      return MessageDigest.getInstance(algorithm);
    } catch (NoSuchAlgorithmException e) {
      throw new UnsupportedOperationException("hash algorithm " + algorithm + " not available", e);
    }
  }

  static UplcAst.Const sha2_256(List<UplcAst.Const> args) {
    Builtins.checkArgCount(Builtins.builtinName("sha2_256"), args, 1);
    byte[] data = Builtins.getByteString(args, 0, "sha2_256");
    MessageDigest md = SHA256.get();
    md.reset();
    byte[] hash = md.digest(data);
    return UplcAst.Const.ByteStringValue.fromOwnedBytes(hash);
  }

  static UplcAst.Const sha3_256(List<UplcAst.Const> args) {
    Builtins.checkArgCount(Builtins.builtinName("sha3_256"), args, 1);
    byte[] data = Builtins.getByteString(args, 0, "sha3_256");
    MessageDigest md = SHA3_256.get();
    md.reset();
    byte[] hash = md.digest(data);
    return UplcAst.Const.ByteStringValue.fromOwnedBytes(hash);
  }

  static UplcAst.Const blake2b_256(List<UplcAst.Const> args) {
    Builtins.checkArgCount(Builtins.builtinName("blake2b_256"), args, 1);
    byte[] data = Builtins.getByteString(args, 0, "blake2b_256");
    byte[] hash =
        Blake2b.backend() == Blake2b.BOUNCY_CASTLE && SODIUM_BLAKE2B != null
            ? SODIUM_BLAKE2B.hash(data, 256)
            : Blake2b.hash256(data);
    return UplcAst.Const.ByteStringValue.fromOwnedBytes(hash);
  }

  static UplcAst.Const blake2b_224(List<UplcAst.Const> args) {
    Builtins.checkArgCount(Builtins.builtinName("blake2b_224"), args, 1);
    byte[] data = Builtins.getByteString(args, 0, "blake2b_224");
    byte[] hash =
        Blake2b.backend() == Blake2b.BOUNCY_CASTLE && SODIUM_BLAKE2B != null
            ? SODIUM_BLAKE2B.hash(data, 224)
            : Blake2b.hash224(data);
    return UplcAst.Const.ByteStringValue.fromOwnedBytes(hash);
  }

  static UplcAst.Const ripemd160(List<UplcAst.Const> args) {
    Builtins.checkArgCount(Builtins.builtinName("ripemd160"), args, 1);
    byte[] data = Builtins.getByteString(args, 0, "ripemd160");
    RIPEMD160Digest digest = RIPEMD160_DIGEST.get();
    digest.reset();
    byte[] hash = new byte[digest.getDigestSize()];
    digest.update(data, 0, data.length);
    digest.doFinal(hash, 0);
    return UplcAst.Const.ByteStringValue.fromOwnedBytes(hash);
  }

  static UplcAst.Const keccak_256(List<UplcAst.Const> args) {
    Builtins.checkArgCount(Builtins.builtinName("keccak_256"), args, 1);
    byte[] data = Builtins.getByteString(args, 0, "keccak_256");
    KeccakDigest digest = KECCAK_256_DIGEST.get();
    digest.reset();
    digest.update(data, 0, data.length);
    byte[] hash = new byte[32];
    digest.doFinal(hash, 0);
    return UplcAst.Const.ByteStringValue.fromOwnedBytes(hash);
  }

  /** Helper: compute a MessageDigest hash. */
  static byte[] messageDigest(String algorithm, byte[] data) {
    try {
      return MessageDigest.getInstance(algorithm).digest(data);
    } catch (NoSuchAlgorithmException e) {
      throw new UnsupportedOperationException("hash algorithm " + algorithm + " not available", e);
    }
  }

  // ===========================================================================
  // Ed25519 signature verification
  // ===========================================================================

  static UplcAst.Const verifyEd25519(List<UplcAst.Const> args) {
    Builtins.checkArgCount(Builtins.builtinName("verifyEd25519"), args, 3);
    byte[] publicKey = Builtins.getByteString(args, 0, "verifyEd25519");
    byte[] message = Builtins.getByteString(args, 1, "verifyEd25519");
    byte[] signature = Builtins.getByteString(args, 2, "verifyEd25519");
    boolean valid;
    if (Ed25519.backend() == Ed25519.BOUNCY_CASTLE && SODIUM_ED25519 != null) {
      // Same validation as Ed25519.verifyOrThrow, then verify on the pre-resolved libsodium
      // backend (the installed backend may have latched to BouncyCastle before this class
      // loaded).
      if (publicKey == null || publicKey.length != Ed25519.PUBLIC_KEY_SIZE) {
        throw new IllegalArgumentException(
            "Ed25519 public key must be "
                + Ed25519.PUBLIC_KEY_SIZE
                + " bytes, got "
                + (publicKey == null ? "null" : publicKey.length));
      }
      if (signature == null || signature.length != Ed25519.SIGNATURE_SIZE) {
        throw new IllegalArgumentException(
            "Ed25519 signature must be "
                + Ed25519.SIGNATURE_SIZE
                + " bytes, got "
                + (signature == null ? "null" : signature.length));
      }
      valid = SODIUM_ED25519.verify(publicKey, message, signature);
    } else {
      valid = Ed25519.verifyOrThrow(publicKey, message, signature);
    }
    return UplcAst.Const.BoolValue.of(valid);
  }

  // ===========================================================================
  // secp256k1 ECDSA
  // ===========================================================================

  private static final java.math.BigInteger SECP256K1_N =
      new java.math.BigInteger(
          "FFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFEBAAEDCE6AF48A03BBFD25E8CD0364141", 16);
  private static final java.math.BigInteger SECP256K1_N_HALF = SECP256K1_N.shiftRight(1);

  static UplcAst.Const verifyEcdsaSecp256k1(List<UplcAst.Const> args) {
    Builtins.checkArgCount(Builtins.builtinName("verifyEcdsaSecp256k1Signature"), args, 3);
    byte[] publicKey = Builtins.getByteString(args, 0, "verifyEcdsaSecp256k1Signature");
    byte[] message = Builtins.getByteString(args, 1, "verifyEcdsaSecp256k1Signature");
    byte[] signature = Builtins.getByteString(args, 2, "verifyEcdsaSecp256k1Signature");
    // Failure semantics must match the canonical Plutus denotation
    // (PlutusCore/Crypto/Secp256k1.hs) + libsecp256k1: a script ERROR arises ONLY from a
    // malformed input — a non-32-byte message, a bad public-key encoding, or a compact-signature
    // PARSE OVERFLOW (r >= N or s >= N, which secp256k1_ecdsa_signature_parse_compact rejects). A
    // well-formed-but-non-verifying signature — INCLUDING r==0 / s==0 (which parse fine; an
    // all-zero signature is a common on-chain optional/threshold-sig slot) — must evaluate to the
    // boolean FALSE, NOT abort the script (verifyDSIGN = Left _ ⇒ False). See
    // lode/research/crypto/ecdsa-verify-zero-sig-rca.md.
    // Upstream pins the ECDSA verification key to exactly SECP256K1_ECDSA_PUBKEY_BYTES = 33:
    // rawDeserialiseVerKeyDSIGN checks that width, so any other length — notably the 65-byte
    // uncompressed 0x04‖x‖y form, which BouncyCastle decodes happily — fails to deserialise and is
    // a
    // script error. Without this check a valid uncompressed key with a matching low-S signature
    // evaluated to True here and phase-2-failed on every other node.
    if (publicKey.length != 33)
      throw new CekMachine.CekException(
          "verifyEcdsaSecp256k1Signature: public key must be 33 bytes (compressed)");
    if (message.length != 32)
      throw new CekMachine.CekException("verifyEcdsaSecp256k1Signature: message must be 32 bytes");
    if (signature.length != 64)
      throw new CekMachine.CekException(
          "verifyEcdsaSecp256k1Signature: signature must be 64 bytes");
    // Upstream (PlutusCore/Crypto/Secp256k1.hs) parses and validates the public key FIRST
    // (EvaluationFailure on a bad key) and only afterwards inspects the signature: a bad key
    // must abort even when the signature would otherwise evaluate to False (out-of-range or
    // high-S). Check the compressed prefix up front; verifyOrThrow (or validateCompressedPublicKey
    // on the high-S early-return branch) performs the single ECPoint decompression before any
    // False return.
    if (publicKey[0] != 0x02 && publicKey[0] != 0x03)
      throw new CekMachine.CekException("verifyEcdsaSecp256k1Signature: invalid public key");
    java.math.BigInteger r = new java.math.BigInteger(1, signature, 0, 32);
    java.math.BigInteger s = new java.math.BigInteger(1, signature, 32, 32);
    // Compact-parse overflow is the ONLY range condition that is a script error (r,s in [0, N)).
    if (r.compareTo(SECP256K1_N) >= 0)
      throw new CekMachine.CekException("verifyEcdsaSecp256k1Signature: r out of range");
    if (s.compareTo(SECP256K1_N) >= 0)
      throw new CekMachine.CekException("verifyEcdsaSecp256k1Signature: s out of range");
    // Reject high-S signatures (BIP62 low-S rule): validate the key point first (PLT5-5), then
    // return False without running ECDSASigner. The all-zero (r, s) probe decodes the key (throwing
    // on an off-curve key, exactly as validateCompressedPublicKey did) and returns false on the
    // zero range check — so no second public-key validation path is needed.
    if (s.compareTo(SECP256K1_N_HALF) > 0) {
      try {
        com.zw3rk.bean.crypto.Secp256k1.verifyOrThrow(
            publicKey, message, java.math.BigInteger.ZERO, java.math.BigInteger.ZERO);
      } catch (IllegalArgumentException e) {
        throw new CekMachine.CekException("verifyEcdsaSecp256k1Signature: invalid public key");
      }
      return UplcAst.Const.BoolValue.of(false);
    }
    try {
      // Single parse above, single key decode inside verifyOrThrow — which decompresses publicKey
      // once BEFORE checking r/s <= 0, so an off-curve key with r==0 / s==0 still throws
      // IllegalArgumentException (PLT5-5), while a valid key with r==0 / s==0 returns false.
      boolean valid = com.zw3rk.bean.crypto.Secp256k1.verifyOrThrow(publicKey, message, r, s);
      return UplcAst.Const.BoolValue.of(valid);
    } catch (IllegalArgumentException e) {
      throw new CekMachine.CekException("verifyEcdsaSecp256k1Signature: invalid public key");
    }
  }

  static UplcAst.Const verifySchnorrSecp256k1(List<UplcAst.Const> args) {
    Builtins.checkArgCount(Builtins.builtinName("verifySchnorrSecp256k1Signature"), args, 3);
    byte[] publicKey = Builtins.getByteString(args, 0, "verifySchnorrSecp256k1Signature");
    byte[] message = Builtins.getByteString(args, 1, "verifySchnorrSecp256k1Signature");
    byte[] signature = Builtins.getByteString(args, 2, "verifySchnorrSecp256k1Signature");
    boolean valid =
        com.zw3rk.bean.crypto.SchnorrBip340.verifyOrThrow(publicKey, message, signature);
    return UplcAst.Const.BoolValue.of(valid);
  }
}
