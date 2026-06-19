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

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborReader;
import java.io.ByteArrayOutputStream;
import java.lang.foreign.MemorySegment;
import java.util.Arrays;
import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * Golden + structural tests for {@link HardForkApplyTxErrCodec}. The golden bytes are the wire form
 * derived directly from the pinned ouroboros-consensus + cardano-ledger sources (see {@code
 * lode/research/ouroboros-network/localtxsubmission-reject-reason.md}); they pin the deep nesting
 * so a tag/era-index/ordering regression is caught.
 */
final class HardForkApplyTxErrCodecTest {

  private static byte[] filled(int n, int b) {
    byte[] a = new byte[n];
    Arrays.fill(a, (byte) b);
    return a;
  }

  private static byte[] concat(byte[]... parts) {
    ByteArrayOutputStream out = new ByteArrayOutputStream();
    for (byte[] p : parts) {
      out.writeBytes(p);
    }
    return out.toByteArray();
  }

  @Test
  void badInputsUtxoSingleInputMatchesTheSourceDerivedGolden() {
    byte[] txId = filled(32, 0xAB);
    byte[] cbor =
        HardForkApplyTxErrCodec.encode(
            new ConwayApplyTxErr.BadInputsUtxo(List.of(new Transaction.Input(txId, 0))));

    // [ [6, [ [1,[2,[1,[0, [ [<txid32>, 0] ] ]]]] ] ] ]  — every byte from the source-derived spec.
    byte[] expected =
        concat(
            new byte[] {
              (byte) 0x81, //               encodeEitherMismatch [Right]
              (byte) 0x82, //               encodeNS [eraIndex, applyTxErr]
              (byte) 0x06, //                 era index 6 (Conway)
              (byte) 0x81, //                 ApplyTxError — 1 predicate failure (def-len)
              (byte) 0x82,
              (byte) 0x01, //     ConwayUtxowFailure (tag 1)
              (byte) 0x82,
              (byte) 0x02, //       UtxoFailure (tag 2)
              (byte) 0x82,
              (byte) 0x01, //         AlonzoInBabbageUtxoPredFailure (tag 1)
              (byte) 0x82,
              (byte) 0x00, //           BadInputsUTxO (tag 0)
              (byte) 0x81, //                          Set TxIn — 1 element, no 258 tag
              (byte) 0x82, //                            TxIn = [txId, index]
              (byte) 0x58,
              (byte) 0x20 //                  bstr, length 32
            },
            txId,
            new byte[] {(byte) 0x00}); //                  index 0

    assertArrayEquals(expected, cbor, "BadInputsUTxO single-input wire form");
  }

  @Test
  void envelopeStructureRoundTripsAsHardForkApplyTxErr() {
    byte[] txId = filled(32, 0x11);
    byte[] cbor =
        HardForkApplyTxErrCodec.encode(
            new ConwayApplyTxErr.BadInputsUtxo(List.of(new Transaction.Input(txId, 7))));

    CborReader r = new CborReader(MemorySegment.ofArray(cbor));
    assertEquals(1, r.readArrayHeader(), "encodeEitherMismatch Right => list len 1");
    assertEquals(2, r.readArrayHeader(), "encodeNS => list len 2");
    assertEquals(HardForkApplyTxErrCodec.CONWAY_ERA_INDEX, r.readUInt(), "era index 6");
    assertEquals(1, r.readArrayHeader(), "ApplyTxError => 1 failure");
    assertEquals(2, r.readArrayHeader());
    assertEquals(1, r.readUInt(), "ConwayUtxowFailure");
    assertEquals(2, r.readArrayHeader());
    assertEquals(2, r.readUInt(), "UtxoFailure");
    assertEquals(2, r.readArrayHeader());
    assertEquals(1, r.readUInt(), "AlonzoInBabbageUtxoPredFailure");
    assertEquals(2, r.readArrayHeader());
    assertEquals(0, r.readUInt(), "BadInputsUTxO");
    assertEquals(1, r.readArrayHeader(), "Set TxIn => 1 element");
    assertEquals(2, r.readArrayHeader(), "TxIn => [txId, index]");
    assertArrayEquals(txId, r.readByteString().toArray(java.lang.foreign.ValueLayout.JAVA_BYTE));
    assertEquals(7, r.readUInt());
  }

