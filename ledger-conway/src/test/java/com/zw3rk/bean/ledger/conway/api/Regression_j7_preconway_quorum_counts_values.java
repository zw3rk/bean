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
package com.zw3rk.bean.ledger.conway.api;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborReader;
import com.zw3rk.bean.cbor.CborSegments;
import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.ledger.conway.GenesisKeysFixture;
import com.zw3rk.bean.ledger.conway.PreConwayStateFixture;
import com.zw3rk.bean.ledger.conway.PreConwayUpdateState;
import com.zw3rk.bean.ledger.conway.Ratio;
import com.zw3rk.bean.ledger.conway.UpdateProposals;
import com.zw3rk.bean.ledger.conway.UpdateProposals.ParamsUpdate;
import com.zw3rk.bean.ledger.conway.UpdateProposals.Update;
import java.lang.foreign.MemorySegment;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.Test;

/**
 * J7: the genesis quorum of a pre-Conway parameter update counts the votes by the value they
 * propose. It counted them by their bytes, so two genesis keys that proposed the same values in two
 * spellings were one vote each for two updates, and an update that had its quorum was not enacted.
 *
 * <p>The rule, cardano-ledger {@code a8202cd7f3}, {@code
 * eras/shelley/impl/src/Cardano/Ledger/Shelley/Rules/Ppup.hs:214-227}: {@code votedFuturePParams}
 * folds the proposals into a {@code Map (PParamsUpdate era) Word64} with {@code Map.insertWith (+)
 * vote 1}, keeps the entries with at least {@code quorumN} votes and, when there is exactly one,
 * returns {@code applyPPUpdates pp ppu}: the parameters with the voted values. The key of that map
 * is the decoded {@code PParamsUpdate}, a newtype of the record of its fields whose {@code Eq} and
 * {@code Ord} are derived ({@code
 * libs/cardano-ledger-core/src/Cardano/Ledger/Core/PParams.hs:229-238}); the bytes a proposal
 * arrived in are no part of it, and no part of what is enacted. The same at {@code
 * cardano-ledger-conway-1.22.1.0} ({@code Shelley/Rules/Ppup.hs:217-230}, {@code
 * Core/PParams.hs:212-221}).
 *
 * <p>This fold enacts the bytes of the winning vote, so it has to say which vote that is when the
 * winning value was spelled more than one way: the shortest spelling, and among the shortest the
 * least in unsigned byte order, whichever genesis key cast it.
 */
final class Regression_j7_preconway_quorum_counts_values {

  private static final HexFormat HEX = HexFormat.of();

  /** {@code {0: 500}}, the 500 in the two bytes the Haskell encoder writes. */
  private static final String NARROW = "a1001901f4";

  /** {@code {0: 500}}, the 500 in four bytes. */
  private static final String WIDE = "a1001a000001f4";

  /** {@code {0: 500}}, the 500 in eight bytes and the map of indefinite length. */
  private static final String WIDEST = "bf001b00000000000001f4ff";

  private static ParamsUpdate decode(String updateHex) {
    return UpdateProposals.decodeParamsUpdate(HEX.parseHex(updateHex));
  }

  private static String genesisKey(int i) {
    byte[] hash = new byte[28];
    Arrays.fill(hash, (byte) i);
    return HEX.formatHex(hash);
  }

  // The network of these tests: genesis keys genesisKey(1) to genesisKey(7), whose delegates sign
  // every update folded below (PreConwayStateFixture). The tests here are about the tally.
  private static final String[] GENESIS_KEYS = {
    genesisKey(1),
    genesisKey(2),
    genesisKey(3),
    genesisKey(4),
    genesisKey(5),
    genesisKey(6),
    genesisKey(7)
  };

