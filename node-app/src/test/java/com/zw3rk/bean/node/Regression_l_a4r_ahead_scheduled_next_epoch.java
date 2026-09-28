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
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.ledger.conway.ProtocolParams;
import com.zw3rk.bean.ledger.conway.SnapshotLoader;
import java.util.HashMap;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;

/**
 * Regression (L-A4r-AHEAD, residual of L-A4r): a candidate fork block in an epoch the live tip has
 * not entered yet was armed with the latest KNOWN protocol major and parameters, because bean
 * learned an enactment only when its own tip crossed the boundary. A candidate that crosses a
 * hard-fork boundary ahead of the live tip was judged under the OLD major, so a block valid only
 * under the new rules (a new builtin, a new cost model) failed and a canonical fork was refused.
 *
 * <p>Upstream fixes that enactment one epoch early: the pulser started at the boundary into E
 * decides what the boundary into E+1 enacts, and {@code futurePParams} carries the result ({@code
 * Conway/Rules/Epoch.hs}: {@code cgsCurPParamsL .~ nextEpochPParams govState0}). Both branches of a
 * fork that crosses E+1 share that state, so it is known before crossing. The fix schedules it in
 * {@link BlockValidator}'s per-epoch history without touching the live validator.
 */
final class Regression_l_a4r_ahead_scheduled_next_epoch {

  private static final int OLD_MAJOR = 10;
  private static final int NEW_MAJOR = 11;
  private static final long TIP_EPOCH = 1_233;
  private static final long HARD_FORK_EPOCH = TIP_EPOCH + 1;
  private static final ProtocolParams OLD_PARAMS = new ProtocolParams(44, 155_381);
  private static final ProtocolParams NEW_PARAMS = new ProtocolParams(45, 155_381);

  /** A live validator whose tip is in TIP_EPOCH, under OLD_MAJOR, with E+1 already decided. */
  private static BlockValidator liveBeforeTheHardFork(AtomicInteger liveMajor) {
    BlockValidator v = new BlockValidator(new HashMap<>(), OLD_PARAMS, -1, true);
    v.setEnactedProtocolMajor(liveMajor::get);
    v.scheduleProtocolParams(HARD_FORK_EPOCH, NEW_PARAMS, NEW_MAJOR);
    return v;
  }

  /** (−) A candidate block past the boundary the tip has not crossed gets the new major. */
  @Test
  void aCandidateBlockAheadOfTheTipGetsTheScheduledMajorAndParameters() {
    BlockValidator v = liveBeforeTheHardFork(new AtomicInteger(OLD_MAJOR));

    BlockValidator fork =
        v.forkForEpoch(HARD_FORK_EPOCH, new HashMap<>(), null, null, null).orElseThrow();

    assertEquals(NEW_MAJOR, fork.enactedProtocolMajorOrDefault());
    assertEquals(NEW_PARAMS, v.protocolParamsForEpoch(HARD_FORK_EPOCH).orElseThrow());
  }

  /** (+) The tip's own epoch and the live validator are untouched by the schedule. */
  @Test
  void theTipEpochAndTheLiveValidatorKeepTheOldMajorAndParameters() {
    BlockValidator v = liveBeforeTheHardFork(new AtomicInteger(OLD_MAJOR));

    assertEquals(
        OLD_MAJOR,
        v.forkForEpoch(TIP_EPOCH, new HashMap<>(), null, null, null)
            .orElseThrow()
            .enactedProtocolMajorOrDefault());
    assertEquals(OLD_PARAMS, v.protocolParamsForEpoch(TIP_EPOCH).orElseThrow());
    assertEquals(OLD_MAJOR, v.enactedProtocolMajorOrDefault());
    assertEquals(OLD_PARAMS, v.protocolParams());
  }

