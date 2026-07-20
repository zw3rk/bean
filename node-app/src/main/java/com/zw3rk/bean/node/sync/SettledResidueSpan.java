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
package com.zw3rk.bean.node.sync;

import com.zw3rk.bean.network.protocols.Tip;
import java.util.Collection;
import java.util.Comparator;
import java.util.List;
import java.util.Optional;

/**
 * The TURBO snapshot-residue span computation (lode/plan/turbo-snapshot-residue.md).
 *
 * <p>When a node boots from a Mithril {@code --snapshot} at point <b>S</b> and the network is at
 * tip <b>T</b>, the ~stale settled gap between them is handed, unhelpfully, to the serial live
 * follower (one core, per-block libsodium verify). TURBO catches that gap up with the from-genesis
 * bulk pipeline — but <b>only the SETTLED span</b> {@code [S, T−k]} (k = the security parameter, in
 * blocks) is safe to bulk-fetch out of order and batch-verify: settled history cannot reorg, so its
 * ranges are independent and the cofactored ed25519-dalek batch verify accepts exactly what strict
 * per-verify does. The <b>volatile tail</b> {@code (T−k, T]} (the last k blocks) stays on the
 * serial live follower with per-header VRF/KES + libsodium verify — TURBO must <b>never</b>
 * bulk-fetch it.
 *
 * <p>These are the pure decisions that place the settled boundary and drive the catch-up loop:
 *
 * <ul>
 *   <li>{@link #quorumTip} — the boundary is measured from the tip a <b>majority</b> of the
 *       responding peers confirm (the median-ish quorum height), so a single <b>lagging</b> relay
 *       cannot drag the settled span down — yet no single peer can inflate it either (#200 Defect 2).
 *   <li>{@link #settledBoundaryHeight} — {@code T.blockNo − k}, the highest block TURBO may fetch.
 *   <li>{@link #monotoneBoundary} — the boundary never regresses across re-probes, so a laggier
 *       peer answering later, or a shallow rollback, can never un-settle blocks TURBO already
 *       fetched.
 *   <li>{@link #worthTurbo} — a residue below one BlockFetch range unit is skipped (the follower
 *       handles the trivial tail; spinning up the parallel pipeline for &lt; a unit is pointless).
 *   <li>{@link #shouldReExtend} — if T advanced while TURBO ran (any new settled blocks), run
 *       another pass so the handoff tracks the current {@code T−k}; a static tip hands off.
 * </ul>
 *
 * <p>All static and pure over its inputs — no I/O, trivially unit-testable. The block-exact
 * boundary is enforced by bounding {@link FromGenesisSync#run(long)} to the settled block count:
 * its header stream stops after that many points, so the volatile tail is never enumerated, let
 * alone fetched.
 */
public final class SettledResidueSpan {

  private SettledResidueSpan() {}

  /**
   * One TURBO pass's plan over the settled residue: whether to run at all, the snapshot height it
   * starts from, the settled boundary height it stops at, and the quorum tip it was computed against
   * (null when no peer reported a concrete tip).
   */
  public record Plan(boolean turbo, long fromBlockNo, long boundaryBlockNo, Tip quorumTip) {

    /** How many settled blocks this pass would fetch ({@code boundary − from}, never negative). */
    public long settledBlocks() {
      return Math.max(0, boundaryBlockNo - fromBlockNo);
    }

    /** A no-op plan: nothing to turbo (no concrete tip, or the residue is below a unit). */
    public static Plan skip(long fromBlockNo, long boundaryBlockNo, Tip quorumTip) {
      return new Plan(false, fromBlockNo, boundaryBlockNo, quorumTip);
    }
  }

