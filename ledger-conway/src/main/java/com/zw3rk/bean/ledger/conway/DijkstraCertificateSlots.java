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
package com.zw3rk.bean.ledger.conway;

import com.zw3rk.bean.cbor.CborReader;

/**
 * The two trailing certificate slots of a Dijkstra {@code block_body}, decoded the way the Haskell
 * block-body decoder decodes them (decoder version 12, the Dijkstra era's {@code eraProtVerLow}).
 *
 * <p>Upstream reads both slots with {@code decodeNullStrictMaybe decCBOR}, so a body whose
 * certificate cannot be decoded is not a block at all, however few transactions it carries
 * (cardano-ledger {@code d93c654699c8f10c883a625168f65dd387abc695}, {@code
 * eras/dijkstra/impl/src/Cardano/Ledger/Dijkstra/BlockBody/Internal.hs:198-206}):
 *
 * <ul>
 *   <li><b>Leios slot</b> — {@code null} or a {@code LeiosCert}, {@code decodeRecordNamed
 *       "LeiosCert" (const 2)} of a signers bitfield and a signature ({@code
 *       libs/cardano-ledger-binary/src/Cardano/Ledger/Binary/Decoding/DecCBOR.hs:710-734}). The
 *       record is a definite 2-array, or an indefinite array closed after two items ({@code
 *       Decoder.hs:690-699}). The signers are a byte string, definite or indefinite with the chunks
 *       concatenated ({@code decodeBytes} at version 12, {@code Decoder.hs:358-363}), of at most
 *       {@value #MAX_SIGNER_BYTES} bytes: {@code maxLeiosCertSignersBytes = (maxLeiosCommitteeSize
 *       + 7) / 8} with {@code maxLeiosCommitteeSize = 2^16} (cardano-base {@code
 *       cardano-crypto-leios/src/Cardano/Crypto/Leios.hs:176-179}). The signature is {@code
 *       SigDSIGN LeiosDSIGN}, {@code decodeFixedSized} ({@code Decoder.hs:365-366}) of a byte
 *       string, again definite or indefinite; {@code LeiosDSIGN = BLS12381MinSigDSIGN}, whose
 *       signature is a compressed G1 point of {@value #SIGNATURE_BYTES} bytes ({@code
 *       cardano-crypto-class/src/Cardano/Crypto/DSIGN/BLS12381/Internal.hs}, {@code
 *       FixedSizeCodec}, {@code FixedSize = CompressedPointSize (DualCurve curve)}).
 *   <li><b>Peras slot</b> — {@code null} or a {@code PerasCert}, a {@code newtype} over {@code
 *       ByteArray} with a derived {@code DecCBOR} ({@code Internal.hs:222-224}): a byte string,
 *       definite or indefinite at version 12 ({@code Decoder.hs:1379-1385}).
 * </ul>
 *
 * <p><b>Not checked here:</b> upstream's signature decoder also refuses a 48-byte string that is
 * not a valid compressed G1 point in the prime-order subgroup ({@code rawDecodeFixedSized}, {@code
 * blsUncompress}). That needs the BLS backend, which this module does not depend on; it is a
 * recorded follow-up, so a certificate with the right size and an invalid point is still admitted.
 *
 * <p>Both readers throw {@link IllegalStateException} naming the slot, the same refusal a bad
 * transaction-array shape gets in {@link ConwayBlockBody#decodeNonSegregated(byte[], int)}. The
 * decoded certificate is not kept: observers take the certificate from the raw body bytes.
 */
final class DijkstraCertificateSlots {

  /** {@code (maxLeiosCommitteeSize + 7) / 8} with {@code maxLeiosCommitteeSize = 65536}. */
  static final int MAX_SIGNER_BYTES = (65_536 + 7) / 8;

  /** A compressed BLS12-381 G1 point, the {@code MinSig} signature size. */
  static final int SIGNATURE_BYTES = 48;

  private static final int NULL_MAJOR = 7;

  private DijkstraCertificateSlots() {}

  /**
   * Consume the {@code leios_certificate / nil} slot, refusing what the Haskell decoder refuses.
   */
  static void readLeios(CborReader r) {
    if (readNullIfPresent(r, "leios_certificate")) {
      return;
    }
    long fields = readArrayHeader(r, "leios_certificate");
    if (fields >= 0 && fields != 2) {
      throw new IllegalStateException(
          "Dijkstra leios_certificate must be a 2-element array, got " + fields + " elements");
    }
    int signers = byteString(r, "leios_certificate signers").length;
    if (signers > MAX_SIGNER_BYTES) {
      throw new IllegalStateException(
          "Dijkstra leios_certificate signers of "
              + signers
              + " bytes exceeds the maximum of "
              + MAX_SIGNER_BYTES);
    }
    int signature = byteString(r, "leios_certificate signature").length;
    if (signature != SIGNATURE_BYTES) {
      throw new IllegalStateException(
          "Dijkstra leios_certificate signature must be "
              + SIGNATURE_BYTES
              + " bytes, got "
              + signature);
    }
    if (fields < 0 && !r.tryReadBreak()) {
      throw new IllegalStateException("Dijkstra leios_certificate carries more than 2 elements");
    }
  }

  /**
   * Consume the {@code peras_certificate / nil} slot, refusing what the Haskell decoder refuses.
   */
  static void readPeras(CborReader r) {
    if (!readNullIfPresent(r, "peras_certificate")) {
      byteString(r, "peras_certificate");
    }
  }

  private static boolean readNullIfPresent(CborReader r, String slot) {
    try {
      if (r.peekMajorType() == NULL_MAJOR) {
        r.readNull(); // any other simple value is not null, and no certificate decoder takes one
        return true;
      }
      return false;
    } catch (RuntimeException e) {
      throw new IllegalStateException("Dijkstra " + slot + " is malformed: " + e.getMessage(), e);
    }
  }

  private static long readArrayHeader(CborReader r, String slot) {
    try {
      return r.readArrayHeader();
    } catch (RuntimeException e) {
      throw new IllegalStateException(
          "Dijkstra " + slot + " must be an array: " + e.getMessage(), e);
    }
  }

  private static byte[] byteString(CborReader r, String what) {
    try {
      return r.readByteString().toArray(java.lang.foreign.ValueLayout.JAVA_BYTE);
    } catch (RuntimeException e) {
      throw new IllegalStateException(
          "Dijkstra " + what + " must be a byte string: " + e.getMessage(), e);
    }
  }
}