  /** (+) Once the live tip records its own enactment at the boundary, the record wins. */
  @Test
  void aRecordedEnactmentReplacesTheSchedule() {
    AtomicInteger liveMajor = new AtomicInteger(OLD_MAJOR);
    BlockValidator v = liveBeforeTheHardFork(liveMajor);
    ProtocolParams recorded = new ProtocolParams(46, 155_381);

    v.refreshProtocolParams(HARD_FORK_EPOCH, recorded, NEW_MAJOR);
    liveMajor.set(NEW_MAJOR);

    assertEquals(recorded, v.protocolParamsForEpoch(HARD_FORK_EPOCH).orElseThrow());
    assertEquals(
        OLD_MAJOR,
        v.forkForEpoch(TIP_EPOCH, new HashMap<>(), null, null, null)
            .orElseThrow()
            .enactedProtocolMajorOrDefault());
  }

  /** (+) A schedule for an epoch the recorded history already covers is ignored. */
  @Test
  void aScheduleBehindTheRecordedHistoryIsIgnored() {
    BlockValidator v = new BlockValidator(new HashMap<>(), OLD_PARAMS, -1, true);
    v.setEnactedProtocolMajor(() -> OLD_MAJOR);
    v.refreshProtocolParams(HARD_FORK_EPOCH, OLD_PARAMS, OLD_MAJOR);

    v.scheduleProtocolParams(HARD_FORK_EPOCH, NEW_PARAMS, NEW_MAJOR);

    assertEquals(OLD_PARAMS, v.protocolParamsForEpoch(HARD_FORK_EPOCH).orElseThrow());
    assertEquals(
        OLD_MAJOR,
        v.forkForEpoch(HARD_FORK_EPOCH, new HashMap<>(), null, null, null)
            .orElseThrow()
            .enactedProtocolMajorOrDefault());
  }

  /**
   * (+) Without a wired live major source the whole path costs at the compiled-in default; a
   * scheduled major must not mix a real major into it.
   */
  @Test
  void withoutALiveMajorSourceTheScheduledMajorIsNotUsed() {
    BlockValidator v = new BlockValidator(new HashMap<>(), OLD_PARAMS, -1, true);
    v.scheduleProtocolParams(HARD_FORK_EPOCH, NEW_PARAMS, NEW_MAJOR);

    assertEquals(
        v.enactedProtocolMajorOrDefault(),
        v.forkForEpoch(HARD_FORK_EPOCH, new HashMap<>(), null, null, null)
            .orElseThrow()
            .enactedProtocolMajorOrDefault());
  }

  // --- The boot wiring: the snapshot's futurePParams (ConwayGovState idx 5) ---

  /** (−) A definite update to a new major in the snapshot reaches the candidate past the tip. */
  @Test
  void aDefiniteSnapshotUpdateSchedulesTheNextEpoch() {
    byte[] next = pparams(NEW_MAJOR, 45);
    BlockValidator v = bootedFromSnapshot();

    assertTrue(GovernanceBoot.scheduleSnapshotNextEpoch(v, snapshot(definite(next)), TIP_EPOCH));

    assertEquals(
        NEW_MAJOR,
        v.forkForEpoch(HARD_FORK_EPOCH, new HashMap<>(), null, null, null)
            .orElseThrow()
            .enactedProtocolMajorOrDefault());
    assertEquals(
        SnapshotLoader.protocolParamsFromArray(next),
        v.protocolParamsForEpoch(HARD_FORK_EPOCH).orElseThrow());
    assertEquals(OLD_MAJOR, v.enactedProtocolMajorOrDefault());
  }

  /** (−) A potential update carries the pulser's forced result, and is scheduled the same way. */
  @Test
  void aPotentialSnapshotUpdateSchedulesTheNextEpoch() {
    BlockValidator v = bootedFromSnapshot();

    assertTrue(
        GovernanceBoot.scheduleSnapshotNextEpoch(
            v, snapshot(potential(pparams(NEW_MAJOR, 45))), TIP_EPOCH));

    assertEquals(
        NEW_MAJOR,
        v.forkForEpoch(HARD_FORK_EPOCH, new HashMap<>(), null, null, null)
            .orElseThrow()
            .enactedProtocolMajorOrDefault());
  }

