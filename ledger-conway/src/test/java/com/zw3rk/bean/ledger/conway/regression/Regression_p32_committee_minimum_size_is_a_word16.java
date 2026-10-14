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
package com.zw3rk.bean.ledger.conway.regression;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborException;
import com.zw3rk.bean.cbor.CborReader;
import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.cbor.TxPartGrammar;
import com.zw3rk.bean.ledger.conway.Enact;
import com.zw3rk.bean.ledger.conway.SnapshotLoader;
import java.lang.foreign.MemorySegment;
import org.junit.jupiter.api.Test;

/**
 * P32: {@code committeeMinSize} is a {@code Word16}, so no parameter array of the Haskell node
 * holds one at or above 2<sup>16</sup>, let alone one at or above 2<sup>63</sup> that a {@code
 * long} reads back negative. The two places that put the value into bean's parameter array or take
 * it out of a snapshot's read it as that type: enactment of a {@code ParameterChange} ({@link
 * Enact#applyParameterChange}) and the snapshot loader ({@link
 * SnapshotLoader#loadCommitteeMinSize}), whose result the node compares signed against the active
 * member count. Both took any unsigned integer.
 *
 * <p>The rule, cardano-ledger {@code a8202cd7f3}: {@code cppCommitteeMinSize :: THKD ... f Word16}
 * ({@code eras/conway/impl/src/Cardano/Ledger/Conway/PParams.hs:696}; Dijkstra's {@code
 * dppCommitteeMinSize} too, {@code eras/dijkstra/impl/src/Cardano/Ledger/Dijkstra/PParams.hs:175}),
 * update key 27 ({@code Conway/PParams.hs:1291}). {@code DecCBOR (PParams era)} reads each field
 * with its {@code decCBOR} ({@code libs/cardano-ledger-core/src/Cardano/Ledger/Core/PParams.hs:
 * 210-217}), and {@code DecCBOR (PParamsUpdate era)} each present field with it too ({@code
 * :262-298}); {@code decCBOR @Word16 = decodeWord16} ({@code libs/cardano-ledger-binary/src/
 * Cardano/Ledger/Binary/Decoding/DecCBOR.hs:162-163}, {@code Decoding/Decoder.hs:1664-1665}), which
 * refuses a uint past 65535. {@code cardano-ledger-conway-1.22.1.0}, the relays' revision, has the
 * same type and decoders ({@code Conway/PParams.hs:694, :1286}; {@code Core/PParams.hs: 193-200,
 * :245-263}; {@code DecCBOR.hs:151-152}; {@code Decoder.hs:1469-1470}).
 *
 * <p>A transaction never brought such an update in: the grammar walk types the update of every
 * proposal on the wire, block, replay and forge paths ({@code PParamUpdateGrammar}), and the last
 * test here pins that for key 27.
 */
final class Regression_p32_committee_minimum_size_is_a_word16 {

  private static final long TWO_TO_THE_63 = Long.MIN_VALUE;

  // ---- fail before the fix -------------------------------------------------------------------

  /** Enactment installed {@code committeeMinSize = 2^63}; no node decodes that update. */
  @Test
  void enactmentRefusesAMinimumOfTwoToTheSixtyThree() {
    IllegalArgumentException refused =
        assertThrows(
            IllegalArgumentException.class,
            () -> Enact.applyParameterChange(pparams(), update(TWO_TO_THE_63)));
    assertTrue(refused.getMessage().contains("27"), refused.getMessage());
  }

  /** One past the largest {@code Word16} is refused by the same rule. */
  @Test
  void enactmentRefusesAMinimumPastTheLargestWord16() {
    assertThrows(
        IllegalArgumentException.class,
        () -> Enact.applyParameterChange(pparams(), update(65_536L)));
  }

  /** The snapshot loader returned 2^63 as a negative minimum, which every member count meets. */
  @Test
  void theSnapshotLoaderRefusesAMinimumOfTwoToTheSixtyThree() {
    assertThrows(
        IllegalArgumentException.class,
        () -> SnapshotLoader.loadCommitteeMinSize(pparamsWithMinimum(TWO_TO_THE_63)));
    assertThrows(
        IllegalArgumentException.class,
        () -> SnapshotLoader.loadCommitteeMinSize(pparamsWithMinimum(65_536L)));
  }

