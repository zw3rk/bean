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
package com.zw3rk.bean.node;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.consensus.leios.LeiosParams;
import com.zw3rk.bean.ledger.conway.LeiosPrototype;
import com.zw3rk.bean.ledger.conway.Ratio;
import com.zw3rk.bean.node.genesis.DijkstraGenesis.LeiosGenesisParams;
import com.zw3rk.bean.node.leios.EnactedParamHistory;
import com.zw3rk.bean.node.leios.LeiosParamsSchedule;
import java.math.BigInteger;
import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * PARAM-RESTORE (phase 2): the schedules' {@code seedBase}, {@code restore}, {@code
 * snapshotHistory} and {@code discardAfter}, for the Leios schedule and, as parity, the
 * reference-script cap schedule. The failure rule is the one {@code enact} has always had: a bad
 * base or history throws and leaves the schedule as it was.
 */
final class ParamScheduleRestoreTest {

  private static final Ratio TAU = new Ratio(BigInteger.valueOf(3), BigInteger.valueOf(4));

  /** The dijkstra-genesis values the live node starts from (refs 40000, txs 260000). */
  private static final LeiosGenesisParams GENESIS =
      new LeiosGenesisParams(1_000, 4_000, 40_000, 900, TAU, 40_000, 260_000, 1, 1, 4_000_000);

  private static LeiosGenesisParams snapshotArray(long refs, long txs) {
    return new LeiosGenesisParams(1_000, 4_000, 40_000, 900, TAU, refs, txs, 1, 1, 4_000_000);
  }

  private static LeiosParamsSchedule leios() {
    return new LeiosParamsSchedule(GENESIS, 1_000, 90_112);
  }

  private static byte[] ebLimits(long refs, long txs) {
    return new CborWriter()
        .writeMapHeader(2)
        .writeUInt(45)
        .writeUInt(refs)
        .writeUInt(46)
        .writeUInt(txs)
        .toByteArray();
  }

  /** {@code {40: 0}}: a 0 ms announcement period, which the conversion refuses. */
  private static byte[] zeroPeriod() {
    return new CborWriter().writeMapHeader(1).writeUInt(40).writeUInt(0).toByteArray();
  }

  private static byte[] caps(long perBlock, long perTx) {
    return new CborWriter()
        .writeMapHeader(2)
        .writeUInt(34)
        .writeUInt(perBlock)
        .writeUInt(35)
        .writeUInt(perTx)
        .toByteArray();
  }

  // ----- row 3: a snapshot base ------------------------------------------------------------

  @Test
  void aSnapshotBaseAnswersFromItsEpochAndEnactmentsFoldOntoIt() {
    LeiosParamsSchedule s = leios();
    s.seedBase(24, snapshotArray(308_000, 2_000_000));

    assertEquals(308_000, s.paramsFor(24).sizeEb());
    assertEquals(2_000_000, s.paramsFor(24).sizeEbTx());
    assertEquals(308_000, s.paramsFor(30).sizeEb(), "no later enactment: the base stands");
    assertEquals(308_000, s.paramsFor(5).sizeEb(), "below the base epoch the base answers");

    s.enact(26, List.of(ebLimits(500_000, 3_000_000)));
    assertEquals(500_000, s.paramsFor(26).sizeEb());
    assertEquals(308_000, s.paramsFor(25).sizeEb(), "the enactment is in force from epoch 26");
  }

  @Test
  void anEnactmentAtOrBelowTheBaseEpochIsAlreadyInTheBaseAndNotAppliedAgain() {
    LeiosParamsSchedule s = leios();
    s.seedBase(24, snapshotArray(308_000, 2_000_000));
    s.enact(24, List.of(ebLimits(111_000, 222_000)));
    assertEquals(308_000, s.paramsFor(24).sizeEb());
    s.enact(25, List.of(ebLimits(111_000, 222_000)));
    assertEquals(111_000, s.paramsFor(25).sizeEb());
  }

  @Test
  void aSnapshotBaseThatIsUnchangedFromGenesisIsStillTheBase() {
    LeiosParamsSchedule s = leios();
    s.seedBase(7, snapshotArray(40_000, 260_000));
    assertEquals(40_000, s.paramsFor(7).sizeEb());
    assertTrue(s.describe().contains("snapshot@7"), s.describe());
  }

