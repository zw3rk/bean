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

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.consensus.runtime.BlockSink;
import com.zw3rk.bean.consensus.runtime.CompositeBlockSink;
import com.zw3rk.bean.consensus.runtime.EpochSchedule;
import com.zw3rk.bean.consensus.runtime.GovernanceTracker;
import com.zw3rk.bean.consensus.runtime.LedgerStateTracker;
import com.zw3rk.bean.ledger.conway.LedgerPoint;
import com.zw3rk.bean.ledger.conway.LedgerState;
import com.zw3rk.bean.ledger.conway.LedgerStateCheckpointCodec;
import com.zw3rk.bean.ledger.conway.StakeSnapshot;
import com.zw3rk.bean.ledger.conway.governance.GovStateCheckpointCodec;
import com.zw3rk.bean.network.protocols.Point;
import com.zw3rk.bean.network.protocols.blockfetch.BlockView;
import com.zw3rk.bean.diagnostics.checkpoint.CheckpointVerifyingBlockSink.Verdict;
import com.zw3rk.bean.diagnostics.checkpoint.LedgerCheckpointResume.Validated;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/**
 * WP-F coverage for {@link CheckpointVerifyingBlockSink}: the verify-and-flag decorator must be
 * <b>transparent</b> (never perturb the fold) and must fire a byte-exact verdict exactly at the
 * checkpoint's settled point — MATCH when the fresh fold agrees with the checkpoint (a TRUST resume
 * would be safe), DIVERGED when it does not (TRUST must stay off — the #149 wedge).
 */
final class CheckpointVerifyingBlockSinkTest {

  @Test
  void matchesAtTheSettledPointWhenTheFreshFoldAgreesAndStaysTransparent() {
    // A control fold of the head [b0,b1] yields the σ+gov the checkpoint carries at the mid point.
    byte[] poolId = fill(28, 0xAA);
    List<Blk> chain = chain(poolId);
    Blk mid = chain.get(1); // slot 102 — a real block the fold applies

    LedgerStateTracker ctrlSigma = seededTracker();
    GovernanceTracker ctrlGov = new GovernanceTracker();
    BlockSink ctrl = new CompositeBlockSink(List.of(ctrlSigma, ctrlGov));
    ctrl.applyBlock(point(chain.get(0)), chain.get(0).raw);
    ctrl.applyBlock(point(mid), mid.raw);
    LedgerCheckpoint cp =
        new LedgerCheckpoint(
            Point.at(mid.slot, mid.hash),
            LedgerStateCheckpointCodec.encode(ctrlSigma.ledgerState().snapshot()),
            GovStateCheckpointCodec.encode(ctrlGov.govState(), ctrlGov.delegationState()));
    Validated validated = new Validated(cp, new LedgerPoint(mid.slot, mid.hash));

    // Fold the WHOLE chain through the verifying wrapper; it must fire MATCH at the mid point.
    LedgerStateTracker sigma = seededTracker();
    GovernanceTracker gov = new GovernanceTracker();
    BlockSink core = new CompositeBlockSink(List.of(sigma, gov));
    CheckpointVerifyingBlockSink verify =
        new CheckpointVerifyingBlockSink(core, validated, sigma, gov);

    verify.applyBlock(point(chain.get(0)), chain.get(0).raw);
    assertEquals(Verdict.PENDING, verify.verdict(), "not yet at the settled point");
    verify.applyBlock(point(mid), mid.raw);
    assertEquals(Verdict.MATCH, verify.verdict(), "byte-exact at the settled point ⇒ MATCH");
    verify.applyBlock(point(chain.get(2)), chain.get(2).raw);
    verify.applyBlock(point(chain.get(3)), chain.get(3).raw);

    // Transparency: the wrapped fold's final state equals an unwrapped fold's final state.
    LedgerStateTracker plainSigma = seededTracker();
    GovernanceTracker plainGov = new GovernanceTracker();
    BlockSink plain = new CompositeBlockSink(List.of(plainSigma, plainGov));
    for (Blk b : chain) {
      plain.applyBlock(point(b), b.raw);
    }
    assertArrayEquals(
        LedgerStateCheckpointCodec.encode(plainSigma.ledgerState().snapshot()),
        LedgerStateCheckpointCodec.encode(sigma.ledgerState().snapshot()),
        "the decorator does not perturb the σ fold");
  }

