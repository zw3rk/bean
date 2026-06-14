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
package com.zw3rk.bean.node.regression;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;

import com.zw3rk.bean.ledger.conway.LedgerPoint;
import com.zw3rk.bean.network.protocols.Point;
import com.zw3rk.bean.node.NodeFollower;
import java.util.Optional;
import org.junit.jupiter.api.Test;

/**
 * Regression for {@code lode/postmortem/2026-06-12-node-restart-overlay-gap.md}: a node restart
 * that left the chain store's tip ahead of the UTxO overlay (e.g. the snapshot was re-fetched but
 * the chain store not wiped) silently dropped every post-snapshot UTxO from {@code query utxo}.
 *
 * <p>The follow used to resume from the chain store's tip, only falling back to the
 * overlay/snapshot point when the store was empty. So with the overlay reset to its base while the
 * store was ahead, the follow started past the overlay and the blocks in between were never applied
 * to it — a permanent gap in the served UTxO view, surfacing in the wallet as "missing
 * transactions".
 *
 * <p>The fix makes {@link NodeFollower#resumeStart} pick the EARLIER (by slot) of the chain store's
 * tip and the overlay's resume point, so the follow NEVER starts ahead of the overlay: a behind
 * overlay is caught up by re-following from its point.
 */
final class Regression_node_resume_overlay_gap {

  private static Point at(long slot) {
    return Point.at(slot, new byte[] {(byte) slot});
  }

  /**
   * The bug scenario: chain store ahead, overlay at its base. The resume point MUST be the
   * overlay's point (the earlier), so the in-between blocks are re-applied to the overlay — never
   * the store's tip, which would skip them and leave the UTxO view permanently short.
   */
  @Test
  void overlayBehindStore_resumesFromOverlayPoint_notStoreTip() {
    Point overlayBase = at(114_475_124L); // snapshot base the overlay reset to
    Point storeTip = at(114_503_007L); // chain store left ahead from a prior, un-wiped run
    assertEquals(
        overlayBase,
        NodeFollower.resumeStart(storeTip, overlayBase),
        "must resume from the overlay's point so the post-snapshot blocks are re-applied (no gap)");
  }

  /** The normal resume: store and overlay advanced together — resume from that shared tip. */
  @Test
  void storeAndOverlayAligned_resumesFromTip() {
    Point tip = at(114_600_000L);
    assertEquals(tip, NodeFollower.resumeStart(tip, tip));
  }

  /** Cold start (empty store): catch up from the overlay's point (the snapshot base). */
  @Test
  void emptyStore_resumesFromOverlayPoint() {
    Point overlayBase = at(114_475_124L);
    assertEquals(overlayBase, NodeFollower.resumeStart(null, overlayBase));
  }

  /** No store and no overlay: resume from origin (genesis). */
  @Test
  void emptyStore_noOverlay_resumesFromOrigin() {
    assertSame(Point.ORIGIN, NodeFollower.resumeStart(null, null));
    assertSame(Point.ORIGIN, NodeFollower.resumeStart(null, Point.ORIGIN));
  }

  /** A store with no overlay (e.g. the no-snapshot follower) resumes from its stored tip. */
  @Test
  void storeWithoutOverlay_resumesFromTip() {
    Point tip = at(42L);
    assertEquals(tip, NodeFollower.resumeStart(tip, null));
    assertEquals(tip, NodeFollower.resumeStart(tip, Point.ORIGIN));
  }

  /**
   * Defensive: an overlay somehow ahead of the store still resumes from the EARLIER point (the
   * store tip), so the overlay's idempotent apply skips the re-sent blocks it already holds.
   */
  @Test
  void overlayAheadOfStore_resumesFromStoreTip() {
    Point storeTip = at(100L);
    Point overlayAhead = at(200L);
    assertEquals(storeTip, NodeFollower.resumeStart(storeTip, overlayAhead));
  }

  // --- the live-overlay resume overload (memory catchup-relay-drop-overlay-loop) -----------------
  // The original resume used a STATIC startup snapshot point, so after a relay dropped the
  // connection mid-catch-up the reconnect rewound to the snapshot and re-followed the same blocks
  // forever (nothing settled within the connection window). The fix resumes from the overlay's
  // LIVE applied point (advances per block), so a reconnect goes forward.

  private static LedgerPoint applied(long slot) {
    return new LedgerPoint(slot, new byte[] {(byte) slot});
  }

  @Test
  void liveOverlayPointAheadOfColdStart_resumesForwardNotRewind() {
    Point coldStart = at(114_400_000L); // the startup snapshot point (overlay's cold base)
    Point storeTip = at(114_406_115L); // followed this far before the relay dropped the connection
    Optional<LedgerPoint> liveOverlay =
        Optional.of(applied(114_406_110L)); // the overlay applied ~all of them
    long resumed = NodeFollower.resumeStart(storeTip, liveOverlay, coldStart).slotNo();
    assertEquals(
        114_406_110L,
        resumed,
        "resume from the live overlay point (forward), NOT rewind to the cold-start snapshot");
  }

  @Test
  void noOverlayAppliedYet_fallsBackToColdStart() {
    // First (cold) connection: no sink has applied anything, so the static snapshot point bounds
    // the
    // resume — the original no-gap behaviour for a genuine cold start.
    Point coldStart = at(114_400_000L);
    Point storeTip = at(114_406_115L);
    assertEquals(
        coldStart,
        NodeFollower.resumeStart(storeTip, Optional.empty(), coldStart),
        "with no applied point, fall back to the cold-start snapshot point");
  }
}
