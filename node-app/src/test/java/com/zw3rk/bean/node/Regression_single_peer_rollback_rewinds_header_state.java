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
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.consensus.runtime.EpochSchedule;
import com.zw3rk.bean.ledger.conway.LedgerPoint;
import com.zw3rk.bean.ledger.conway.Nonce;
import com.zw3rk.bean.ledger.conway.PoolDistribution;
import com.zw3rk.bean.ledger.conway.PraosNonces;
import com.zw3rk.bean.ledger.conway.Ratio;
import com.zw3rk.bean.network.protocols.Point;
import com.zw3rk.bean.network.protocols.ProtocolException;
import com.zw3rk.bean.network.protocols.chainsync.BlockHeader;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/**
 * A-HIGH-05 (2026-08-17 pre-publication catalogue) — a single-peer {@code RollBackward} rolled the
 * ChainDb and the ledger sink back but never rewound the {@link HeaderMonitor}, so the producer's
 * self-computed η diverged from the chain it actually adopted (the #198 η-reorg-fold-corruption
 * class, fixed for {@link PeerHeaderValidator} via its undo log but left open on the {@code --target}
 * single-peer path a live producer uses).
 *
 * <p><b>The mechanism.</b> {@link HeaderMonitor#check} carries a forward-only idempotency guard
 * ({@code slot <= lastFoldedSlot ⇒ return true}) that exists to absorb a re-delivered block. After a
 * rollback the guard still held the ROLLED-OFF tip's slot, so every header of the replacement branch
 * at or below it was neither validated nor folded — while the rolled-off blocks' VRF contributions
 * stayed in the maintained nonces. The evolving/candidate nonce therefore tracked a chain bean no
 * longer had, and {@code liveEpochNonce()} handed the producer a WRONG η: invalid leader VRFs and a
 * silently wrong leadership schedule.
 *
 * <p><b>The fix.</b> {@link HeaderMonitor#rollbackTo} rewinds the live validation state to the
 * rollback point's own checkpoint (the same bounded per-header history {@code validateCandidate} /
 * {@code commitCandidate} already keep), and the follow's {@code RollBackward} branch rewinds header
 * state together with the ChainDb and the sink — failing closed (a {@link ProtocolException},
 * exactly as a ChainDb-refused rollback does) when the exact state at that point is no longer
 * retained, rather than folding the replacement branch onto stale η.
 */
final class Regression_single_peer_rollback_rewinds_header_state {

  private static final byte[] ISSUER = filled(28, 0xA1);
  private static final byte[] GENESIS_PREV = filled(32, 0x66);

  private static byte[] filled(int n, int b) {
    byte[] a = new byte[n];
    Arrays.fill(a, (byte) b);
    return a;
  }

  private static PraosNonces seed() {
    return new PraosNonces(
        new Nonce(filled(32, 0x01)),
        new Nonce(filled(32, 0x02)),
        new Nonce(filled(32, 0x03)),
        new Nonce(filled(32, 0x04)),
        new Nonce(filled(32, 0x05)));
  }

  /**
   * A monitor with accept-all crypto over the Preview schedule (k=432 ⇒ a 432-checkpoint history),
   * so the fold — not the KES/VRF chain — is what the test exercises.
   */
  private static HeaderMonitor monitor() {
    return new HeaderMonitor(
        seed(),
        0L,
        EpochSchedule.forNetwork("preview"),
        new PoolDistribution(List.of(), 0L),
        Map.of(),
        Ratio.of(1, 20),
        HeaderMonitor.randomnessStabilisationWindow(432),
        129_600,
        62,
        (raw, nonce, sigma, f, kesPeriod, kesEvolutions, leadership, vrfHash) -> true);
  }

  private static BlockHeader header(long slot, int vrfFill, byte[] prevHash) {
    return new BlockHeader(
        BlockHeader.CONWAY_ERA,
        slot, // blockNo (irrelevant to the fold)
        slot,
        prevHash,
        ISSUER,
        filled(64, vrfFill), // per-block-distinct VRF output ⇒ a distinct fold
        1L,
        filled(32, 0x44),
        0L, // opcert counter
        9L,
        0L,
        new byte[] {(byte) vrfFill, (byte) slot}); // opaque rawHeader
  }

  private static LedgerPoint pointOf(BlockHeader h) {
    return new LedgerPoint(h.slot(), h.headerHash());
  }

  private static Point networkPointOf(BlockHeader h) {
    return Point.at(h.slot(), h.headerHash());
  }

  /** The block A both branches share, and the two competing suffixes above it. */
  private static BlockHeader blockA() {
    return header(100, 0x20, GENESIS_PREV);
  }

  private static List<BlockHeader> ourBranch(BlockHeader a) {
    BlockHeader b = header(200, 0x21, a.headerHash());
    return List.of(b, header(300, 0x22, b.headerHash()));
  }

