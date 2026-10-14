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

import static com.zw3rk.bean.ledger.conway.ConwayCborDatasetWrappers.MIN_BODY;
import static com.zw3rk.bean.ledger.conway.ConwayCborDatasetWrappers.bstr;
import static com.zw3rk.bean.ledger.conway.ConwayCborDatasetWrappers.cat;
import static com.zw3rk.bean.ledger.conway.ConwayCborDatasetWrappers.hex;
import static com.zw3rk.bean.ledger.conway.ConwayCborDatasetWrappers.tx;
import static com.zw3rk.bean.ledger.conway.TailFieldFixtures.filled;
import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.HexFormat;
import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * A7: from Conway a vkey-witness field and a Plutus-script field that are present are not empty,
 * and from protocol version 12 a vkey-witness field holds no witness twice.
 *
 * <p><b>The rules</b>, cardano-ledger {@code a8202cd7f3}, {@code
 * eras/alonzo/impl/src/Cardano/Ledger/Alonzo/TxWits.hs}:
 *
 * <ul>
 *   <li>{@code :616-627} — {@code addrWitsSetDecoder}, the reader of key 0 from decoder version 9
 *       ({@code :629-634, :653-661}): below 12 {@code allowTag setTag} then {@code Set.fromList .
 *       NE.toList <$> decodeNonEmptyList decCBOR}, which fails an empty list ({@code
 *       libs/cardano-ledger-binary/src/Cardano/Ledger/Binary/Decoding/Decoder.hs:545-550}) and
 *       keeps one of two equal witnesses; from 12 {@code decodeNonEmptySetLikeEnforceNoDuplicates},
 *       which also fails when the set is smaller than the number of elements read ({@code
 *       Decoder.hs:1043-1052, :1079-1097}). Below 9 it is {@code Set.fromList <$> decodeList};
 *   <li>{@code :737-754} — {@code scriptDecoderV9}, the reader of keys 3, 6 and 7 from decoder
 *       version 9: {@code "Empty list of scripts is not allowed"}; below 9 {@code scriptDecoder},
 *       which takes an empty list ({@code :756-764});
 *   <li>{@code libs/cardano-ledger-core/src/Cardano/Ledger/Keys/WitVKey.hs:61, :71-81} — two
 *       witnesses are one element when key and signature are equal; the same key under another
 *       signature is a second element, and the UTXOW rule judges both signatures.
 * </ul>
 *
 * <p>The tag the relays run, {@code cardano-ledger-conway-1.22.1.0}, has the same rules ({@code
 * TxWits.hs:610-625, :628-646, :700-722}; {@code Decoder.hs:520-525}; {@code
 * Binary/Decoding/Annotated.hs:249-275} for the version-12 reader; {@code WitVKey.hs:46, :56-66}).
 *
 * <p>Before the fix bean read an empty field as an absent one and kept every copy of a repeated
 * witness at every version. Hand-built inputs.
 */
final class Regression_a7_witness_fields_non_empty_and_no_witness_twice {

  private static final HexFormat HEX = HexFormat.of();

  private static final byte[] VKEY = filled(32, 0x11);
  private static final byte[] OTHER_VKEY = filled(32, 0x12);
  private static final byte[] SIGNATURE = filled(64, 0x21);
  private static final byte[] OTHER_SIGNATURE = filled(64, 0x22);

  private static byte[] witness(byte[] vkey, byte[] signature) {
    return cat(hex("82"), bstr(vkey), bstr(signature));
  }

  /** {@code {key: value}}. */
  private static byte[] wits(int key, byte[] value) {
    return cat(hex("a1"), new byte[] {(byte) key}, value);
  }

  private static List<byte[]> segments(byte[] witnessSet) {
    return List.of(cat(hex("81"), MIN_BODY), cat(hex("81"), witnessSet), hex("a0"), hex("80"));
  }

  /** The three spellings of an empty list a set field takes. */
  private static final byte[][] EMPTY = {hex("80"), hex("d9010280"), hex("9fff")};

  private static final int[] VKEY_AND_SCRIPT_KEYS = {0, 3, 6, 7};

  @Test
  void aPresentEmptyFieldIsRefusedFromConway() {
    for (int key : VKEY_AND_SCRIPT_KEYS) {
      for (byte[] empty : EMPTY) {
        byte[] ws = wits(key, empty);
        String what = "key " + key + " " + HEX.formatHex(empty);
        for (int major : new int[] {9, 10, 11, 12}) {
          assertThrows(
              RuntimeException.class,
              () -> ConwayTx.decodeWitnessSet(ws, major),
              what + " @" + major);
          assertThrows(
              RuntimeException.class,
              () -> ConwayTx.decodeTransaction(tx(MIN_BODY, ws, hex("f6")), major),
              what + " on the wire @" + major);
        }
        assertThrows(
            RuntimeException.class, () -> ConwayBlockBody.decode(segments(ws)), what + " (block)");
      }
    }
  }

