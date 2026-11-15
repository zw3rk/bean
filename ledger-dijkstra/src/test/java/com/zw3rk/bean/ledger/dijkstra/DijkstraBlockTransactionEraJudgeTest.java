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
package com.zw3rk.bean.ledger.dijkstra;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborException;
import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.ledger.conway.ConwayBlockBody;
import com.zw3rk.bean.ledger.conway.TxFieldRefused;
import com.zw3rk.bean.ledger.conway.TxLevelProjection;
import com.zw3rk.bean.ledger.conway.ValidationException;
import java.util.HexFormat;
import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * P2, N1 and the owner's ruling of 2026-10-13 on a Dijkstra block: a transaction the Dijkstra
 * decoder cannot read refuses the whole block, and one it reads (and the Conway decoder does not)
 * stays in the block.
 *
 * <p>The rule, cardano-ledger {@code a8202cd7f3}. A Dijkstra block body decodes every transaction
 * ({@code decodeSeq decodeDijkstraTopTxInBlock}, {@code
 * eras/dijkstra/impl/src/Cardano/Ledger/Dijkstra/BlockBody/Internal.hs:198-201}, {@code
 * Dijkstra/Tx.hs:167-173}), and each sub-transaction inside it ({@code Dijkstra/Tx.hs:178-184}). A
 * certificate of either level is {@code decodeRecordSum "DijkstraTxCert"}, whose pool registration
 * goes to {@code poolTxCertDecoder} ({@code Dijkstra/TxCert.hs:238-245}); a relay is the closed sum
 * {@code decodeRecordSum "StakePoolRelay"}, tags 0 to 2 and {@code invalidKey} otherwise ({@code
 * libs/cardano-ledger-core/src/Cardano/Ledger/State/StakePool.hs:435-450}). A witness-set native
 * script is {@code decodeRecordSum "DijkstraNativeScriptRaw"} ({@code
 * Dijkstra/Scripts.hs:291-316}). The tag the relays run, {@code cardano-ledger-conway-1.22.1.0},
 * has the same relay rule ({@code State/StakePool.hs:403-418}); no network its relays serve has a
 * Dijkstra block.
 *
 * <p>Before the fix a relay refusal behind body key 23 was raised only inside the level projection,
 * where the stake fold counted it and the UTxO fold skipped it: the block was adopted. Hand-built
 * inputs.
 */
final class DijkstraBlockTransactionEraJudgeTest {

  private static final TxLevelProjection DIJKSTRA = DijkstraTxLevels.INSTANCE;

  private static final String H28 = "581c" + "1c".repeat(28);
  private static final String H32 = "5820" + "1c".repeat(32);

  /** {@code {0: [], 1: [], 2: 0}}. */
  private static final String MIN_BODY = "a3 00 80 01 80 02 00";

  /** A reward account: header {@code e1}, 28 zero bytes. */
  private static final String REWARD_ACCOUNT = "581d e1" + "00".repeat(28);

  /** {@code [2, dns]}: a multi-host-name relay. */
  private static final String RELAY_OK = "82 02 69 " + "61".repeat(9);

  /** {@code [3, dns]}: relay tag 3 does not exist. */
  private static final String RELAY_UNKNOWN_TAG = "82 03 69 " + "61".repeat(9);

  /** {@code [6, [0, keyhash]]}: the Dijkstra guard arm. */
  private static final String GUARD = "82 06 82 00 " + H28;

  private static byte[] hex(String spaced) {
    return HexFormat.of().parseHex(spaced.replace(" ", ""));
  }

  /** {@code 4: [[3, operator, vrf, 0, 0, 1/2, reward_account, [], [relay], nil]]}. */
  private static String poolRegistration(String relay) {
    return "04 81 8a 03 "
        + H28
        + H32
        + " 00 00 d81e820102 "
        + REWARD_ACCOUNT
        + " 80 81 "
        + relay
        + " f6";
  }

  /** {@code {0: [input], 1: [output]}} plus {@code extra} key-value pairs. */
  private static String subBody(int extraPairs, String extra) {
    return "a"
        + (2 + extraPairs)
        + " 00 81 82 5820"
        + "33".repeat(32)
        + " 00 01 81 a2 00 581d 60"
        + "00".repeat(28)
        + " 01 01 "
        + extra;
  }

