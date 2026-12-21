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

import com.zw3rk.bean.consensus.runtime.ConwayShapedBody;
import com.zw3rk.bean.consensus.runtime.GovernanceTracker;
import com.zw3rk.bean.consensus.runtime.LedgerStateTracker;
import com.zw3rk.bean.consensus.utxo.MultiForkUtxoSink;
import com.zw3rk.bean.ledger.conway.ConwayBlockBody;
import com.zw3rk.bean.ledger.conway.LedgerPoint;
import com.zw3rk.bean.network.protocols.blockfetch.BlockView;
import com.zw3rk.bean.network.protocols.chainsync.BlockHeader;
import com.zw3rk.bean.storage.ChainExtension;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Optional;

/**
 * Exact, bounded validation of a buffered single-peer branch before it becomes canonical. Candidate
 * UTxO/header/reward/cert/governance state is isolated and discarded on rejection; only the header
 * state has an explicit post-switch commit because the other live trackers are advanced by {@link
 * ReorgCoordinator} after the store switch. The ledger half is {@link AnchoredBranchLedger}, shared
 * with the multi-peer {@link MultiPeerBranchLedgerGate}.
 */
public final class SinglePeerValidationWindow {

  public enum Verdict {
    VALID,
    INVALID,
    STATE_UNAVAILABLE,
    /**
     * P10: the branch certifies an Endorser Block whose closure is not held, so it was not judged.
     * Not a verdict on the branch: the caller keeps it and offers it again (a fetch of the closure
     * is running), and does not switch until it is judged.
     */
    CLOSURE_NOT_HELD
  }

  public record CandidateBlock(ReorgCoordinator.ForkBlock block, BlockHeader header) {}

  public record Prepared(Verdict verdict, Runnable commit, Runnable rollback) {
    static Prepared valid(Runnable commit, Runnable rollback) {
      return new Prepared(Verdict.VALID, commit, rollback);
    }

    static Prepared invalid() {
      return new Prepared(Verdict.INVALID, () -> {}, () -> {});
    }

    static Prepared unavailable() {
      return new Prepared(Verdict.STATE_UNAVAILABLE, () -> {}, () -> {});
    }

    static Prepared closureNotHeld() {
      return new Prepared(Verdict.CLOSURE_NOT_HELD, () -> {}, () -> {});
    }
  }

  private final HeaderMonitor headers;
  private final MultiForkUtxoSink utxo;
  private final BlockValidator blocks;
  private final AnchoredBranchLedger ledger;
  /** R3 C-1: the cert tracker whose ANCESTOR-point round anchors pre-commit monotonicity. */
  private final LedgerStateTracker accounts;

  public SinglePeerValidationWindow(
      HeaderMonitor headers,
      MultiForkUtxoSink utxo,
      BlockValidator blocks,
      LedgerStateTracker accounts,
      GovernanceTracker governance) {
    this(headers, utxo, blocks, accounts, governance, null);
  }

  /**
   * @param closures the certified Endorser Block closures of a candidate branch (P10), on a node
   *     whose adoption folds them; null judges a branch on its ranking blocks alone
   */
  public SinglePeerValidationWindow(
      HeaderMonitor headers,
      MultiForkUtxoSink utxo,
      BlockValidator blocks,
      LedgerStateTracker accounts,
      GovernanceTracker governance,
      BranchClosures closures) {
    this.headers = headers;
    this.utxo = utxo;
    this.blocks = blocks;
    this.accounts = accounts;
    this.ledger =
        new AnchoredBranchLedger(utxo, blocks, accounts, governance).withClosures(closures);
  }

