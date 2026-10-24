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
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.Arrays;
import java.util.HexFormat;
import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * NDC-4 (committee): the wire form of {@code UnelectedCommitteeVoters} (GOV Sum 18) in the Conway
 * and Dijkstra predicate-failure trees, and the existing committee failures (GOVCERT Sum 3 and 5)
 * beside it.
 *
 * <p>Conway: cardano-ledger {@code a8202cd7f3} {@code Conway/Rules/Gov.hs:220, 260, 302-303}
 * ({@code UnelectedCommitteeVoters (NonEmpty (Credential HotCommitteeRole))}, {@code Sum
 * UnelectedCommitteeVoters 18 !> To committee}); Dijkstra {@code d93c6546} {@code
 * Dijkstra/Rules/Gov.hs:113, 154, 196-197}. A {@code NonEmpty} encodes as a plain list ({@code
 * libs/cardano-ledger-binary/.../EncCBOR.hs:307}, {@code encCBOR = encCBOR . toList}), not as the
 * tag-258 set {@code ConflictingCommitteeUpdate} uses; the elements are the source {@code Set}'s
 * ascending order, {@code data Credential = ScriptHashObj | KeyHashObj} with derived {@code Ord}:
 * script (wire kind 1) before key (kind 0), then the hash bytes.
 */
final class HardForkApplyTxErrCodecCommitteeTest {

  private static final HexFormat HEX = HexFormat.of();

  private static final ConwayApplyTxErr.Cred KEY_11 =
      new ConwayApplyTxErr.Cred(0, filled(28, 0x11));
  private static final ConwayApplyTxErr.Cred KEY_22 =
      new ConwayApplyTxErr.Cred(0, filled(28, 0x22));
  private static final ConwayApplyTxErr.Cred SCRIPT_33 =
      new ConwayApplyTxErr.Cred(1, filled(28, 0x33));

  /** {@code [3, [18, [ [1, h33], [0, h11], [0, h22] ]]]}: script first, then keys by hash. */
  private static final String GOLDEN_TAIL =
      "8203"
          + "8212"
          + "83"
          + "8201581c"
          + "33".repeat(28)
          + "8200581c"
          + "11".repeat(28)
          + "8200581c"
          + "22".repeat(28);

  @Test
  void conwayEncodesAPlainListInSetOrderWhateverTheInputOrder() {
    ConwayApplyTxErr failure =
        new ConwayApplyTxErr.UnelectedCommitteeVoters(List.of(KEY_22, SCRIPT_33, KEY_11));
    String hex = HEX.formatHex(HardForkApplyTxErrCodec.encode(failure));
    assertTrue(hex.endsWith(GOLDEN_TAIL), hex);
    assertTrue(hex.startsWith("81820681"), hex); // [Right? [6 (Conway), [failure]]]
  }

  @Test
  void dijkstraEncodesTheSameBytesUnderEraSeven() {
    ConwayApplyTxErr failure =
        new ConwayApplyTxErr.UnelectedCommitteeVoters(List.of(KEY_22, SCRIPT_33, KEY_11));
    String hex = HEX.formatHex(HardForkApplyTxErrCodec.encodeDijkstra(failure));
    assertTrue(hex.endsWith(GOLDEN_TAIL), hex);
    assertTrue(hex.startsWith("818207818201"), hex); // [[7 (Dijkstra), [[1 LedgerFailure, ..]]]]
  }

  @Test
  void conwayRoundTripsInWireOrder() {
    ConwayApplyTxErr failure =
        new ConwayApplyTxErr.UnelectedCommitteeVoters(List.of(KEY_22, SCRIPT_33, KEY_11));
    assertCreds(
        List.of(SCRIPT_33, KEY_11, KEY_22),
        HardForkApplyTxErrCodec.decodeFirst(HardForkApplyTxErrCodec.encode(failure)).orElseThrow());
  }

  @Test
  void dijkstraRoundTripsInWireOrder() {
    ConwayApplyTxErr failure = new ConwayApplyTxErr.UnelectedCommitteeVoters(List.of(KEY_22));
    assertCreds(
        List.of(KEY_22),
        HardForkApplyTxErrCodec.decodeFirst(HardForkApplyTxErrCodec.encodeDijkstra(failure))
            .orElseThrow());
  }

  /**
   * The committee GOVCERT failures keep their shape: [5, cred] and [3, cred] under CertsFailure.
   */
  @Test
  void theGovCertCommitteeFailuresRoundTripInBothTrees() {
    for (boolean dijkstra : new boolean[] {false, true}) {
      for (ConwayApplyTxErr failure :
          List.<ConwayApplyTxErr>of(
              new ConwayApplyTxErr.UnknownCommitteeMember(KEY_11),
              new ConwayApplyTxErr.CommitteeHasPreviouslyResigned(SCRIPT_33))) {
        byte[] bytes =
            dijkstra
                ? HardForkApplyTxErrCodec.encodeDijkstra(failure)
                : HardForkApplyTxErrCodec.encode(failure);
        ConwayApplyTxErr decoded = HardForkApplyTxErrCodec.decodeFirst(bytes).orElseThrow();
        assertEquals(failure.getClass(), decoded.getClass());
        ConwayApplyTxErr.Cred expected =
            failure instanceof ConwayApplyTxErr.UnknownCommitteeMember u
                ? u.member()
                : ((ConwayApplyTxErr.CommitteeHasPreviouslyResigned) failure).member();
        ConwayApplyTxErr.Cred actual =
            decoded instanceof ConwayApplyTxErr.UnknownCommitteeMember u
                ? u.member()
                : ((ConwayApplyTxErr.CommitteeHasPreviouslyResigned) decoded).member();
        assertEquals(expected.kind(), actual.kind());
        assertArrayEquals(expected.hash(), actual.hash());
      }
    }
  }

  private static void assertCreds(List<ConwayApplyTxErr.Cred> expected, ConwayApplyTxErr decoded) {
    ConwayApplyTxErr.UnelectedCommitteeVoters unelected =
        (ConwayApplyTxErr.UnelectedCommitteeVoters) decoded;
    assertEquals(expected.size(), unelected.hotCredentials().size());
    for (int i = 0; i < expected.size(); i++) {
      assertEquals(expected.get(i).kind(), unelected.hotCredentials().get(i).kind());
      assertArrayEquals(expected.get(i).hash(), unelected.hotCredentials().get(i).hash());
    }
  }

  private static byte[] filled(int n, int value) {
    byte[] out = new byte[n];
    Arrays.fill(out, (byte) value);
    return out;
  }
}