  /** The winner among {@code proposals}, one genesis key each, at a quorum of {@code quorum}. */
  private static Optional<ParamsUpdate> winner(long quorum, String... proposals) {
    // k = 10, f = 1/2: a stability window of 60 slots. Slot 10 of epoch 5, whose next epoch
    // starts at slot 1000, is before the cutoff, so the proposals are for the current epoch.
    PreConwayUpdateState state =
        PreConwayStateFixture.initial(10, Ratio.of(1, 2), quorum, GENESIS_KEYS);
    for (int i = 0; i < proposals.length; i++) {
      Update update = new Update(Map.of(genesisKey(i + 1), decode(proposals[i])), 5L);
      state = PreConwayStateFixture.collect(state, update, 10L, 5L, 1000L);
    }
    return state.tally();
  }

  private static void assertWinner(String expectedSpelling, long quorum, String... proposals) {
    Optional<ParamsUpdate> winner = winner(quorum, proposals);
    assertTrue(winner.isPresent(), "a quorum of " + quorum + " among " + List.of(proposals));
    assertEquals(expectedSpelling, HEX.formatHex(winner.orElseThrow().rawBytes()));
  }

  // ---- fails before the fix: two spellings of one update were two updates --------------------

  /** Two genesis keys, a quorum of two, one integer in two widths: that update wins. */
  @Test
  void aQuorumReachedInTwoWidthsOfOneIntegerHasItsWinner() {
    assertWinner(NARROW, 2, NARROW, WIDE);
    assertWinner(NARROW, 2, WIDE, NARROW);
  }

  /** The order of the keys and the length form of the map are not part of the update. */
  @Test
  void aQuorumReachedInTwoOrdersOfTheKeysHasItsWinner() {
    String ascending = "a200010502"; // {0: 1, 5: 2}
    String descending = "a205020001"; // {5: 2, 0: 1}
    String indefinite = "bf00010502ff"; // {_ 0: 1, 5: 2}
    assertWinner(ascending, 2, descending, ascending);
    assertWinner(ascending, 3, indefinite, descending, ascending);
    assertWinner(descending, 2, indefinite, descending);
  }

  /** A ratio is its reduced value: 1/2, 2/4 and the indefinite list are one update. */
  @Test
  void aQuorumReachedInTwoSpellingsOfOneRatioHasItsWinner() {
    String half = "a10ad81e820102"; // {10: 30([1, 2])}
    String twoQuarters = "a10ad81e820204"; // {10: 30([2, 4])}
    String indefinite = "a10ad81e9f0102ff"; // {10: 30([_ 1, 2])}
    assertWinner(half, 2, twoQuarters, half);
    assertWinner(half, 3, indefinite, half, twoQuarters);
    assertWinner(twoQuarters, 2, twoQuarters, indefinite);
  }

  /** The protocol version, the nonce and the typed records are compared as values too. */
  @Test
  void aQuorumReachedInTwoSpellingsOfAStructuredValueHasItsWinner() {
    // {14: [7, 0]} and {14: [_ 7, 0]}
    assertWinner("a10e820700", 2, "a10e9f0700ff", "a10e820700");
    // {13: [0]} and {13: [_ 0]}
    assertWinner("a10d8100", 2, "a10d9f00ff", "a10d8100");
    // {20: [1000, 2000]}, the terms in two bytes and in four
    assertWinner("a114821903e81907d0", 2, "a114821a000003e81a000007d0", "a114821903e81907d0");
    // {19: [30([1, 2]), 30([1, 3])]} and the same prices unreduced
    assertWinner(
        "a11382d81e820102d81e820103",
        2,
        "a11382d81e820204d81e820309",
        "a11382d81e820102d81e820103");
    // {18: {0: [166 zeros]}}: the list of definite and of indefinite length, and a first pair of
    // the same language that the last pair replaces
    String definite = HEX.formatHex(costModels(false, false));
    assertWinner(definite, 2, HEX.formatHex(costModels(true, false)), definite);
    assertWinner(definite, 2, HEX.formatHex(costModels(false, true)), definite);
  }