  @Test
  void aBaseAboveTheW42WireLimitIsRefusedAndTheScheduleKeepsWhatItHad() {
    LeiosParamsSchedule s = new LeiosParamsSchedule(GENESIS, 1_000, 90_112, LeiosPrototype.W42);
    LeiosParams before = s.paramsFor(3);
    assertThrows(RuntimeException.class, () -> s.seedBase(24, snapshotArray(600_001, 260_000)));
    assertEquals(before, s.paramsFor(3));
    assertFalse(s.describe().contains("snapshot@"), s.describe());
    // at the limit it is accepted: the refusal is the value, nothing else
    s.seedBase(24, snapshotArray(600_000, 260_000));
    assertEquals(600_000, s.paramsFor(24).sizeEb());
  }

  // ----- the previous array answers below the base epoch -----------------------------------

  private static LeiosGenesisParams withCommittee(long committee) {
    return new LeiosGenesisParams(
        1_000, 4_000, 40_000, committee, TAU, 308_000, 2_000_000, 1, 1, 4_000_000);
  }

  @Test
  void aPreviousBaseAnswersBelowTheSnapshotEpochSoItsCommitteeIsSeatedFromThePreviousSize() {
    LeiosParamsSchedule s = leios();
    s.seedBase(24, withCommittee(500), withCommittee(900));
    assertEquals(500, s.paramsFor(24).committeeSize());
    assertEquals(900, s.paramsFor(23).committeeSize());
    assertEquals(900, s.paramsFor(3).committeeSize());
    assertEquals(
        900,
        com.zw3rk.bean.node.leios.LeiosProducerService.seatingParamsFor(s::paramsFor, 24)
            .committeeSize());
    s.enact(26, List.of(ebLimits(500_000, 3_000_000)));
    assertEquals(900, s.paramsFor(23).committeeSize(), "an enactment does not move the past");
    assertEquals(500, s.paramsFor(25).committeeSize());
    assertFalse(s.describe().contains("no previous array"), s.describe());
  }

  @Test
  void withoutAPreviousBaseTheCurrentOneAnswersBelow() {
    LeiosParamsSchedule s = leios();
    s.seedBase(24, withCommittee(500));
    assertEquals(500, s.paramsFor(23).committeeSize());
    assertTrue(s.describe().contains("no previous array"), s.describe());
  }

  @Test
  void aPreviousBaseAboveTheW42LimitRefusesTheSeedAndKeepsTheSchedule() {
    LeiosParamsSchedule s = new LeiosParamsSchedule(GENESIS, 1_000, 90_112, LeiosPrototype.W42);
    LeiosGenesisParams tooBig =
        new LeiosGenesisParams(1_000, 4_000, 40_000, 900, TAU, 600_001, 1, 1, 1, 1);
    assertThrows(RuntimeException.class, () -> s.seedBase(24, withCommittee(500), tooBig));
    assertEquals(900, s.paramsFor(23).committeeSize(), "the genesis schedule is untouched");
  }

  // ----- row 4: restore from a checkpoint's history ---------------------------------------

  @Test
  void aRestoredScheduleEqualsTheOneThatEnacted() {
    LeiosParamsSchedule live = leios();
    live.enact(24, List.of(ebLimits(308_000, 2_000_000)));
    live.enact(31, List.of(ebLimits(400_000, 2_500_000)));

    LeiosParamsSchedule restored = leios();
    restored.restore(live.snapshotHistory(40));

    assertEquals(live.describe(), restored.describe());
    assertEquals(live.changeEpochs(), restored.changeEpochs());
    assertEquals(308_000, restored.paramsFor(24).sizeEb());
    assertEquals(400_000, restored.paramsFor(31).sizeEb());
    assertEquals(40_000, restored.paramsFor(23).sizeEb());
  }

  @Test
  void theHistoryForACheckpointHoldsOnlyEntriesAtOrBelowTheSettledEpoch() {
    LeiosParamsSchedule live = leios();
    live.enact(24, List.of(ebLimits(308_000, 2_000_000)));
    live.enact(31, List.of(ebLimits(400_000, 2_500_000)));

    assertEquals(List.of(24L), List.copyOf(live.snapshotHistory(30).entries().keySet()));
    assertEquals(List.of(24L, 31L), List.copyOf(live.snapshotHistory(31).entries().keySet()));
    assertTrue(live.snapshotHistory(23).isEmpty());
    LeiosParamsSchedule restored = leios();
    restored.restore(live.snapshotHistory(30));
    assertEquals(308_000, restored.paramsFor(40).sizeEb(), "epoch 31 was not settled: not kept");
  }

