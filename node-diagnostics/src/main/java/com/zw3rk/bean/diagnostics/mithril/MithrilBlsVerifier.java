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
package com.zw3rk.bean.diagnostics.mithril;

import com.zw3rk.bean.crypto.Blake2b;
import com.zw3rk.bean.crypto.sodium.Bls12381;
import java.math.BigInteger;
import java.util.List;

/**
 * Verification-only BLS operations for Mithril's STM concatenation proof. The live signer remains
 * in node-app and delegates its closed-loop checks to this lower verification boundary.
 */
public final class MithrilBlsVerifier {

  private static final byte[] EMPTY_DST = new byte[0];

  /**
   * CBOR/ZCash compressed-point encoding: bit 6 (0x40) of the first byte flags the point at
   * infinity.
   */
  private static final int INFINITY_FLAG = 0x40;

  private MithrilBlsVerifier() {}

  /**
   * Reject the identity element before it reaches a pairing. {@code g1Uncompress}/{@code
   * g2Uncompress} check encoding, on-curve and prime-order subgroup, but the identity <em>is</em>
   * in the subgroup, so it passes all three. It cannot be allowed through: {@code e(H(m), O)} and
   * {@code e(O, g2)} are both 1, so an identity verification key paired with an identity signature
   * makes {@code finalVerify} accept <em>every</em> message — a universal forgery, not a corner
   * case. {@code BlsVote.validG1}/{@code validG2} already reject it for the Leios path; this is the
   * same check, and the Mithril path needed it just as much.
   */
  private static byte[] notTheIdentity(byte[] compressedPoint, byte[] uncompressed) {
    if ((compressedPoint[0] & INFINITY_FLAG) != 0) {
      throw new IllegalArgumentException("BLS point is the identity (point at infinity)");
    }
    return uncompressed;
  }

  /** Verify one Mithril min-sig BLS signature. */
  public static boolean verify(byte[] signature, byte[] verificationKey, byte[] message) {
    byte[] signaturePoint;
    byte[] verificationKeyPoint;
    try {
      signaturePoint = notTheIdentity(signature, Bls12381.g1Uncompress(signature));
      verificationKeyPoint =
          notTheIdentity(verificationKey, Bls12381.g2Uncompress(verificationKey));
    } catch (RuntimeException invalidPoint) {
      return false;
    }
    byte[] messagePoint = Bls12381.g1HashToGroup(message, EMPTY_DST);
    return Bls12381.finalVerify(
        Bls12381.millerLoop(messagePoint, verificationKeyPoint),
        Bls12381.millerLoop(signaturePoint, Bls12381.g2Generator()));
  }

  /**
   * Evaluate the dense mapping for one lottery index: {@code Blake2b-512("map" || message ||
   * index_le64 || signature)}.
   */
  public static byte[] evaluateDenseMapping(byte[] signature, byte[] message, long index) {
    // R5-S3-12: assemble the "map" || message || index_le64 || signature preimage directly into
    // one byte array — no ByteArrayOutputStream, no intermediate index/signature copies.
    byte[] preimage = prepareDenseMappingPreimage(signature, message);
    return evaluatePreparedDenseMapping(preimage, 3 + message.length, index);
  }

  /**
   * The dense-mapping preimage with the 8 index bytes left zeroed: {@code "map" || message || 0^8
   * || signature}. One per (signature, message); the per-index evaluation only patches the index
   * slot instead of re-copying the message and the signature.
   */
  static byte[] prepareDenseMappingPreimage(byte[] signature, byte[] message) {
    byte[] payload = new byte[3 + message.length + 8 + signature.length];
    payload[0] = 'm';
    payload[1] = 'a';
    payload[2] = 'p';
    System.arraycopy(message, 0, payload, 3, message.length);
    System.arraycopy(signature, 0, payload, 3 + message.length + 8, signature.length);
    return payload;
  }