  @Test
  void flagsDivergenceWhenTheCheckpointDisagrees() {
    byte[] poolId = fill(28, 0xAA);
    List<Blk> chain = chain(poolId);
    Blk mid = chain.get(1);

    // A checkpoint whose σ was captured after only b0 (missing b1's delegation) — so at the mid
    // point
    // the fresh fold (b0+b1) will NOT match it: a DIVERGENCE the verify must flag.
    LedgerStateTracker staleSigma = seededTracker();
    GovernanceTracker staleGov = new GovernanceTracker();
    BlockSink stale = new CompositeBlockSink(List.of(staleSigma, staleGov));
    stale.applyBlock(point(chain.get(0)), chain.get(0).raw); // only b0
    LedgerCheckpoint cp =
        new LedgerCheckpoint(
            Point.at(mid.slot, mid.hash), // claims the mid point…
            LedgerStateCheckpointCodec.encode(staleSigma.ledgerState().snapshot()), // …but stale σ
            GovStateCheckpointCodec.encode(staleGov.govState(), staleGov.delegationState()));
    Validated validated = new Validated(cp, new LedgerPoint(mid.slot, mid.hash));

    LedgerStateTracker sigma = seededTracker();
    GovernanceTracker gov = new GovernanceTracker();
    BlockSink core = new CompositeBlockSink(List.of(sigma, gov));
    CheckpointVerifyingBlockSink verify =
        new CheckpointVerifyingBlockSink(core, validated, sigma, gov);
    verify.applyBlock(point(chain.get(0)), chain.get(0).raw);
    verify.applyBlock(point(mid), mid.raw);
    assertEquals(
        Verdict.DIVERGED,
        verify.verdict(),
        "fresh σ at the mid point differs from the stale checkpoint");
  }

  /**
   * Regression (task #27): a comparison that throws must not leave the detector permanently
   * indistinguishable from "hasn't run yet." The old code caught the exception, set {@code fired}
   * so the comparison is never retried, but left {@code verdict} at {@link Verdict#PENDING} — a
   * detector that silently disabled itself while still reporting the "not proven yet" state, rather
   * than an explicit "could not prove anything" state. {@link
   * CheckpointVerifyingBlockSink#recordError} is the extracted failure handler {@code maybeVerify}'s
   * catch now delegates to (package-visible exactly so this failure path can be driven directly,
   * since provoking a genuine throw from the byte-exact re-encode of already-valid in-memory state
   * needs a real internal bug, not any input a test can construct).
   */
  @Test
  void recordErrorNeverLeavesTheVerdictAtPendingWhenTheComparisonThrows() {
    byte[] poolId = fill(28, 0xAA);
    List<Blk> chain = chain(poolId);
    Blk mid = chain.get(1);
    LedgerCheckpoint cp =
        new LedgerCheckpoint(Point.at(mid.slot, mid.hash), new byte[0], new byte[0]);
    Validated validated = new Validated(cp, new LedgerPoint(mid.slot, mid.hash));
    CheckpointVerifyingBlockSink verify =
        new CheckpointVerifyingBlockSink(
            new CompositeBlockSink(List.of()), validated, seededTracker(), new GovernanceTracker());
    assertEquals(Verdict.PENDING, verify.verdict(), "nothing has run yet");

    verify.recordError(new RuntimeException("simulated internal codec bug"));

    assertEquals(
        Verdict.ERROR,
        verify.verdict(),
        "an errored comparison must be its own verdict, never left looking like PENDING");
  }

  /**
   * (+) The correct case pinned alongside the regression: {@link Verdict#ERROR} carries the same
   * "do not trust this" weight as {@link Verdict#DIVERGED} for any caller gating TRUST mode on the
   * verdict — it must never be treated as safe merely because it isn't literally DIVERGED.
   */
  @Test
  void errorVerdictIsNotMatchAndNotPending() {
    byte[] poolId = fill(28, 0xAA);
    Blk mid = chain(poolId).get(1);
    LedgerCheckpoint cp =
        new LedgerCheckpoint(Point.at(mid.slot, mid.hash), new byte[0], new byte[0]);
    Validated validated = new Validated(cp, new LedgerPoint(mid.slot, mid.hash));
    CheckpointVerifyingBlockSink verify =
        new CheckpointVerifyingBlockSink(
            new CompositeBlockSink(List.of()), validated, seededTracker(), new GovernanceTracker());

    verify.recordError(new IllegalStateException("simulated"));

    assertTrue(
        verify.verdict() == Verdict.ERROR
            && verify.verdict() != Verdict.MATCH
            && verify.verdict() != Verdict.PENDING,
        "ERROR must be a distinct, unsafe verdict");
  }

  /**
   * (-) AD152: an {@link Error} (OutOfMemoryError from the settled-point re-encode) must be
   * contained like a RuntimeException: the verdict becomes ERROR and the fold is not perturbed.
   * (+) a clean body leaves the verdict untouched; (regression) the Error does not escape.
   */
  @Test
  void ad152_anErrorFromTheComparisonIsContainedAndRecordedAsError() {
    Blk mid = chain(fill(28, 0xAA)).get(1);
    LedgerCheckpoint cp =
        new LedgerCheckpoint(Point.at(mid.slot, mid.hash), new byte[0], new byte[0]);
    Validated validated = new Validated(cp, new LedgerPoint(mid.slot, mid.hash));
    CheckpointVerifyingBlockSink verify =
        new CheckpointVerifyingBlockSink(
            new CompositeBlockSink(List.of()), validated, seededTracker(), new GovernanceTracker());

    verify.guarded(() -> {}); // (+)
    assertEquals(Verdict.PENDING, verify.verdict());

    verify.guarded(
        () -> {
          throw new OutOfMemoryError("simulated re-encode OOM");
        });
    assertEquals(Verdict.ERROR, verify.verdict());
  }

  // ── fixtures
  // ────────────────────────────────────────────────────────────────────────────────────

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
    // transaction_witness_sets: one empty witness set per body (b == w, D-BVEC).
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