  /**
   * The <b>quorum</b> network tip: the highest tip that at least a strict <b>majority</b> of the
   * responding (non-origin) peers confirm — i.e. sort the concrete tips by block number descending
   * and take the one at index {@code n/2} (for 3 peers, the median). Empty when no peer reports a
   * concrete (non-origin) tip.
   *
   * <p>This replaces the earlier <b>min-across-peers</b> choice (#200 Defect 2): with min, a single
   * lagging relay in the producer's swarm dragged the settled boundary down to {@code laggard − k},
   * stranding tens of thousands of genuinely-settled slots for the serial follower (the 2026-07-20
   * mainnet shadow handed off ~45k slots short of the live tip because one relay lagged). A majority
   * quorum is still <b>safe</b> — the boundary it yields is {@code quorumTip − k}, which is ≥ k deep
   * on a MAJORITY of peers, so a reorg (bounded by k) cannot un-settle it — while being robust to a
   * single laggard (a low outlier is ignored) AND to a single mis-reporting peer (a high outlier
   * needs a majority to move the boundary, so one peer cannot inflate the span into volatile
   * territory).
   */
  public static Optional<Tip> quorumTip(Collection<Tip> peerTips) {
    List<Tip> concrete =
        peerTips.stream()
            .filter(t -> t != null && !t.point().isOrigin())
            .sorted(Comparator.comparingLong(Tip::blockNo).reversed())
            .toList();
    if (concrete.isEmpty()) {
      return Optional.empty();
    }
    // Strict majority of responders: for n peers, floor(n/2)+1 must confirm the boundary. The tip at
    // index floor(n/2) in the descending order is exactly the highest block ≥ that many peers hold
    // (index 1 of 3 ⇒ the median; index 0 of 1 ⇒ the only tip; index 1 of 2 ⇒ the lower of two).
    return Optional.of(concrete.get(concrete.size() / 2));
  }

  /** The settled boundary height — {@code tipBlockNo − k}, never below 0. */
  public static long settledBoundaryHeight(long tipBlockNo, long k) {
    return Math.max(0, tipBlockNo - k);
  }

  /**
   * The non-regressing boundary across re-probes: {@code max(previous, candidate)}. TURBO never
   * un-settles a block it already fetched, so a lower fresh candidate (a laggier peer, a shallow
   * rollback within k) is ignored — only forward progress moves the boundary.
   */
  public static long monotoneBoundary(long previousBoundary, long candidateBoundary) {
    return Math.max(previousBoundary, candidateBoundary);
  }

  /** Whether at least one full range unit of settled blocks is available (else skip / hand off). */
  public static boolean worthTurbo(long settledBlocks, int unitSize) {
    return settledBlocks >= unitSize;
  }

  /**
   * Plan one TURBO pass. Starts at {@code snapshotBlockNo} (the height the local store/snapshot is
   * already at) and stops at the monotone settled boundary computed from the quorum peer tip.
   * A residue below one {@code unitSize} — including a boundary at or below the snapshot (the whole
   * gap is within k of the tip) — plans a skip.
   *
   * @param snapshotBlockNo the block height TURBO resumes from (the snapshot point S's height)
   * @param peerTips the peers' current tips (any subset that responded)
   * @param k the security parameter (blocks) — the volatile-window depth never bulk-fetched
   * @param unitSize the BlockFetch range unit; a residue smaller than this is not worth turbo
   * @param previousBoundary the highest boundary a prior pass reached (monotone floor; {@code
   *     snapshotBlockNo} on the first pass)
   */
  public static Plan plan(
      long snapshotBlockNo, Collection<Tip> peerTips, long k, int unitSize, long previousBoundary) {
    Optional<Tip> t = quorumTip(peerTips);
    if (t.isEmpty()) {
      return Plan.skip(snapshotBlockNo, previousBoundary, null);
    }
    long boundary = monotoneBoundary(previousBoundary, settledBoundaryHeight(t.get().blockNo(), k));
    long from = Math.max(snapshotBlockNo, previousBoundary);
    long settled = Math.max(0, boundary - from);
    boolean turbo = worthTurbo(settled, unitSize);
    return new Plan(turbo, from, boundary, t.get());
  }

  /**
   * Whether to run another TURBO pass after one reached {@code reachedBoundary}: whenever a fresh
   * probe's settled boundary is <b>any</b> amount beyond it (T advanced mid-turbo, so more history
   * has settled). Tracking every forward advance — not only a full unit — keeps the handoff at the
   * <b>current</b> {@code T−k}, i.e. within k of the LATEST live tip. Handing off after only a
   * {@code ≥ unit} advance left the boundary at a stale early {@code T−k}, up to a whole unit + k
   * behind the tip that kept advancing (Defect 2, #200 — the "~44k slots short of tip" the
   * 2026-07-20 mainnet shadow saw). The boundary is monotone ({@link #monotoneBoundary}) so a
   * regressed probe never re-extends, and the caller's {@code maxPasses} bounds a fast-racing tip;
   * a static tip (no new settled blocks) stops the loop.
   */
  public static boolean shouldReExtend(long reachedBoundary, long freshBoundary) {
    return freshBoundary > reachedBoundary;
  }
}
