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
 * <p><b>Shared between the follow loop and the forge thread (#171).</b> On the {@code --target}
 * producer path this one instance is shared: the follow loop calls {@link #offer}/{@link #reset} as
 * it accumulates the branch, and the producer calls {@link #adoptBestBeforeForge} right before it
 * reads the tip to build a block. Every public method is therefore {@code synchronized} on this
 * instance, so a follow-side accumulate and a forge-side adopt never interleave a reorg with a
 * block apply against the shared {@link BlockSink}. {@link ReorgCoordinator#reorg} and every {@link
 * ChainDb} mutation are additionally internally synchronised. Lock order is forge {@code ForgeLoop
 * → SinglePeerForkReorg → ChainDb/sink} and follow {@code SinglePeerForkReorg → ChainDb/sink} —
 * acyclic (the follow side never takes the {@code ForgeLoop} monitor), so no deadlock. Off the
 * producer path (a pure follower / other callers) the instance is still used from one thread, and
 * the synchronisation is uncontended.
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
   * Adopt-best-BEFORE-forge (#171) — the forge thread's counterpart of {@link #offer}. Called on
   * the producer thread immediately before it reads {@link ChainDb#tip()} to build a block: it
   * reorgs bean off a stale PRIVATE fork onto the competing network branch the follow loop has
   * accumulated, whenever that branch is <em>at least as long</em> as our current tip. The
   * producer's tip read then sees the network tip and the forged block extends the network chain,
   * not our own fork.
   *
   * <p><b>Why {@code >=} (equal-or-longer), not the strictly-longer Praos rule {@link #offer}
   * uses.</b> {@link #offer} keeps ours at a genuine tie (anti-minority-fork, first-seen wins) —
   * the right rule for a passive follower. But bean here is a single NAT'd edge <em>producer</em>:
   * it self-extends its own fork to equal height faster than the follow reorg can catch up (the
   * #114 100%-orphan strand — "131065 then 131066-on-131065"), and it cannot diffuse that fork, so
   * the network will never adopt it. Keeping an equal-height private fork is a guaranteed orphan;
   * abandoning it to forge on the network chain gives the next block a fair shot. A strictly
   * <em>shorter</em> buffered branch is still refused — right after a forge our own newest block
   * may yet be adopted, so we do not throw it away for a shorter competitor.
   *
   * <p>A non-empty buffered branch means our tip is off the upstream's served chain — on the
   * single-peer path that is precisely our own forge (a block linking to our tip routes normally
   * and resets the buffer; see {@link NodeFollower}). So adopting the branch always means "rejoin
   * the network chain", never "abandon a legitimately-leading tip".
   *
   * @return {@link Result#SWITCHED} if it reorged onto the network branch (tip now the branch tip,
   *     sink re-folded); {@link Result#BUFFERED} if it kept our tip (no branch buffered, or our tip
   *     is genuinely ahead) — forge on our own tip; {@link Result#REJECTED_TOO_DEEP} if the branch
   *     is preferred but forks deeper than {@code k} (untouched — suspect the peer).
   */
  public synchronized Result adoptBestBeforeForge() {
    if (branch.isEmpty()) {
      return Result.BUFFERED; // no competing network branch — forge on our own tip
    }
    long candBlockNo = branch.getLast().stored().blockNo();
    long ourTipBlockNo = chainDb.tip().map(StoredBlock::blockNo).orElse(-1L);
    if (candBlockNo < ourTipBlockNo) {
      return Result.BUFFERED; // our tip is genuinely ahead — keep it, forge on it
    }
    // candBlockNo >= ourTipBlockNo: the network branch is at least as long as our (private) tip —
    // reorg onto it via the same primitive offer/the multi-peer path use, then forge on the result.
    boolean switched = coordinator.reorg(anchorHash, anchorPoint, List.copyOf(branch));
    reset();
    return switched ? Result.SWITCHED : Result.REJECTED_TOO_DEEP;
  }

  /**
   * Drop any accumulated branch — called after a switch, and when we make progress on our chain.
   */
  public synchronized void reset() {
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
  public synchronized Result offer(ReorgCoordinator.ForkBlock forkBlock, BlockHeader header) {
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
