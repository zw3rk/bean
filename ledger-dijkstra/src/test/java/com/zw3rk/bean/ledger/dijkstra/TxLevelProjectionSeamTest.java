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
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.crypto.Blake2b;
import com.zw3rk.bean.ledger.conway.TxLevelProjection;
import com.zw3rk.bean.testkit.DijkstraSubTxWire;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/**
 * <b>The seam pin for {@link TxLevelProjection}</b> — the four fold rules of a Dijkstra {@code
 * sub_transactions} hierarchy, asserted on the implementation {@code node-app} arms, against ids
 * this test computes for itself.
 *
 * <p>The rules and their upstream coordinates (cardano-ledger @ {@code
 * 9edd1c664054803348e5f9edfa13529e4e844284}, the deployed Musashi pin; the reading is
 * {@code lode/plan/dijkstra-sub-transaction-fold.md}):
 *
 * <ol>
 *   <li><b>order</b> — sub levels first, in wire order, then the parent ({@code
 *       Rules/Ledger.hs:373-387}, {@code Rules/SubLedgers.hs:128-135});
 *   <li><b>identity</b> — each level's outputs key under THAT level's own body hash ({@code
 *       Rules/SubUtxo.hs:268} → {@code Shelley/Rules/Utxo.hs:621} → {@code State/UTxO.hs:158} →
 *       {@code Core.hs:656});
 *   <li><b>fee</b> — the parent's alone ({@code Shelley/Rules/Utxo.hs:602});
 *   <li><b>refusal</b> — a sub-level withdrawal is never folded (#204; {@code drainAccounts} occurs
 *       exactly once in the era, at the parent, {@code Rules/Ledger.hs:417});
 *   <li><b>refusal</b> — nor are sub-level certificates (key 4) or governance (keys 19/20): the pin
 *       DISCARDS them on a valid parent ({@code Rules/Ledger.hs:390/414/455} seeds CERTS from the
 *       ORIGINAL {@code certState} and returns {@code certStateAfterCERTS}) while upstream {@code
 *       b5ebf702c}, which is not an ancestor of the pin, APPLIES them, and bean does not know which
 *       rev the deployed network runs. A <em>parent</em>-level certificate is unambiguous and still
 *       folds.
 * </ol>
 *
 * <p><b>Why the ids are recomputed here.</b> Reading a level's expected id back from the decoder
 * would make this tautological: a projection and a decoder that agree on a <em>wrong</em> id would
 * both pass. Every id below is {@code Blake2b.hash256} of the fixture's own bytes, formed in this
 * file.
 *
 * <p><b>Teeth:</b> key a sub level's outputs under the parent id and assertion (2) fails; fold the
 * parent first and (1) fails; mark a sub level fee-bearing and (3) fails; delete the withdrawal
 * refusal and (4) fails; delete the certificate/governance refusal and (5) fails. And the
 * UTxO-only shapes magic-164 actually carries must keep folding throughout — that is what
 * un-quarantines forging, so a refusal that swallowed them would be a worse bug than the one it
 * closes.
 */
final class TxLevelProjectionSeamTest {

  private static final TxLevelProjection PROJECTION = DijkstraTxLevels.INSTANCE;

  private static final byte[] ADDRESS = DijkstraSubTxWire.enterpriseAddress();
  private static final byte[] PARENT_INPUT = DijkstraSubTxWire.filled(32, 0xA1);
  private static final byte[] SUB_A_INPUT = DijkstraSubTxWire.filled(32, 0xB2);
  private static final byte[] SUB_B_INPUT = DijkstraSubTxWire.filled(32, 0xC3);
  private static final byte[] REF_INPUT = DijkstraSubTxWire.filled(32, 0xD5);
  private static final byte[] COLLATERAL_INPUT = DijkstraSubTxWire.filled(32, 0xE6);

  // ---------------------------------------------------------------------------------------------
  // isHierarchy — the predicate that keeps every non-Dijkstra path byte-identical
  // ---------------------------------------------------------------------------------------------

