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

import com.zw3rk.bean.ledger.conway.LedgerPoint;
import com.zw3rk.bean.network.protocols.chainsync.BlockHeader;
import com.zw3rk.bean.storage.ChainDb;
import com.zw3rk.bean.storage.ImmutableDb.StoredBlock;
import java.util.List;
import java.util.Optional;

/**
 * The concrete {@link ChainSelection.ReorgExecutor}: turns a decided switch into the real
 * fetch-bodies → {@link ChainDb#switchToFork} → roll-and-reapply-sinks sequence, via the {@link
 * ReorgCoordinator} (Stage D1 wiring; the multi-peer stage E reuses it). The header-only branch's
 * bodies are fetched on demand (fetch-on-select, Stage C2) through an injected {@link
 * BranchBuilder} — BlockFetch in production, a stub in tests.
 *
 * <p>Outcome mapping: the common ancestor must still be in the chain store (else the intersection
 * has settled past {@code k} → {@link ChainSelection.Outcome#REJECTED_TOO_DEEP}); bodies that
 * cannot be fetched yield {@link ChainSelection.Outcome#CANNOT_FETCH} (retry later, chain
 * untouched); a coordinator that refuses the switch (a {@code >k} reorg caught by {@code
 * switchToFork}) also yields {@code REJECTED_TOO_DEEP}.
 */
public final class ChainDbReorgExecutor implements ChainSelection.ReorgExecutor {

  /** Fetches the bodies for {@code headers} (oldest-first) and bundles them for the reorg. */
  @FunctionalInterface
  public interface BranchBuilder {
    /** The fork blocks for the headers, or empty if any body could not be fetched. */
    Optional<List<ReorgCoordinator.ForkBlock>> build(List<BlockHeader> headers);
  }

  /**
   * #184 (LF-3 follow-up): the largest forward CATCH-UP suffix adopted in a single {@link #execute}
   * — sized to fetch comfortably within the follow's {@code REORG_FETCH_BUDGET_MILLIS} (4 s)
   * all-or-nothing body fetch. The LF-3 anchor-hold keeps the whole {@code >k}-ahead gap in the
   * candidate fragment, so without a cap a linear catch-up would try to fetch THOUSANDS of bodies
   * in one budget window — which never completes, so the tip never advances (the live LF-3 wedge:
   * bean pulled 1 GB re-fetching the same range while frozen at one block). Adopting a bounded
   * leading chunk commits progress each call; the remainder is adopted on the next call.
   */
  static final int DEFAULT_MAX_ADOPT_CHUNK = 512;

  private final ChainDb chainDb;
  private final ReorgCoordinator coordinator;
  private final BranchBuilder branchBuilder;

  /**
   * #183 (LF-2): permit a fork deeper than {@code k} — for re-anchoring onto an operator-trusted
   * seed's authoritative chain <b>only</b>. An untrusted executor is built with {@code false} and
   * keeps the long-range-attack defense. See {@link TrustedPeerReanchorPolicy}.
   */
  private final boolean allowDeepRollback;

  /** #184 (LF-3): the forward-catch-up chunk bound (see {@link #DEFAULT_MAX_ADOPT_CHUNK}). */
  private final int maxAdoptChunk;

  public ChainDbReorgExecutor(
      ChainDb chainDb, ReorgCoordinator coordinator, BranchBuilder branchBuilder) {
    this(chainDb, coordinator, branchBuilder, false);
  }

  /**
   * @param allowDeepRollback bypass the {@code k} depth-bound so the reorg may fork deeper than
   *     {@code k} — a trusted re-anchor (#183) only. The common ancestor must still be a real
   *     stored block; this never fabricates history.
   */
  public ChainDbReorgExecutor(
      ChainDb chainDb,
      ReorgCoordinator coordinator,
      BranchBuilder branchBuilder,
      boolean allowDeepRollback) {
    this(chainDb, coordinator, branchBuilder, allowDeepRollback, DEFAULT_MAX_ADOPT_CHUNK);
  }

