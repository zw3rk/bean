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
package com.zw3rk.bean.diagnostics.checkpoint;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.consensus.runtime.BlockSink;
import com.zw3rk.bean.consensus.runtime.CompositeBlockSink;
import com.zw3rk.bean.consensus.runtime.EpochSchedule;
import com.zw3rk.bean.consensus.runtime.GovernanceTracker;
import com.zw3rk.bean.consensus.runtime.LedgerStateTracker;
import com.zw3rk.bean.diagnostics.checkpoint.CheckpointVerifyingBlockSink.Verdict;
import com.zw3rk.bean.diagnostics.checkpoint.LedgerCheckpointResume.Validated;
import com.zw3rk.bean.ledger.conway.Governance;
import com.zw3rk.bean.ledger.conway.LedgerPoint;
import com.zw3rk.bean.ledger.conway.LedgerState;
import com.zw3rk.bean.ledger.conway.LedgerStateCheckpointCodec;
import com.zw3rk.bean.ledger.conway.StakeSnapshot;
import com.zw3rk.bean.ledger.conway.governance.GovStateCheckpointCodec;
import com.zw3rk.bean.network.protocols.Point;
import com.zw3rk.bean.network.protocols.blockfetch.BlockView;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/**
 * T148: the verifying sink must fold the stashed snapshot pulser into the fresh governance bytes
 * ({@code GovStateCheckpointCodec.encode} 4-arg form). With a pulser in progress the 2-arg form
 * writes the no-pulser shape, so a checkpoint written from live pulser state would never match —
 * the sink must compare pulser-inclusive bytes on both sides.
 */
final class Regression_t148_verify_includes_snapshot_pulser {

  @Test
  void pulserInProgressMatchesWhenBothSidesCarryIt() {
    byte[] poolId = fill(28, 0xAA);
    List<Blk> chain = chain(poolId);
    Blk mid = chain.get(1); // slot 102 — a real block the fold applies

    // Slots 101-104 stay in preview epoch 0, so a pulser seeded for epoch 0 stays current.
    Governance.GovActionId action = new Governance.GovActionId(fill(32, 0xE1), 0);
    Map<Governance.GovActionId, byte[]> raw = Map.of(action, fill(16, 0xE2));

    // A control fold of the head [b0,b1], pulser-seeded exactly like the live fold below.
    LedgerStateTracker ctrlSigma = seededTracker();
    GovernanceTracker ctrlGov = new GovernanceTracker();
    ctrlGov.seedSnapshotPulser(0L, raw);
    BlockSink ctrl = new CompositeBlockSink(List.of(ctrlSigma, ctrlGov));
    ctrl.applyBlock(point(chain.get(0)), chain.get(0).raw);
    ctrl.applyBlock(point(mid), mid.raw);
    byte[] pulserGov =
        GovStateCheckpointCodec.encode(
            ctrlGov.govState(),
            ctrlGov.delegationState(),
            ctrlGov.snapshotPulserEpoch(),
            ctrlGov.snapshotPulserRaw());
    assertNotEquals(
        GovStateCheckpointCodec.encode(ctrlGov.govState(), ctrlGov.delegationState()),
        pulserGov,
        "precondition: the pulser changes the encoded governance bytes");
    LedgerCheckpoint cp =
        new LedgerCheckpoint(
            Point.at(mid.slot, mid.hash),
            LedgerStateCheckpointCodec.encode(ctrlSigma.ledgerState().snapshot()),
            pulserGov);
    Validated validated = new Validated(cp, new LedgerPoint(mid.slot, mid.hash));

    // Fold the WHOLE chain through the verifying wrapper; it must fire MATCH at the mid point.
    LedgerStateTracker sigma = seededTracker();
    GovernanceTracker gov = new GovernanceTracker();
    gov.seedSnapshotPulser(0L, raw);
    BlockSink core = new CompositeBlockSink(List.of(sigma, gov));
    CheckpointVerifyingBlockSink verify =
        new CheckpointVerifyingBlockSink(core, validated, sigma, gov);

    verify.applyBlock(point(chain.get(0)), chain.get(0).raw);
    assertEquals(Verdict.PENDING, verify.verdict(), "not yet at the settled point");
    verify.applyBlock(point(mid), mid.raw);
    assertEquals(Verdict.MATCH, verify.verdict(), "pulser-carrying folds must match byte-exactly");
  }

  private record Blk(long slot, byte[] hash, byte[] raw) {}

  private static LedgerPoint point(Blk b) {
    return new LedgerPoint(b.slot, b.hash);
  }