  @Test
  void aBodyWithoutSubTransactionsIsNotAHierarchyAndTheConwayIdentityNeverClaimsOne() {
    byte[] conwayShaped =
        DijkstraSubTxWire.conwayShapedBody(PARENT_INPUT, 0, ADDRESS, 2_000_000, 200_000);
    assertFalse(
        PROJECTION.isHierarchy(conwayShaped),
        "a body with no key 23 must take the caller's existing single-level path");
    assertEquals(
        1,
        PROJECTION.levelsOf(conwayShaped).size(),
        "a body with no key 23 projects to exactly one level");
    assertFalse(
        TxLevelProjection.CONWAY.isHierarchy(hierarchyBody()),
        "the Conway identity must never claim a hierarchy — that is what makes it inert");
  }

  @Test
  void isHierarchyNeverThrowsOnBytesThatAreNotABody() {
    assertFalse(PROJECTION.isHierarchy(new byte[0]), "empty input");
    assertFalse(PROJECTION.isHierarchy(new byte[] {(byte) 0x9f}), "an array, not a body map");
    assertFalse(
        PROJECTION.isHierarchy(new byte[] {(byte) 0xa1, 0x00}), "a body map truncated after key 0");
    assertDoesNotThrow(
        () -> PROJECTION.isHierarchy(new byte[] {(byte) 0xa1, 0x17}),
        "whatever the answer, the predicate must return one — refusal is levelsOf's job");
  }

  @Test
  void aTruncatedBodyClaimingKey23IsRefusedByLevelsOfNotSwallowedByThePredicate() {
    byte[] truncated = {(byte) 0xa1, 0x17}; // {23: <nothing>}
    assertTrue(
        PROJECTION.isHierarchy(truncated),
        "the predicate reads keys and nothing else, so it cannot know the value is missing");
    assertThrows(
        RuntimeException.class,
        () -> PROJECTION.levelsOf(truncated),
        "the refusal belongs to levelsOf — the one place a fold site has a containment path");
  }

  @Test
  void aSingleLevelDirectDepositFoldsAsLevelsAndIsNotAHierarchy() {
    byte[] deposit =
        DijkstraSubTxWire.body(
            Map.of(
                0,
                DijkstraSubTxWire.inputSet(PARENT_INPUT, 0),
                1,
                DijkstraSubTxWire.outputs(DijkstraSubTxWire.txOut(ADDRESS, 2_000_000)),
                2,
                new CborWriter().writeUInt(200_000).toByteArray(),
                25,
                new CborWriter()
                    .writeMapHeader(1)
                    .writeBytes(DijkstraSubTxWire.rewardAddress(0x71))
                    .writeUInt(700_000)
                    .toByteArray()));
    assertFalse(PROJECTION.isHierarchy(deposit), "key 25 alone has one level");
    assertTrue(PROJECTION.foldsAsLevels(deposit), "the Conway decoder refuses key 25");
    assertTrue(PROJECTION.claimsRawParts(deposit, null), "the fold claims the raw body");
    assertFalse(TxLevelProjection.CONWAY.foldsAsLevels(deposit), "CONWAY stays inert");
    List<TxLevelProjection.TxLevel> levels = PROJECTION.levelsOf(deposit);
    assertEquals(1, levels.size(), "a key-25 body projects to the parent alone");
    assertTrue(levels.get(0).feeBearing());
    assertArrayEquals(Blake2b.hash256(deposit), levels.get(0).txId());
  }

  @Test
  void isHierarchyAgreesWithTheLevelCount() {
    for (byte[] fixture :
        List.of(
            DijkstraSubTxWire.conwayShapedBody(PARENT_INPUT, 0, ADDRESS, 2_000_000, 200_000),
            hierarchyBody())) {
      assertEquals(
          PROJECTION.levelsOf(fixture).size() > 1,
          PROJECTION.isHierarchy(fixture),
          "isHierarchy and levelsOf must never disagree about how many levels a body has");
    }
  }

  // ---------------------------------------------------------------------------------------------
  // order, identity, fee
  // ---------------------------------------------------------------------------------------------

