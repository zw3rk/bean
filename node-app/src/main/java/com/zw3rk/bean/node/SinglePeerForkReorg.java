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
import com.zw3rk.bean.consensus.peras.AnchoredFragmentView;
import com.zw3rk.bean.consensus.peras.FragmentPoint;
import com.zw3rk.bean.consensus.peras.PerasChainOrder;
import com.zw3rk.bean.consensus.peras.PerasWeightSnapshot;
import com.zw3rk.bean.consensus.peras.WeightedSelectView;
import com.zw3rk.bean.consensus.runtime.BlockSink;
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
 * <p><b>Equal-length ties — two policies.</b> On a pure follower / multi-peer path the full Praos
 * order (the VRF tiebreak) is consulted via {@link ChainOrder} when both headers project to a
 * {@link SelectView}; otherwise ours is kept (anti-minority-fork, first-seen wins). On the
 * single-peer <em>producer</em> path (the {@code abandonOwnForkAtEqualHeight} policy, #171) an
 * equal-height buffered branch is instead <b>always preferred</b>: there, a buffered branch is by
 * construction the network's chain and our equal-height tip is by construction our own forge (a
 * block that links to our tip routes normally and resets the buffer — see {@link NodeFollower}), so
 * keeping it is a guaranteed orphan (a NAT'd edge producer cannot diffuse it). Abandoning it as
 * soon as the network produces its competing block at equal height — rather than waiting for the
 * branch to grow strictly longer (the #114 starvation, where bean self-extended its fork to equal
 * height faster than the follow reorg caught up) — rejoins the network chain so the next forge gets
 * a fair shot. One side of a real height race always extends, so the rule converges regardless.
 *
 * <p><b>Threading — all sink mutation stays on the follow loop (the #171 live-safety
 * invariant).</b> {@link #offer}, {@link #decide} and {@link #reset} — the only methods that reorg
 * (mutate the shared {@link BlockSink} through the {@link ReorgCoordinator}) — run <em>solely</em>
 * on the one follow loop, exactly as in #170; they are not synchronised because no other thread
 * calls them. The producer thread NEVER reorgs here: it only reads {@link
 * #forgeShouldDeferToNetworkBranch}, a lock-free {@code volatile} snapshot the follow loop
 * publishes, so it can decide whether to defer a forge without ever entering the sink apply path.
 * This is deliberate: the reverted first #171 attempt drove the reorg from the forge thread, and a
 * forge-thread {@code sink.rollbackTo} + re-apply racing the follow loop's apply/diff threw inside
 * {@code MultiForkUtxoSink.diffOf} (the sink's own {@code synchronized} methods serialise
 * same-thread access, but the forge thread reading the non-sink-guarded Endorser-Block tx source
 * while decoding corrupted it), killed the follow thread, and wedged the live node. Keeping the
 * forge thread strictly read-only removes that hazard by construction. See {@code
 * Regression_171_forge_reorg_sink_concurrency}.
 *
 * <p><b>Validation before visibility (H-01).</b> Production construction supplies a {@link
 * SinglePeerValidationWindow}. Once a branch becomes preferred, that window reconstructs exact
 * bounded ancestor state and validates the complete candidate header/ledger progression in
 * isolation. An invalid branch, or one whose exact state has fallen outside the retained window, is
 * rejected before {@link ReorgCoordinator} mutates the chain or sinks. Candidate nonce/op-cert
 * state becomes live only after the coordinated switch succeeds.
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
    /** The branch would exceed its cumulative retained-byte ceiling; reset without retaining it. */
    REJECTED_TOO_LARGE,
    /** The block's parent is not on our chain — cannot anchor a fork below our tip; untouched. */
    UNANCHORABLE,
    /** The preferred branch failed exact header/ledger validation; chain and sinks untouched. */
    REJECTED_INVALID,
    /** Exact ancestor validation state was outside the bounded window; fail closed. */
    REJECTED_STATE_UNAVAILABLE,
    /**
     * The preferred branch certifies an Endorser Block whose closure is not held, so it could not
     * be judged yet. The chain is untouched and the branch stays buffered: a fetch of the closure
     * is running, and the next offered block of the branch has it judged again.
     */
    HELD_FOR_CLOSURE
  }

  private final ChainDb chainDb;
  private final ReorgCoordinator coordinator;
  private final ChainOrder order;

  /**
   * Peras Wave P2: live weight-snapshot source for the weighted {@code decide} branch. Defaults to
   * {@link PerasWeightSnapshot#EMPTY} (legacy raw-{@code blockNo} decide, byte-identical) via the
   * existing constructors; a {@code --peras} wiring supplies the cert-store-backed snapshot.
   */
  private final java.util.function.Supplier<PerasWeightSnapshot> perasSnapshots;

  private final SinglePeerValidationWindow validationWindow;

  /**
   * #171 single-peer producer policy: at exactly equal height, abandon our own (un-diffusable)
   * forge for the buffered network branch instead of applying the VRF tiebreak. True only on the
   * single-peer producer path; false for a pure follower / multi-peer (which keep strict Praos).
   */
  private final boolean abandonOwnForkAtEqualHeight;

  /**
   * Current deployed maximum retained bytes for one valid block: a 16 KiB ChainSync header plus the
   * 90,112-byte block body held twice (the stored form and the sink reapply form). Multiplying by
   * {@code k} admits a full, maximum-sized valid rollback window while bounding adversarial
   * cumulative retention. The explicit constructor below is a package-visible test seam.
   */
  private static final long MAX_RETAINED_BYTES_PER_BLOCK = 16L * 1024L + 2L * 90_112L;

  private final long maxRetainedBytes;

  // The accumulated competing branch (oldest-first) and its common ancestor on our chain. Empty
  // between reorgs; single-thread state (the follow loop).
  private final List<ReorgCoordinator.ForkBlock> branch = new ArrayList<>();
  private final List<BlockHeader> branchHeaders = new ArrayList<>();
  private byte[] anchorHash;
  private LedgerPoint anchorPoint;
  private long anchorBlockNo = -1L;
  private long retainedBytes;
  // Constant-size tombstone for a rejected branch. A peer may keep streaming its descendants
  // after the first pre-retention rejection; remember only the last hash so every continuation is
  // rejected consistently without retaining any header/body bytes.
  private byte[] rejectedBranchTipHash;
  private Result rejectedBranchResult;

  /**
   * #171: the block number of the currently-buffered network branch tip, or {@code -1} when no
   * branch is buffered. Published by the follow loop on every {@link #offer}/{@link #reset}; read
   * lock-free by the producer thread in {@link #forgeShouldDeferToNetworkBranch}. {@code volatile}
   * so the producer thread sees the follow loop's latest write with no lock — the forge thread
   * never touches {@link #branch} or the sink, only this snapshot.
   */
  private volatile long bufferedBranchTipBlockNo = -1L;

  /**
   * Peras CRITICAL-6: true iff the weighted snapshot is empty or the buffered branch is at least as
   * heavy as ours. Published by the follow loop alongside {@link #bufferedBranchTipBlockNo}; gates
   * {@link #forgeShouldDeferToNetworkBranch} so a heavier boosted chain is never forge-suppressed
   * by a longer-but-lighter buffered fork.
   */
  private volatile boolean bufferedBranchNotLighter = true;

  /** Set by {@link #ourSuffixView} when our suffix exceeds k; consumed by {@link #decide}. */
  private boolean ourSuffixTooDeep;

  /** A pure follower / multi-peer reorg (strict Praos VRF tiebreak at equal height). */
  public SinglePeerForkReorg(ChainDb chainDb, BlockSink ledger) {
    this(chainDb, ledger, false);
  }

  /**
   * @param abandonOwnForkAtEqualHeight #171: on the single-peer producer path, prefer an
   *     equal-height buffered network branch over our own forge (see the class doc). Off (strict
   *     Praos) for a pure follower / multi-peer.
   */
  public SinglePeerForkReorg(
      ChainDb chainDb, BlockSink ledger, boolean abandonOwnForkAtEqualHeight) {
    this(chainDb, ledger, abandonOwnForkAtEqualHeight, null);
  }

  public SinglePeerForkReorg(
      ChainDb chainDb,
      BlockSink ledger,
      boolean abandonOwnForkAtEqualHeight,
      SinglePeerValidationWindow validationWindow) {
    this(
        chainDb,
        ledger,
        abandonOwnForkAtEqualHeight,
        validationWindow,
        Math.multiplyExact((long) chainDb.maxRollbackDepth() + 1L, MAX_RETAINED_BYTES_PER_BLOCK));
  }

  SinglePeerForkReorg(
      ChainDb chainDb,
      BlockSink ledger,
      boolean abandonOwnForkAtEqualHeight,
      long maxRetainedBytes) {
    this(chainDb, ledger, abandonOwnForkAtEqualHeight, null, maxRetainedBytes);
  }

  SinglePeerForkReorg(
      ChainDb chainDb,
      BlockSink ledger,
      boolean abandonOwnForkAtEqualHeight,
      SinglePeerValidationWindow validationWindow,
      long maxRetainedBytes) {
    this(
        chainDb,
        ledger,
        abandonOwnForkAtEqualHeight,
        validationWindow,
        maxRetainedBytes,
        () -> PerasWeightSnapshot.EMPTY);
  }

  /**
   * Peras Wave P2: as the package-visible test-seam constructor, plus the live weight snapshot.
   * With an empty snapshot {@link #decide} is byte-identical to legacy.
   */
  public SinglePeerForkReorg(
      ChainDb chainDb,
      BlockSink ledger,
      boolean abandonOwnForkAtEqualHeight,
      SinglePeerValidationWindow validationWindow,
      java.util.function.Supplier<PerasWeightSnapshot> perasSnapshots) {
    this(
        chainDb,
        ledger,
        abandonOwnForkAtEqualHeight,
        validationWindow,
        Math.multiplyExact((long) chainDb.maxRollbackDepth() + 1L, MAX_RETAINED_BYTES_PER_BLOCK),
        perasSnapshots);
  }

  SinglePeerForkReorg(
      ChainDb chainDb,
      BlockSink ledger,
      boolean abandonOwnForkAtEqualHeight,
      SinglePeerValidationWindow validationWindow,
      long maxRetainedBytes,
      java.util.function.Supplier<PerasWeightSnapshot> perasSnapshots) {
    if (maxRetainedBytes < 0) {
      throw new IllegalArgumentException("maxRetainedBytes must be non-negative");
    }
    this.chainDb = chainDb;
    this.coordinator = new ReorgCoordinator(chainDb, ledger);
    this.order = ChainOrder.conway();
    this.perasSnapshots = perasSnapshots == null ? () -> PerasWeightSnapshot.EMPTY : perasSnapshots;
    this.validationWindow = validationWindow;
    this.abandonOwnForkAtEqualHeight = abandonOwnForkAtEqualHeight;
    this.maxRetainedBytes = maxRetainedBytes;
  }

  /** The live Peras weight snapshot (never null; EMPTY when Peras is off). */
  PerasWeightSnapshot perasWeightSnapshot() {
    PerasWeightSnapshot snapshot = perasSnapshots.get();
    return snapshot == null ? PerasWeightSnapshot.EMPTY : snapshot;
  }

  /**
   * Drop any accumulated branch — called after a switch, and when we make progress on our chain.
   */
  public void reset() {
    branch.clear();
    branchHeaders.clear();
    anchorHash = null;
    anchorPoint = null;
    anchorBlockNo = -1L;
    retainedBytes = 0L;
    rejectedBranchTipHash = null;
    rejectedBranchResult = null;
    bufferedBranchTipBlockNo = -1L; // no competing branch buffered — publish to the forge thread
    bufferedBranchNotLighter = true;
  }

  /**
   * Read-only (#171 live-safe) forge-side decision: whether the producer should DEFER this forge
   * slot to the follow loop's reorg rather than build another block. Returns {@code true} iff the
   * single-peer producer abandon policy is active AND the follow loop currently has a competing
   * network branch buffered.
   *
   * <p><b>Why "a branch is buffered" is the right condition.</b> On the single-peer path a branch
   * is buffered only when a followed block did not link to our tip — i.e. our tip is OFF the
   * upstream's served chain, which (the upstream serves one chain) means our tip is our own forge.
   * Under the equal-height abandon policy, an equal-or-longer competing branch switches us
   * immediately, so a branch only <em>persists</em> in the buffer when it is still strictly shorter
   * — precisely the "we self-extended our private fork ahead of the network" case (the #114
   * starvation / a double-leader-slot run). Building yet another block there just deepens a
   * guaranteed orphan; skipping lets the network catch up so the follow loop switches us at equal
   * height, and the next leader slot forges on the network tip. Once we relink to the network chain
   * the follow loop {@link #reset}s the buffer, so this stops deferring.
   *
   * <p><b>Lock-free and side-effect-free.</b> Reads only the {@code volatile} {@link
   * #bufferedBranchTipBlockNo} the follow loop publishes — it NEVER touches {@link #branch}, the
   * {@link ReorgCoordinator}, or the sink. This is the whole point of the redesign: the forge
   * thread must not enter the sink apply path (the reverted first #171 wedged the live node doing
   * exactly that). A momentary skew vs the follow loop costs at most one wrong skip/forge decision,
   * which is harmless.
   */
  public boolean forgeShouldDeferToNetworkBranch() {
    // A competing network branch buffered ⇒ our tip is an un-diffusable private fork the follow
    // loop
    // is racing to replace. Volatile read published by the follow loop; false when the policy is
    // off
    // (pure follower / multi-peer) or no branch is buffered.
    return abandonOwnForkAtEqualHeight && bufferedBranchTipBlockNo >= 0 && bufferedBranchNotLighter;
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

    if (rejectedBranchTipHash != null && Arrays.equals(rejectedBranchTipHash, block.prevHash())) {
      rejectedBranchTipHash = block.hash().clone();
      return rejectedBranchResult;
    }

    // Idempotent re-delivery of the current branch tip: nothing new to accumulate — re-evaluate the
    // (unchanged) decision so a duplicate never corrupts the branch nor spuriously reorgs.
    if (!branch.isEmpty() && Arrays.equals(branchTipHash(), block.hash())) {
      Result r = decide(header);
      publishBufferedTip();
      return r;
    }

    if (!branch.isEmpty() && Arrays.equals(branchTipHash(), block.prevHash())) {
      if (!retain(forkBlock, header)) {
        return rejectRetentionLimit(block.hash());
      }
    } else {
      // Start a fresh branch: its parent must be a block on our chain (the fork point below our
      // tip). If it is not, we cannot anchor a reorg — a deeper/unknown fork honest single-peer
      // Praos never serves; report it so the caller falls back to the pre-#170 skip.
      Optional<StoredBlock> anchor = chainDb.get(block.prevHash());
      if (anchor.isEmpty()) {
        reset(); // publishes bufferedBranchTipBlockNo = -1
        return Result.UNANCHORABLE;
      }
      long ourTipBlockNo = chainDb.tip().map(StoredBlock::blockNo).orElse(anchor.get().blockNo());
      if (ourTipBlockNo - anchor.get().blockNo() > chainDb.maxRollbackDepth()) {
        reset();
        return rejectWithoutRetention(block.hash(), Result.REJECTED_TOO_DEEP);
      }
      reset();
      anchorHash = anchor.get().hash().clone();
      anchorPoint = new LedgerPoint(anchor.get().slotNo(), anchorHash);
      anchorBlockNo = anchor.get().blockNo();
      if (!retain(forkBlock, header)) {
        return rejectRetentionLimit(block.hash());
      }
    }
    Result r = decide(header);
    // Publish the buffered network-branch tip height to the forge thread (or -1 if decide switched
    // and reset the branch). Lock-free hand-off — the forge thread reads this volatile, never the
    // branch itself.
    publishBufferedTip();
    return r;
  }

  /** Retain one new branch block only when both the count and cumulative-byte bounds allow it. */
  private boolean retain(ReorgCoordinator.ForkBlock forkBlock, BlockHeader header) {
    if (branch.size() > chainDb.maxRollbackDepth()) {
      return false;
    }
    long bytes = retainedBytes(forkBlock);
    if (bytes > maxRetainedBytes - retainedBytes) {
      return false;
    }
    branch.add(forkBlock);
    branchHeaders.add(header);
    retainedBytes += bytes;
    return true;
  }

  private Result rejectRetentionLimit(byte[] rejectedTip) {
    boolean tooDeep = branch.size() > chainDb.maxRollbackDepth();
    reset();
    Result result = tooDeep ? Result.REJECTED_TOO_DEEP : Result.REJECTED_TOO_LARGE;
    return rejectWithoutRetention(rejectedTip, result);
  }

  private Result rejectWithoutRetention(byte[] rejectedTip, Result result) {
    rejectedBranchTipHash = rejectedTip == null ? null : rejectedTip.clone();
    rejectedBranchResult = result;
    return result;
  }

  private static long retainedBytes(ReorgCoordinator.ForkBlock forkBlock) {
    ChainDb.Block stored = forkBlock.stored();
    return (long) stored.header().length + stored.body().length + forkBlock.rawBlock().length;
  }

  int bufferedBlockCount() {
    return branch.size();
  }

  long bufferedBytes() {
    return retainedBytes;
  }

  /** Publish the current buffered-branch tip height (−1 if none) for the forge thread to read. */
  private void publishBufferedTip() {
    // Publish the WEIGHT gate BEFORE the height: forgeShouldDeferToNetworkBranch reads
    // bufferedBranchTipBlockNo first, so a fresh height must never be seen with stale weight
    // state from the previous branch.
    bufferedBranchNotLighter = computeBufferedBranchNotLighter();
    bufferedBranchTipBlockNo = branch.isEmpty() ? -1L : branch.getLast().stored().blockNo();
  }

  /** Empty snapshot (or unbuildable views) preserves legacy defer; otherwise branch >= ours. */
  private boolean computeBufferedBranchNotLighter() {
    PerasWeightSnapshot snapshot = perasWeightSnapshot();
    if (snapshot.isEmpty() || branch.isEmpty() || anchorHash == null) {
      return true;
    }
    try {
      Optional<AnchoredFragmentView> ours = ourSuffixView();
      Optional<AnchoredFragmentView> cand = branchView();
      if (ours.isEmpty() || cand.isEmpty()) {
        return true; // fail to legacy defer rather than forge blind onto a competing branch
      }
      Optional<long[]> totals =
          PerasChainOrder.normalizedTotalWeights(snapshot, ours.orElseThrow(), cand.orElseThrow());
      if (totals.isEmpty()) {
        return true;
      }
      // Follow-up: deferral is gated on OUR boost — with ourBoost == 0 the buffered branch is
      // known-losing only by height (the #171 private-fork case), so defer regardless of weight
      // (an unrelated cert elsewhere must not disable #171). Only a BOOSTED our-tip suppresses
      // deferral, and then only when the branch is actually lighter than our boosted total.
      long ourBoost =
          WeightedSelectView.of(snapshot, ours.orElseThrow())
              .map(WeightedSelectView::weightBoost)
              .orElse(0L);
      if (ourBoost == 0L) {
        return true;
      }
      return Long.compareUnsigned(totals.orElseThrow()[1], totals.orElseThrow()[0]) >= 0;
    } catch (RuntimeException viewFailure) {
      return true;
    }
  }

  /** Decide whether the accumulated branch is now preferred and, if so, execute the reorg. */
  private Result decide(BlockHeader candHeader) {
    long candBlockNo = branch.getLast().stored().blockNo();
    long ourTipBlockNo = chainDb.tip().map(StoredBlock::blockNo).orElse(-1L);

    // Peras Wave P2 AUDIT: the raw-blockNo clauses below (longer wins / shorter refused /
    // equal-height abandon) are correct ONLY with an empty snapshot. With boosts, a shorter
    // branch can be heavier (must switch — legacy clause 1 would refuse it forever) and our
    // equal-height tip can be heavier (legacy abandon would drop it for a lighter branch). The
    // weighted pre-check decides whenever fragment views are buildable; the length-based k cap
    // was already enforced at offer() (anchor depth), so CON-22 is unchanged. Unbuildable views
    // (unparsed tip header) fall through to legacy exactly.
    Optional<Boolean> weighted = weightedPrefer(candHeader);
    if (ourSuffixTooDeep) {
      reset();
      return Result.REJECTED_TOO_DEEP;
    }

    boolean prefer;
    if (weighted.isPresent()) {
      prefer = weighted.get();
    } else if (candBlockNo != ourTipBlockNo) {
      // Praos clause 1 — longest chain. Strictly longer wins; strictly shorter keeps ours. This is
      // era-agnostic (no header decode) and is the operative case for #114 (bean many blocks
      // behind). Applies to BOTH policies: a strictly-shorter network branch is refused even under
      // abandon (our newest block may yet be adopted — do not throw it away for a shorter one).
      prefer = candBlockNo > ourTipBlockNo;
    } else if (abandonOwnForkAtEqualHeight) {
      // #171 single-peer producer: equal height and a branch buffered ⇒ our tip is our own
      // un-diffusable forge and the branch is the network's chain (a linking block would have
      // routed normally and reset the buffer). Keeping our fork is a guaranteed orphan; abandon it
      // now — as soon as the network matches our height — so the producer forges on the network
      // chain, not its stale private fork (the #114 100%-orphan strand). No wait for strictly
      // longer (the starvation the reverted first #171 tried to close on the forge thread instead).
      prefer = true;
    } else {
      // Pure follower / multi-peer: the strict Praos order (the VRF/opcert tiebreak) when both
      // headers project; otherwise keep ours (first-seen wins, anti-minority-fork).
      prefer = tiebreakPrefersCandidate(candHeader);
    }
    if (!prefer) {
      return Result.BUFFERED;
    }

    SinglePeerValidationWindow.Prepared prepared = null;
    if (validationWindow != null) {
      List<SinglePeerValidationWindow.CandidateBlock> candidates = new ArrayList<>(branch.size());
      for (int i = 0; i < branch.size(); i++) {
        candidates.add(
            new SinglePeerValidationWindow.CandidateBlock(branch.get(i), branchHeaders.get(i)));
      }
      prepared = validationWindow.prepare(anchorPoint, anchorBlockNo, candidates);
      if (prepared.verdict() == SinglePeerValidationWindow.Verdict.CLOSURE_NOT_HELD) {
        // Hold the switch (owner ruling of 2026-10-13): not judged is not rejected. Dropping the
        // branch here would leave nothing to judge once the closure arrives; a single peer serves
        // each block once.
        return Result.HELD_FOR_CLOSURE;
      }
      if (prepared.verdict() != SinglePeerValidationWindow.Verdict.VALID) {
        Result rejected =
            prepared.verdict() == SinglePeerValidationWindow.Verdict.INVALID
                ? Result.REJECTED_INVALID
                : Result.REJECTED_STATE_UNAVAILABLE;
        byte[] rejectedTip = branch.isEmpty() ? null : branch.getLast().stored().hash();
        reset();
        return rejected == Result.REJECTED_INVALID
            ? rejectWithoutRetention(rejectedTip, rejected)
            : rejected;
      }
    }
    try {
      boolean switched =
          prepared == null
              ? coordinator.reorg(anchorHash, anchorPoint, List.copyOf(branch))
              : coordinator.reorg(
                  anchorHash,
                  anchorPoint,
                  List.copyOf(branch),
                  prepared.commit(),
                  prepared.rollback());
      return switched ? Result.SWITCHED : Result.REJECTED_TOO_DEEP;
    } finally {
      reset();
    }
  }

  /**
   * Peras Wave P2 weighted preference over the common anchor (the buffered branch's fork point):
   * heavier total weight wins; lighter never abandons our (possibly boosted) tip — including under
   * the equal-height producer abandon, which fires only at EQUAL total weight; equal weight defers
   * to the legacy equal-height policy (abandon, else the Praos tiebreak). Empty when the snapshot
   * is empty or a tip view cannot be projected (unparsed header) — the caller then runs the legacy
   * clauses byte-for-byte.
   */
  private Optional<Boolean> weightedPrefer(BlockHeader candHeader) {
    ourSuffixTooDeep = false;
    PerasWeightSnapshot snapshot = perasWeightSnapshot();
    if (snapshot.isEmpty() || branch.isEmpty() || anchorHash == null) {
      return Optional.empty();
    }
    Optional<AnchoredFragmentView> ours = ourSuffixView();
    Optional<AnchoredFragmentView> cand = branchView();
    if (ours.isEmpty() || cand.isEmpty()) {
      return Optional.empty();
    }
    Optional<long[]> totals =
        PerasChainOrder.normalizedTotalWeights(snapshot, ours.orElseThrow(), cand.orElseThrow());
    if (totals.isEmpty()) {
      return Optional.empty(); // same anchor by construction — defensive fall-through to legacy
    }
    long[] pair = totals.orElseThrow();
    int cmp = Long.compareUnsigned(pair[1], pair[0]);
    if (cmp > 0) {
      return Optional.of(true); // heavier (incl. shorter-but-heavier): switch once validated
    }
    if (cmp < 0) {
      return Optional.of(false); // lighter: never abandon our heavier chain for it
    }
    // Equal total weight: the producer abandon owns the tie; otherwise delegate to the weighted
    // Praos tiebreak (PerasChainOrder equalizes blockNo before VRF/opcert), never raw blockNo.
    if (abandonOwnForkAtEqualHeight) {
      return Optional.of(true);
    }
    Optional<WeightedSelectView> oursW = WeightedSelectView.of(snapshot, ours.orElseThrow());
    Optional<WeightedSelectView> candW = WeightedSelectView.of(snapshot, cand.orElseThrow());
    if (oursW.isPresent() && candW.isPresent()) {
      return Optional.of(
          new PerasChainOrder(order).preferCandidate(oursW.orElseThrow(), candW.orElseThrow()));
    }
    return Optional.of(tiebreakPrefersCandidate(candHeader));
  }

  /** Our suffix after the branch anchor, walked from ChainDb (bounded by the rollback depth). */
  private Optional<AnchoredFragmentView> ourSuffixView() {
    Optional<StoredBlock> anchor = chainDb.get(anchorHash);
    if (anchor.isEmpty()) {
      return Optional.empty();
    }
    FragmentPoint anchorPoint =
        new FragmentPoint(
            anchor.orElseThrow().slotNo(),
            anchor.orElseThrow().hash(),
            anchor.orElseThrow().blockNo());
    List<FragmentPoint> points = new ArrayList<>();
    StoredBlock lastWalked = null;
    byte[] cursor = anchorHash;
    int k = chainDb.maxRollbackDepth();
    while (true) {
      Optional<StoredBlock> next = chainDb.next(cursor);
      if (next.isEmpty()) {
        break;
      }
      if (points.size() > k) {
        ourSuffixTooDeep = true;
        return Optional.empty();
      }
      StoredBlock block = next.orElseThrow();
      points.add(new FragmentPoint(block.slotNo(), block.hash(), block.blockNo()));
      lastWalked = block;
      cursor = block.hash();
    }
    if (points.size() > k) {
      ourSuffixTooDeep = true;
      return Optional.empty();
    }
    if (points.isEmpty()) {
      return Optional.of(AnchoredFragmentView.emptyAt(Optional.of(anchorPoint)));
    }
    // Decode the tip view from the LAST WALKED block — never a separate chainDb.tip() read, so a
    // concurrent self-forge cannot tear the view from the walked points.
    Optional<SelectView> tipView = decodeView(lastWalked.header());
    if (tipView.isEmpty()) {
      return Optional.empty();
    }
    return Optional.of(new AnchoredFragmentView(Optional.of(anchorPoint), points, tipView));
  }

  /** The buffered branch as an anchored fragment view (anchor = the fork point on our chain). */
  private Optional<AnchoredFragmentView> branchView() {
    Optional<StoredBlock> anchor = chainDb.get(anchorHash);
    if (anchor.isEmpty() || branch.isEmpty()) {
      return Optional.empty();
    }
    FragmentPoint anchorPoint =
        new FragmentPoint(
            anchor.orElseThrow().slotNo(),
            anchor.orElseThrow().hash(),
            anchor.orElseThrow().blockNo());
    List<FragmentPoint> points = new ArrayList<>(branch.size());
    for (ReorgCoordinator.ForkBlock forkBlock : branch) {
      ChainDb.Block stored = forkBlock.stored();
      points.add(new FragmentPoint(stored.slotNo(), stored.hash(), stored.blockNo()));
    }
    BlockHeader lastHeader = branchHeaders.get(branchHeaders.size() - 1);
    if (lastHeader == null) {
      return Optional.empty();
    }
    Optional<SelectView> tipView = viewOf(lastHeader);
    if (tipView.isEmpty()) {
      return Optional.empty();
    }
    return Optional.of(new AnchoredFragmentView(Optional.of(anchorPoint), points, tipView));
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