  /** {@code 23: [[sub_body, {}, nil]]}. */
  private static String subTransactions(String subBody) {
    return "17 81 83 " + subBody + " a0 f6";
  }

  /** A parent body whose key 23 PRECEDES key 4 on the wire. */
  private static String hierarchyThenCertificates(String relay) {
    return "a5 00 80 01 80 02 00 " + subTransactions(subBody(0, "")) + poolRegistration(relay);
  }

  /** A prototype-2026w35 non-segregated body of one {@code [body, witness_set, nil]}. */
  private static byte[] block(String body, String witnessSet) {
    return new CborWriter()
        .writeArrayHeader(4)
        .writeNull()
        .writeArrayHeader(1)
        .writeArrayHeader(3)
        .writeEncoded(hex(body))
        .writeEncoded(hex(witnessSet))
        .writeNull()
        .writeNull()
        .writeNull()
        .toByteArray();
  }

  private static List<byte[]> segments(String body, String witnessSet) {
    return List.of(hex("81" + body), hex("81" + witnessSet), hex("a0"), hex("80"));
  }

  private static ConwayBlockBody.BlockTransaction only(String body, String witnessSet) {
    return ConwayBlockBody.decodeNonSegregated(block(body, witnessSet), 12, DIJKSTRA)
        .transactions()
        .get(0);
  }

  private static RuntimeException refused(String body, String witnessSet) {
    RuntimeException nonSegregated =
        assertThrows(
            RuntimeException.class,
            () -> ConwayBlockBody.decodeNonSegregated(block(body, witnessSet), 12, DIJKSTRA),
            body);
    assertThrows(
        RuntimeException.class,
        () -> ConwayBlockBody.decode(segments(body, witnessSet), false, 12, DIJKSTRA),
        "the legacy segregated Dijkstra ranking block: " + body);
    return nonSegregated;
  }

  // ---- (-) P2: a pool relay refusal behind body key 23
  // -------------------------------------------

  @Test
  void anInvalidRelayBehindTheSubTransactionsKeyRefusesTheBlock() {
    RuntimeException refused = refused(hierarchyThenCertificates(RELAY_UNKNOWN_TAG), "a0");
    assertInstanceOf(TxFieldRefused.class, refused);
    assertTrue(refused.getMessage().contains("relay"), refused.getMessage());
  }

  @Test
  void anInvalidRelayInsideASubTransactionRefusesTheBlock() {
    String body =
        "a4 00 80 01 80 02 00 " + subTransactions(subBody(1, poolRegistration(RELAY_UNKNOWN_TAG)));
    assertInstanceOf(TxFieldRefused.class, refused(body, "a0"));
  }

  @Test
  void aDnsNameOver128BytesBehindTheSubTransactionsKeyRefusesTheBlock() {
    String longDns = "82 02 7881 " + "61".repeat(129);
    assertInstanceOf(TxFieldRefused.class, refused(hierarchyThenCertificates(longDns), "a0"));
  }

  // ---- (-) every other decode failure of a hierarchy --------------------------------------------

  @Test
  void aMalformedSubTransactionRefusesTheBlock() {
    // sub_transaction with two elements: decodeRecordNamed "DijkstraSubTx" (const 3)
    refused("a4 00 80 01 80 02 00 17 81 82 " + subBody(0, "") + " a0", "a0");
    // a sub_transaction_body carrying the fee key
    refused("a4 00 80 01 80 02 00 " + subTransactions(subBody(1, "02 00")), "a0");
    // an empty sub_transactions set
    refused("a4 00 80 01 80 02 00 17 80", "a0");
  }

  @Test
  void aBodyKeyNoEraAssignsRefusesTheBlock() {
    refused("a4 00 80 01 80 02 00 18 63 00", "a0"); // key 99
  }

  // ---- (-) N1: the witness set
  // -------------------------------------------------------------------

  @Test
  void aWrongCountNativeScriptInAWitnessSetRefusesTheBlock() {
    RuntimeException refused = refused(MIN_BODY, "a1 01 81 83 00 " + H28 + " 00");
    assertInstanceOf(CborException.class, refused);
    assertTrue(refused.getMessage().contains("record size mismatch"), refused.getMessage());
  }