  @Test
  void subLevelsComeFirstInWireOrderAndTheParentLast() {
    byte[] subA = DijkstraSubTxWire.subTransactionBody(SUB_A_INPUT, 0, ADDRESS, 1_000_000);
    byte[] subB = DijkstraSubTxWire.subTransactionBody(SUB_B_INPUT, 0, ADDRESS, 1_500_000);
    byte[] parent = hierarchyBody(subA, subB);

    List<TxLevelProjection.TxLevel> levels = PROJECTION.levelsOf(parent);

    assertEquals(3, levels.size(), "two sub levels plus the parent");
    assertArrayEquals(subA, levels.get(0).rawBody(), "the FIRST sub_transaction, in wire order");
    assertArrayEquals(subB, levels.get(1).rawBody(), "the SECOND sub_transaction, in wire order");
    assertArrayEquals(parent, levels.get(2).rawBody(), "the parent is folded LAST");
  }

  @Test
  void everyLevelCarriesTheBlake2bOfItsOwnBodyAndTheSubIdIsNotTheParents() {
    byte[] subA = DijkstraSubTxWire.subTransactionBody(SUB_A_INPUT, 0, ADDRESS, 1_000_000);
    byte[] parent = hierarchyBody(subA);

    // Computed here, from the fixture's own bytes — never read back from the decoder.
    byte[] expectedSubId = Blake2b.hash256(subA);
    byte[] expectedParentId = Blake2b.hash256(parent);

    List<TxLevelProjection.TxLevel> levels = PROJECTION.levelsOf(parent);

    assertArrayEquals(
        expectedSubId,
        levels.get(0).txId(),
        "a sub level's outputs key under the SUB body's own id (State/UTxO.hs:158)");
    assertArrayEquals(expectedParentId, levels.get(1).txId(), "the parent keys under its own id");
    assertFalse(
        Arrays.equals(expectedSubId, expectedParentId),
        "the fixture must actually distinguish the two ids, or the assertion above is vacuous");
    for (TxLevelProjection.TxLevel level : levels) {
      assertArrayEquals(
          Blake2b.hash256(level.rawBody()),
          level.txId(),
          "every level's id is Blake2b-256 of exactly the bytes it carries");
      assertArrayEquals(
          level.txId(),
          level.tx().txId(),
          "the Conway projection of a level carries that level's id, not the re-projection's");
    }
  }

  @Test
  void onlyTheParentLevelIsFeeBearing() {
    byte[] subA = DijkstraSubTxWire.subTransactionBody(SUB_A_INPUT, 0, ADDRESS, 1_000_000);
    byte[] subB = DijkstraSubTxWire.subTransactionBody(SUB_B_INPUT, 0, ADDRESS, 1_500_000);
    List<TxLevelProjection.TxLevel> levels = PROJECTION.levelsOf(hierarchyBody(subA, subB));

    assertFalse(levels.get(0).feeBearing(), "a sub level never bears the fee");
    assertFalse(levels.get(1).feeBearing(), "a sub level never bears the fee");
    assertTrue(levels.get(2).feeBearing(), "the parent bears the single fee for the hierarchy");
    assertEquals(200_000L, levels.get(2).tx().fee(), "and it is the parent body's own key 2");
  }

  @Test
  void eachLevelsRawOutputsAreTheVerbatimBytesOfItsOwnOutputs() {
    byte[] subOut = DijkstraSubTxWire.txOut(ADDRESS, 1_000_000);
    byte[] subA =
        DijkstraSubTxWire.body(
            Map.of(
                0, DijkstraSubTxWire.inputSet(SUB_A_INPUT, 0),
                1, DijkstraSubTxWire.outputs(subOut)));
    byte[] parentOut = DijkstraSubTxWire.txOut(ADDRESS, 2_000_000);

    List<TxLevelProjection.TxLevel> levels = PROJECTION.levelsOf(hierarchyBody(subA));

    assertEquals(1, levels.get(0).rawOutputs().size());
    assertArrayEquals(subOut, levels.get(0).rawOutputs().get(0), "the sub level's verbatim TxOut");
    assertEquals(1, levels.get(1).rawOutputs().size());
    assertArrayEquals(parentOut, levels.get(1).rawOutputs().get(0), "the parent's verbatim TxOut");
  }

  // ---------------------------------------------------------------------------------------------
  // the refusal that must NOT be "fixed"
  // ---------------------------------------------------------------------------------------------

