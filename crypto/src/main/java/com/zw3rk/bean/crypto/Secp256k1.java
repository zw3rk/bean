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

import java.math.BigInteger;
import org.bouncycastle.asn1.ASN1Integer;
import org.bouncycastle.asn1.ASN1Sequence;
import org.bouncycastle.crypto.params.ECDomainParameters;
import org.bouncycastle.crypto.params.ECPublicKeyParameters;
import org.bouncycastle.crypto.signers.ECDSASigner;
import org.bouncycastle.jce.ECNamedCurveTable;
import org.bouncycastle.jce.spec.ECNamedCurveParameterSpec;
import org.bouncycastle.math.ec.ECPoint;

/**
 * secp256k1 ECDSA verification using BouncyCastle (a composition over a vetted library — rule 10;
 * no primitive re-implemented).
 *
 * <p><strong>Two verification surfaces, different strictness:</strong>
 *
 * <ul>
 *   <li>{@link #verifyCanonical} enforces <em>Cardano's canonical rules</em> — 32-byte message,
 *       64-byte compact low-S signature — the exact strictness the Plutus builtin {@code
 *       VERIFY_ECDSA_SECP256K1_SIGNATURE} and libsecp256k1 require. <b>Consensus/ledger callers
 *       must use this.</b>
 *   <li>{@link #verify} / {@link #verifyOrThrow} are a <em>general, permissive</em> BouncyCastle
 *       verify: they accept compressed (33B) or uncompressed (65B) public keys, DER-encoded
 *       <em>or</em> compact (64B r‖s) signatures, high-S values, and any message length. They do
 *       NOT enforce Cardano canonicality — a footgun for a caller that assumes they do.
 * </ul>
 */
public final class Secp256k1 {

  private Secp256k1() {}

  private static final ECDomainParameters DOMAIN;

  static {
    ECNamedCurveParameterSpec spec = ECNamedCurveTable.getParameterSpec("secp256k1");
    DOMAIN = new ECDomainParameters(spec.getCurve(), spec.getG(), spec.getN(), spec.getH());
  }

  /** Half the curve order N — the BIP-62 low-S boundary (canonical iff {@code s ≤ N/2}). */
  private static final BigInteger N_HALF = DOMAIN.getN().shiftRight(1);

  /**
   * Verify a secp256k1 ECDSA signature under <strong>Cardano's canonical rules</strong> — the exact
   * strictness the Plutus builtin {@code VERIFY_ECDSA_SECP256K1_SIGNATURE} and libsecp256k1
   * require, which {@link #verify}/{@link #verifyOrThrow} deliberately do NOT enforce. Prefer this
   * from any consensus/ledger caller.
   *
   * <p>Returns {@code true} only when ALL hold:
   *
   * <ul>
   *   <li>{@code message} is exactly 32 bytes;
   *   <li>{@code signature} is exactly 64 bytes — compact {@code r‖s}; DER is rejected;
   *   <li>{@code r, s ∈ [0, N)} (the compact-parse range libsecp256k1 enforces);
   *   <li>{@code s ≤ N/2} (BIP-62 low-S — a malleated high-S counterpart is rejected);
   *   <li>the signature verifies against {@code publicKey} for {@code message}.
   * </ul>
   *
   * <p>This is a total, fail-closed boolean predicate: any malformed or non-canonical input returns
   * {@code false} (it never throws). It does not distinguish "malformed" from "well-formed but not
   * verifying" — a caller that needs the Plutus error-vs-False distinction (a script ERROR on a bad
   * length/range vs the boolean False on a high-S / non-verifying sig) layers that on top, as
   * {@code BuiltinCrypto.verifyEcdsaSecp256k1} does (and so its consensus accept set is unaffected
   * by this method's existence).
   *
   * @param publicKey the 33-byte compressed public key (upstream pins {@code
   *     SECP256K1_ECDSA_PUBKEY_BYTES = 33}; the 65-byte uncompressed form is non-canonical → false)
   * @param message the 32-byte message hash (any other length is non-canonical → false)
   * @param signature the 64-byte compact {@code r‖s} signature (DER is non-canonical → false)
   * @return true iff the signature is valid AND canonical
   */
  public static boolean verifyCanonical(byte[] publicKey, byte[] message, byte[] signature) {
    if (publicKey == null || message == null || signature == null) {
      return false;
    }
    // Cardano requires a 33-byte compressed key, a 32-byte message hash and a 64-byte compact
    // signature; DER (70-72B) and any other length are non-canonical. The key width matters as much
    // as the others: rawDeserialiseVerKeyDSIGN accepts only 33 bytes, so accepting the 65-byte
    // uncompressed form here would widen the accept set past the node's.
    if (publicKey.length != 33 || message.length != 32 || signature.length != 64) {
      return false;
    }
    if (publicKey[0] != 0x02 && publicKey[0] != 0x03) {
      return false;
    }
    // Zero-slice compact r‖s parse (no copyOfRange temporaries).
    BigInteger r = new BigInteger(1, signature, 0, 32);
    BigInteger s = new BigInteger(1, signature, 32, 32);
    BigInteger n = DOMAIN.getN();
    // Compact-parse range: r, s ∈ [1, N) — libsecp256k1's parse_compact rejects r,s ≥ N, and a
    // zero half is not a verifying signature either (both were false via the signer before).
    if (r.signum() <= 0 || r.compareTo(n) >= 0 || s.signum() <= 0 || s.compareTo(n) >= 0) {
      return false;
    }
    // BIP-62 low-S canonicality: reject s > N/2.
    if (s.compareTo(N_HALF) > 0) {
      return false;
    }
    // Single ECPoint decompression feeding the vetted BouncyCastle verify; fail closed on any
    // malformed public key or signer-level refusal.
    try {
      ECPoint q = DOMAIN.getCurve().decodePoint(publicKey);
      if (q.isInfinity()) {
        return false;
      }
      return verifyPoint(q, message, r, s);
    } catch (RuntimeException badKeyOrSignature) {
      return false;
    }
  }

