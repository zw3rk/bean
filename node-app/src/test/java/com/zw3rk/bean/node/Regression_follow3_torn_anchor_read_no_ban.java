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

import static com.zw3rk.bean.node.FollowRegressionSupport.filled;
import static com.zw3rk.bean.node.FollowRegressionSupport.hashOf;
import static com.zw3rk.bean.node.FollowRegressionSupport.hdr;
import static com.zw3rk.bean.node.FollowRegressionSupport.ourChain;
import static com.zw3rk.bean.node.FollowRegressionSupport.toBlock;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.consensus.CandidateFragment;
import com.zw3rk.bean.ledger.conway.LedgerPoint;
import com.zw3rk.bean.network.protocols.chainsync.BlockHeader;
import com.zw3rk.bean.storage.ChainDb;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Regression for FOLLOW-3 (2026-07-13 deep review §A) — a TORN {@code (anchorHash, headers)} read
 * must not permanently ban an honest catch-up peer.
 *
 * <p><b>The bug.</b> {@code executeReport(fragment.anchorHash(), fragment.headers())} was two
 * separate synchronized calls. A concurrent {@code extend()} on a fragment at {@code maxLength}
 * slides the window between the two reads, so the anchor no longer links to the headers. The reorg's
 * {@code switchToFork} linkage pre-check then fails → {@code reorg} returns false → mapped to {@link
 * ChainSelection.Outcome#REJECTED_TOO_DEEP} → the (untrusted) peer is <b>permanently banned</b> —
 * for a race, not a real {@code >k} fork.
 *
 * <p><b>The fix.</b> (a) snapshot {@code (anchorHash, headers)} atomically ({@link
 * CandidateFragment#snapshot()}) so the pair is always consistent; (b) treat a linkage-refused
 * reorg as RETRYABLE ({@link ChainSelection.Outcome#CANNOT_FETCH}), not a {@code >k} fork — so even
 * a stale/torn anchor never trips the deep-fork ban.
 */
final class Regression_follow3_torn_anchor_read_no_ban {

  /** A branch builder that returns each header as a fork block (bodies "fetched"). */
  private static ChainDbReorgExecutor.BranchBuilder builderFor(Map<String, byte[]> ns8ByHashHex) {
    return headers -> {
      List<ReorgCoordinator.ForkBlock> out = new ArrayList<>(headers.size());
      for (BlockHeader h : headers) {
        byte[] ns8 = ns8ByHashHex.get(java.util.HexFormat.of().formatHex(h.headerHash()));
        ChainDb.Block block = toBlock(ns8);
        out.add(
            new ReorgCoordinator.ForkBlock(block, new LedgerPoint(h.slot(), h.headerHash()), ns8));
      }
      return Optional.of(out);
    };
  }

  /**
   * A branch whose head does NOT link to the fallback anchor — exactly the shape a torn
   * {@code (anchorHash, headers)} read produces (the anchor slid ahead of the headers). It must be
   * treated as retryable, not a {@code >k} fork the executor bans for.
   */
  @Test
  void tornNonLinkingBranchIsRetryableNotABan(@TempDir java.nio.file.Path dir) {
    ChainDb db = ourChain(dir); // our tip = block 3 at slot 300
    byte[] ourTip = db.tip().orElseThrow().hash();

    // A branch that forks from a hash that is NOT our tip (a fabricated ancestor) — so its head does
    // not link to the anchor we pass. This is the observable footprint of the torn read.
    byte[] fabricatedAncestor = filled(32, 0x9E);
    byte[] hA = hdr(10, 1000, fabricatedAncestor, 0x40);
    byte[] hB = hdr(11, 1100, hashOf(hA), 0x40);
    Map<String, byte[]> ns8ByHash = new HashMap<>();
    ns8ByHash.put(java.util.HexFormat.of().formatHex(hashOf(hA)), hA);
    ns8ByHash.put(java.util.HexFormat.of().formatHex(hashOf(hB)), hB);
    List<BlockHeader> branch = List.of(BlockHeader.decode(hA), BlockHeader.decode(hB));

    ChainDbReorgExecutor executor =
        new ChainDbReorgExecutor(
            db, new ReorgCoordinator(db, new FollowRegressionSupport.NoopSink()), builderFor(ns8ByHash));

    // The fallback anchor is our real, stored, within-k tip — but the branch head does not link to
    // it (the torn read). BEFORE the fix this reaches switchToFork's linkage failure → false →
    // REJECTED_TOO_DEEP (the executor's caller would then ban the peer). AFTER the fix it is a
    // benign, retryable CANNOT_FETCH — no ban.
    ChainDbReorgExecutor.ExecReport report = executor.executeReport(ourTip, branch);

    assertEquals(3, db.tip().orElseThrow().blockNo(), "the chain is untouched by the refused switch");
    assertFalse(
        report.outcome() == ChainSelection.Outcome.REJECTED_TOO_DEEP,
        "a torn/non-linking anchor is a RACE, not a >k fork — it must not map to the deep-fork ban"
            + " (FOLLOW-3)");
    assertEquals(
        ChainSelection.Outcome.CANNOT_FETCH,
        report.outcome(),
        "a linkage-refused switch is retryable (CANNOT_FETCH), so an honest peer is never banned"
            + " (FOLLOW-3)");
  }

  /**
   * The atomic snapshot: {@link CandidateFragment#snapshot()} returns a consistent {@code
   * (anchorHash, headers)} pair — the anchor links to the first header — and matches the individual
   * accessors. This is the pair the executor now consumes, so it can never straddle an extend().
   */
  @Test
  void snapshotReturnsAConsistentLinkingAnchorHeadersPair() {
    byte[] anchor = filled(32, 0x11);
    CandidateFragment frag =
        new CandidateFragment(anchor, header -> true, /* maxLength= */ 4);
    byte[] h1 = hdr(1, 100, anchor, 0x40);
    byte[] h2 = hdr(2, 200, hashOf(h1), 0x40);
    assertTrue(frag.extend(BlockHeader.decode(h1)));
    assertTrue(frag.extend(BlockHeader.decode(h2)));

    CandidateFragment.Snapshot snap = frag.snapshot();
    assertArrayEquals(frag.anchorHash(), snap.anchorHash(), "snapshot anchor == fragment anchor");
    assertEquals(2, snap.headers().size(), "snapshot carries the fragment's headers");
    assertArrayEquals(
        snap.anchorHash(),
        snap.headers().get(0).prevHash(),
        "the snapshot anchor LINKS to the first header — a consistent, non-torn pair (FOLLOW-3)");
    assertArrayEquals(
        hashOf(h2), snap.headers().get(1).headerHash(), "the snapshot tip is the fragment tip");
  }
}