  @Test
  void aSubLevelWithdrawalIsRefusedRatherThanFolded() {
    byte[] subWithWithdrawal =
        DijkstraSubTxWire.body(
            Map.of(
                0,
                DijkstraSubTxWire.inputSet(SUB_A_INPUT, 0),
                1,
                DijkstraSubTxWire.outputs(DijkstraSubTxWire.txOut(ADDRESS, 1_000_000)),
                5,
                DijkstraSubTxWire.withdrawals(DijkstraSubTxWire.rewardAddress(0xD4), 500_000)));
    byte[] parent = hierarchyBody(subWithWithdrawal);

    RuntimeException refused =
        assertThrows(RuntimeException.class, () -> PROJECTION.levelsOf(parent));
    assertTrue(
        refused.getMessage().contains("withdrawal"),
        "the refusal must name the rule it is refusing on: " + refused.getMessage());
    // And the predicate still says "hierarchy": a fold site must reach levelsOf and get the loud,
    // countable refusal, not quietly take the single-level path.
    assertTrue(PROJECTION.isHierarchy(parent), "isHierarchy must not pre-judge the refusal");
  }

  @Test
  void aSubLevelCertificateIsRefusedRatherThanFolded() {
    // The hazard this refusal closes: at the pin (9edd1c66, Rules/Ledger.hs:390/414/455) a VALID
    // parent seeds CERTS from the ORIGINAL certState and returns certStateAfterCERTS, so the sub
    // levels' certificate effects are DISCARDED; upstream b5ebf702c (not an ancestor of the pin)
    // seeds from certStateAfterSubLedgers, so they are APPLIED. bean's fold applies them. Until the
    // rev magic-164 runs is established, folding either way is a silent sigma divergence — so the
    // hierarchy is refused, loudly and countably, instead.
    byte[] subWithCert =
        DijkstraSubTxWire.body(
            Map.of(
                0,
                DijkstraSubTxWire.inputSet(SUB_A_INPUT, 0),
                1,
                DijkstraSubTxWire.outputs(DijkstraSubTxWire.txOut(ADDRESS, 1_000_000)),
                4,
                DijkstraSubTxWire.stakeRegistrationCerts(
                    DijkstraSubTxWire.filled(28, 0xEE), 2_000_000)));
    byte[] parent = hierarchyBody(subWithCert);

    RuntimeException refused =
        assertThrows(RuntimeException.class, () -> PROJECTION.levelsOf(parent));
    assertTrue(
        refused.getMessage().contains("certificates/governance"),
        "the refusal must name the rule it is refusing on: " + refused.getMessage());
    assertTrue(PROJECTION.isHierarchy(parent), "isHierarchy must not pre-judge the refusal");
  }

  @Test
  void aSubLevelGovernanceKeyIsRefusedByPresenceAlone() {
    // Keys 19/20 ride the same ambiguity (Rules/SubLedger.hs GOV writes into the same
    // certStateAfterSubLedgers the valid arm drops at the pin), so they are refused the same way —
    // and by PRESENCE, exactly as DijkstraTx enforces the sub level's fee/collateral asymmetry.
    // HC1: an EMPTY value is refused by the body decoder itself now (Dijkstra/TxBody.hs failOnNull,
    // d93c6546 :421, :428), so the presence rule is shown with one vote / one proposal, and the
    // empty values are checked to stay refused below.
    for (Map.Entry<Integer, byte[]> govKey : Map.of(19, oneVote(), 20, oneProposal()).entrySet()) {
      byte[] subWithGov =
          DijkstraSubTxWire.body(
              Map.of(
                  0,
                  DijkstraSubTxWire.inputSet(SUB_A_INPUT, 0),
                  1,
                  DijkstraSubTxWire.outputs(DijkstraSubTxWire.txOut(ADDRESS, 1_000_000)),
                  govKey.getKey(),
                  govKey.getValue()));
      byte[] parent = hierarchyBody(subWithGov);

      RuntimeException refused =
          assertThrows(
              RuntimeException.class,
              () -> PROJECTION.levelsOf(parent),
              "a sub level carrying body key " + govKey.getKey() + " must be refused");
      assertTrue(
          refused.getMessage().contains("body key " + govKey.getKey()),
          "the refusal must name the key: " + refused.getMessage());
    }
    for (Map.Entry<Integer, byte[]> govKey : Map.of(19, emptyMap(), 20, emptySet()).entrySet()) {
      byte[] subWithEmpty =
          DijkstraSubTxWire.body(
              Map.of(
                  0,
                  DijkstraSubTxWire.inputSet(SUB_A_INPUT, 0),
                  1,
                  DijkstraSubTxWire.outputs(DijkstraSubTxWire.txOut(ADDRESS, 1_000_000)),
                  govKey.getKey(),
                  govKey.getValue()));
      assertThrows(
          RuntimeException.class,
          () -> PROJECTION.levelsOf(hierarchyBody(subWithEmpty)),
          "an empty body key " + govKey.getKey() + " stays refused");
    }
  }

