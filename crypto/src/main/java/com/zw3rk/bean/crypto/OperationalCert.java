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

import java.nio.ByteBuffer;

/**
 * A Praos operational certificate: the offline <em>cold</em> key authorizes a hot {@linkplain
 * Sum6Kes KES} verification key for a span of KES periods. A block's issuer presents this so
 * verifiers can trust its KES signatures without the cold key ever touching an online node.
 *
 * <p>The cold key signs (Ed25519) the bytes {@code rawHotKesVKey(32) ‖ word64BE(counter) ‖
 * word64BE(kesPeriod)} — exactly cardano-ledger's {@code OCertSignable} representation ({@code
 * Cardano.Protocol.TPraos.OCert}). A certificate is valid for a block whose KES period lies in
 * {@code [kesPeriod, kesPeriod + maxEvolutions)} (with {@code maxEvolutions = }{@link
 * Sum6Kes#PERIODS}); the block's KES signature is then checked at period {@code blockKesPeriod -
 * kesPeriod}.
 *
 * <p>(Lives in {@code crypto} for now as a cold-key→hot-KES authorization; it will move to a
 * consensus module when one exists.)
 */
public record OperationalCert(
    byte[] hotKesVKey, long counter, long kesPeriod, byte[] coldSignature) {

  /** The hot KES verification key is a 32-byte Blake2b-256 (Sum6KES vkey); reject anything else. */
  public OperationalCert {
    if (hotKesVKey == null || hotKesVKey.length != 32) {
      throw new IllegalArgumentException(
          "operational certificate hot KES vkey must be 32 bytes, got "
              + (hotKesVKey == null ? "null" : hotKesVKey.length));
    }
    if (coldSignature == null) {
      // L-01 (audit CRYPTO-5): a null cold signature is a malformed operational certificate at the
      // CBOR-decode boundary, not a programming bug — surface a diagnosable error, not a bare NPE
      // from .clone(). An empty [] (the unsigned-cert signable-bytes construction) and a 64-byte
      // Ed25519 signature are both legal and left to the crypto verify.
      throw new IllegalArgumentException("operational certificate cold signature must not be null");
    }
    hotKesVKey = hotKesVKey.clone();
    coldSignature = coldSignature.clone();
  }

  /** The bytes the cold key signs: {@code hotKesVKey ‖ word64BE(counter) ‖ word64BE(kesPeriod)}. */
  public byte[] signableBytes() {
    return ByteBuffer.allocate(hotKesVKey.length + 2 * Long.BYTES)
        .put(hotKesVKey)
        .putLong(counter) // ByteBuffer is big-endian by default
        .putLong(kesPeriod)
        .array();
  }

  /** True iff {@code coldVKey} (the block issuer's cold key) authorized this hot KES key. */
  public boolean verify(byte[] coldVKey) {
    return Ed25519.verify(coldVKey, signableBytes(), coldSignature);
  }

  /**
   * True iff a block at {@code blockKesPeriod} falls within this certificate's evolution window.
   */
  public boolean withinWindow(long blockKesPeriod, int maxEvolutions) {
    if (Long.compareUnsigned(blockKesPeriod, kesPeriod) < 0) {
      return false;
    }
    long end = kesPeriod + maxEvolutions;
    if (Long.compareUnsigned(end, kesPeriod) < 0) {
      // Unsigned wrap (upstream cardano-ledger OCert.hs Word arithmetic: c0 <= kp &&
      // kp < c0 + maxKESiterations): the wrapped end lies below kesPeriod, so no period >=
      // kesPeriod satisfies the upper bound — the window is empty, not unbounded.
      return false;
    }
    return Long.compareUnsigned(blockKesPeriod, end) < 0;
  }

  /** Issue a certificate: the cold key signs the authorization of {@code hotKesVKey}. */
  public static OperationalCert issue(
      byte[] coldSecretKey, byte[] hotKesVKey, long counter, long kesPeriod) {
    OperationalCert unsigned = new OperationalCert(hotKesVKey, counter, kesPeriod, new byte[0]);
    byte[] signature = Ed25519.sign(coldSecretKey, unsigned.signableBytes());
    return new OperationalCert(hotKesVKey, counter, kesPeriod, signature);
  }
}