  /** Below decoder version 9 the field is {@code decodeList}: empty is legal, in a block too. */
  @Test
  void aPresentEmptyFieldIsReadBeforeConway() {
    for (int key : VKEY_AND_SCRIPT_KEYS) {
      for (byte[] empty : new byte[][] {hex("80"), hex("9fff")}) { // no set tag before Conway
        byte[] ws = wits(key, empty);
        String what = "key " + key + " " + HEX.formatHex(empty);
        WitnessSet decoded = assertDoesNotThrow(() -> ConwayTx.decodeWitnessSet(ws, 8), what);
        assertTrue(decoded.vkeyWitnesses().isEmpty(), what);
        assertTrue(
            ConwayBlockBody.decode(segments(ws), true).transactions().get(0).decoded(),
            what + " (pre-Conway block)");
      }
    }
  }

  private static final byte[] TWICE =
      wits(0, cat(hex("82"), witness(VKEY, SIGNATURE), witness(VKEY, SIGNATURE)));

  /** The same witness, its key under a two-byte length the second time: one decoded value. */
  private static final byte[] TWICE_OTHER_SPELLING =
      wits(
          0,
          cat(
              hex("82"),
              witness(VKEY, SIGNATURE),
              cat(hex("82"), hex("590020"), VKEY, bstr(SIGNATURE))));

  @Test
  void aWitnessHeldTwiceIsRefusedFromProtocolVersion12() {
    for (byte[] ws : new byte[][] {TWICE, TWICE_OTHER_SPELLING}) {
      assertThrows(RuntimeException.class, () -> ConwayTx.decodeWitnessSet(ws, 12));
      assertThrows(
          RuntimeException.class,
          () -> ConwayTx.decodeTransaction(tx(MIN_BODY, ws, hex("f6")), 12),
          "on the wire at a Dijkstra tip");
    }
  }

  /** Below 12 the field is {@code Set.fromList}: the repeat is not a decode failure. */
  @Test
  void aWitnessHeldTwiceDecodesBelowProtocolVersion12() {
    for (byte[] ws : new byte[][] {TWICE, TWICE_OTHER_SPELLING}) {
      for (int major : new int[] {8, 9, 10, 11}) {
        assertDoesNotThrow(() -> ConwayTx.decodeWitnessSet(ws, major), "protocol major " + major);
      }
      assertTrue(ConwayBlockBody.decode(segments(ws)).transactions().get(0).decoded());
    }
  }

  /** The valid neighbours at every version: one witness, two keys, one key under two signatures. */
  @Test
  void distinctWitnessesDecodeAtEveryVersion() {
    byte[] one = wits(0, cat(hex("81"), witness(VKEY, SIGNATURE)));
    byte[] twoKeys =
        wits(0, cat(hex("82"), witness(VKEY, SIGNATURE), witness(OTHER_VKEY, SIGNATURE)));
    byte[] twoSignatures =
        wits(0, cat(hex("82"), witness(VKEY, SIGNATURE), witness(VKEY, OTHER_SIGNATURE)));
    for (int major : new int[] {8, 9, 11, 12}) {
      assertEquals(1, ConwayTx.decodeWitnessSet(one, major).vkeyWitnesses().size());
      assertEquals(2, ConwayTx.decodeWitnessSet(twoKeys, major).vkeyWitnesses().size());
      // WitVKey's Ord is the key hash, then the signature hash: both stay in the set.
      assertEquals(2, ConwayTx.decodeWitnessSet(twoSignatures, major).vkeyWitnesses().size());
    }
  }

  @Test
  void aNonEmptyScriptFieldDecodesAtEveryVersion() {
    for (int key : new int[] {3, 6, 7}) {
      byte[] ws = wits(key, cat(hex("81"), bstr(new byte[] {1, 2, 3})));
      for (int major : new int[] {8, 9, 11, 12}) {
        WitnessSet decoded = ConwayTx.decodeWitnessSet(ws, major);
        int scripts =
            decoded.plutusV1Scripts().size()
                + decoded.plutusV2Scripts().size()
                + decoded.plutusV3Scripts().size();
        assertEquals(1, scripts, "key " + key + " @" + major);
      }
    }
  }
}