  /** b0 registers + funds + delegates to a pool; b1..b3 are plain. */
  private static List<Blk> chain(byte[] poolId) {
    byte[] cred = fill(28, 0x55);
    byte[] reg =
        conwayBlockWithTxs(
            poolRegBody(poolId, fill(32, 0x01)),
            bodyWithOutput(baseAddress(0x55), 100L),
            delegationBody(cred, poolId));
    byte[] plain = conwayBlockWithTxs();
    return List.of(
        new Blk(101, hashFor(1), reg),
        new Blk(102, hashFor(2), plain),
        new Blk(103, hashFor(3), plain),
        new Blk(104, hashFor(4), plain));
  }

  private static LedgerStateTracker seededTracker() {
    LedgerState ls = new LedgerState();
    StakeSnapshot empty = new StakeSnapshot(Map.of(), Map.of());
    ls.seedSnapshots(empty, empty, empty, 0L);
    return new LedgerStateTracker(ls, EpochSchedule.forNetwork("preview"));
  }

  private static byte[] fill(int n, int b) {
    byte[] a = new byte[n];
    Arrays.fill(a, (byte) b);
    return a;
  }

  private static byte[] delegationBody(byte[] staker, byte[] poolId) {
    return new CborWriter()
        .writeMapHeader(4)
        .writeUInt(0)
        .writeArrayHeader(0)
        .writeUInt(1) // outputs
        .writeArrayHeader(0)
        .writeUInt(2) // fee
        .writeUInt(0)
        .writeUInt(4)
        .writeArrayHeader(1)
        .writeArrayHeader(3)
        .writeUInt(2)
        .writeArrayHeader(2)
        .writeUInt(0)
        .writeBytes(staker)
        .writeBytes(poolId)
        .toByteArray();
  }

  private static byte[] poolRegBody(byte[] poolId, byte[] vrf) {
    return new CborWriter()
        .writeMapHeader(4)
        .writeUInt(0)
        .writeArrayHeader(0)
        .writeUInt(1) // outputs
        .writeArrayHeader(0)
        .writeUInt(2) // fee
        .writeUInt(0)
        .writeUInt(4)
        .writeArrayHeader(1)
        .writeArrayHeader(10)
        .writeUInt(3)
        .writeBytes(poolId)
        .writeBytes(vrf)
        .writeUInt(0)
        .writeUInt(170_000_000L)
        .writeTag(30)
        .writeArrayHeader(2)
        .writeUInt(0)
        .writeUInt(1)
        .writeBytes(fill(29, 0xE0))
        .writeArrayHeader(0)
        .writeArrayHeader(0)
        .writeNull()
        .toByteArray();
  }

  private static byte[] baseAddress(int stakeByte) {
    byte[] a = new byte[57];
    Arrays.fill(a, 1, 29, (byte) 0x11);
    Arrays.fill(a, 29, 57, (byte) stakeByte);
    return a;
  }

  private static byte[] bodyWithOutput(byte[] address, long coin) {
    return new CborWriter()
        .writeMapHeader(3)
        .writeUInt(0)
        .writeArrayHeader(0)
        .writeUInt(1)
        .writeArrayHeader(1)
        .writeMapHeader(2)
        .writeUInt(0)
        .writeBytes(address)
        .writeUInt(1)
        .writeUInt(coin)
        .writeUInt(2)
        .writeUInt(170_000L)
        .toByteArray();
  }

  private static byte[] conwayBlockWithTxs(byte[]... txBodies) {
    CborWriter b =
        new CborWriter()
            .writeArrayHeader(2)
            .writeUInt(BlockView.CONWAY_BLOCK)
            .writeArrayHeader(5)
            .writeEncoded(bareHeader())
            .writeArrayHeader(txBodies.length);
    for (byte[] body : txBodies) {
      b.writeEncoded(body);
    }
    b.writeArrayHeader(txBodies.length);
    for (int i = 0; i < txBodies.length; i++) {
      b.writeMapHeader(0);
    }
    return b.writeMapHeader(0).writeArrayHeader(0).toByteArray();
  }

  private static byte[] bareHeader() {
    return new CborWriter()
        .writeArrayHeader(2)
        .writeArrayHeader(10)
        .writeUInt(1)
        .writeUInt(1)
        .writeBytes(new byte[32])
        .writeBytes(new byte[32])
        .writeBytes(new byte[32])
        .writeArrayHeader(2)
        .writeBytes(new byte[64])
        .writeBytes(new byte[80])
        .writeUInt(1)
        .writeBytes(new byte[32])
        .writeArrayHeader(4)
        .writeBytes(new byte[32])
        .writeUInt(0)
        .writeUInt(0)
        .writeBytes(new byte[64])
        .writeArrayHeader(2)
        .writeUInt(9)
        .writeUInt(0)
        .writeBytes(new byte[448])
        .toByteArray();
  }

  private static byte[] hashFor(long n) {
    byte[] h = new byte[32];
    for (int i = 0; i < 8; i++) {
      h[i] = (byte) (n >>> (8 * i));
    }
    return h;
  }
}