  /** Validate the complete preferred branch from its exact common ancestor. */
  public Prepared prepare(LedgerPoint anchor, long anchorBlockNo, List<CandidateBlock> branch) {
    if (headers == null || utxo == null || blocks == null || !headers.hasCheckpoint(anchor)) {
      return Prepared.unavailable();
    }
    if (!hasExactSuccession(anchor, anchorBlockNo, branch)) {
      return Prepared.invalid();
    }
    List<BlockHeader> candidateHeaders = branch.stream().map(CandidateBlock::header).toList();
    Optional<HeaderMonitor.Candidate> headerCandidate;
    try {
      headerCandidate = headers.validateCandidate(anchor, candidateHeaders);
    } catch (HeaderValidationException rejected) {
      return Prepared.invalid();
    }
    if (headerCandidate.isEmpty()) {
      return Prepared.invalid();
    }

    List<BlockView> views;
    List<ConwayBlockBody> bodies;
    try {
      views =
          branch.stream().map(candidate -> BlockView.decode(candidate.block().rawBlock())).toList();
      bodies = views.stream().map(ConwayShapedBody::of).toList();
    } catch (RuntimeException malformed) {
      return Prepared.invalid();
    }

    // R3 C-1: branch-scoped Peras cert monotonicity, PRE-COMMIT — before the ledger judge and
    // before prepare can return VALID (i.e. before ReorgCoordinator touches ChainDb, the sinks
    // or HeaderMonitor). The running latest anchors at the branch ANCESTOR's on-chain round and
    // threads forward per candidate block; a cert at or below it rejects the whole branch here,
    // leaving the canonical chain exactly as it was. The folded check in LedgerStateTracker
    // remains defense-in-depth.
    if (accounts != null && accounts.perasTrackingEnabled()) {
      var branchLatest = accounts.latestPerasCertRoundNoAt(anchor);
      for (BlockView view : views) {
        var cert = LedgerStateTracker.perasCertRoundOfBlock(view);
        if (cert.isPresent()
            && branchLatest.isPresent()
            && cert.get().compareTo(branchLatest.get()) <= 0) {
          return Prepared.invalid();
        }
        if (cert.isPresent()) {
          branchLatest = cert;
        }
      }
    }

    List<BlockValidator.BranchBlock> ledgerBranch = new ArrayList<>(bodies.size());
    for (int i = 0; i < bodies.size(); i++) {
      // P10: with what a Dijkstra header says about Endorser Blocks (null for a Conway block).
      ledgerBranch.add(
          new BlockValidator.BranchBlock(
              branch.get(i).header().slot(),
              null,
              bodies.get(i),
              BranchClosures.linkOf(views.get(i))));
    }
    AnchoredBranchLedger.Outcome outcome =
        ledger.judge(
            anchor,
            ledgerBranch,
            headers::epochOfSlot,
            (validator, block) ->
                accepts(validator, block.slot(), block.body(), block.closureOnly()));
    if (outcome == AnchoredBranchLedger.Outcome.CLOSURE_NOT_HELD) {
      return Prepared.closureNotHeld();
    }
    if (outcome == AnchoredBranchLedger.Outcome.STATE_UNAVAILABLE
        || outcome == AnchoredBranchLedger.Outcome.BOUNDARY_UNJUDGED) {
      // BOUNDARY_UNJUDGED is only produced when the judge is wired withBoundaryCut(), which this
      // window does not do; fail closed if that ever changes.
      return Prepared.unavailable();
    }
    if (outcome == AnchoredBranchLedger.Outcome.INVALID) {
      return Prepared.invalid();
    }
    HeaderMonitor.Candidate validatedHeaders = headerCandidate.orElseThrow();
    HeaderMonitor.LiveSnapshot previousHeaders = headers.snapshotLiveState();
    return Prepared.valid(
        () -> headers.commitCandidate(validatedHeaders),
        () -> headers.restoreLiveState(previousHeaders));
  }

  /**
   * Whether a block is acceptable to the branch judge. Same outcome as the linear follow, which
   * adopts a block unless {@link BlockValidator#check} throws (X28). A {@code false} return without
   * a throw means every divergence was monitor-only (a monitor-only validator, or a stale {@code
   * ProposalDepositIncorrect} under enforcement). {@code check} has already counted and logged
   * it, so the branch is acceptable: a monitor must never change what is adopted.
   */
  static boolean accepts(BlockValidator validator, long slot, ConwayBlockBody body) {
    return accepts(validator, slot, body, false);
  }

  /**
   * Whether a leg is acceptable to the branch judge. A closure-only leg (an Endorser Block's
   * transactions shown as its certifying block) is judged with closure context: the ranking
   * block's block-level caps never apply to it (upstream measures {@code txSeqBlockBodyL} only).
   */
  static boolean accepts(
      BlockValidator validator, long slot, ConwayBlockBody body, boolean closureOnly) {
    try {
      validator.check(slot, body, closureOnly);
      return true;
    } catch (RuntimeException rejected) {
      return false;
    }
  }

  private static boolean hasExactSuccession(
      LedgerPoint anchor, long anchorBlockNo, List<CandidateBlock> branch) {
    ChainExtension.Parent parent =
        new ChainExtension.Parent(anchorBlockNo, anchor.slot(), anchor.hash());
    for (CandidateBlock candidate : branch) {
      if (candidate == null || candidate.header() == null || candidate.block() == null) {
        return false;
      }
      ReorgCoordinator.ForkBlock fork = candidate.block();
      var stored = fork.stored();
      BlockHeader header = candidate.header();
      if (!ChainExtension.isExtension(
              parent, stored.blockNo(), stored.slotNo(), stored.prevHash(), true, true)
          || header.blockNo() != stored.blockNo()
          || stored.slotNo() != header.slot()
          || fork.point().slot() != header.slot()
          || !Arrays.equals(stored.hash(), header.headerHash())
          || !Arrays.equals(fork.point().hash(), header.headerHash())
          || !Arrays.equals(header.prevHash(), parent.hash())) {
        return false;
      }
      parent = new ChainExtension.Parent(stored.blockNo(), stored.slotNo(), stored.hash());
    }
    return !branch.isEmpty();
  }
}