  @Test
  void aRestoreOntoASnapshotBaseFoldsTheHistoryOntoIt() {
    LeiosParamsSchedule live = leios();
    live.seedBase(10, snapshotArray(100_000, 300_000));
    live.enact(24, List.of(ebLimits(308_000, 2_000_000)));

    LeiosParamsSchedule restored = leios();
    restored.seedBase(10, snapshotArray(100_000, 300_000));
    restored.restore(live.snapshotHistory(30));
    assertEquals(live.describe(), restored.describe());
    assertEquals(100_000, restored.paramsFor(20).sizeEb());
    assertEquals(308_000, restored.paramsFor(24).sizeEb());
  }

  /** W43 nit (1): a sidecar origin ahead of the base is refused; one at or below is adopted. */
  @Test
  void aSidecarOriginAheadOfTheBaseIsRefusedAndAnEqualOneAdopted() {
    EnactedParamHistory h = EnactedParamHistory.EMPTY.plus(8, List.of(ebLimits(100_000, 300_000)));
    LeiosParamsSchedule.Origin ahead =
        new LeiosParamsSchedule.Origin(20, snapshotArray(100_000, 300_000), 100_000, 300_000);
    LeiosParamsSchedule s = leios();
    String before = s.describe();
    assertThrows(
        IllegalStateException.class,
        () -> s.seedBase(10, snapshotArray(100_000, 300_000), null, h, ahead));
    assertEquals(before, s.describe(), "refused: the schedule is as it was");
    assertEquals(-1, s.origin().epoch());

    LeiosParamsSchedule.Origin ok = new LeiosParamsSchedule.Origin(5, GENESIS, 40_000, 260_000);
    s.seedBase(10, snapshotArray(100_000, 300_000), null, h, ok);
    assertEquals(5, s.origin().epoch(), "an origin at or before the base is adopted");
  }

  /** W43 nit (1): the raw-45/46 equality runs on a seed with a history, under the ceiling. */
  @Test
  void aSidecarWhoseHistoryDoesNotExplainTheBaseIsRefused() {
    EnactedParamHistory h = EnactedParamHistory.EMPTY.plus(8, List.of(ebLimits(100_000, 300_000)));
    LeiosParamsSchedule.Origin o = new LeiosParamsSchedule.Origin(5, GENESIS, 40_000, 260_000);
    LeiosParamsSchedule s = leios();
    assertThrows(
        IllegalStateException.class,
        () -> s.seedBase(10, snapshotArray(50_000, 300_000), null, h, o));
    assertEquals(-1, s.origin().epoch());
  }

  @Test
  void aHistoryThatDoesNotConvertOrDecodeIsRefusedAndTheScheduleKeepsWhatItHad() {
    LeiosParamsSchedule s = leios();
    s.enact(24, List.of(ebLimits(308_000, 2_000_000)));
    String before = s.describe();

    EnactedParamHistory zero = EnactedParamHistory.EMPTY.plus(26, List.of(zeroPeriod()));
    assertThrows(RuntimeException.class, () -> s.restore(zero));
    assertEquals(before, s.describe());

    EnactedParamHistory garbage =
        EnactedParamHistory.EMPTY.plus(26, List.of(new byte[] {(byte) 0xFF}));
    assertThrows(RuntimeException.class, () -> s.restore(garbage));
    assertEquals(before, s.describe());
    assertEquals(308_000, s.paramsFor(30).sizeEb());
  }

  // ----- rows 6 and 7: rollback and re-crossing --------------------------------------------

  @Test
  void aRollbackAcrossTheBoundaryDropsItsEntryAndARecrossingEnactsAgain() {
    LeiosParamsSchedule s = leios();
    s.enact(24, List.of(ebLimits(308_000, 2_000_000)));

    s.discardAfter(23);
    assertEquals(40_000, s.paramsFor(24).sizeEb(), "the undone boundary is no longer in force");
    assertTrue(s.changeEpochs().isEmpty());

    s.enact(24, List.of(ebLimits(250_000, 1_000_000)));
    assertEquals(250_000, s.paramsFor(24).sizeEb(), "the new fork's list replaces the old");
  }

  @Test
  void aRollbackWithinOrAfterTheEntryKeepsIt() {
    LeiosParamsSchedule s = leios();
    s.enact(24, List.of(ebLimits(308_000, 2_000_000)));
    String before = s.describe();
    s.discardAfter(24);
    s.discardAfter(99);
    assertEquals(before, s.describe());
  }

  @Test
  void aRollbackKeepsTheEarlierEntriesAndDropsOnlyTheLaterOnes() {
    LeiosParamsSchedule s = leios();
    s.enact(24, List.of(ebLimits(308_000, 2_000_000)));
    s.enact(31, List.of(ebLimits(400_000, 2_500_000)));
    s.discardAfter(30);
    assertEquals(List.of(24L), s.changeEpochs());
    assertEquals(308_000, s.paramsFor(40).sizeEb());
  }

