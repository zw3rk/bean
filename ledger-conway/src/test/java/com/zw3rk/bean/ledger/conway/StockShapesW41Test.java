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
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborException;
import java.security.MessageDigest;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * LF4 (w41 step 7a): the served {@code PParams} array of rc-2026w41 (54 entries) and the update
 * keys 49-56, each only under the rc-2026w41 generation; the w36 array (46) is unchanged.
 *
 * <p>The rule, cardano-ledger {@code 505fa72260632fca6df33e18e18719730bf9a460}: {@code EncCBOR
 * (PParams era)} writes every {@code eraPParams} entry in order, {@code encodeListLen n} then each
 * field's {@code encCBOR} ({@code libs/cardano-ledger-core/src/Cardano/Ledger/Core/PParams.hs:
 * 204-209}); Dijkstra's list has 54 entries, the w36 46 plus {@code perasMinCandidateBlockAge} …
 * {@code refInputsCostPerDatumByte} appended ({@code
 * eras/dijkstra/impl/src/Cardano/Ledger/Dijkstra/PParams.hs:741-795}). In the array {@code
 * perasBootstrapRound} is the default {@code EncCBOR (StrictMaybe Word32)}, {@code
 * encodeStrictMaybe}: {@code []} or {@code [x]} ({@code
 * libs/cardano-ledger-binary/src/Cardano/Ledger/Binary/Encoding/EncCBOR.hs:315-316}, {@code
 * Encoder.hs:331-334}; read by {@code decodeMaybeVarLen}, {@code Decoding/Decoder.hs:584-601}), and
 * in the update map it is {@code encodeNullStrictMaybe}: {@code null} or {@code x} ({@code
 * PParams.hs:1072-1079}).
 *
 * <p>The golden is ouroboros-consensus {@code 5cc95f4caf294751318f8637ab2fb60d5de6eb29} {@code
 * ouroboros-consensus-cardano/golden/cardano/QueryVersion3/CardanoNodeToClientVersion19/Result_Dijkstra_EmptyPParams}
 * (206 bytes, sha256 {@code 08b842dc…ce17810}): the {@code QueryIfCurrent} success {@code [result]}
 * around {@code emptyDijkstraPParams}. The same file at {@code
 * cbd100331abaf65d20e9362c75039db0ff50c080} (w40a; identical at {@code 7db3f7c0}, w39) is the w36
 * array (182 bytes, sha256 {@code 260a8e86…f58c2b}). The pin {@code a8202cd7f3} and the relays'
 * {@code cardano-ledger-conway-1.22.1.0} have no rc-2026w41 parameters.
 */
final class StockShapesW41Test {

  private static final HexFormat HEX = HexFormat.of();

  /** {@code Result_Dijkstra_EmptyPParams} at {@code 5cc95f4c}: {@code 81} then 54 entries. */
  static final String W41_GOLDEN =
      "819836000000190800000000001864d81e820001d81e820001d81e820001820c000000a082d81e820001"
          + "d81e8200018200008200000018960585d81e820001d81e820001d81e820001d81e820001d81e820001"
          + "8ad81e820001d81e820001d81e820001d81e820001d81e820001d81e820001d81e820001d81e820001"
          + "d81e820001d81e820001000000000000d81e820001000001d81e82011b8ac7230489e80000f6d81e8200"
          + "0100000000d81e82000100008200000000d81e82011b8ac7230489e80000000080d81e8200010000";

  /** {@code Result_Dijkstra_EmptyPParams} at {@code cbd10033}: {@code 81} then 46 entries. */
  static final String W36_GOLDEN =
      "81982e000000190800000000001864d81e820001d81e820001d81e820001820c000000a082d81e820001"
          + "d81e8200018200008200000018960585d81e820001d81e820001d81e820001d81e820001d81e820001"
          + "8ad81e820001d81e820001d81e820001d81e820001d81e820001d81e820001d81e820001d81e820001"
          + "d81e820001d81e820001000000000000d81e820001000001d81e82011b8ac7230489e80000f6d81e8200"
          + "0100000000d81e820001000082000000";