  @Test
  void aGuardArmDoesNotHideAMalformedScriptBesideIt() {
    // a short key hash after the arm: the typed Conway decode never reached it
    assertInstanceOf(
        TxFieldRefused.class,
        refused(MIN_BODY, "a1 01 82 " + GUARD + " 82 00 581b" + "1c".repeat(27)));
    // a wrong field count after the arm
    assertInstanceOf(
        CborException.class, refused(MIN_BODY, "a1 01 82 " + GUARD + " 83 00 " + H28 + " 00"));
  }

  @Test
  void aSubTransactionsWitnessSetIsJudgedToo() {
    String sub = "17 81 83 " + subBody(0, "") + " a1 01 81 83 00 " + H28 + " 00" + " f6";
    refused("a4 00 80 01 80 02 00 " + sub, "a0");
  }

  // ---- (+) what the Dijkstra decoder reads stays in the block -----------------------------------

  @Test
  void aValidHierarchyWithAValidRelayIsKeptAndProjects() {
    String body = hierarchyThenCertificates(RELAY_OK);
    ConwayBlockBody.BlockTransaction kept = only(body, "a0");

    assertFalse(kept.decoded(), "the Conway-shaped record cannot hold a hierarchy");
    assertArrayEquals(hex(body), kept.bodyBytes());
    assertTrue(DIJKSTRA.isHierarchy(kept.bodyBytes()));
    List<TxLevelProjection.TxLevel> levels = DIJKSTRA.levelsOf(kept.bodyBytes());
    assertEquals(2, levels.size(), "the sub level, then the parent");
    assertTrue(levels.get(1).tx().certificates().poolRegistration(), "the parent registers a pool");

    assertFalse(
        ConwayBlockBody.decode(segments(body, "a0"), false, 12, DIJKSTRA)
            .transactions()
            .get(0)
            .decoded(),
        "the legacy segregated Dijkstra ranking block keeps it too");
  }

  /** A hierarchy bean reads but will not fold is not a decode failure: the block stands. */
  @Test
  void aHierarchyTheProjectionWillNotFoldIsStillKept() {
    String withdrawal = "05 a1 " + REWARD_ACCOUNT + " 01";
    String body = "a4 00 80 01 80 02 00 " + subTransactions(subBody(1, withdrawal));
    ConwayBlockBody.BlockTransaction kept = only(body, "a0");

    assertFalse(kept.decoded());
    assertThrows(
        ValidationException.class,
        () -> DIJKSTRA.levelsOf(kept.bodyBytes()),
        "the fold sites still count this hierarchy and keep forging vetoed");
  }

  @Test
  void aWellFormedGuardArmWitnessSetIsDecoded() {
    ConwayBlockBody.BlockTransaction kept = only(MIN_BODY, "a1 01 81 " + GUARD);
    assertTrue(kept.decoded(), "from decoder version 12 the typed witness decode reads it (T14)");
    assertFalse(DIJKSTRA.isHierarchy(kept.bodyBytes()));
  }

  @Test
  void aConwayShapedTransactionStaysDecoded() {
    assertTrue(only(MIN_BODY, "a0").decoded());
    assertTrue(only("a4 00 80 01 80 02 00 " + poolRegistration(RELAY_OK), "a0").decoded());
  }

  // ---- the judge on its own
  // -----------------------------------------------------------------------

  @Test
  void theJudgeThrowsTheDijkstraDecodersRefusalAndNotTheConwayOne() {
    IllegalStateException conwayRefusal = new IllegalStateException("conway refused");
    RuntimeException thrown =
        assertThrows(
            RuntimeException.class,
            () ->
                DIJKSTRA.requireEraDecodes(
                    hex(hierarchyThenCertificates(RELAY_UNKNOWN_TAG)), hex("a0"), conwayRefusal));
    assertInstanceOf(TxFieldRefused.class, thrown);
    assertDoesNotThrow(
        () ->
            DIJKSTRA.requireEraDecodes(
                hex(hierarchyThenCertificates(RELAY_OK)), hex("a0"), conwayRefusal));
  }
}