  /**
   * Seven genesis keys vote one value in three spellings, at a quorum of five. The winner is the
   * same spelling whichever key cast which vote, and whatever order the votes are held in.
   */
  @Test
  void theWinningSpellingDoesNotDependOnWhoCastIt() {
    String[] spellings = {WIDEST, WIDE, WIDE, NARROW, WIDEST, WIDE, WIDEST};
    for (int rotation = 0; rotation < spellings.length; rotation++) {
      String[] votes = new String[spellings.length];
      for (int i = 0; i < spellings.length; i++) {
        votes[i] = spellings[(i + rotation) % spellings.length];
      }
      assertWinner(NARROW, 5, votes);
    }
    // Without the shortest spelling the next one stands for the value.
    assertWinner(WIDE, 2, WIDEST, WIDE);
    assertWinner(WIDE, 2, WIDE, WIDEST);
  }

  /**
   * The effect of the item: the accounting fold enacts the update that two genesis keys proposed in
   * two spellings, and what it writes into the parameter array is the same bytes either way.
   */
  @Test
  void theFoldEnactsAQuorumReachedInTwoSpellings() {
    for (String[] votes : List.of(new String[] {NARROW, WIDE}, new String[] {WIDE, NARROW})) {
      LedgerAccountingPreConwayState fold = foldWithQuorumOfTwo();
      fold.observeBlockEra(2);
      // The fixture's stability window (129,600 slots) is longer than its epoch (86,400 slots),
      // so a proposal of epoch 0 is for epoch 1 and is tallied at the boundary that ends epoch 1.
      for (int i = 0; i < votes.length; i++) {
        PreConwayFoldFixture.collect(
            fold, new Update(Map.of(genesisKey(i + 1), decode(votes[i])), 1L), 10L + i, 0L);
      }
      assertFalse(fold.atEpochBoundary(0L).winnerApplied(), "nothing is tallied yet");
      assertEquals(44L, minFeeA(fold), "the genesis value until the update is enacted");

      assertTrue(
          fold.atEpochBoundary(1L).winnerApplied(), "two votes for minFeeA = 500 are a quorum");
      assertArrayEquals(HEX.parseHex("1901f4"), firstField(fold), "the shortest spelling of 500");
    }
  }

  // ---- the neighbours ------------------------------------------------------------------------

  /** The same bytes are the same update, and reach their quorum, as before. */
  @Test
  void identicalProposalsStillReachTheirQuorum() {
    assertWinner(NARROW, 2, NARROW, NARROW);
    assertWinner(WIDE, 2, WIDE, WIDE);
    assertWinner(NARROW, 1, NARROW);
  }

  /** Two values are two updates: neither has a quorum of two with one vote. */
  @Test
  void differentValuesAreStillDifferentUpdates() {
    assertTrue(winner(2, "a10019012c", "a100190130").isEmpty()); // minFeeA 300 and 304
    assertTrue(winner(2, NARROW, "a1011901f4").isEmpty()); // 500 under key 0 and under key 1
    assertTrue(winner(2, NARROW, "a2001901f40500").isEmpty()); // one field and two
    assertTrue(winner(2, "a10ad81e820102", "a10ad81e820103").isEmpty()); // 1/2 and 1/3
    assertTrue(winner(2, "a10e820700", "a10e820701").isEmpty()); // version 7.0 and 7.1
    assertTrue(winner(3, NARROW, WIDE).isEmpty(), "two votes are not a quorum of three");
    // A quorum that two values meet has no winner, as before.
    assertTrue(winner(1, "a10019012c", "a100190130").isEmpty());
  }