  /** The replacement branch the peer serves after the rollback — SAME slots as ours (200, 300). */
  private static List<BlockHeader> peerBranch(BlockHeader a) {
    BlockHeader b = header(200, 0x31, a.headerHash());
    return List.of(b, header(300, 0x32, b.headerHash()));
  }

  // -------------------------------------------------------------- the defect (RED before the fix)

  @Test
  void afterARollbackTheReplacementBranchIsFoldedAndEtaMatchesAFromScratchFold() {
    BlockHeader a = blockA();

    // The truth: a monitor that only ever saw the adopted chain A → peerBranch.
    HeaderMonitor reference = monitor();
    reference.check(a);
    peerBranch(a).forEach(reference::check);

    // The live follow: fold our branch, then the peer rolls us back to A and serves ITS branch at
    // the very same slots (200, 300) — all at or below the rolled-off tip slot.
    HeaderMonitor live = monitor();
    live.check(a);
    ourBranch(a).forEach(live::check);
    assertEquals(3L, live.checkedCount(), "precondition: our three headers folded");

    NodeFollower.rewindHeaderStateOnRollback(live, networkPointOf(a));
    for (BlockHeader h : peerBranch(a)) {
      assertTrue(h.slot() <= 300, "precondition: the replacement branch is at/below the old tip");
      live.check(h);
    }

    assertEquals(
        5L,
        live.checkedCount(),
        "the replacement branch's headers must be VALIDATED after a rollback — before the fix the"
            + " forward-only lastFoldedSlot guard skipped them entirely");
    assertArrayEquals(
        reference.liveEpochNonce(),
        live.liveEpochNonce(),
        "η must match a from-scratch fold of the ADOPTED chain (the producer forges with this)");
    assertArrayEquals(
        reference.nextEpochNonce(),
        live.nextEpochNonce(),
        "the candidate nonce (η of the next epoch) must match the adopted chain too — the rolled-off"
            + " blocks' VRF contributions are gone");
    assertEquals(
        reference.nonces(),
        live.nonces(),
        "every maintained Praos nonce matches the adopted chain after the rewind");
  }

  // ------------------------------------------------------------------- the guard is not weakened

  @Test
  void aRollbackToTheCurrentTipIsANoOpAndTheDuplicateGuardStillHolds() {
    BlockHeader a = blockA();
    List<BlockHeader> ours = ourBranch(a);
    HeaderMonitor live = monitor();
    live.check(a);
    ours.forEach(live::check);
    PraosNonces atTip = live.nonces();

    // The peer re-anchors us at the tip we already hold (the common cursor-positioning RollBackward):
    // nothing was folded above it, so header state must not move...
    NodeFollower.rewindHeaderStateOnRollback(live, networkPointOf(ours.get(1)));
    assertEquals(atTip, live.nonces(), "a rollback to our own tip must not disturb header state");

    // ...and the idempotency guard the #78/#198 family depends on is intact: re-delivering the tip
    // must NOT double-count its VRF contribution.
    live.check(ours.get(1));
    assertEquals(atTip, live.nonces(), "a re-delivered tip header must never fold twice");
    assertEquals(3L, live.checkedCount(), "the duplicate is still skipped, not re-validated");
  }

  @Test
  void aRollbackDeeperThanTheRetainedHeaderHistoryFailsClosed() {
    BlockHeader a = blockA();
    HeaderMonitor live = monitor();
    live.check(a);
    ourBranch(a).forEach(live::check);

    // A point below the folded range that the monitor never checkpointed: its exact state is not
    // retained, so the rewind cannot be performed and the follow must NOT keep folding onto state
    // that still carries the rolled-off blocks (it throws, exactly as a ChainDb-refused rollback).
    Point unknown = Point.at(50, filled(32, 0x7E));
    assertFalse(live.rollbackTo(new LedgerPoint(50, filled(32, 0x7E))), "state at 50 is not held");
    assertThrows(
        ProtocolException.class,
        () -> NodeFollower.rewindHeaderStateOnRollback(live, unknown),
        "an un-rewindable header state must fail closed, never fold on past it");
  }

  @Test
  void aNullMonitorOrAnOriginRollbackIsAcceptedUnchanged() {
    // The monitor is optional on the follow path (no --enforce-validation / no snapshot inputs), and
    // a rollback to ORIGIN is declined by the ChainDb before this point — neither may throw.
    NodeFollower.rewindHeaderStateOnRollback(null, Point.at(100, filled(32, 0x11)));
    HeaderMonitor live = monitor();
    live.check(blockA());
    NodeFollower.rewindHeaderStateOnRollback(live, Point.ORIGIN);
    assertEquals(1L, live.checkedCount(), "an ORIGIN rollback leaves the monitor untouched");
  }
}