  /**
   * The w41 golden's array spelled as a decoder also accepts it: a two-byte length head, a
   * non-minimal integer (entry 0, entry 53), a healing factor in an indefinite list (47), the empty
   * maybe as an indefinite list (50) and an unreduced zero (51).
   */
  private static final String W41_NON_CANONICAL =
      "99003618000000190800000000001864d81e820001d81e820001d81e820001820c000000a082d81e820001"
          + "d81e8200018200008200000018960585d81e820001d81e820001d81e820001d81e820001d81e820001"
          + "8ad81e820001d81e820001d81e820001d81e820001d81e820001d81e820001d81e820001d81e820001"
          + "d81e820001d81e820001000000000000d81e820001000001d81e82011b8ac7230489e80000f6d81e8200"
          + "0100000000d81e82000100008200000000d81e9f011b8ac7230489e80000ff00009fffd81e820005001b"
          + "0000000000000000";

  /**
   * The array inside a {@code QueryIfCurrent} success: the golden without its leading {@code 81}.
   */
  static byte[] array(String golden) {
    byte[] all = HEX.parseHex(golden);
    assertEquals((byte) 0x81, all[0]);
    return Arrays.copyOfRange(all, 1, all.length);
  }

  /** The w41 array: entries 0-45 are the w36 array's, 46-53 the eight rc-2026w41 parameters. */
  static String w41Array(String w36Array, String eightEntries) {
    return "9836" + w36Array.substring(4) + eightEntries;
  }

  private static String hex(byte[] b) {
    return HEX.formatHex(b);
  }

  /** (+) The upstream golden is a fixed point of the rc-2026w41 array: it round-trips. */
  @Test
  void theRc2026w41GoldenRoundTrips() throws Exception {
    assertEquals(206, HEX.parseHex(W41_GOLDEN).length);
    assertEquals(
        "08b842dc127d5a475e31667365024e9d39e6524c9cb0e3ffddf7be553ce17810",
        hex(MessageDigest.getInstance("SHA-256").digest(HEX.parseHex(W41_GOLDEN))));
    byte[] held = array(W41_GOLDEN);
    assertTrue(StockShapes.isProtocolParameters(held, LeiosPrototype.W42));
    assertArrayEquals(held, StockShapes.protocolParameters(held, LeiosPrototype.W42));
  }

  /** (+) Every spelling a decoder accepts is served as the golden's bytes. */
  @Test
  void aNonCanonicalRc2026w41ArrayIsServedAsTheGolden() {
    byte[] held = HEX.parseHex(W41_NON_CANONICAL);
    assertTrue(StockShapes.isProtocolParameters(held, LeiosPrototype.W42));
    assertEquals(
        hex(array(W41_GOLDEN)), hex(StockShapes.protocolParameters(held, LeiosPrototype.W42)));
  }

  /** (+) A present bootstrap round is {@code [x]} in either list form. */
  @Test
  void aPresentBootstrapRoundIsAOneElementList() {
    String w36 = hex(array(W36_GOLDEN));
    String tail = "00d81e82011b8ac7230489e800000000%sd81e8200010000";
    assertEquals(
        w41Array(w36, String.format(tail, "811a000f4240")),
        hex(
            StockShapes.protocolParameters(
                HEX.parseHex(w41Array(w36, String.format(tail, "9f1a000f4240ff"))),
                LeiosPrototype.W42)));
  }

  /** (-) The bootstrap round in the array is a list of at most one, never the update's null. */
  @Test
  void aBootstrapRoundOutsideTheMaybeIsRefused() {
    String w36 = hex(array(W36_GOLDEN));
    String tail = "00d81e82011b8ac7230489e800000000%sd81e8200010000";
    for (String bad : List.of("f6", "07", "820708", "9f0708ff")) {
      byte[] held = HEX.parseHex(w41Array(w36, String.format(tail, bad)));
      assertThrows(
          CborException.class,
          () -> StockShapes.protocolParameters(held, LeiosPrototype.W42),
          "bootstrap round " + bad);
    }
  }

  /** (+, the w36 neighbour) The 46-entry golden still round-trips, at every generation. */
  @Test
  void theW36GoldenStillRoundTrips() {
    assertEquals(182, HEX.parseHex(W36_GOLDEN).length);
    byte[] held = array(W36_GOLDEN);
    assertTrue(StockShapes.isProtocolParameters(held));
    assertArrayEquals(held, StockShapes.protocolParameters(held));
    for (LeiosPrototype generation : LeiosPrototype.values()) {
      assertTrue(StockShapes.isProtocolParameters(held, generation), generation.name());
      assertArrayEquals(held, StockShapes.protocolParameters(held, generation), generation.name());
    }
  }

