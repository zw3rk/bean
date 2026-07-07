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
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.consensus.CandidateFragment;
import com.zw3rk.bean.consensus.SelectView;
import com.zw3rk.bean.ledger.conway.LedgerPoint;
import com.zw3rk.bean.network.protocols.chainsync.BlockHeader;
import com.zw3rk.bean.node.ChainDbReorgExecutor;
import com.zw3rk.bean.node.ChainSelection;
import com.zw3rk.bean.node.ReorgCoordinator;
import com.zw3rk.bean.node.TrustedPeerReanchorPolicy;
import com.zw3rk.bean.storage.ChainDb;
import com.zw3rk.bean.storage.ImmutableDb;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Regression for #184 / LF-3 — the leios multi-peer follow wedged: bean's committed tip froze at
 * block N while the operator-trusted seed held a validated chain far ahead, and every attempt to
 * adopt it was reported "fork deeper than k" and the LF-2 trusted re-anchor held forever ("common
 * ancestor not yet a stored block"). Live RCA: the trusted seed intersected at bean's OWN tip (so
 * bean was NOT on a divergent fork — the seed's chain was merely a linear extension >k AHEAD of
 * us), but the {@link CandidateFragment} is a {@code k}-bounded sliding window: once the seed's
 * chain got more than {@code k} blocks ahead, the window slid its anchor ABOVE bean's committed
 * tip, so {@link ChainDbReorgExecutor#execute} could no longer find a stored common ancestor and
 * returned {@link ChainSelection.Outcome#REJECTED_TOO_DEEP} — misread as a {@code >k} fork. That is
 * un-recoverable no matter how many times the re-anchor retries.
 *
 * <p>The #184 fix injects a committed-chain oracle into the fragment so its window HOLDS the anchor
 * at bean's committed tip during a forward catch-up. The reorg executor then keeps a stored common
 * ancestor and adopts the ahead chain — bean converges. This regression pins both halves: the pure
 * {@code k}-bounded window (the bug) rejects a {@code >k}-ahead linear catch-up, and the
 * committed-chain-aware window (the fix) adopts it.
 */
final class Regression_184_leios_catchup_reanchor {

  private static final int K = 3;

  /** A chained header for {@code blockNo}/{@code slot} linking to {@code prevHash}. */
  private static BlockHeader header(long blockNo, byte[] prevHash) {
    byte[] raw =
        new byte[] {(byte) blockNo, (byte) (blockNo >> 8), (byte) (blockNo >> 16), (byte) 0x5A};
    return new BlockHeader(
        BlockHeader.CONWAY_ERA,
        blockNo,
        100L * blockNo,
        prevHash,
        new byte[28],
        new byte[64],
        1L,
        new byte[32],
        0L,
        9L,
        0L,
        raw);
  }

  /** The ChainDb form of a header (hash = the header identity, so the fragment + store agree). */
  private static ChainDb.Block block(BlockHeader h) {
    return new ChainDb.Block(
        h.blockNo(), h.slot(), h.headerHash(), h.prevHash(), h.rawHeader(), new byte[] {0x01});
  }

  /** Build the linked header chain block 0..last (genesis prev = empty). */
  private static List<BlockHeader> chain(int last) {
    List<BlockHeader> hs = new ArrayList<>(last + 1);
    byte[] prev = new byte[0];
    for (int n = 0; n <= last; n++) {
      BlockHeader h = header(n, prev);
      hs.add(h);
      prev = h.headerHash();
    }
    return hs;
  }

  /**
   * A BranchBuilder that turns the fragment's headers into fork blocks (bodies always "fetched").
   */
  private static ChainDbReorgExecutor.BranchBuilder branchBuilder() {
    return budgetedBranchBuilder(Integer.MAX_VALUE);
  }

  /**
   * A BranchBuilder that models the live all-or-nothing fetch budget: a request for MORE than
   * {@code maxPerFetch} headers "times out" and returns empty — exactly as {@code branchBuilderFor}
   * does when {@code bodies.size() != headers.size()} within {@code REORG_FETCH_BUDGET_MILLIS} (4
   * s). A bounded request succeeds.
   */
  private static ChainDbReorgExecutor.BranchBuilder budgetedBranchBuilder(int maxPerFetch) {
    return headers -> {
      if (headers.size() > maxPerFetch) {
        return Optional.empty(); // the bulk fetch exceeds the budget — never completes
      }
      List<ReorgCoordinator.ForkBlock> out = new ArrayList<>(headers.size());
      for (BlockHeader h : headers) {
        out.add(
            new ReorgCoordinator.ForkBlock(
                block(h), new LedgerPoint(h.slot(), h.headerHash()), h.rawHeader()));
      }
      return Optional.of(out);
    };
  }

  private static ChainDb storeThrough(java.nio.file.Path dir, List<BlockHeader> headers, int tip) {
    ChainDb db = new ChainDb(new ImmutableDb(dir.resolve("immutable")), K);
    for (int n = 0; n <= tip; n++) {
      assertTrue(db.addBlock(block(headers.get(n))), "block " + n + " links + is stored");
    }
    assertEquals(tip, db.tip().orElseThrow().blockNo(), "tip before catch-up");
    return db;
  }

  // THE BUG: a pure k-bounded fragment slides its anchor past our tip when a peer is >k ahead, so
  // the
  // reorg executor cannot find a stored common ancestor and rejects the (adoptable, linear)
  // catch-up.
  @Test
  void pureKBoundedWindowCannotAdoptAChainMoreThanKAhead(@TempDir java.nio.file.Path dir) {
    // Our chain is 0..3 (tip 3); the peer's chain is 0..13 — a linear extension 10 blocks (>k)
    // ahead.
    List<BlockHeader> full = chain(13);
    ChainDb db = storeThrough(dir, full, 3);

    // Pure k-bounded window (the pre-#184 behaviour): no committed-chain oracle.
    CandidateFragment frag = new CandidateFragment(full.get(3).headerHash(), h -> true, K);
    for (int n = 4; n <= 13; n++) {
      assertTrue(frag.extend(full.get(n)), "peer header " + n + " validates + links");
    }
    // The window slid: the anchor is above our tip, and no header links to a stored block.
    ChainDbReorgExecutor executor =
        new ChainDbReorgExecutor(db, new ReorgCoordinator(db, null), branchBuilder());
    ChainSelection.Outcome outcome = executor.execute(frag.anchorHash(), frag.headers());
    assertEquals(
        ChainSelection.Outcome.REJECTED_TOO_DEEP,
        outcome,
        "the bug: a >k-ahead linear catch-up is misread as a >k fork and rejected");
    assertEquals(3, db.tip().orElseThrow().blockNo(), "so bean stays wedged at its old tip");
  }

  // THE FIX: with the committed-chain oracle the window holds its anchor at our committed tip, so
  // the
  // executor finds the stored common ancestor (our tip) and adopts the whole >k-ahead chain.
  @Test
  void committedChainAwareWindowAdoptsAChainMoreThanKAhead(@TempDir java.nio.file.Path dir) {
    List<BlockHeader> full = chain(13);
    ChainDb db = storeThrough(dir, full, 3);

    // #184: the committed-chain oracle keeps the anchor at our tip while the un-committed suffix is
    // held. (The suffix is NOT in the store yet — only 0..3 are committed.)
    CandidateFragment frag =
        new CandidateFragment(
            full.get(3).headerHash(), h -> true, K, hash -> db.get(hash).isPresent());
    for (int n = 4; n <= 13; n++) {
      assertTrue(frag.extend(full.get(n)), "peer header " + n + " validates + links");
    }
    assertEquals(
        full.get(3).blockNo(),
        // the anchor block, decoded from the fragment: it is still our committed tip (block 3)
        db.get(frag.anchorHash()).orElseThrow().blockNo(),
        "the anchor is HELD at our committed tip, not slid above it");

    ChainDbReorgExecutor executor =
        new ChainDbReorgExecutor(db, new ReorgCoordinator(db, null), branchBuilder());
    ChainSelection.Outcome outcome = executor.execute(frag.anchorHash(), frag.headers());
    assertEquals(
        ChainSelection.Outcome.SWITCHED,
        outcome,
        "the fix: bean adopts the trusted seed's >k-ahead canonical chain and converges");
    assertEquals(
        13, db.tip().orElseThrow().blockNo(), "bean's committed tip caught up to the peer");
  }

  // ---- LF-3 follow-up: a bulk >k-ahead catch-up must COMMIT in bounded chunks ----

  // THE RESIDUAL BUG (deployed LF-3 exposed it): the anchor-hold keeps the whole >k gap in one
  // fragment, so execute tries to fetch the ENTIRE suffix in one all-or-nothing budget window —
  // which
  // never completes for a large gap → CANNOT_FETCH → the tip never advances (bean pulled 1 GB
  // frozen
  // at one block). Modelled by a builder that fails for a bulk (> budget) request.
  @Test
  void aBulkCatchUpExceedingTheFetchBudgetNeverCommitsWithoutChunking(
      @TempDir java.nio.file.Path dir) {
    List<BlockHeader> full = chain(103); // tip 3, peer 100 blocks ahead — a bulk catch-up
    ChainDb db = storeThrough(dir, full, 3);
    List<BlockHeader> branch = full.subList(4, full.size());
    // DEFAULT chunk (512) > 100, so the whole 100-block suffix is fetched at once — and the budget
    // only serves 10, so the all-or-nothing build returns empty.
    ChainDbReorgExecutor executor =
        new ChainDbReorgExecutor(db, new ReorgCoordinator(db, null), budgetedBranchBuilder(10));
    ChainSelection.Outcome outcome = executor.execute(full.get(3).headerHash(), branch);
    assertEquals(
        ChainSelection.Outcome.CANNOT_FETCH,
        outcome,
        "the bug: one all-or-nothing fetch of the whole gap exceeds the budget and never"
            + " completes");
    assertEquals(3, db.tip().orElseThrow().blockNo(), "so the tip never advances — wedged");
  }

  // THE FIX: cap the forward-catch-up suffix to a fetchable chunk. Each execute commits one chunk
  // and
  // advances the tip; repeated calls converge onto the far-ahead canonical chain.
  @Test
  void aBulkCatchUpCommitsInBoundedChunksAndConverges(@TempDir java.nio.file.Path dir) {
    List<BlockHeader> full = chain(103);
    ChainDb db = storeThrough(dir, full, 3);
    List<BlockHeader> branch = full.subList(4, full.size());
    // The budget serves up to 10 per fetch; cap the adopt chunk at 8 (≤ budget) so every chunk
    // build
    // completes. A genuine reorg is never chunked — this is a pure forward extend of our tip.
    ChainDbReorgExecutor executor =
        new ChainDbReorgExecutor(
            db,
            new ReorgCoordinator(db, null),
            budgetedBranchBuilder(10),
            /* allowDeepRollback= */ false,
            /* maxAdoptChunk= */ 8);
    int guard = 0;
    while (db.tip().orElseThrow().blockNo() < 103 && guard++ < 1000) {
      ChainSelection.Outcome outcome = executor.execute(full.get(3).headerHash(), branch);
      assertEquals(
          ChainSelection.Outcome.SWITCHED, outcome, "each bounded chunk fetches + commits");
    }
    assertEquals(
        103,
        db.tip().orElseThrow().blockNo(),
        "the tip advanced chunk-by-chunk all the way to the far-ahead canonical tip");
    assertTrue(guard <= 15, "converged in ~ceil(100/8) chunks, not thrashing: " + guard);
  }

  // ---- Facet B: prefer the trusted seed's chain at an equal-height divergence ----

  private static final String SEED = "leios-node.play.dev.cardano.org:3001";
  private static final String LEDGER_PEER = "52.58.138.208:3001";

  private static SelectView view(long blockNo, long slot, int vrfSeed) {
    byte[] vrf = new byte[64];
    vrf[0] = (byte) vrfSeed;
    return new SelectView(blockNo, slot, new byte[28], 0L, vrf);
  }

  // Test B: an untrusted --ledger-peers peer and the trusted seed are at the SAME height but a
  // DIFFERENT block (a competing minority fork). Bean must prefer the trusted seed's block, not
  // strand on the untrusted sibling. (The strict-Praos winner here is the untrusted peer.)
  @Test
  void prefersTheTrustedSeedAtAnEqualHeightDivergence() {
    Map<String, SelectView> tips = new LinkedHashMap<>();
    tips.put(LEDGER_PEER, view(17240, 345595, 0x11)); // untrusted, different VRF (a forked sibling)
    tips.put(SEED, view(17240, 345505, 0x22)); // trusted seed's canonical at the same height
    String chosen =
        TrustedPeerReanchorPolicy.preferTrustedSeedAtEqualHeight(LEDGER_PEER, tips, Set.of(SEED));
    assertEquals(SEED, chosen, "bean converges on the trusted seed, not the untrusted fork");
  }

  // A strictly-LONGER untrusted chain still wins (only the equal-height tie is redirected) — the
  // seed
  // is not a throughput gate; an untrusted peer racing ahead on the seed's own chain keeps serving.
  @Test
  void doesNotRedirectWhenTheUntrustedWinnerIsStrictlyLonger() {
    Map<String, SelectView> tips = new LinkedHashMap<>();
    tips.put(LEDGER_PEER, view(17250, 345700, 0x11)); // 10 blocks ahead of the seed
    tips.put(SEED, view(17240, 345505, 0x22));
    String chosen =
        TrustedPeerReanchorPolicy.preferTrustedSeedAtEqualHeight(LEDGER_PEER, tips, Set.of(SEED));
    assertEquals(LEDGER_PEER, chosen, "a strictly-longer chain wins by length regardless of trust");
  }

  // An untrusted peer serving the SEED'S OWN block back (same block) is not a competing fork — keep
  // it (no needless churn onto the seed).
  @Test
  void doesNotRedirectWhenTheUntrustedPeerIsOnTheSeedsChain() {
    SelectView shared = view(17240, 345505, 0x22);
    Map<String, SelectView> tips = new LinkedHashMap<>();
    tips.put(LEDGER_PEER, shared);
    tips.put(SEED, shared);
    String chosen =
        TrustedPeerReanchorPolicy.preferTrustedSeedAtEqualHeight(LEDGER_PEER, tips, Set.of(SEED));
    assertEquals(LEDGER_PEER, chosen, "same block ⇒ not a fork ⇒ no redirect");
  }

  // With no trust anchors (a pure follower / no --peers / --target) the strict-Praos winner is
  // kept.
  @Test
  void keepsTheStrictWinnerWhenThereAreNoTrustAnchors() {
    Map<String, SelectView> tips = new LinkedHashMap<>();
    tips.put(LEDGER_PEER, view(17240, 345595, 0x11));
    tips.put("other:3001", view(17240, 345505, 0x22));
    String chosen =
        TrustedPeerReanchorPolicy.preferTrustedSeedAtEqualHeight(
            LEDGER_PEER, tips, Set.<String>of());
    assertEquals(LEDGER_PEER, chosen, "no trust anchors ⇒ strict Praos is unchanged");
  }
}
