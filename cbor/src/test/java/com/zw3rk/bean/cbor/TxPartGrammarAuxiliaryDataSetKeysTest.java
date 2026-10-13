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
package com.zw3rk.bean.cbor;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.util.HexFormat;
import java.util.Map;
import org.junit.jupiter.api.Test;

/**
 * C8: a block's {@code auxiliary_data_set} may name a transaction index once from decoder version
 * 9.
 *
 * <p>The rule, cardano-ledger {@code a8202cd7f3}. The segment is decoded as an {@code IntMap}
 * before anything looks at its indices: {@code auxDataMap <- decCBOR} then {@code auxDataSeqDecoder
 * bodiesLength auxDataMap} ({@code
 * eras/alonzo/impl/src/Cardano/Ledger/Alonzo/BlockBody/Internal.hs:226-228}; {@code
 * auxDataSeqDecoder :: Int -> IntMap a -> …}, {@code
 * eras/shelley/impl/src/Cardano/Ledger/Shelley/BlockBody/Internal.hs:230-236}). Conway's block body
 * is that decoder ({@code eras/conway/impl/src/Cardano/Ledger/Conway/BlockBody.hs:34}) at decoder
 * version 9 ({@code ProtVerLow ConwayEra = 9}, {@code
 * libs/cardano-ledger-core/internal/Cardano/Ledger/Internal/Definition/Era.hs:132}). {@code DecCBOR
 * (IntMap v)} is {@code decodeIntMap decCBOR} ({@code
 * libs/cardano-ledger-binary/src/Cardano/Ledger/Binary/Decoding/DecCBOR.hs:477-478}), and {@code
 * decodeIntMap} ({@code libs/cardano-ledger-binary/src/Cardano/Ledger/Binary/Decoding/
 * Decoder.hs:848-868}):
 *
 * <ul>
 *   <li>from version 9 ({@code :852-859}) is {@code decodeMapLikeEnforceNoDuplicatesInternal
 *       IntMap.fromList IntMap.size decodeMapLenOrIndef} ({@code :833-846}), which fails when the
 *       map it built is smaller than the number of pairs it read: {@code when (len /= count) $ fail
 *       "Final number of elements: …"} ({@code :1043-1052});
 *   <li>from version 2 to 8 ({@code :860}) is {@code IntMap.fromList <$> decodeCollection …}: the
 *       last pair of an index wins and nothing fails.
 * </ul>
 *
 * <p>The key is {@code decodeInt} ({@code :867}), so two spellings of one integer are one key, and
 * neither branch asks for sorted keys. The tag the relays run, {@code
 * cardano-ledger-conway-1.22.1.0}, has the same rule ({@code Alonzo/BlockBody/Internal.hs:223-225},
 * {@code Decoding/DecCBOR.hs:409-410}, {@code Decoding/Decoder.hs:823-843, :808-821, :1018-1027}).
 */
final class TxPartGrammarAuxiliaryDataSetKeysTest {

  private static final HexFormat HEX = HexFormat.of();

  private static final int SHELLEY = 2;
  private static final int BABBAGE = 7;
  private static final int CONWAY = 9;
  private static final int DIJKSTRA = 12;

  /** Shelley metadata {@code {1: 2}}: an auxiliary_data item every version reads. */
  private static final String AUX_A = "a10102";

  /** Shelley metadata {@code {1: 3}}. */
  private static final String AUX_B = "a10103";

  private static byte[] hex(String spaced) {
    return HEX.parseHex(spaced.replace(" ", ""));
  }

  // ---- (-) a repeated index is refused from decoder version 9 -------------------------------

  /**
   * {@code {0: A, 0: B}}. Upstream reads two pairs, builds an {@code IntMap} of size one and fails
   * ({@code Decoder.hs:1046-1051}); keeping the last payload is the pre-Conway rule only.
   */
  @Test
  void aRepeatedIndexIsRefusedFromDecoderVersion9() {
    byte[] segment = hex("a2 00" + AUX_A + "00" + AUX_B);
    for (int version : new int[] {CONWAY, 10, 11, DIJKSTRA}) {
      assertThrows(
          CborException.class,
          () -> TxPartGrammar.auxiliaryDataSet(segment, version),
          "version " + version);
    }
  }

