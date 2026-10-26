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

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.consensus.runtime.EpochSchedule;
import com.zw3rk.bean.consensus.runtime.GovernanceTracker;
import com.zw3rk.bean.consensus.runtime.LedgerStateTracker;
import com.zw3rk.bean.ledger.conway.DRepStakeDistribution;
import com.zw3rk.bean.ledger.conway.GenesisPParams;
import com.zw3rk.bean.ledger.conway.GovState;
import com.zw3rk.bean.ledger.conway.Governance.GovAction;
import com.zw3rk.bean.ledger.conway.Governance.GovActionId;
import com.zw3rk.bean.ledger.conway.Governance.ProposalProcedure;
import com.zw3rk.bean.ledger.conway.Governance.ProtocolVersion;
import com.zw3rk.bean.ledger.conway.GovernanceEnactment;
import com.zw3rk.bean.ledger.conway.GovernanceEnactment.CommitteeState;
import com.zw3rk.bean.ledger.conway.GovernanceEnactment.Inputs;
import com.zw3rk.bean.ledger.conway.LedgerPoint;
import com.zw3rk.bean.ledger.conway.Mempool;
import com.zw3rk.bean.ledger.conway.ProtocolParams;
import com.zw3rk.bean.ledger.conway.RatifyLoop;
import com.zw3rk.bean.ledger.conway.RatifyRules.GovRelation;
import com.zw3rk.bean.ledger.conway.Ratio;
import com.zw3rk.bean.ledger.conway.SnapshotLoader;
import com.zw3rk.bean.ledger.conway.VoteDelegationState;
import com.zw3rk.bean.node.localclient.SnapshotNodeQueryState;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * B1 T9: the epoch the RATIFY monitor's enact consumer reports. The shadow keys the protocol
 * version it learns from the monitor ({@link RatifyMonitor#setEnactedVersionSink}) on that epoch,
 * so it is pinned here by a boundary: a hard fork enacted at the boundary INTO epoch {@code E + 1}
 * is reported with {@code E + 1}, the ENTERING epoch, the epoch {@code enactedIdsForEpoch} and the
 * updates sink use. It is not in force during {@code E}, and a rollback to {@code E} drops it.
 *
 * <p>Fixture: {@code Regression_ws76_served_major_follows_ratify}'s (one HardForkInitiation 10 to
 * 11, every threshold zero, a healthy committee; the first monitored boundary {@code E} takes the
 * snapshot's own outcome).
 */
final class Regression_b1_enact_epoch_is_the_entering_epoch {

  private static final EpochSchedule EPOCHS = new EpochSchedule(100, 0, 0, 100);
  private static final long BOOTSTRAP = 4;
  private static final long E = BOOTSTRAP + 1;

  private static List<byte[]> base() {
    List<byte[]> e = new ArrayList<>();
    for (int i = 0; i < GenesisPParams.WIDTH; i++) {
      e.add(new CborWriter().writeUInt(i).toByteArray());
    }
    e.set(12, new CborWriter().writeArrayHeader(2).writeUInt(10).writeUInt(0).toByteArray());
    return e;
  }

  private static byte[] version(byte[] array) {
    return GenesisPParams.slots(array).get(12);
  }

  private static byte[] pair(long major) {
    return new CborWriter().writeArrayHeader(2).writeUInt(major).writeUInt(0).toByteArray();
  }

  private record Rig(RatifyMonitor monitor, GenesisParamState state, List<String> reported) {}

  private static Rig rig(Path dir) throws IOException {
    Path stateFile = dir.resolve("state");
    SnapshotBootFixture.writeState(stateFile);
    SnapshotNodeQueryState served = new SnapshotNodeQueryState(Files.readAllBytes(stateFile), null);
    served.enact(pparams(10));
    ProtocolParams params = SnapshotLoader.protocolParamsFromArray(pparams(10));
    BlockValidator blocks = new BlockValidator(new HashMap<>(), params, 0, true);
    blocks.setEpochOfSlot(EPOCHS::epochOf);
    Mempool mempool = new Mempool(new HashMap<>(), params, 0, 1 << 20);
    mempool.setProtocolMajor(10);
    GovernanceTracker governance =
        new GovernanceTracker(
            GovState.seeded(
                Map.of(proposalId(), new ProposalProcedure(0, new byte[0], hardFork())), Map.of()),
            VoteDelegationState.EMPTY);
    GovernanceBoot.RatifySeed seed =
        new GovernanceBoot.RatifySeed(
            EPOCHS,
            BOOTSTRAP,
            GovRelation.ROOT,
            served::protocolParametersCbor,
            bestEffortInputs(),
            pp -> {},
            "snapshot",
            (g, o) -> {});
    RatifyMonitor monitor =
        GovernanceBoot.buildRatifyMonitor(
            seed, governance, new LedgerStateTracker(), served, blocks, mempool);
    GenesisParamState state = new GenesisParamState(base());
    List<String> reported = new ArrayList<>();
    monitor.setEnactedVersionSink(
        (epoch, v) -> {
          reported.add(epoch + ":" + v.major() + "." + v.minor());
          state.enactVersion(epoch, v.major(), v.minor());
        });
    monitor.setRolledBackToEpochSink(state::discardAfter);
    monitor.seedSnapshotOutcome(
        E, new RatifyLoop.Outcome(pparams(10), GovRelation.ROOT, List.of(), List.of()));
    monitor.applyBlock(point(E), new byte[0]);
    return new Rig(monitor, state, reported);
  }

  @Test
  void aHardForkIsReportedWithTheEnteringEpochAndRolledBackWithIt(@TempDir Path dir)
      throws IOException {
    Rig r = rig(dir);
    // The first monitored boundary took the snapshot's outcome: version 10 reported for E.
    assertEquals(List.of(E + ":10.0"), r.reported());
    assertArrayEquals(pair(10), version(r.state().servedArrayFor(E + 5)));

    r.monitor().applyBlock(point(E + 1), new byte[0]);

    assertEquals(List.of(E + ":10.0", (E + 1) + ":11.0"), r.reported());
    assertArrayEquals(pair(10), version(r.state().servedArrayFor(E)), "not in force during E");
    assertArrayEquals(pair(11), version(r.state().servedArrayFor(E + 1)), "in force from E + 1");

    r.monitor().rollbackTo(new LedgerPoint(slot(E) + 1, new byte[32]));

    assertArrayEquals(pair(10), version(r.state().servedArrayFor(E + 1)), "the rollback drops it");
  }

  // ---- fixture (as Regression_ws76_served_major_follows_ratify)

  private static GovAction hardFork() {
    return new GovAction.HardForkInitiation(Optional.empty(), new ProtocolVersion(11, 0));
  }

  private static java.util.function.LongFunction<Inputs> bestEffortInputs() {
    return epoch ->
        new Inputs(
            new DRepStakeDistribution(Map.of()),
            cred -> false,
            List.of(),
            0L,
            new CommitteeState(List.of(), Ratio.ZERO, false, true),
            id -> 1_000_000L,
            GovernanceEnactment.UNBOUNDED_TREASURY);
  }

  private static GovActionId proposalId() {
    byte[] tx = new byte[32];
    tx[0] = 7;
    return new GovActionId(tx, 0);
  }

  private static long slot(long epoch) {
    return EPOCHS.shelleyFirstSlot()
        + (epoch - EPOCHS.shelleyFirstEpoch()) * EPOCHS.shelleyEpochLength();
  }

  private static LedgerPoint point(long epoch) {
    return new LedgerPoint(slot(epoch), new byte[32]);
  }

  private static byte[] pparams(int major) {
    CborWriter w = new CborWriter().writeArrayHeader(31);
    for (int i = 0; i <= 8; i++) {
      w.writeUInt(0);
    }
    zeroRational(w);
    zeroRational(w);
    zeroRational(w);
    w.writeArrayHeader(2).writeUInt(major).writeUInt(0);
    w.writeUInt(0);
    w.writeUInt(0);
    w.writeMapHeader(0);
    w.writeArrayHeader(2);
    zeroRational(w);
    zeroRational(w);
    w.writeArrayHeader(2).writeUInt(0).writeUInt(0);
    w.writeArrayHeader(2).writeUInt(0).writeUInt(0);
    w.writeUInt(0);
    w.writeUInt(0);
    w.writeUInt(0);
    zeroThresholds(w, 5);
    zeroThresholds(w, 10);
    w.writeUInt(0);
    w.writeUInt(0);
    w.writeUInt(0);
    w.writeUInt(200);
    w.writeUInt(0);
    w.writeUInt(0);
    zeroRational(w);
    return w.toByteArray();
  }

  private static void zeroThresholds(CborWriter w, int n) {
    w.writeArrayHeader(n);
    for (int i = 0; i < n; i++) {
      zeroRational(w);
    }
  }

  private static void zeroRational(CborWriter w) {
    w.writeTag(30).writeArrayHeader(2).writeUInt(0).writeUInt(1);
  }
}