  @Test
  void setTxInIsEmittedInHaskellOrdTxInOrder() {
    // Two inputs supplied out of order: lower txId must come first; equal txId orders by index.
    byte[] lo = filled(32, 0x01);
    byte[] hi = filled(32, 0xFF);
    byte[] cbor =
        HardForkApplyTxErrCodec.encode(
            new ConwayApplyTxErr.BadInputsUtxo(
                List.of(new Transaction.Input(hi, 5), new Transaction.Input(lo, 9))));

    // Walk to the Set and assert the first TxIn is the lower txId.
    CborReader r = new CborReader(MemorySegment.ofArray(cbor));
    r.readArrayHeader(); // [Right]
    r.readArrayHeader(); // encodeNS
    r.readUInt(); // era
    r.readArrayHeader(); // ApplyTxError
    r.readArrayHeader();
    r.readUInt(); // ConwayUtxowFailure
    r.readArrayHeader();
    r.readUInt(); // UtxoFailure
    r.readArrayHeader();
    r.readUInt(); // AlonzoInBabbage
    r.readArrayHeader();
    r.readUInt(); // BadInputsUTxO
    assertEquals(2, r.readArrayHeader(), "Set TxIn => 2 elements");
    r.readArrayHeader(); // first TxIn
    assertArrayEquals(
        lo,
        r.readByteString().toArray(java.lang.foreign.ValueLayout.JAVA_BYTE),
        "lower txId sorts first");
  }

  @Test
  void largeSetUsesIndefiniteLengthAbove23Inputs() {
    // 24 distinct inputs (> lengthThreshold) => the Set must be indefinite-length (0x9f … 0xff).
    var inputs = new java.util.ArrayList<Transaction.Input>();
    for (int i = 0; i < 24; i++) {
      inputs.add(new Transaction.Input(filled(32, i), 0));
    }
    byte[] cbor = HardForkApplyTxErrCodec.encode(new ConwayApplyTxErr.BadInputsUtxo(inputs));
    // The Set header is the 14th byte after the fixed prefix [81 82 06 81 82 01 82 02 82 01 82 00].
    assertEquals((byte) 0x9f, cbor[12], "indefinite-array header for a >23-element Set");
    assertEquals((byte) 0xff, cbor[cbor.length - 1], "indefinite-array break terminator");
  }

  @Test
  void rejectsEmptyFailureListAndEmptyInputSet() {
    assertThrows(IllegalArgumentException.class, () -> HardForkApplyTxErrCodec.encode(List.of()));
    assertThrows(
        IllegalArgumentException.class, () -> new ConwayApplyTxErr.BadInputsUtxo(List.of()));
  }

  @Test
  void feeTooSmallEncodesThroughTheAlonzoUtxoEnvelopeWithMinThenSupplied() {
    // [ [6, [ [1,[2,[1,[4, minFee, theFee]]]] ] ] ] — same envelope as BadInputsUTxO, Alonzo tag 4.
    byte[] cbor = HardForkApplyTxErrCodec.encode(new ConwayApplyTxErr.FeeTooSmall(161_629, 1_000));
    CborReader r = new CborReader(MemorySegment.ofArray(cbor));
    assertEquals(1, r.readArrayHeader(), "encodeEitherMismatch Right");
    assertEquals(2, r.readArrayHeader(), "encodeNS");
    assertEquals(HardForkApplyTxErrCodec.CONWAY_ERA_INDEX, r.readUInt());
    assertEquals(1, r.readArrayHeader(), "ApplyTxError => 1 failure");
    assertEquals(2, r.readArrayHeader());
    assertEquals(1, r.readUInt(), "ConwayUtxowFailure");
    assertEquals(2, r.readArrayHeader());
    assertEquals(2, r.readUInt(), "UtxoFailure");
    assertEquals(2, r.readArrayHeader());
    assertEquals(1, r.readUInt(), "AlonzoInBabbageUtxoPredFailure");
    assertEquals(3, r.readArrayHeader(), "FeeTooSmallUTxO = [4, minFee, theFee]");
    assertEquals(4, r.readUInt(), "AlonzoUtxoPredFailure.FeeTooSmallUTxO tag 4");
    assertEquals(161_629, r.readUInt(), "minFee (expected) is encoded first");
    assertEquals(1_000, r.readUInt(), "supplied fee is encoded second");
  }

  @Test
  void replyMajorTypeIsArrayNotText_theRegressionThatBrokeCardanoCli() {
    byte[] cbor =
        HardForkApplyTxErrCodec.encode(
            new ConwayApplyTxErr.BadInputsUtxo(List.of(new Transaction.Input(filled(32, 1), 0))));
    int majorType = (cbor[0] & 0xFF) >> 5;
    assertTrue(
        majorType == 4, "reject reason must start as a CBOR array (major 4), never text (3)");
  }
}