  /**
   * Evaluate the dense mapping over a {@link #prepareDenseMappingPreimage prepared} payload,
   * patching the 8 little-endian index bytes at {@code indexOffset} in place. The payload is
   * caller-owned scratch (single-threaded reuse across a signer's indexes); all 8 slot bytes are
   * rewritten on every call.
   */
  static byte[] evaluatePreparedDenseMapping(byte[] payload, int indexOffset, long index) {
    for (int i = 0; i < 8; i++) {
      payload[indexOffset + i] = (byte) (index >>> (8 * i));
    }
    return Blake2b.hash512(payload);
  }

  /** Verify Mithril's rogue-key-safe aggregate of min-sig BLS signatures. */
  public static boolean verifyAggregate(
      byte[] message, List<byte[]> verificationKeys, List<byte[]> signatures) {
    int size = signatures.size();
    if (size == 0 || verificationKeys.size() != size) {
      return false;
    }
    byte[] aggregateSignaturePoint;
    byte[] aggregateVerificationKeyPoint;
    try {
      if (size == 1) {
        aggregateSignaturePoint =
            notTheIdentity(signatures.getFirst(), Bls12381.g1Uncompress(signatures.getFirst()));
        aggregateVerificationKeyPoint =
            notTheIdentity(
                verificationKeys.getFirst(), Bls12381.g2Uncompress(verificationKeys.getFirst()));
      } else {
        // SEC-F-5: one O(N) scalar buffer, not N preimage streams. Every contributor's
        // 48-byte signature is copied once into 0..size*48; each iteration overwrites only
        // the final 8 bytes (bigEndianU64(i)) before the 128-bit hash.
        byte[] scalarInput = new byte[size * 48 + 8];
        for (int s = 0; s < size; s++) {
          if (signatures.get(s).length != 48) {
            return false; // malformed G1 signature (the uncompress below would reject it too)
          }
          System.arraycopy(signatures.get(s), 0, scalarInput, s * 48, 48);
        }
        BigInteger[] scalars = new BigInteger[size];
        byte[][] signaturePoints = new byte[size][];
        byte[][] verificationKeyPoints = new byte[size][];
        for (int i = 0; i < size; i++) {
          // R5-S3-16: write the 8 big-endian index bytes directly into scalarInput — no
          // per-iteration index array.
          for (int b = 0; b < 8; b++) {
            scalarInput[size * 48 + b] = (byte) (i >>> (8 * (7 - b)));
          }
          scalars[i] = littleEndianScalar(Blake2b.hash128(scalarInput));
          // Every contributor is checked, not just the aggregate: the rogue-key scalars make one
          // identity contributor hard to spot in the sum, and a signer set that admits one has
          // already lost the property the aggregate is supposed to carry.
          signaturePoints[i] =
              notTheIdentity(signatures.get(i), Bls12381.g1Uncompress(signatures.get(i)));
          verificationKeyPoints[i] =
              notTheIdentity(
                  verificationKeys.get(i), Bls12381.g2Uncompress(verificationKeys.get(i)));
        }
        aggregateSignaturePoint = Bls12381.g1MultiScalarMul(scalars, signaturePoints);
        aggregateVerificationKeyPoint = Bls12381.g2MultiScalarMul(scalars, verificationKeyPoints);
      }
    } catch (RuntimeException invalidPoint) {
      return false;
    }
    byte[] messagePoint = Bls12381.g1HashToGroup(message, EMPTY_DST);
    return Bls12381.finalVerify(
        Bls12381.millerLoop(messagePoint, aggregateVerificationKeyPoint),
        Bls12381.millerLoop(aggregateSignaturePoint, Bls12381.g2Generator()));
  }

  private static BigInteger littleEndianScalar(byte[] littleEndian) {
    // R5-S3-16: reverse the fresh hash output in place instead of allocating a big-endian copy.
    for (int i = 0, j = littleEndian.length - 1; i < j; i++, j--) {
      byte tmp = littleEndian[i];
      littleEndian[i] = littleEndian[j];
      littleEndian[j] = tmp;
    }
    return new BigInteger(1, littleEndian);
  }
}
