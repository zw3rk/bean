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
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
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

    // [ [6, [ [1,[0,[1, 258([ [<txid32>, 0] ]) ]]] ] ] ] — deployed Conway-native wire form.
    byte[] expected =
        concat(
            new byte[] {
              (byte) 0x81, //               encodeEitherMismatch [Right]
              (byte) 0x82, //               encodeNS [eraIndex, applyTxErr]
              (byte) 0x06, //                 era index 6 (Conway)
              (byte) 0x81, //                 ApplyTxError — 1 predicate failure (def-len)
              (byte) 0x82,
              (byte) 0x01, //     ConwayLedgerPredFailure.ConwayUtxowFailure (tag 1)
              (byte) 0x82,
              (byte) 0x00, //       ConwayUtxowPredFailure.UtxoFailure (tag 0)
              (byte) 0x82,
              (byte) 0x01, //         ConwayUtxoPredFailure.BadInputsUTxO (tag 1)
              (byte) 0xd9,
              (byte) 0x01,
              (byte) 0x02, //          tag 258 (CBOR set) on the NonEmptySet
              (byte) 0x81, //                            set — 1 element
              (byte) 0x82, //                            TxIn = [txId, index]
              (byte) 0x58,
              (byte) 0x20 //                  bstr, length 32
            },
            txId,
            new byte[] {(byte) 0x00}); //                  index 0

    assertArrayEquals(expected, cbor, "BadInputsUTxO single-input wire form (Conway-native)");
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
    assertEquals(0, r.readUInt(), "ConwayUtxowPredFailure.UtxoFailure (tag 0)");
    assertEquals(2, r.readArrayHeader());
    assertEquals(1, r.readUInt(), "ConwayUtxoPredFailure.BadInputsUTxO (tag 1)");
    assertEquals(258, r.readTag(), "NonEmptySet carries CBOR set tag 258");
    assertEquals(1, r.readArrayHeader(), "set => 1 element");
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
    r.readUInt(); // UtxoFailure (0)
    r.readArrayHeader();
    r.readUInt(); // BadInputsUTxO (1)
    assertEquals(258, r.readTag(), "set tag 258");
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
    // Prefix: [81 82 06 81 82 01 82 00 82 01] (10) + [d9 01 02] set tag 258 (3) => set header at
    // 13.
    assertEquals((byte) 0xd9, cbor[10], "set tag 258 byte 1");
    assertEquals((byte) 0x9f, cbor[13], "indefinite-array header for a >23-element Set");
    assertEquals((byte) 0xff, cbor[cbor.length - 1], "indefinite-array break terminator");
  }

  @Test
  void rejectsEmptyFailureListAndEmptyInputSet() {
    assertThrows(IllegalArgumentException.class, () -> HardForkApplyTxErrCodec.encode(List.of()));
    assertThrows(
        IllegalArgumentException.class, () -> new ConwayApplyTxErr.BadInputsUtxo(List.of()));
  }

  @Test
  void feeTooSmallEncodesThroughTheConwayUtxoEnvelopeAtTag5() {
    // [ [6, [ [1,[0,[5, minFee, theFee]]] ] ] ] — Conway-native: UtxoFailure(0),
    // FeeTooSmallUTxO(5).
    byte[] cbor = HardForkApplyTxErrCodec.encode(new ConwayApplyTxErr.FeeTooSmall(161_629, 1_000));
    CborReader r = new CborReader(MemorySegment.ofArray(cbor));
    assertEquals(1, r.readArrayHeader(), "encodeEitherMismatch Right");
    assertEquals(2, r.readArrayHeader(), "encodeNS");
    assertEquals(HardForkApplyTxErrCodec.CONWAY_ERA_INDEX, r.readUInt());
    assertEquals(1, r.readArrayHeader(), "ApplyTxError => 1 failure");
    assertEquals(2, r.readArrayHeader());
    assertEquals(1, r.readUInt(), "ConwayUtxowFailure");
    assertEquals(2, r.readArrayHeader());
    assertEquals(0, r.readUInt(), "ConwayUtxowPredFailure.UtxoFailure (tag 0)");
    assertEquals(3, r.readArrayHeader(), "FeeTooSmallUTxO = [5, c1, c2]");
    assertEquals(5, r.readUInt(), "ConwayUtxoPredFailure.FeeTooSmallUTxO tag 5");
    assertEquals(161_629, r.readUInt(), "minFee (expected) first");
    assertEquals(1_000, r.readUInt(), "supplied fee second");
  }

  @Test
  void validationTagMismatchMatchesTheSourceDerivedUtxosGolden() {
    // The ONLY ledger verdict for "a Plutus script failed" (T20). Derived from cardano-ledger
    // a8202cd7:
    //   ConwayLedgerPredFailure.ConwayUtxowFailure          (Ledger.hs)  Sum 1 -> [1, _]
    //   ConwayUtxowPredFailure.UtxoFailure                  (Utxow.hs)   Sum 0 -> [0, _]
    //   ConwayUtxoPredFailure.UtxosFailure                  (Utxo.hs)    Sum 0 -> [0, _]
    //   ConwayUtxosPredFailure.ValidationTagMismatch        (Utxos.hs)   Sum 0 !> To v !> To d
    //   IsPhase2Valid                                       (Tx.hs)      -> CBOR bool
    //   TagMismatchDescription.FailedUnexpectedly           (Utxos.hs)   Sum 1 !> To fs
    //   FailureDescription.PlutusFailure                    (Utxos.hs)   Sum 1 !> To s !> To b
    byte[] cbor =
        HardForkApplyTxErrCodec.encode(
            new ConwayApplyTxErr.ValidationTagMismatch(
                true, List.of(new ConwayApplyTxErr.PlutusFailure("boom", new byte[0]))));
    byte[] expected =
        new byte[] {
          (byte) 0x81, //             encodeEitherMismatch [Right]
          (byte) 0x82, //             encodeNS [eraIndex, applyTxErr]
          (byte) 0x06, //               era index 6 (Conway)
          (byte) 0x81, //               ApplyTxError — 1 predicate failure
          (byte) 0x82,
          (byte) 0x01, //     ConwayUtxowFailure (tag 1)
          (byte) 0x82,
          (byte) 0x00, //       UtxoFailure (tag 0)
          (byte) 0x82,
          (byte) 0x00, //         UtxosFailure (tag 0)
          (byte) 0x83,
          (byte) 0x00, //           ValidationTagMismatch (tag 0) — 3-element Sum
          (byte) 0xf5, //           IsPhase2Valid = true (CBOR bool)
          (byte) 0x82,
          (byte) 0x01, //           FailedUnexpectedly (tag 1)
          (byte) 0x81, //             NonEmpty FailureDescription — 1 element
          (byte) 0x83,
          (byte) 0x01, //             PlutusFailure (tag 1 — NOT 0; upstream kept a removed
          //                          constructor's numbering for N2C stability)
          (byte) 0x64,
          (byte) 0x62,
          (byte) 0x6f,
          (byte) 0x6f,
          (byte) 0x6d, //             "boom"
          (byte) 0x40 //              reconstructionDetail: empty byte string
        };
    assertArrayEquals(expected, cbor, "ValidationTagMismatch/FailedUnexpectedly wire form");

    ConwayApplyTxErr decoded = HardForkApplyTxErrCodec.decodeFirst(cbor).orElseThrow();
    ConwayApplyTxErr.ValidationTagMismatch back =
        assertInstanceOf(ConwayApplyTxErr.ValidationTagMismatch.class, decoded);
    assertTrue(back.declaredValid(), "the is_valid tag the transaction carried");
    assertEquals(1, back.failures().size());
    assertEquals("boom", back.failures().get(0).description());
    assertArrayEquals(new byte[0], back.failures().get(0).reconstructionDetail());
  }

  @Test
  void validationTagMismatchWithNoFailuresIsPassedUnexpectedly() {
    // Upstream's TagMismatchDescription is PassedUnexpectedly | FailedUnexpectedly (NonEmpty …);
    // the NonEmpty makes the empty list unrepresentable there, so bean's empty list IS Sum 0.
    byte[] cbor =
        HardForkApplyTxErrCodec.encode(
            new ConwayApplyTxErr.ValidationTagMismatch(false, List.of()));
    assertArrayEquals(
        new byte[] {
          (byte) 0x81,
          (byte) 0x82,
          (byte) 0x06,
          (byte) 0x81,
          (byte) 0x82,
          (byte) 0x01, // ConwayUtxowFailure
          (byte) 0x82,
          (byte) 0x00, // UtxoFailure
          (byte) 0x82,
          (byte) 0x00, // UtxosFailure
          (byte) 0x83,
          (byte) 0x00, // ValidationTagMismatch
          (byte) 0xf4, //             IsPhase2Valid = false
          (byte) 0x81,
          (byte) 0x00 // PassedUnexpectedly (Sum 0, no args)
        },
        cbor,
        "ValidationTagMismatch/PassedUnexpectedly wire form");

    ConwayApplyTxErr.ValidationTagMismatch back =
        assertInstanceOf(
            ConwayApplyTxErr.ValidationTagMismatch.class,
            HardForkApplyTxErrCodec.decodeFirst(cbor).orElseThrow());
    assertFalse(back.declaredValid());
    assertTrue(back.failures().isEmpty(), "empty failures round-trips as PassedUnexpectedly");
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

  /**
   * T103 — a Conway {@code InvalidPrevGovActionId} whose {@code govAction} array is indefinite
   * decodes the anchor exactly like the definite twin (mirroring the Dijkstra arm).
   */
  @Test
  void invalidPrevGovActionIdWithIndefiniteGovActionDecodesTheAnchor() {
    byte[] anchorHash = filled(32, 0xCD);
    String url = "https://example.com/a";
    byte[] cbor =
        HardForkApplyTxErrCodec.encode(
            new ConwayApplyTxErr.InvalidPrevGovActionId(6, url, anchorHash));
    // govAction [6] followed by the anchor array: 81 06 82 — patched to indefinite 9f 06 ff 82.
    byte[] indef =
        spliceOnce(
            cbor,
            new byte[] {(byte) 0x81, (byte) 0x06, (byte) 0x82},
            new byte[] {(byte) 0x9f, (byte) 0x06, (byte) 0xff, (byte) 0x82});
    ConwayApplyTxErr.InvalidPrevGovActionId back =
        assertInstanceOf(
            ConwayApplyTxErr.InvalidPrevGovActionId.class,
            HardForkApplyTxErrCodec.decodeFirst(indef).orElseThrow());
    assertEquals(6, back.govActionType());
    assertEquals(url, back.anchorUrl());
    assertArrayEquals(anchorHash, back.anchorHash());
  }

  /**
   * T104 — a {@code 2^32 + k} govAction type must not alias to the small {@code int} {@code k}:
   * {@code decodeFirst} fails closed (its {@code catch (RuntimeException) -> empty} contract)
   * instead of returning the type-6 failure.
   */
  @Test
  void widenedGovActionTypeDoesNotAliasToASmallInt() {
    byte[] cbor =
        HardForkApplyTxErrCodec.encode(
            new ConwayApplyTxErr.InvalidPrevGovActionId(
                6, "https://example.com/a", filled(32, 0xCD)));
    assertEquals(
        6,
        assertInstanceOf(
                ConwayApplyTxErr.InvalidPrevGovActionId.class,
                HardForkApplyTxErrCodec.decodeFirst(cbor).orElseThrow())
            .govActionType(),
        "the narrow twin decodes as type 6");
    // Widen only the govAction type uint to 2^32 + 6, keeping the array definite.
    byte[] patched =
        spliceOnce(
            cbor,
            new byte[] {(byte) 0x81, (byte) 0x06, (byte) 0x82},
            new byte[] {
              (byte) 0x81,
              (byte) 0x1b,
              (byte) 0x00,
              (byte) 0x00,
              (byte) 0x00,
              (byte) 0x01,
              (byte) 0x00,
              (byte) 0x00,
              (byte) 0x00,
              (byte) 0x06,
              (byte) 0x82
            });
    assertTrue(
        HardForkApplyTxErrCodec.decodeFirst(patched).isEmpty(),
        "a 2^32 + 6 govAction type must fail closed, never decode as type 6");
  }

  /**
   * T104 — a {@code 2^32 + k} Voter tag must not alias to the small {@code int} {@code k}: {@code
   * decodeFirst} fails closed (its {@code catch (RuntimeException) -> empty} contract) instead of
   * returning the tag-2 voter.
   */
  @Test
  void widenedVoterTagDoesNotAliasToASmallInt() {
    byte[] cbor =
        HardForkApplyTxErrCodec.encode(
            new ConwayApplyTxErr.VotersDoNotExist(
                List.of(new ConwayApplyTxErr.Voter(2, filled(32, 0xAB)))));
    assertEquals(
        2,
        assertInstanceOf(
                ConwayApplyTxErr.VotersDoNotExist.class,
                HardForkApplyTxErrCodec.decodeFirst(cbor).orElseThrow())
            .voters()
            .get(0)
            .tag(),
        "the narrow twin decodes with tag 2");
    // Voter [2, h32] opens with 82 02 5820 ab — widen only the tag uint to 2^32 + 2.
    byte[] patched =
        spliceOnce(
            cbor,
            new byte[] {(byte) 0x82, (byte) 0x02, (byte) 0x58, (byte) 0x20, (byte) 0xAB},
            new byte[] {
              (byte) 0x82,
              (byte) 0x1b,
              (byte) 0x00,
              (byte) 0x00,
              (byte) 0x00,
              (byte) 0x01,
              (byte) 0x00,
              (byte) 0x00,
              (byte) 0x00,
              (byte) 0x02,
              (byte) 0x58,
              (byte) 0x20,
              (byte) 0xAB
            });
    assertTrue(
        HardForkApplyTxErrCodec.decodeFirst(patched).isEmpty(),
        "a 2^32 + 2 Voter tag must fail closed, never decode as tag 2");
  }

  /**
   * Replace the single occurrence of {@code needle} in {@code cbor} with {@code replacement}; the
   * occurrence must be unique so the patch cannot silently hit the wrong site if the encoder
   * changes shape.
   */
  private static byte[] spliceOnce(byte[] cbor, byte[] needle, byte[] replacement) {
    int first = indexOf(cbor, needle, 0);
    assertTrue(first >= 0, "the patch site must exist in the encoded failure");
    assertEquals(
        -1, indexOf(cbor, needle, first + 1), "the patch site must be unique in the encoding");
    byte[] out = new byte[cbor.length - needle.length + replacement.length];
    System.arraycopy(cbor, 0, out, 0, first);
    System.arraycopy(replacement, 0, out, first, replacement.length);
    System.arraycopy(
        cbor,
        first + needle.length,
        out,
        first + replacement.length,
        cbor.length - first - needle.length);
    return out;
  }

  private static int indexOf(byte[] haystack, byte[] needle, int from) {
    outer:
    for (int i = from; i + needle.length <= haystack.length; i++) {
      for (int j = 0; j < needle.length; j++) {
        if (haystack[i + j] != needle[j]) {
          continue outer;
        }
      }
      return i;
    }
    return -1;
  }
}