  /**
   * Single-shot ECDSA verification of {@code (r, s)} against the already-decoded point {@code q}.
   */
  private static boolean verifyPoint(ECPoint q, byte[] messageHash, BigInteger r, BigInteger s) {
    ECDSASigner signer = new ECDSASigner();
    signer.init(false, new ECPublicKeyParameters(q, DOMAIN));
    return signer.verifySignature(messageHash, r, s);
  }

  /**
   * Verify a secp256k1 ECDSA signature with <strong>general (non-Cardano) semantics</strong>.
   *
   * <p><b>Accepts high-S and DER.</b> This is a plain BouncyCastle ECDSA verify; it does NOT
   * enforce Cardano/libsecp256k1 canonicality (64-byte compact only, low-S, exact 32-byte message).
   * A consensus/ledger caller MUST use {@link #verifyCanonical} instead. This raw method is for
   * callers that intentionally want the permissive behaviour.
   *
   * @param publicKey 33-byte compressed or 65-byte uncompressed public key
   * @param message message hash (any length; BouncyCastle truncates over-long input to the curve
   *     order)
   * @param signature DER-encoded (70-72 bytes) or compact (64 bytes r‖s) signature
   * @return true if the signature is valid (high-S accepted)
   */
  public static boolean verify(byte[] publicKey, byte[] message, byte[] signature) {
    try {
      return verifyOrThrow(publicKey, message, signature);
    } catch (Exception e) {
      return false;
    }
  }

  /**
   * Validate a 33-byte compressed secp256k1 public key (upstream {@code secp256k1_ec_pubkey_parse}:
   * the prefix must be {@code 0x02}/{@code 0x03} and the x-coordinate must decompress to a valid
   * curve point).
   *
   * @param publicKey the 33-byte compressed public key
   * @throws IllegalArgumentException if the key is not a valid compressed secp256k1 point
   */
  public static void validateCompressedPublicKey(byte[] publicKey) {
    if (publicKey == null
        || publicKey.length != 33
        || (publicKey[0] != 0x02 && publicKey[0] != 0x03)) {
      throw new IllegalArgumentException("Invalid compressed secp256k1 public key");
    }
    // Throws IllegalArgumentException when the x-coordinate is not on the curve.
    DOMAIN.getCurve().decodePoint(publicKey);
  }