  @Test
  void aParentLevelCertificateOrGovernanceActionStillFolds() {
    // Only SUB levels are ambiguous. The parent's CERTS runs and its result is returned under BOTH
    // readings (Rules/Ledger.hs:414 seeds it, :455 returns certStateAfterCERTS), so refusing a
    // parent-level certificate would be a false-reject, not a fail-closed.
    byte[] subA = DijkstraSubTxWire.subTransactionBody(SUB_A_INPUT, 0, ADDRESS, 1_000_000);
    byte[] parent =
        DijkstraSubTxWire.body(
            Map.of(
                0,
                DijkstraSubTxWire.inputSet(PARENT_INPUT, 0),
                1,
                DijkstraSubTxWire.outputs(DijkstraSubTxWire.txOut(ADDRESS, 2_000_000)),
                2,
                uint(200_000),
                4,
                DijkstraSubTxWire.stakeRegistrationCerts(
                    DijkstraSubTxWire.filled(28, 0xEE), 2_000_000),
                19,
                oneVote(),
                23,
                DijkstraSubTxWire.subTransactionSet(
                    List.of(DijkstraSubTxWire.subTransaction(subA)))));

    List<TxLevelProjection.TxLevel> levels =
        assertDoesNotThrow(
            () -> PROJECTION.levelsOf(parent),
            "the parent level's certificates and governance are unambiguous and must still fold");
    assertEquals(2, levels.size(), "the sub level plus the parent");
    assertFalse(
        levels.get(1).tx().certificates().isEmpty(),
        "and the parent level carries them into the fold");
  }

  @Test
  void theLiveMagic164UtxoOnlyShapesStillFold() {
    // The payloads magic-164 actually carries: parent keys {0,1,2,18,23} and {0,1,2,13,18,23} over
    // UTxO-only sub levels. These MUST keep folding — it is what un-quarantines forging on the
    // producer, and the refusal above must not reach them.
    byte[] subPlain = DijkstraSubTxWire.subTransactionBody(SUB_A_INPUT, 0, ADDRESS, 1_000_000);
    byte[] subWithRefInputs =
        DijkstraSubTxWire.body(
            Map.of(
                0, DijkstraSubTxWire.inputSet(SUB_B_INPUT, 0),
                1, DijkstraSubTxWire.outputs(DijkstraSubTxWire.txOut(ADDRESS, 1_500_000)),
                18, DijkstraSubTxWire.inputSet(REF_INPUT, 0)));
    byte[] subs =
        DijkstraSubTxWire.subTransactionSet(
            List.of(
                DijkstraSubTxWire.subTransaction(subPlain),
                DijkstraSubTxWire.subTransaction(subWithRefInputs)));

    Map<Integer, byte[]> shared =
        Map.of(
            0, DijkstraSubTxWire.inputSet(PARENT_INPUT, 0),
            1, DijkstraSubTxWire.outputs(DijkstraSubTxWire.txOut(ADDRESS, 2_000_000)),
            2, uint(200_000),
            18, DijkstraSubTxWire.inputSet(REF_INPUT, 0),
            23, subs);
    Map<Integer, byte[]> withCollateral = new java.util.TreeMap<>(shared);
    withCollateral.put(13, DijkstraSubTxWire.inputSet(COLLATERAL_INPUT, 0));

    for (Map<Integer, byte[]> parentFields : List.of(shared, withCollateral)) {
      byte[] parent = DijkstraSubTxWire.body(parentFields);
      List<TxLevelProjection.TxLevel> levels =
          assertDoesNotThrow(
              () -> PROJECTION.levelsOf(parent),
              "the live magic-164 parent key set " + parentFields.keySet() + " must still fold");
      assertEquals(3, levels.size(), "two sub levels plus the parent");
      assertArrayEquals(subPlain, levels.get(0).rawBody());
      assertArrayEquals(subWithRefInputs, levels.get(1).rawBody());
      assertTrue(levels.get(2).feeBearing(), "the parent still bears the single fee");
      assertEquals(200_000L, levels.get(2).tx().fee());
    }
  }

