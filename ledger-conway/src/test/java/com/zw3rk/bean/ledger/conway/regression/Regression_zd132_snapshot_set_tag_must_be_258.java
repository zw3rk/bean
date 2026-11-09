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

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.ledger.conway.RewardUpdate;
import com.zw3rk.bean.ledger.conway.SnapshotGovStateLoader;
import com.zw3rk.bean.ledger.conway.SnapshotLoader;
import java.util.Arrays;
import org.junit.jupiter.api.Test;

/**
 * ZD132 (the T107 class): a Conway {@code set<..>} carries no tag or the set tag 258; a different
 * tag is a decode error upstream ({@code decodeSetTag}/{@code allowTag}; see {@code
 * ConwayCbor.requireSetTag258}). The snapshot loaders' set readers consumed and discarded any
 * major-type-6 tag.
 */
final class Regression_zd132_snapshot_set_tag_must_be_258 {

  /** A ConwayGovState whose pulser snapshot holds an empty proposals set under {@code setTag}. */
  private static byte[] govStateWithPulserSet(long setTag) {
    CborWriter w = new CborWriter().writeArrayHeader(7);
    for (int i = 0; i <= 5; i++) {
      w.writeUInt(0); // proposals, committee, constitution, cur/prev/future pparams
    }
    w.writeArrayHeader(2); // dRepPulsingState = [PulsingSnapshot, RatifyState]
    w.writeArrayHeader(4); // PulsingSnapshot
    if (setTag >= 0) {
      w.writeTag(setTag);
    }
    w.writeArrayHeader(0); // the (empty) psProposals set
    return w.toByteArray();
  }

  @Test
  void aSetTagOtherThan258IsRefusedByTheGovStateReader() {
    for (long tag : new long[] {0, 30, 257, 259, 24}) {
      assertThrows(
          IllegalStateException.class,
          () -> SnapshotGovStateLoader.loadPulserGovActionStatesRaw(govStateWithPulserSet(tag)),
          "tag " + tag);
    }
  }

  @Test
  void tag258OrNoTagIsAcceptedByTheGovStateReader() {
    assertTrue(
        SnapshotGovStateLoader.loadPulserGovActionStatesRaw(govStateWithPulserSet(258)).isEmpty());
    assertTrue(
        SnapshotGovStateLoader.loadPulserGovActionStatesRaw(govStateWithPulserSet(-1)).isEmpty());
  }

  /** A snapshot whose nesRu is complete with one reward credential whose set has {@code setTag}. */
  private static byte[] snapshotWithRewardSet(long setTag) {
    CborWriter w = new CborWriter();
    w.writeArrayHeader(2).writeUInt(1); // [snapshotVersion, [ledgerState, headerState]]
    w.writeArrayHeader(2);
    w.writeArrayHeader(1); // telescope: one arm (the current era)
    w.writeArrayHeader(2).writeUInt(0); // [bound, versionedState]
    w.writeArrayHeader(2).writeUInt(2); // [2, shelleyLedgerState]
    w.writeArrayHeader(2).writeUInt(0); // shelleyLedgerState = [tip, NewEpochState]
    w.writeArrayHeader(5);
    w.writeUInt(0).writeUInt(0).writeUInt(0).writeUInt(0); // nesEL, nesBprev, nesBcur, nesEs
    w.writeArrayHeader(1); // StrictMaybe SJust
    w.writeArrayHeader(2).writeUInt(1); // PulsingRewUpdate: complete
    w.writeArrayHeader(5).writeUInt(0).writeUInt(0); // RewardUpdate: deltaT, deltaR
    w.writeMapHeader(1);
    w.writeArrayHeader(2).writeUInt(0).writeBytes(filled(28, 0x11)); // credential
    if (setTag >= 0) {
      w.writeTag(setTag);
    }
    w.writeArrayHeader(1);
    w.writeArrayHeader(3).writeUInt(0).writeBytes(filled(28, 0x22)).writeUInt(5_000); // reward
    w.writeUInt(0).writeUInt(0); // deltaFees, nonMyopic
    return w.toByteArray();
  }

  @Test
  void aSetTagOtherThan258IsRefusedByTheRewardUpdateReader() {
    for (long tag : new long[] {0, 30, 257, 259}) {
      assertThrows(
          IllegalStateException.class,
          () -> SnapshotLoader.loadRewardUpdate(snapshotWithRewardSet(tag)),
          "tag " + tag);
    }
  }

  @Test
  void tag258OrNoTagIsAcceptedByTheRewardUpdateReader() {
    for (long tag : new long[] {258, -1}) {
      RewardUpdate update =
          SnapshotLoader.loadRewardUpdate(snapshotWithRewardSet(tag));
      assertEquals(1, update.rewardsByCredential().size(), "tag " + tag);
      assertEquals(5_000L, update.rewardsByCredential().values().iterator().next(), "tag " + tag);
    }
  }

  private static byte[] filled(int n, int b) {
    byte[] a = new byte[n];
    Arrays.fill(a, (byte) b);
    return a;
  }
}