  /** The indefinite map {@code {_ 0: A, 0: B}} is the same map ({@code decodeMapLenOrIndef}). */
  @Test
  void aRepeatedIndexInAnIndefiniteMapIsRefused() {
    byte[] segment = hex("bf 00" + AUX_A + "00" + AUX_B + "ff");
    assertThrows(CborException.class, () -> TxPartGrammar.auxiliaryDataSet(segment, CONWAY));
    assertThrows(CborException.class, () -> TxPartGrammar.auxiliaryDataSet(segment, DIJKSTRA));
  }

  /** A repeat need not be adjacent, and need not differ: {@code {0: A, 1: A, 0: A}}. */
  @Test
  void aLaterRepeatOfTheSamePayloadIsRefused() {
    byte[] segment = hex("a3 00" + AUX_A + "01" + AUX_A + "00" + AUX_A);
    assertThrows(CborException.class, () -> TxPartGrammar.auxiliaryDataSet(segment, CONWAY));
  }

  /**
   * {@code 00} and {@code 18 00} are one {@code Int} ({@code decodeInt}, {@code Decoder.hs:867}),
   * so they are one key of the {@code IntMap}.
   */
  @Test
  void twoSpellingsOfOneIndexAreARepeat() {
    byte[] segment = hex("a2 00" + AUX_A + "1800" + AUX_B);
    assertThrows(CborException.class, () -> TxPartGrammar.auxiliaryDataSet(segment, CONWAY));
  }

  // ---- (+) the valid neighbours ---------------------------------------------------------------

  /** Distinct indices decode at every version, each value verbatim. */
  @Test
  void distinctIndicesDecodeAtEveryVersion() {
    byte[] segment = hex("a2 00" + AUX_A + "01" + AUX_B);
    for (int version : new int[] {SHELLEY, BABBAGE, CONWAY, DIJKSTRA}) {
      Map<Integer, byte[]> set = TxPartGrammar.auxiliaryDataSet(segment, version);
      assertEquals(2, set.size(), "version " + version);
      assertArrayEquals(hex(AUX_A), set.get(0), "version " + version);
      assertArrayEquals(hex(AUX_B), set.get(1), "version " + version);
    }
  }

  /** Neither branch of {@code decodeIntMap} above version 1 asks for sorted keys. */
  @Test
  void distinctIndicesNeedNotBeSorted() {
    byte[] definite = hex("a2 01" + AUX_B + "00" + AUX_A);
    byte[] indefinite = hex("bf 01" + AUX_B + "00" + AUX_A + "ff");
    for (byte[] segment : new byte[][] {definite, indefinite}) {
      for (int version : new int[] {CONWAY, DIJKSTRA}) {
        Map<Integer, byte[]> set = TxPartGrammar.auxiliaryDataSet(segment, version);
        assertEquals(2, set.size(), "version " + version);
        assertArrayEquals(hex(AUX_A), set.get(0), "version " + version);
        assertArrayEquals(hex(AUX_B), set.get(1), "version " + version);
      }
    }
  }

  /** The empty set, either spelling. */
  @Test
  void theEmptySetDecodes() {
    assertEquals(0, TxPartGrammar.auxiliaryDataSet(hex("a0"), CONWAY).size());
    assertEquals(0, TxPartGrammar.auxiliaryDataSet(hex("bf ff"), CONWAY).size());
    assertEquals(0, TxPartGrammar.auxiliaryDataSet(hex("a0"), DIJKSTRA).size());
  }

  /**
   * Below decoder version 9 the map is {@code IntMap.fromList} ({@code Decoder.hs:860}): the last
   * pair of an index wins and the decode succeeds.
   */
  @Test
  void belowDecoderVersion9TheLastPairOfAnIndexWins() {
    byte[] segment = hex("a2 00" + AUX_A + "00" + AUX_B);
    for (int version : new int[] {SHELLEY, BABBAGE, 8}) {
      Map<Integer, byte[]> set = TxPartGrammar.auxiliaryDataSet(segment, version);
      assertEquals(1, set.size(), "version " + version);
      assertArrayEquals(hex(AUX_B), set.get(0), "version " + version);
    }
  }
}