  /**
   * @param maxAdoptChunk the largest forward catch-up suffix adopted in one {@link #execute}
   *     (#184); a genuine rollback-reorg is never chunked. Injectable so a test can pin a small
   *     bound.
   */
  public ChainDbReorgExecutor(
      ChainDb chainDb,
      ReorgCoordinator coordinator,
      BranchBuilder branchBuilder,
      boolean allowDeepRollback,
      int maxAdoptChunk) {
    if (maxAdoptChunk < 1) {
      throw new IllegalArgumentException("maxAdoptChunk must be positive: " + maxAdoptChunk);
    }
    this.chainDb = chainDb;
    this.coordinator = coordinator;
    this.branchBuilder = branchBuilder;
    this.allowDeepRollback = allowDeepRollback;
    this.maxAdoptChunk = maxAdoptChunk;
  }

  @Override
  public ChainSelection.Outcome execute(byte[] anchorFallbackHash, List<BlockHeader> branch) {
    // Bootstrap: an empty chain store (fresh from a snapshot) has no stored ancestor — the branch
    // is
    // the initial chain extending the snapshot anchor (anchorFallbackHash). Add it all, with no
    // sink
    // rollback (the sinks are already at the snapshot point) — a null ancestor point signals that.
    boolean bootstrap = chainDb.tip().isEmpty();

    // Otherwise find the TRUE common ancestor: the deepest branch header already on our chain. For
    // a
    // linear extend it is our current tip (so we roll back nothing and just append the new tail);
    // for a reorg it is the divergence point. Using the fragment's anchor blindly would roll back
    // the whole window on every extend. The anchor is the fallback when none of the branch's
    // headers
    // are on our chain yet (a genuine reorg off a point below them all).
    byte[] ancestorHash = anchorFallbackHash;
    int firstNew = 0;
    LedgerPoint ancestorPoint = null; // null ⇒ bootstrap (no sink rollback)
    if (!bootstrap) {
      for (int i = branch.size() - 1; i >= 0; i--) {
        if (chainDb.get(branch.get(i).headerHash()).isPresent()) {
          ancestorHash = branch.get(i).headerHash();
          firstNew = i + 1;
          break;
        }
      }
      Optional<StoredBlock> ancestor = chainDb.get(ancestorHash);
      if (ancestor.isEmpty()) {
        // The common ancestor is no longer in our store — it settled past k; too deep.
        return ChainSelection.Outcome.REJECTED_TOO_DEEP;
      }
      ancestorPoint = new LedgerPoint(ancestor.get().slotNo(), ancestorHash);
    }

    List<BlockHeader> suffix = branch.subList(firstNew, branch.size());
    if (suffix.isEmpty()) {
      return ChainSelection.Outcome.SWITCHED; // the candidate is already fully on our chain (no-op)
    }

    // #184 (LF-3 follow-up): bound a forward CATCH-UP to a fetchable chunk. When the branch simply
    // EXTENDS our current tip (a linear catch-up — no rollback), the LF-3 anchor-hold keeps the
    // whole
    // >k-ahead gap in the candidate fragment, so this suffix can be THOUSANDS of headers. Building
    // them all in ONE all-or-nothing body fetch never completes within the follow's fetch budget,
    // so
    // the tip never advances and the peer-ahead watchdog re-fetches the same range forever (the
    // live
    // LF-3 wedge: 1 GB pulled while frozen). Adopt the leading chunk and let the next call resume
    // (its ancestor is the just-committed chunk tip) — each chunk is a valid forward extension of
    // the
    // SAME branch, so chunking never fabricates or reorders history. A genuine REORG (the ancestor
    // is
    // BELOW our tip) is NOT chunked: a partial rollback could strand us on a shorter prefix a
    // competing peer then out-scores, churning; those suffixes are bounded by k anyway.
    byte[] ancestor = ancestorHash; // effectively-final copy for the lambda
    boolean rollbackReorg =
        ancestorPoint != null
            && chainDb.tip().map(t -> !java.util.Arrays.equals(t.hash(), ancestor)).orElse(false);
    if (!rollbackReorg && suffix.size() > maxAdoptChunk) {
      suffix = suffix.subList(0, maxAdoptChunk);
    }

    Optional<List<ReorgCoordinator.ForkBlock>> built = branchBuilder.build(suffix);
    if (built.isEmpty()) {
      return ChainSelection.Outcome.CANNOT_FETCH; // bodies unavailable; leave the chain as-is
    }
    boolean switched =
        coordinator.reorg(ancestorHash, ancestorPoint, built.get(), allowDeepRollback);
    return switched ? ChainSelection.Outcome.SWITCHED : ChainSelection.Outcome.REJECTED_TOO_DEEP;
  }
}