  // ---------------------------------------------------------------------------------------------
  // the Conway identity
  // ---------------------------------------------------------------------------------------------

  @Test
  void theConwayIdentityProjectsOneFeeBearingLevelWithTheBodysOwnId() {
    byte[] conwayShaped =
        DijkstraSubTxWire.conwayShapedBody(PARENT_INPUT, 0, ADDRESS, 2_000_000, 200_000);

    List<TxLevelProjection.TxLevel> levels = TxLevelProjection.CONWAY.levelsOf(conwayShaped);

    assertEquals(1, levels.size());
    assertArrayEquals(Blake2b.hash256(conwayShaped), levels.get(0).txId());
    assertArrayEquals(conwayShaped, levels.get(0).rawBody());
    assertTrue(levels.get(0).feeBearing());
    assertEquals(200_000L, levels.get(0).tx().fee());
  }

  // ---------------------------------------------------------------------------------------------
  // fixtures
  // ---------------------------------------------------------------------------------------------

  /** A parent {@code {0,1,2,23}} carrying the given sub bodies, each wrapped as a sub-tx. */
  private static byte[] hierarchyBody(byte[]... subBodies) {
    byte[][] bodies =
        subBodies.length == 0
            ? new byte[][] {
              DijkstraSubTxWire.subTransactionBody(SUB_A_INPUT, 0, ADDRESS, 1_000_000)
            }
            : subBodies;
    return DijkstraSubTxWire.bodyWithSubTransactions(
        PARENT_INPUT,
        0,
        ADDRESS,
        2_000_000,
        200_000,
        Arrays.stream(bodies).map(DijkstraSubTxWire::subTransaction).toList());
  }

  private static byte[] uint(long v) {
    return new CborWriter().writeUInt(v).toByteArray();
  }

  /** {@code {[0, h28]: {[h32, 0]: [0, null]}}}: one committee-hot-key vote on one action. */
  private static byte[] oneVote() {
    return new CborWriter()
        .writeMapHeader(1)
        .writeArrayHeader(2)
        .writeUInt(0)
        .writeBytes(DijkstraSubTxWire.filled(28, 0x22))
        .writeMapHeader(1)
        .writeArrayHeader(2)
        .writeBytes(DijkstraSubTxWire.filled(32, 0x33))
        .writeUInt(0)
        .writeArrayHeader(2)
        .writeUInt(0)
        .writeNull()
        .toByteArray();
  }

  /** {@code 258([[0, reward_account, [6], ["", h32]]])}: one info-action proposal. */
  private static byte[] oneProposal() {
    byte[] rewardAccount = new byte[29];
    rewardAccount[0] = (byte) 0xe0;
    return new CborWriter()
        .writeTag(258)
        .writeArrayHeader(1)
        .writeArrayHeader(4)
        .writeUInt(0)
        .writeBytes(rewardAccount)
        .writeArrayHeader(1)
        .writeUInt(6)
        .writeArrayHeader(2)
        .writeText("")
        .writeBytes(DijkstraSubTxWire.filled(32, 0x44))
        .toByteArray();
  }

  /** An empty {@code voting_procedures} map — key 19 present, nothing in it. */
  private static byte[] emptyMap() {
    return new CborWriter().writeMapHeader(0).toByteArray();
  }

  /** An empty 258-tagged {@code proposal_procedures} set — key 20 present, nothing in it. */
  private static byte[] emptySet() {
    return new CborWriter().writeTag(258).writeArrayHeader(0).toByteArray();
  }
}
