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
import java.util.Arrays;
import org.bouncycastle.asn1.ASN1Integer;
import org.bouncycastle.asn1.ASN1Sequence;
import org.bouncycastle.crypto.params.ECDomainParameters;
import org.bouncycastle.crypto.params.ECPublicKeyParameters;
import org.bouncycastle.crypto.signers.ECDSASigner;
import org.bouncycastle.jce.ECNamedCurveTable;
import org.bouncycastle.jce.spec.ECNamedCurveParameterSpec;
import org.bouncycastle.math.ec.ECPoint;

/**
 * secp256k1 ECDSA verification using BouncyCastle.
 *
 * <p>Used by the Plutus V2 builtin {@code VERIFY_ECDSA_SECP256K1_SIGNATURE}.
 * Accepts compressed (33B) or uncompressed (65B) public keys and
 * DER-encoded or compact (64B r‖s) signatures.
 */
public final class Secp256k1 {

  private Secp256k1() {}

  private static final ECDomainParameters DOMAIN;

  static {
    ECNamedCurveParameterSpec spec = ECNamedCurveTable.getParameterSpec("secp256k1");
    DOMAIN = new ECDomainParameters(
        spec.getCurve(), spec.getG(), spec.getN(), spec.getH());
  }

  /**
   * Verify a secp256k1 ECDSA signature.
   *
   * @param publicKey 33-byte compressed or 65-byte uncompressed public key
   * @param message   32-byte message hash
   * @param signature DER-encoded (70-72 bytes) or compact (64 bytes r‖s) signature
   * @return true if the signature is valid
   */
  public static boolean verify(byte[] publicKey, byte[] message, byte[] signature) {
    try {
      return verifyOrThrow(publicKey, message, signature);
    } catch (Exception e) {
      return false;
    }
  }

  /**
   * Verify with full validation — throws on malformed inputs.
   */
  public static boolean verifyOrThrow(byte[] publicKey, byte[] message, byte[] signature)
      throws java.io.IOException {
    // Parse public key
    ECPoint q = DOMAIN.getCurve().decodePoint(ensureUncompressed(publicKey));
    ECPublicKeyParameters pubKey = new ECPublicKeyParameters(q, DOMAIN);

    // Parse signature
    BigInteger r, s;
    if (signature.length == 64) {
      // Compact format: 32 bytes r, 32 bytes s
      r = new BigInteger(1, Arrays.copyOfRange(signature, 0, 32));
      s = new BigInteger(1, Arrays.copyOfRange(signature, 32, 64));
    } else {
      // DER format. ASN1Sequence.getInstance validates the structure and accepts both DER and DL
      // sequence encodings — the old (DERSequence) cast threw ClassCastException on a non-DER
      // sequence form (which the lenient catch in verify() then turned into a spurious "false").
      ASN1Sequence seq = ASN1Sequence.getInstance(signature);
      r = ((ASN1Integer) seq.getObjectAt(0)).getValue();
      s = ((ASN1Integer) seq.getObjectAt(1)).getValue();
    }

    ECDSASigner signer = new ECDSASigner();
    signer.init(false, pubKey);
    return signer.verifySignature(message, r, s);
  }

  /** Ensure the public key is in uncompressed format (04 ‖ x ‖ y). */
  private static byte[] ensureUncompressed(byte[] key) {
    if (key.length == 65) return key;
    if (key.length == 33) {
      // Decompress: use BouncyCastle's curve point decoding
      ECPoint point = DOMAIN.getCurve().decodePoint(key);
      return point.getEncoded(false);
    }
    throw new IllegalArgumentException("Invalid public key length: " + key.length);
  }
}
