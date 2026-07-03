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

import com.zw3rk.bean.consensus.ChainOrder;
import com.zw3rk.bean.consensus.SelectView;
import com.zw3rk.bean.ledger.conway.LedgerPoint;
import com.zw3rk.bean.network.protocols.chainsync.BlockHeader;
import com.zw3rk.bean.storage.ChainDb;
import com.zw3rk.bean.storage.ImmutableDb.StoredBlock;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Optional;

/**
 * Single-peer fork choice — the {@code --target} follow's counterpart of the multi-peer {@code
 * MultiPeerFollower.selectAndMaybeSwitch} (#170, the real fix for #114).
 *
 * <p><b>The gap it closes.</b> {@link ChainDb#addBlock} extends the CURRENT tip only. On the
 * single-peer follow path, once bean (a producer) forges a block onto its own tip and loses the
 * height race, its tip is a private orphan: the upstream's network blocks fork BELOW that tip (at
 * the forge's parent), so they no longer link and {@link NodeFollower#persistFollowedBlock} skips
 * them ({@code inOurChain=false}). Bean is stranded on its own fork forever — it never sees a
 * ChainSync RollBackward (the peer's cursor simply serves forward from the fork point), and the
 * multi-peer reorg machinery (candidate fragments + {@code selectAndMaybeSwitch}) is not wired on
 * the single-peer path.
 *
 * <p><b>What it does.</b> It <em>accumulates</em> the competing branch the upstream serves that
 * forks below our tip and, once that branch is <em>strictly longer</em> (the Praos longest-chain
 * rule — clause 1 of {@link ChainOrder#preferCandidate}), reorgs onto it through the very same
 * {@link ReorgCoordinator} the multi-peer path uses: roll the {@link ChainDb} back to the fork
 * point, adopt the network branch, and re-fold the derived state (UTxO + CertState) along it. The
 * producer's next {@code mayForge} then reads the reorged (network) tip and forges on it.
 *
 * <p><b>Equal-length ties.</b> At exactly equal height the full Praos order (the VRF tiebreak) is
 * consulted via {@link ChainOrder}, but only when both headers project to a {@link SelectView};
 * otherwise ours is kept (anti-minority-fork, first-seen wins). One side of a real height race
 * always extends, so the strictly-longer rule converges — it is what resolves #114's observed
 * stranding, where bean's tip was hundreds of slots / many blocks behind the network.
 *
 * <p><b>Single-threaded.</b> Instances are used from one follow loop; the accumulation state is not
 * shared. Concurrent forge-thread tip advances are safe: {@link ReorgCoordinator#reorg} and every
 * {@link ChainDb} mutation are internally synchronised, and a reorg rolls back to the fork point
 * regardless of what the forge did in between.
 *
 * <p><b>Deliberately NOT re-run on the reorg path (documented residual):</b> the phase-1 {@code
 * BlockValidator} check and the Praos {@code HeaderMonitor} nonce fold. Both are keyed to <em>our
 * chain's</em> live state (the current tip's UTxO / nonce), so running them against a block that
 * forks below the tip would compare against the wrong state and emit spurious divergences — the
 * multi-peer {@link ReorgCoordinator} likewise does not re-validate a switched branch. The UTxO +
 * CertState re-fold (the correctness-critical part) IS done, by the sink rollback/re-apply.
 */
public final class SinglePeerForkReorg {

  /** The outcome of offering a followed block that did not link to our tip. */
  public enum Result {
    /** Accumulated into the competing branch; not yet strictly preferred, chain untouched. */
    BUFFERED,
    /** The branch became strictly longer (or won the tie) → reorged onto it; tip switched. */
    SWITCHED,
    /** Preferred but the fork is deeper than {@code k} — refused (suspect the peer); untouched. */
    REJECTED_TOO_DEEP,
    /** The block's parent is not on our chain — cannot anchor a fork below our tip; untouched. */
    UNANCHORABLE
  }

  private final ChainDb chainDb;
  private final ReorgCoordinator coordinator;
  private final ChainOrder order;

  // The accumulated competing branch (oldest-first) and its common ancestor on our chain. Empty
  // between reorgs; single-thread state (the follow loop).
  private final List<ReorgCoordinator.ForkBlock> branch = new ArrayList<>();
  private byte[] anchorHash;
  private LedgerPoint anchorPoint;

  public SinglePeerForkReorg(ChainDb chainDb, BlockSink ledger) {
    this.chainDb = chainDb;
    this.coordinator = new ReorgCoordinator(chainDb, ledger);
    this.order = ChainOrder.conway();
  }

  /**
   * Adopt-best-BEFORE-forge (#171) — STUB (red): returns {@link Result#BUFFERED} unconditionally so
   * the regression pins the required behaviour before it exists. Replaced by the real reorg below.
   */
  public synchronized Result adoptBestBeforeForge() {
    return Result.BUFFERED;
  }

