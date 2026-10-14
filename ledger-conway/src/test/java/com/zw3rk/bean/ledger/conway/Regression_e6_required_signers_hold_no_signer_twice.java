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

import static com.zw3rk.bean.ledger.conway.ConwayCborDatasetWrappers.bodyWith;
import static com.zw3rk.bean.ledger.conway.ConwayCborDatasetWrappers.bstr;
import static com.zw3rk.bean.ledger.conway.ConwayCborDatasetWrappers.cat;
import static com.zw3rk.bean.ledger.conway.ConwayCborDatasetWrappers.hex;
import static com.zw3rk.bean.ledger.conway.ConwayCborDatasetWrappers.txWithBody;
import static com.zw3rk.bean.ledger.conway.TailFieldFixtures.filled;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.util.HexFormat;
import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * E6: {@code required_signers} is a set. From Conway a body that names one signer twice does not
 * decode; before Conway the repeat is dropped.
 *
 * <p>The rule, cardano-ledger {@code a8202cd7f3}: {@code ctbrReqSignerHashes :: Set (KeyHash
 * Guard)} ({@code eras/conway/impl/src/Cardano/Ledger/Conway/TxBody.hs:134}), body key 14 read with
 * {@code From} ({@code :227-232}), which is {@code decodeSet} ({@code
 * libs/cardano-ledger-binary/src/Cardano/Ledger/Binary/Decoding/DecCBOR.hs:469-470}): from decoder
 * version 9 {@code decodeSetEnforceNoDuplicates}, which fails when the set is smaller than the
 * number of elements read, below it {@code Set.fromList} ({@code Decoding/Decoder.hs:942-952,
 * :1043-1052}). Alonzo and Babbage read the same field the same way ({@code Alonzo/TxBody.hs:483},
 * {@code Babbage/TxBody.hs:562}), at decoder versions below 9. Dijkstra's guards are an {@code OSet
 * (Credential Guard)} read by {@code decodeOSet}, which refuses a repeat too ({@code
 * eras/dijkstra/impl/src/Cardano/Ledger/Dijkstra/TxBody.hs:1422-1438}, {@code
 * libs/cardano-data/src/Data/OSet/Strict.hs:109-110}). The tag the relays run, {@code
 * cardano-ledger-conway-1.22.1.0}, has the same rules ({@code Conway/TxBody.hs:134, :227-232};
 * {@code DecCBOR.hs:401-402}; {@code Decoder.hs:917-927, :1018-1027}; {@code
 * Dijkstra/TxBody.hs:1352-1368}).
 *
 * <p>The elements are compared as decoded: one hash under two lengths of its byte-string head is
 * one signer. Before the fix the reader appended every element, and the witness rule, which asks
 * only whether each named key signed, passed. Hand-built inputs.
 */
final class Regression_e6_required_signers_hold_no_signer_twice {

  private static final HexFormat HEX = HexFormat.of();

  private static final byte[] SIGNER = filled(28, 0x51);
  private static final byte[] OTHER = filled(28, 0x52);

  /** The same 28 bytes under a two-byte length. */
  private static final byte[] WIDE_SIGNER = cat(hex("59001c"), SIGNER);

  private static byte[] body(byte[] requiredSigners) {
    return bodyWith(14, requiredSigners);
  }

  private static List<byte[]> segments(byte[] body) {
    return List.of(cat(hex("81"), body), hex("81a0"), hex("a0"), hex("80"));
  }

  private static final byte[][] REPEATED = {
    cat(hex("82"), bstr(SIGNER), bstr(SIGNER)),
    cat(hex("d9010282"), bstr(SIGNER), bstr(SIGNER)), // under the set tag
    cat(hex("82"), bstr(SIGNER), WIDE_SIGNER),
    cat(hex("83"), bstr(SIGNER), bstr(OTHER), bstr(SIGNER)),
    cat(hex("9f"), bstr(SIGNER), bstr(SIGNER), hex("ff"))
  };

  @Test
  void aConwayBodyThatNamesASignerTwiceDoesNotDecode() {
    for (byte[] signers : REPEATED) {
      byte[] body = body(signers);
      String what = HEX.formatHex(signers, 0, 4);
      assertThrows(
          RuntimeException.class,
          () -> ConwayTx.decodeBody(body, false, ConwayTx.BodyLevel.TOP_LEVEL, 9),
          what);
      assertThrows(
          RuntimeException.class, () -> ConwayBlockBody.decode(segments(body)), what + " (block)");
      for (int major : new int[] {9, 10, 11, 12}) {
        assertThrows(
            RuntimeException.class,
            () -> ConwayTx.decodeTransaction(txWithBody(body), major),
            what + " @" + major);
      }
    }
  }

  /** A Dijkstra guard credential named twice: the same refusal, by {@code decodeOSet}. */
  @Test
  void aGuardCredentialNamedTwiceDoesNotDecode() {
    byte[] key = cat(hex("8200"), bstr(SIGNER));
    byte[] script = cat(hex("8201"), bstr(SIGNER));
    for (byte[] credential : new byte[][] {key, script}) {
      byte[] body = body(cat(hex("82"), credential, credential));
      assertThrows(RuntimeException.class, () -> ConwayTx.decodeTransaction(txWithBody(body), 12));
    }
    // A key and a script credential of one hash are two credentials.
    assertDoesNotThrow(
        () -> ConwayTx.decodeTransaction(txWithBody(body(cat(hex("82"), key, script))), 12));
  }

  /** Below decoder version 9 the set is {@code Set.fromList}: the repeat is dropped. */
  @Test
  void aPreConwayBodyKeepsARepeatedSignerOnce() {
    for (byte[] signers :
        new byte[][] {REPEATED[0], REPEATED[2], REPEATED[3], REPEATED[4]}) { // no set tag
      byte[] body = body(signers);
      List<byte[]> kept =
          ConwayBlockBody.decode(segments(body), true).transactions().get(0).tx().requiredSigners();
      assertEquals(signers == REPEATED[3] ? 2 : 1, kept.size(), HEX.formatHex(signers, 0, 4));
      assertArrayEquals(SIGNER, kept.get(0));
    }
  }

  /** The valid neighbour: distinct signers decode at every version, in wire order. */
  @Test
  void distinctSignersDecodeAtEveryVersion() {
    byte[] body = body(cat(hex("82"), bstr(SIGNER), bstr(OTHER)));
    for (boolean preConway : new boolean[] {false, true}) {
      List<byte[]> kept =
          ConwayBlockBody.decode(segments(body), preConway)
              .transactions()
              .get(0)
              .tx()
              .requiredSigners();
      assertEquals(2, kept.size());
      assertArrayEquals(SIGNER, kept.get(0));
      assertArrayEquals(OTHER, kept.get(1));
    }
    for (int major : new int[] {9, 10, 11, 12}) {
      assertDoesNotThrow(
          () -> ConwayTx.decodeTransaction(txWithBody(body), major), "protocol major " + major);
    }
  }
}