  /**
   * What is stored is unchanged: an update is its bytes. Two spellings of one value are two
   * different stored updates, and two states that hold them are two different states: their
   * checkpoints differ.
   */
  @Test
  void anUpdateIsStillStoredAsItsBytes() {
    ParamsUpdate narrow = decode(NARROW);
    ParamsUpdate wide = decode(WIDE);
    assertNotEquals(narrow, wide);
    assertArrayEquals(HEX.parseHex(NARROW), narrow.rawBytes());
    assertArrayEquals(HEX.parseHex(WIDE), wide.rawBytes());

    PreConwayUpdateState empty =
        PreConwayStateFixture.initial(10, Ratio.of(1, 2), 2L, GENESIS_KEYS);
    PreConwayUpdateState heldNarrow =
        PreConwayStateFixture.collect(
            empty, new Update(Map.of(genesisKey(1), narrow), 5L), 10L, 5L, 1000L);
    PreConwayUpdateState heldWide =
        PreConwayStateFixture.collect(
            empty, new Update(Map.of(genesisKey(1), wide), 5L), 10L, 5L, 1000L);
    assertNotEquals(heldNarrow, heldWide);
    assertEquals(wide, heldWide.proposals().get(genesisKey(1)));
  }

  // ---- helpers -------------------------------------------------------------------------------

  /** The pre-Conway fold of the shared genesis fixture, its update quorum lowered to two. */
  private static LedgerAccountingPreConwayState foldWithQuorumOfTwo() {
    LedgerAccountingProvider.EpochSchedule schedule =
        new LedgerAccountingProvider.EpochSchedule(0L, 0L, 86_400L, 86_400L);
    LedgerAccountingProvider.GenesisInputs base =
        LedgerAccountingGenesisSeedCodecTest.providerGenesisInputs(schedule);
    // The premise of the test below is a stability window longer than the epoch: mainnet's k
    // (the shared genesis carries preview's k since HC18).
    String shelley =
        base.shelleyJson()
            .replace("\"securityParam\": 432,", "\"securityParam\": 2160,")
            .replace(
                "\"updateQuorum\": 5,",
                "\"updateQuorum\": 2, \"genDelegs\": "
                    + GenesisKeysFixture.genDelegsJson(
                        PreConwayStateFixture.FIRST_DELEGATE, GENESIS_KEYS)
                    + ",");
    assertNotEquals(base.shelleyJson(), shelley, "the fixture's updateQuorum was replaced");
    return LedgerAccountingGenesisSeed.seed(
            "BYRON",
            base.byronJson(),
            shelley,
            base.alonzoJson(),
            base.conwayJson(),
            LedgerAccountingGenesisSeedCodecTest.providerConfiguration(7),
            new LedgerAccountingPreConwayState.EpochSchedule(0L, 0L, 86_400L, 86_400L))
        .preConway();
  }

  /** The bytes of the first field of the fold's parameter array: {@code minFeeA}. */
  private static byte[] firstField(LedgerAccountingPreConwayState fold) {
    CborReader array = new CborReader(MemorySegment.ofArray(fold.currentArray()));
    array.readArrayHeader();
    return CborSegments.bytes(array.readRawItem());
  }

  private static long minFeeA(LedgerAccountingPreConwayState fold) {
    return new CborReader(MemorySegment.ofArray(firstField(fold))).readUInt();
  }

  /**
   * {@code {18: {0: [166 zeros]}}}: a PlutusV1 cost model. {@code indefiniteList} writes the list
   * with a break; {@code repeatedLanguage} writes a first pair of language 0 whose entries are all
   * one, which the pair of zeros after it replaces.
   */
  private static byte[] costModels(boolean indefiniteList, boolean repeatedLanguage) {
    CborWriter writer = new CborWriter().writeMapHeader(1).writeUInt(18);
    writer.writeMapHeader(repeatedLanguage ? 2 : 1);
    if (repeatedLanguage) {
      writer.writeUInt(0).writeArrayHeader(166);
      for (int i = 0; i < 166; i++) {
        writer.writeUInt(1);
      }
    }
    writer.writeUInt(0);
    if (indefiniteList) {
      writer.writeEncoded(new byte[] {(byte) 0x9f});
    } else {
      writer.writeArrayHeader(166);
    }
    for (int i = 0; i < 166; i++) {
      writer.writeUInt(0);
    }
    if (indefiniteList) {
      writer.writeEncoded(new byte[] {(byte) 0xff});
    }
    return writer.toByteArray();
  }
}