  /** (-, the w36 neighbour) Before rc-2026w41 a 54-entry array is no parameter array, as today. */
  @Test
  void beforeRc2026w41A54EntryArrayIsNoParameterArray() {
    byte[] held = array(W41_GOLDEN);
    assertFalse(StockShapes.isProtocolParameters(held));
    assertThrows(CborException.class, () -> StockShapes.protocolParameters(held));
    for (LeiosPrototype generation : List.of(LeiosPrototype.NONE)) {
      assertFalse(StockShapes.isProtocolParameters(held, generation), generation.name());
      assertThrows(
          CborException.class,
          () -> StockShapes.protocolParameters(held, generation),
          generation.name());
    }
  }

  /** (+) Under rc-2026w41 an update with keys 49-56 is written in field order, 53 as null. */
  @Test
  void theRc2026w41UpdateKeysAreWrittenInFieldOrder() {
    StockCbor.Shape w41 = StockShapes.pparamsUpdate(LeiosPrototype.W42);
    String held =
        "a8 1838 182c 1837 01 1836 d81e82 02 08 1835 f6 1834 07 1833 19ffff"
            + " 1832 d81e82 01 1b8ac7230489e80000 1831 1affffffff";
    String stock =
        "a8 1831 1affffffff 1832 d81e82 01 1b8ac7230489e80000 1833 19ffff 1834 07 1835 f6"
            + " 1836 d81e82 01 04 1837 01 1838 182c";
    assertEquals(
        stock.replace(" ", ""), hex(StockCbor.reencode(w41, HEX.parseHex(held.replace(" ", "")))));
    assertEquals("a1183501", hex(StockCbor.reencode(w41, HEX.parseHex("a1183501"))));
    assertThrows(CborException.class, () -> StockCbor.reencode(w41, HEX.parseHex("a1183580")));
    assertThrows(CborException.class, () -> StockCbor.reencode(w41, HEX.parseHex("a1183900")));
  }

  /** (-, the w36 neighbour) Before rc-2026w41 the update keys 49-56 stay unknown. */
  @Test
  void beforeRc2026w41TheNewUpdateKeysStayUnknown() {
    for (StockCbor.Shape shape :
        List.of(StockShapes.PPARAMS_UPDATE, StockShapes.pparamsUpdate(LeiosPrototype.NONE))) {
      for (int key = 49; key <= 56; key++) {
        byte[] update = HEX.parseHex("a118" + Integer.toHexString(key) + "00");
        assertThrows(CborException.class, () -> StockCbor.reencode(shape, update), "key " + key);
      }
      assertEquals("a20001181d02", hex(StockCbor.reencode(shape, HEX.parseHex("a2181d020001"))));
    }
  }

  /**
   * The inline goldens are the upstream files, pinned by the sha256 recorded from them, so this
   * runs on every host and needs no checkout. The files are IntersectMBO/ouroboros-consensus {@code
   * ouroboros-consensus-cardano/golden/cardano/QueryVersion3/CardanoNodeToClientVersion19/Result_Dijkstra_EmptyPParams}
   * at {@code 5cc95f4caf294751318f8637ab2fb60d5de6eb29} (rc-2026w41, 206 bytes) and at {@code
   * cbd100331abaf65d20e9362c75039db0ff50c080} (w40a, 182 bytes).
   */
  @Test
  void theInlineGoldensAreTheUpstreamFiles() throws Exception {
    assertEquals(
        "08b842dc127d5a475e31667365024e9d39e6524c9cb0e3ffddf7be553ce17810",
        sha256(W41_GOLDEN),
        "Result_Dijkstra_EmptyPParams @ 5cc95f4c");
    assertEquals(
        "260a8e86d070214dfe5099dec55ce444346d404e7b6997b76c85f7dde8f58c2b",
        sha256(W36_GOLDEN),
        "Result_Dijkstra_EmptyPParams @ cbd10033");
  }

  private static String sha256(String golden) throws Exception {
    return hex(MessageDigest.getInstance("SHA-256").digest(HEX.parseHex(golden)));
  }
}