  // ---- the neighbours ------------------------------------------------------------------------

  /** The largest {@code Word16} installs at index 24, and the other fields keep their bytes. */
  @Test
  void enactmentInstallsTheLargestWord16() {
    byte[] enacted = Enact.applyParameterChange(pparams(), update(65_535L));

    assertEquals(65_535L, uintAt(enacted, 24));
    assertEquals(23L, uintAt(enacted, 23));
    assertEquals(25L, uintAt(enacted, 25));
  }

  /** The loader reads the largest {@code Word16}, and a minimum of 0 or 7, as they are. */
  @Test
  void theSnapshotLoaderReadsEveryWord16() {
    assertEquals(65_535L, SnapshotLoader.loadCommitteeMinSize(pparamsWithMinimum(65_535L)));
    assertEquals(7L, SnapshotLoader.loadCommitteeMinSize(pparamsWithMinimum(7L)));
    assertEquals(0L, SnapshotLoader.loadCommitteeMinSize(pparamsWithMinimum(0L)));
  }

  /**
   * The transaction gate: a proposal whose update sets key 27 past {@code Word16} is refused at
   * decoder versions 9 and 12, and the largest {@code Word16} is accepted.
   */
  @Test
  void theTransactionGateTypesKey27AsAWord16() {
    for (int version : new int[] {9, 12}) {
      for (long minimum : new long[] {TWO_TO_THE_63, 65_536L}) {
        byte[] body = body(update(minimum));
        assertThrows(
            CborException.class,
            () -> TxPartGrammar.check(body, TxPartGrammar.Part.BODY, version),
            Long.toUnsignedString(minimum) + " at v" + version);
      }
      byte[] body = body(update(65_535L));
      assertDoesNotThrow(() -> TxPartGrammar.check(body, TxPartGrammar.Part.BODY, version));
    }
  }

  // ---- hand-built wire -----------------------------------------------------------------------

  /** A 31-field Conway array: field {@code i} is the unsigned integer {@code i}. */
  private static byte[] pparams() {
    return pparamsWithMinimum(24L);
  }

  /** A 31-field Conway array: field {@code i} is {@code i}, and field 24 is {@code minimum}. */
  private static byte[] pparamsWithMinimum(long minimum) {
    CborWriter w = new CborWriter().writeArrayHeader(31);
    for (int i = 0; i < 31; i++) {
      w.writeUInt(i == 24 ? minimum : i);
    }
    return w.toByteArray();
  }

  /** {@code {27: minimum}}, the unsigned 64 bits of {@code minimum}. */
  private static byte[] update(long minimum) {
    return new CborWriter().writeMapHeader(1).writeUInt(27L).writeUInt(minimum).toByteArray();
  }

  /**
   * {@code {0: [], 1: [], 2: 0, 20: [[0, account, [0, nil, update, nil], ["", h32]]]}}: a body
   * whose one proposal is a {@code ParameterChange}.
   */
  private static byte[] body(byte[] update) {
    CborWriter w = new CborWriter().writeMapHeader(4);
    w.writeUInt(0L).writeArrayHeader(0);
    w.writeUInt(1L).writeArrayHeader(0);
    w.writeUInt(2L).writeUInt(0L);
    w.writeUInt(20L).writeArrayHeader(1).writeArrayHeader(4).writeUInt(0L);
    byte[] account = new byte[29];
    account[0] = (byte) 0xe0;
    w.writeBytes(account);
    w.writeArrayHeader(4).writeUInt(0L).writeNull().writeEncoded(update).writeNull();
    w.writeArrayHeader(2).writeText("").writeBytes(new byte[32]);
    return w.toByteArray();
  }

  private static long uintAt(byte[] array, int index) {
    CborReader r = new CborReader(MemorySegment.ofArray(array));
    r.readArrayHeader();
    for (int i = 0; i < index; i++) {
      r.skipValue();
    }
    return r.readUInt();
  }
}