  @Test
  void recrossingWithTheSameListIsANoOpAndEnactingTwiceIsIdempotent() {
    LeiosParamsSchedule s = leios();
    s.enact(24, List.of(ebLimits(308_000, 2_000_000)));
    String once = s.describe();
    s.enact(24, List.of(ebLimits(308_000, 2_000_000)));
    assertEquals(once, s.describe());

    s.discardAfter(23);
    s.enact(24, List.of(ebLimits(308_000, 2_000_000)));
    assertEquals(once, s.describe(), "rollback then the same list again: the same schedule");

    s.enact(24, List.of());
    assertTrue(s.changeEpochs().isEmpty(), "a re-crossing that enacts nothing clears the epoch");
    assertNotEquals(once, s.describe());
  }

  // ----- row 9: the reference-script cap schedule, the same rules --------------------------

  private static RefScriptCapSchedule capSchedule() {
    return new RefScriptCapSchedule(1_048_576, 204_800);
  }

  @Test
  void theCapScheduleSeedsFromASnapshotBaseAndFoldsOntoIt() {
    RefScriptCapSchedule s = capSchedule();
    s.seedBase(24, new RefScriptCapSchedule.Caps(2_000_000, 300_000));
    assertTrue(s.describe().contains("snapshot@24: perBlock=2000000,perTx=300000"), s.describe());
    s.enact(26, List.of(caps(3_000_000, 400_000)));
    assertEquals(List.of(26L), s.changeEpochs());
    assertTrue(s.describe().contains("26: perBlock=3000000,perTx=400000"), s.describe());
    s.enact(24, List.of(caps(9, 9)));
    assertEquals(List.of(26L), s.changeEpochs(), "at or below the base epoch: already in it");
  }

  @Test
  void theCapScheduleRefusesACapOutsideWord32AndKeepsWhatItHad() {
    RefScriptCapSchedule s = capSchedule();
    String before = s.describe();
    assertThrows(
        IllegalArgumentException.class,
        () -> s.seedBase(24, new RefScriptCapSchedule.Caps(0x1_0000_0000L, 1)));
    assertThrows(
        IllegalArgumentException.class, () -> s.seedBase(24, new RefScriptCapSchedule.Caps(1, -2)));
    assertEquals(before, s.describe());
  }

  @Test
  void aRestoredCapScheduleEqualsTheOneThatEnactedAndKeepsOnlySettledEntries() {
    RefScriptCapSchedule live = capSchedule();
    live.enact(24, List.of(caps(3_000_000, 400_000)));
    live.enact(31, List.of(caps(4_000_000, 500_000)));

    RefScriptCapSchedule restored = capSchedule();
    restored.restore(live.snapshotHistory(40));
    assertEquals(live.describe(), restored.describe());

    RefScriptCapSchedule settled = capSchedule();
    settled.restore(live.snapshotHistory(30));
    assertEquals(List.of(24L), settled.changeEpochs());
  }

  @Test
  void aBadCapUpdateIsRefusedByEnactAndRestoreAndLeavesTheScheduleAlone() {
    RefScriptCapSchedule s = capSchedule();
    s.enact(24, List.of(caps(3_000_000, 400_000)));
    String before = s.describe();
    byte[] garbage = {(byte) 0xFF};
    assertThrows(RuntimeException.class, () -> s.enact(26, List.of(garbage)));
    assertEquals(before, s.describe(), "enact is atomic now: the bad list was not stored");
    assertThrows(
        RuntimeException.class,
        () -> s.restore(EnactedParamHistory.EMPTY.plus(26, List.of(garbage))));
    assertEquals(before, s.describe());
    s.enact(27, List.of(caps(5_000_000, 600_000)));
    assertEquals(List.of(24L, 27L), s.changeEpochs(), "a later good enactment still works");
  }

  @Test
  void theCapScheduleRollsBackAndRecrossesLikeTheLeiosOne() {
    RefScriptCapSchedule s = capSchedule();
    s.enact(24, List.of(caps(3_000_000, 400_000)));
    s.discardAfter(23);
    assertTrue(s.changeEpochs().isEmpty());
    s.enact(24, List.of(caps(3_000_000, 400_000)));
    String again = s.describe();
    s.enact(24, List.of(caps(3_000_000, 400_000)));
    assertEquals(again, s.describe());
  }
}
