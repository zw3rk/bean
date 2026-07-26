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
import java.io.ByteArrayOutputStream;
import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.util.List;

/**
 * Verification-only BLS operations for Mithril's STM concatenation proof. The live signer remains
 * in node-app and delegates its closed-loop checks to this lower verification boundary.
 */
public final class MithrilBlsVerifier {

  private static final byte[] EMPTY_DST = new byte[0];

  private MithrilBlsVerifier() {}

  /** Verify one Mithril min-sig BLS signature. */
  public static boolean verify(byte[] signature, byte[] verificationKey, byte[] message) {
    byte[] signaturePoint;
    byte[] verificationKeyPoint;
    try {
      signaturePoint = Bls12381.g1Uncompress(signature);
      verificationKeyPoint = Bls12381.g2Uncompress(verificationKey);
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
    ByteArrayOutputStream buffer = new ByteArrayOutputStream();
    buffer.writeBytes("map".getBytes(StandardCharsets.US_ASCII));
    buffer.writeBytes(message);
    buffer.writeBytes(littleEndianU64(index));
    buffer.writeBytes(signature);
    return Blake2b.hash512(buffer.toByteArray());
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
        aggregateSignaturePoint = Bls12381.g1Uncompress(signatures.getFirst());
        aggregateVerificationKeyPoint = Bls12381.g2Uncompress(verificationKeys.getFirst());
      } else {
        ByteArrayOutputStream allSignatures = new ByteArrayOutputStream();
        for (byte[] signature : signatures) {
          allSignatures.writeBytes(signature);
        }
        byte[] scalarBase = allSignatures.toByteArray();
        BigInteger[] scalars = new BigInteger[size];
        byte[][] signaturePoints = new byte[size][];
        byte[][] verificationKeyPoints = new byte[size][];
        for (int i = 0; i < size; i++) {
          ByteArrayOutputStream preimage = new ByteArrayOutputStream();
          preimage.writeBytes(scalarBase);
          preimage.writeBytes(bigEndianU64(i));
          scalars[i] = littleEndianScalar(Blake2b.hash128(preimage.toByteArray()));
          signaturePoints[i] = Bls12381.g1Uncompress(signatures.get(i));
          verificationKeyPoints[i] = Bls12381.g2Uncompress(verificationKeys.get(i));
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

  private static byte[] littleEndianU64(long value) {
    byte[] bytes = new byte[8];
    for (int i = 0; i < bytes.length; i++) {
      bytes[i] = (byte) (value >>> (8 * i));
    }
    return bytes;
  }

  private static byte[] bigEndianU64(long value) {
    byte[] bytes = new byte[8];
    for (int i = 0; i < bytes.length; i++) {
      bytes[7 - i] = (byte) (value >>> (8 * i));
    }
    return bytes;
  }

  private static BigInteger littleEndianScalar(byte[] littleEndian) {
    byte[] bigEndian = new byte[littleEndian.length];
    for (int i = 0; i < littleEndian.length; i++) {
      bigEndian[i] = littleEndian[littleEndian.length - 1 - i];
    }
    return new BigInteger(1, bigEndian);
  }
}