  /**
   * Drop any accumulated branch — called after a switch, and when we make progress on our chain.
   */
  public void reset() {
    branch.clear();
    anchorHash = null;
    anchorPoint = null;
  }

  /**
   * Offer a followed (fetched, decoded) block that did NOT link to our tip and is not already in
   * our chain — i.e. a candidate fork below our tip. {@code header} is the block's parsed header
   * (Conway or Dijkstra), used only for the equal-length VRF tiebreak; it may be {@code null}, in
   * which case a tie keeps ours.
   *
   * @return what happened — see {@link Result}. On {@link Result#SWITCHED} the {@link ChainDb} tip
   *     is now the branch tip and the sink has been re-folded along the branch.
   */
  public Result offer(ReorgCoordinator.ForkBlock forkBlock, BlockHeader header) {
    ChainDb.Block block = forkBlock.stored();

    // Idempotent re-delivery of the current branch tip: nothing new to accumulate — re-evaluate the
    // (unchanged) decision so a duplicate never corrupts the branch nor spuriously reorgs.
    if (!branch.isEmpty() && Arrays.equals(branchTipHash(), block.hash())) {
      return decide(header);
    }

    if (!branch.isEmpty() && Arrays.equals(branchTipHash(), block.prevHash())) {
      branch.add(forkBlock); // continuation of the branch we are accumulating
    } else {
      // Start a fresh branch: its parent must be a block on our chain (the fork point below our
      // tip). If it is not, we cannot anchor a reorg — a deeper/unknown fork honest single-peer
      // Praos never serves; report it so the caller falls back to the pre-#170 skip.
      Optional<StoredBlock> anchor = chainDb.get(block.prevHash());
      if (anchor.isEmpty()) {
        reset();
        return Result.UNANCHORABLE;
      }
      reset();
      anchorHash = anchor.get().hash().clone();
      anchorPoint = new LedgerPoint(anchor.get().slotNo(), anchorHash);
      branch.add(forkBlock);
    }
    return decide(header);
  }

  /** Decide whether the accumulated branch is now preferred and, if so, execute the reorg. */
  private Result decide(BlockHeader candHeader) {
    long candBlockNo = branch.getLast().stored().blockNo();
    long ourTipBlockNo = chainDb.tip().map(StoredBlock::blockNo).orElse(-1L);

    boolean prefer;
    if (candBlockNo != ourTipBlockNo) {
      // Praos clause 1 — longest chain. Strictly longer wins; strictly shorter keeps ours. This is
      // era-agnostic (no header decode) and is the operative case for #114 (bean many blocks
      // behind).
      prefer = candBlockNo > ourTipBlockNo;
    } else {
      // Equal length — consult the full Praos order (the VRF/opcert tiebreak) when both headers
      // project; otherwise keep ours (first-seen wins, anti-minority-fork).
      prefer = tiebreakPrefersCandidate(candHeader);
    }
    if (!prefer) {
      return Result.BUFFERED;
    }

    boolean switched = coordinator.reorg(anchorHash, anchorPoint, List.copyOf(branch));
    reset();
    return switched ? Result.SWITCHED : Result.REJECTED_TOO_DEEP;
  }

  /**
   * At equal height, whether the Praos order strictly prefers the candidate over our tip. Both must
   * project to a {@link SelectView} (a parsed Conway/Dijkstra header); a projection failure keeps
   * ours.
   */
  private boolean tiebreakPrefersCandidate(BlockHeader candHeader) {
    if (candHeader == null) {
      return false;
    }
    Optional<SelectView> cand = viewOf(candHeader);
    Optional<SelectView> ours = chainDb.tip().flatMap(t -> decodeView(t.header()));
    return cand.isPresent() && ours.isPresent() && order.preferCandidate(ours.get(), cand.get());
  }

  private byte[] branchTipHash() {
    return branch.getLast().stored().hash();
  }

  /**
   * Project a parsed header into its fork-choice {@link SelectView}. Unlike {@link
   * SelectView#from}, this admits Dijkstra (Leios ranking) headers too — they carry the same
   * 10-field Praos header_body, so the fork-choice fields are all present; {@code SelectView.from}
   * asserts Conway, which would throw on magic-164. Empty for an unparsed era.
   */
  private static Optional<SelectView> viewOf(BlockHeader h) {
    if (!h.isParsed()) {
      return Optional.empty();
    }
    return Optional.of(
        new SelectView(
            h.blockNo(), h.slot(), h.issuerVkeyHash(), h.opcertCounter(), h.vrfOutput()));
  }

  /** Decode a stored ns8 header and project it, or empty if it is unparsed / undecodable. */
  private static Optional<SelectView> decodeView(byte[] ns8Header) {
    try {
      return viewOf(BlockHeader.decode(ns8Header));
    } catch (RuntimeException undecodable) {
      return Optional.empty();
    }
  }
}