  /** (+) No update, an empty potential, an unchanged array or a bad field schedule nothing. */
  @Test
  void nothingIsScheduledWithoutADecidedChange() {
    byte[] noUpdate = new CborWriter().writeArrayHeader(1).writeUInt(0).toByteArray();
    byte[] emptyPotential =
        new CborWriter().writeArrayHeader(2).writeUInt(2).writeArrayHeader(0).toByteArray();
    byte[] badTag = new CborWriter().writeArrayHeader(1).writeUInt(7).toByteArray();
    byte[][] futures = {noUpdate, emptyPotential, definite(CURRENT), potential(CURRENT), badTag};
    for (byte[] future : futures) {
      BlockValidator v = bootedFromSnapshot();

      assertFalse(GovernanceBoot.scheduleSnapshotNextEpoch(v, snapshot(future), TIP_EPOCH));
      assertEquals(
          OLD_MAJOR,
          v.forkForEpoch(HARD_FORK_EPOCH, new HashMap<>(), null, null, null)
              .orElseThrow()
              .enactedProtocolMajorOrDefault());
    }
  }

  private static final byte[] CURRENT = pparams(OLD_MAJOR, 44);

  private static BlockValidator bootedFromSnapshot() {
    BlockValidator v =
        new BlockValidator(
            new HashMap<>(), SnapshotLoader.protocolParamsFromArray(CURRENT), -1, true);
    v.setEnactedProtocolMajor(() -> OLD_MAJOR);
    return v;
  }

  private static byte[] definite(byte[] pp) {
    return new CborWriter().writeArrayHeader(2).writeUInt(1).writeEncoded(pp).toByteArray();
  }

  private static byte[] potential(byte[] pp) {
    return new CborWriter()
        .writeArrayHeader(2)
        .writeUInt(2)
        .writeArrayHeader(1)
        .writeEncoded(pp)
        .toByteArray();
  }

  /** A snapshot state whose ConwayGovState carries CURRENT at idx 3 and {@code future} at idx 5. */
  private static byte[] snapshot(byte[] future) {
    return new CborWriter()
        .writeArrayHeader(2)
        .writeUInt(1)
        .writeArrayHeader(1) // inner = [ledgerState]
        .writeArrayHeader(1) // telescope = [conwayCurrentEra]
        .writeArrayHeader(2) // current era = [bound, versioned]
        .writeArrayHeader(3)
        .writeUInt(0)
        .writeUInt(0)
        .writeUInt(0) // bound
        .writeArrayHeader(2)
        .writeUInt(2) // versioned = [2, shelleyLedgerState]
        .writeArrayHeader(2)
        .writeUInt(0) // shelleyLedgerState = [tip, NewEpochState]
        .writeArrayHeader(4)
        .writeUInt(0)
        .writeUInt(0)
        .writeUInt(0) // NewEpochState[0..2]; [3] = EpochState
        .writeArrayHeader(2)
        .writeUInt(0) // EpochState = [accountState, LedgerState]
        .writeArrayHeader(2)
        .writeUInt(0) // LedgerState = [certState, UTxOState]
        .writeArrayHeader(4)
        .writeMapHeader(0)
        .writeUInt(0)
        .writeUInt(0) // UTxOState[0..2]; [3] = ConwayGovState
        .writeArrayHeader(7)
        .writeUInt(0) // proposals
        .writeUInt(0) // committee
        .writeUInt(0) // constitution
        .writeEncoded(CURRENT) // curPParams
        .writeUInt(0) // prevPParams
        .writeEncoded(future) // futurePParams
        .writeUInt(0) // drepPulsingState
        .toByteArray();
  }

  /**
   * A short PParams array through idx 14 (coinsPerUTxOByte): idx 0 = minFeeA, idx 12 = [major, 0].
   * {@link SnapshotLoader#protocolParamsFromArray} leaves every later field at its default.
   */
  private static byte[] pparams(int major, long minFeeA) {
    CborWriter w = new CborWriter().writeArrayHeader(15);
    for (int i = 0; i < 15; i++) {
      if (i == 0) {
        w.writeUInt(minFeeA);
      } else if (i == 12) {
        w.writeArrayHeader(2).writeUInt(major).writeUInt(0);
      } else {
        w.writeUInt(i);
      }
    }
    return w.toByteArray();
  }
}