  /**
   * Verify with full validation — throws on malformed inputs.
   *
   * <p><b>Non-Cardano semantics:</b> like {@link #verify}, this accepts high-S and DER and does not
   * check the message length. Use {@link #verifyCanonical} for the Cardano/Plutus accept set.
   */
  public static boolean verifyOrThrow(byte[] publicKey, byte[] message, byte[] signature)
      throws java.io.IOException {
    if (publicKey == null || message == null || signature == null) {
      throw new IllegalArgumentException("secp256k1 verifyOrThrow: null input");
    }
    checkKeyShape(publicKey);
    // Parse signature once (compact zero-slice, no copyOfRange temporaries; DER via
    // ASN1Sequence.getInstance, which validates the structure and accepts both DER and DL sequence
    // encodings). The single ECPoint decompression and the r/s range check happen in the shared
    // tail below — the decompression strictly before the range check (PLT5-5).
    BigInteger r, s;
    if (signature.length == 64) {
      // Compact format: 32 bytes r, 32 bytes s.
      r = new BigInteger(1, signature, 0, 32);
      s = new BigInteger(1, signature, 32, 32);
    } else {
      ASN1Sequence seq = ASN1Sequence.getInstance(signature);
      r = ((ASN1Integer) seq.getObjectAt(0)).getValue();
      s = ((ASN1Integer) seq.getObjectAt(1)).getValue();
    }
    return verifyDecoded(publicKey, message, r, s);
  }

  /**
   * Verify an already-parsed {@code (r, s)} against {@code publicKey} with full validation — throws
   * on malformed inputs. The single ECPoint decompression runs before the {@code r}/{@code s} range
   * check, so an off-curve key throws even when {@code r} or {@code s} is out of range (PLT5-5).
   * Callers that parsed the signature themselves (no re-parse here) use this.
   */
  public static boolean verifyOrThrow(
      byte[] publicKey, byte[] message, BigInteger r, BigInteger s) {
    if (publicKey == null || message == null || r == null || s == null) {
      throw new IllegalArgumentException("secp256k1 verifyOrThrow: null input");
    }
    if (message.length != 32) {
      throw new IllegalArgumentException(
          "secp256k1 verifyOrThrow: message must be 32 bytes, got " + message.length);
    }
    return verifyDecoded(publicKey, message, r, s);
  }

  /**
   * The shared tail: validate the key shape, decompress once, range-check {@code r}/{@code s},
   * verify. General message lengths are the caller's contract (the 3-arg form is permissive; the
   * {@link BigInteger} form pins 32 bytes itself).
   */
  private static boolean verifyDecoded(
      byte[] publicKey, byte[] message, BigInteger r, BigInteger s) {
    ECPoint q = decodeKeyPoint(publicKey);
    // An out-of-range half is not a verifying signature (the signer returned false for these, and
    // verify() maps every refusal to false the same way).
    BigInteger n = DOMAIN.getN();
    if (r.signum() <= 0 || r.compareTo(n) >= 0 || s.signum() <= 0 || s.compareTo(n) >= 0) {
      return false;
    }
    return verifyPoint(q, message, r, s);
  }

  /** Validate the key shape up front: 33-byte compressed (0x02/0x03) or 65-byte uncompressed. */
  private static void checkKeyShape(byte[] publicKey) {
    if (publicKey.length != 33 && publicKey.length != 65) {
      throw new IllegalArgumentException("Invalid public key length: " + publicKey.length);
    }
    if (!((publicKey.length == 33 && (publicKey[0] == 0x02 || publicKey[0] == 0x03))
        || (publicKey.length == 65 && publicKey[0] == 0x04))) {
      throw new IllegalArgumentException("Invalid secp256k1 public key encoding");
    }
  }

  /**
   * Validate the key shape and decompress it once (decodePoint also rejects an x-coordinate that is
   * not on the curve).
   */
  private static ECPoint decodeKeyPoint(byte[] publicKey) {
    checkKeyShape(publicKey);
    ECPoint q = DOMAIN.getCurve().decodePoint(publicKey);
    if (q.isInfinity()) {
      throw new IllegalArgumentException("Invalid secp256k1 public key encoding");
    }
    return q;
  }
}
