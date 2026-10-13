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

import com.zw3rk.bean.consensus.runtime.GovernanceTracker;
import com.zw3rk.bean.consensus.runtime.LedgerStateTracker;
import com.zw3rk.bean.consensus.utxo.UtxoBlockDiff;
import com.zw3rk.bean.ledger.conway.Addresses;
import com.zw3rk.bean.ledger.conway.Cert;
import com.zw3rk.bean.ledger.conway.CertState;
import com.zw3rk.bean.ledger.conway.CertStateSource;
import com.zw3rk.bean.ledger.conway.ConwayBlockBody;
import com.zw3rk.bean.ledger.conway.ConwayTx;
import com.zw3rk.bean.ledger.conway.Credential;
import com.zw3rk.bean.ledger.conway.GovState;
import com.zw3rk.bean.ledger.conway.LedgerPoint;
import com.zw3rk.bean.ledger.conway.ProtocolParams;
import com.zw3rk.bean.ledger.conway.RewardAccountView;
import com.zw3rk.bean.ledger.conway.Transaction;
import com.zw3rk.bean.ledger.conway.UtxoEntry;
import com.zw3rk.bean.storage.LedgerHandle;
import java.util.AbstractMap;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.function.LongUnaryOperator;

/**
 * Judge an ordered candidate branch against the ledger state at its <b>exact</b> common ancestor,
 * reconstructed read-only from the retained history of the live trackers: the UTxO handle at that
 * point ({@link MultiForkUtxoSink#handleAt}), reward accounts and certificate state ({@link
 * LedgerStateTracker#lookupAt}, {@link LedgerStateTracker#certStateAt}), governance ({@link
 * GovernanceTracker#govStateAt}) and the protocol parameters effective for each block's epoch
 * ({@link BlockValidator#protocolParamsForEpoch}). Nothing live is mutated; the candidate state is
 * discarded when the call returns.
 *
 * <p>Fail-closed: when any state the branch needs is not retained at exactly that point, the answer
 * is {@link Outcome#STATE_UNAVAILABLE}, never a judgement against the live tip.
 *
 * <p>Shared by the single-peer {@link SinglePeerValidationWindow} (where it was written) and the
 * multi-peer {@link MultiPeerBranchLedgerGate} (L-A1). Header validation is deliberately not part
 * of this: the single-peer window runs its own {@link HeaderMonitor} candidate, and on {@code
 * --peers} each candidate header has already passed its peer's {@code PeerHeaderValidator}.
 *
 * <p><b>Protocol major.</b> Each block's validator is a {@link BlockValidator#forkForEpoch} fork,
 * armed with the parameters and the protocol major in force for that block's epoch (L-A4r). A block
 * in an epoch the live tip has not entered yet gets what that boundary enacts when it is already
 * decided: the snapshot's {@code futurePParams} for {@code bootstrapEpoch + 1} ({@link
 * BlockValidator#scheduleProtocolParams}), and the frozen pulser's decided parameters and major for
 * every later boundary ({@link BlockValidator#followFrozenPulser}, L-A4r-AHEAD). If that result is
 * not stored, the branch is {@link Outcome#STATE_UNAVAILABLE}. It is never judged under the latest
 * known parameters. ENFORCE then refuses and MONITOR counts, which is the gate's existing answer
 * for this outcome.
 */
public final class AnchoredBranchLedger {

  /** The ledger's answer for the whole branch. */
  public enum Outcome {
    VALID,
    INVALID,
    STATE_UNAVAILABLE
  }

  /** Judges one block with a validator forked onto the candidate state entering that block. */
  @FunctionalInterface
  public interface BlockJudge {
    /** {@code false} stops the walk with {@link Outcome#INVALID}. */
    boolean accept(BlockValidator fork, BlockValidator.BranchBlock block);
  }

  private final MultiForkUtxoSink utxo;
  private final BlockValidator blocks;
  private final LedgerStateTracker accounts;
  private final GovernanceTracker governance;

  /**
   * @param utxo the selected-fork UTxO sink whose retained handles supply the ancestor UTxO
   * @param blocks the configured validator every per-block fork copies its posture from
   * @param accounts reward-account and certificate history; null ⇒ any branch touching them is
   *     unavailable
   * @param governance governance history; null ⇒ any branch carrying governance is unavailable
   */
  public AnchoredBranchLedger(
      MultiForkUtxoSink utxo,
      BlockValidator blocks,
      LedgerStateTracker accounts,
      GovernanceTracker governance) {
    this.utxo = utxo;
    this.blocks = blocks;
    this.accounts = accounts;
    this.governance = governance;
  }

  /** The point the UTxO sink is currently applied at — the anchor of a bootstrap branch. */
  Optional<LedgerPoint> appliedPoint() {
    return utxo == null ? Optional.empty() : utxo.appliedPoint();
  }

  /**
   * Walk {@code branch} (oldest first) from {@code anchor}, forking a validator onto the candidate
   * state entering each block and asking {@code judge} about it, then folding the block into the
   * candidate UTxO, accounts, governance and certificate state.
   *
   * @param epochOfSlot maps each block's slot to the epoch whose parameters apply to it
   */
  public Outcome judge(
      LedgerPoint anchor,
      List<BlockValidator.BranchBlock> branch,
      LongUnaryOperator epochOfSlot,
      BlockJudge judge) {
    return judge(anchor, branch, epochOfSlot, judge, null);
  }

  /**
   * As {@link #judge(LedgerPoint, List, LongUnaryOperator, BlockJudge)}. A null {@code timing}
   * skips the clock. Otherwise the time in this method that is not phase-1 or phase-2 (those are
   * recorded by {@code judge} when it calls the timed branch judge) is state reconstruction.
   */
  Outcome judge(
      LedgerPoint anchor,
      List<BlockValidator.BranchBlock> branch,
      LongUnaryOperator epochOfSlot,
      BlockJudge judge,
      MultiPeerGateTiming timing) {
    if (timing == null) {
      return judgeUntimed(anchor, branch, epochOfSlot, judge);
    }
    long phaseBefore = timing.phaseNanos();
    long started = System.nanoTime();
    try {
      return judgeUntimed(anchor, branch, epochOfSlot, judge);
    } finally {
      long wall = System.nanoTime() - started;
      long phase = timing.phaseNanos() - phaseBefore;
      timing.addReconstruct(Math.max(0L, wall - phase));
    }
  }

  private Outcome judgeUntimed(
      LedgerPoint anchor,
      List<BlockValidator.BranchBlock> branch,
      LongUnaryOperator epochOfSlot,
      BlockJudge judge) {
    if (utxo == null || blocks == null || anchor == null || epochOfSlot == null) {
      return Outcome.STATE_UNAVAILABLE;
    }
    List<ConwayBlockBody> bodies = branch.stream().map(BlockValidator.BranchBlock::body).toList();
    Set<Credential> touchedAccounts = collectAccounts(bodies);
    Set<String> touchedPools = collectPools(bodies);
    Optional<RewardAccountView.Accounts> accountBase =
        touchedAccounts.isEmpty()
            ? Optional.of(new RewardAccountView.Accounts(Set.of(), Map.of(), 0L))
            : accounts == null ? Optional.empty() : accounts.lookupAt(anchor, touchedAccounts);
    if (accountBase.isEmpty()) {
      return Outcome.STATE_UNAVAILABLE;
    }

    boolean touchesGovernance =
        bodies.stream()
            .flatMap(body -> body.transactions().stream())
            .anyMatch(bt -> bt.valid() && bt.decoded() && !bt.tx().governance().isEmpty());
    Optional<GovState> candidateGov =
        governance == null ? Optional.empty() : governance.govStateAt(anchor);
    if (touchesGovernance && candidateGov.isEmpty()) {
      return Outcome.STATE_UNAVAILABLE;
    }

    // P9: every fork below reads its certificate state from this ONE snapshot (BlockValidator
    // wires it as CertStateSource.fixed, which answers every request with the same value), so it
    // must already hold what a block asks a live source for. That is more than the reward
    // accounts: it is also the DRep of each reg_drep and unreg_drep, whose recorded deposit an
    // unreg_drep must refund exactly (Conway GovCert.hs:234-242).
    Set<Credential> certCredentials = collectCertCredentials(bodies, touchedAccounts);
    boolean touchesCertState = !touchedPools.isEmpty() || !certCredentials.isEmpty();
    Optional<CertState> candidateCerts =
        accounts == null
            ? Optional.empty()
            : accounts.certStateAt(anchor, certCredentials, touchedPools);
    if (touchesCertState && candidateCerts.isEmpty()) {
      return Outcome.STATE_UNAVAILABLE;
    }

    Optional<LedgerHandle> exactAnchor = utxo.handleAt(anchor);
    if (exactAnchor.isEmpty()) {
      return Outcome.STATE_UNAVAILABLE;
    }
    LedgerHandle handle = exactAnchor.orElseThrow();
    CandidateAccounts candidateAccounts = new CandidateAccounts(accountBase.orElseThrow());
    GovState gov = candidateGov.orElse(null);
    CertState certState = candidateCerts.orElse(null);
    for (BlockValidator.BranchBlock block : branch) {
      ConwayBlockBody body = block.body();
      long epoch = epochOfSlot.applyAsLong(block.slot());
      Optional<ProtocolParams> effectiveParams = blocks.protocolParamsForEpoch(epoch);
      // L-A4r: the fork carries the parameters AND the protocol major in force for this block's
      // epoch, not the ones enacted on the live tip now.
      Optional<BlockValidator> fork =
          blocks.forkForEpoch(epoch, new HandleUtxoMap(handle), candidateAccounts, gov, certState);
      if (effectiveParams.isEmpty() || fork.isEmpty()) {
        return Outcome.STATE_UNAVAILABLE;
      }
      ProtocolParams params = effectiveParams.orElseThrow();
      BlockValidator validator = fork.orElseThrow();
      if (!judge.accept(validator, block)) {
        return Outcome.INVALID;
      }
      for (ConwayBlockBody.BlockTransaction transaction : body.transactions()) {
        if (!transaction.valid()) {
          continue;
        }
        if (!transaction.decoded()) {
          // ConwayBlockBody contained a transaction this era's decoder refused. There is no decoded
          // content to fold into the candidate accounts/gov/cert overlays, and refusing the whole
          // branch here would stop the node following a chain the network accepted — the wedge the
          // containment exists to end. Skip it; BlockValidator above already declined to judge it,
          // and the σ fold counts it so leadership stays vetoed.
          continue;
        }
        candidateAccounts.apply(transaction.tx());
        if (gov != null && !transaction.tx().governance().isEmpty()) {
          gov = gov.applyTx(transaction.tx().txId(), transaction.tx().governance());
        }
        if (certState != null && !transaction.tx().certificates().isEmpty()) {
          certState =
              certState.applyCertificates(
                  transaction.tx().certificates(), params.keyDeposit(), params.poolDeposit(), 0L);
        }
      }
      handle = handle.apply(UtxoBlockDiff.of(body), block.slot());
    }
    return Outcome.VALID;
  }

  private static Set<Credential> collectAccounts(List<ConwayBlockBody> bodies) {
    Set<Credential> credentials = new LinkedHashSet<>();
    for (ConwayBlockBody body : bodies) {
      for (ConwayBlockBody.BlockTransaction blockTransaction : body.transactions()) {
        if (!blockTransaction.valid() || !blockTransaction.decoded()) {
          continue; // an undecodable transaction declares no reward accounts we can read
        }
        Transaction transaction = blockTransaction.tx();
        for (Transaction.Withdrawal withdrawal : transaction.withdrawalEntries()) {
          Credential credential = Addresses.rewardAccountCredential(withdrawal.rewardAccount());
          if (credential != null) {
            credentials.add(credential);
          }
        }
        for (Cert cert : transaction.certificates().certs()) {
          switch (cert) {
            case Cert.RegStaking registration -> credentials.add(registration.stake());
            case Cert.RegDeleg registration -> credentials.add(registration.stake());
            case Cert.UnRegStaking deregistration -> credentials.add(deregistration.stake());
            default -> {
              // Other certificates do not change reward-account membership.
            }
          }
        }
        for (com.zw3rk.bean.ledger.conway.Governance.ProposalProcedure proposal :
            transaction.governanceProposals()) {
          Credential credential = Addresses.rewardAccountCredential(proposal.rewardAccount());
          if (credential != null) {
            credentials.add(credential);
          }
        }
      }
    }
    return credentials;
  }

  /**
   * The credentials whose certificate state at the anchor the branch can read: the reward accounts
   * of {@link #collectAccounts}, and what {@link CertStateSource#credentialsFor} names for the
   * branch's transactions. The second set is the one a block asks a live certificate source for.
   * Using it here keeps the fixed snapshot from covering less than that request: it adds the DRep
   * credential of every {@code reg_drep} and {@code unreg_drep}, which is not a reward account and
   * so stays out of the reward-account lookup.
   */
  private static Set<Credential> collectCertCredentials(
      List<ConwayBlockBody> bodies, Set<Credential> touchedAccounts) {
    Set<Credential> credentials = new LinkedHashSet<>(touchedAccounts);
    for (ConwayBlockBody body : bodies) {
      for (ConwayBlockBody.BlockTransaction blockTransaction : body.transactions()) {
        if (!blockTransaction.valid() || !blockTransaction.decoded()) {
          continue; // as in collectAccounts: its certificates are neither read nor applied
        }
        credentials.addAll(CertStateSource.credentialsFor(List.of(blockTransaction.tx())));
      }
    }
    return credentials;
  }

  private static Set<String> collectPools(List<ConwayBlockBody> bodies) {
    Set<String> pools = new LinkedHashSet<>();
    for (ConwayBlockBody body : bodies) {
      for (ConwayBlockBody.BlockTransaction blockTransaction : body.transactions()) {
        if (!blockTransaction.valid() || !blockTransaction.decoded()) {
          continue; // an undecodable transaction declares no pool registrations we can read
        }
        for (Cert cert : blockTransaction.tx().certificates().certs()) {
          if (cert instanceof Cert.PoolRegister registration) {
            pools.add(java.util.HexFormat.of().formatHex(registration.poolId()));
          }
        }
      }
    }
    return pools;
  }

  /** Reward-account overlay retained across all blocks of one candidate branch. */
  private static final class CandidateAccounts implements RewardAccountView {
    private final RewardAccountView.Accounts base;
    private final RewardAccountView.Overlay overlay;

    CandidateAccounts(RewardAccountView.Accounts base) {
      this.base = base;
      this.overlay = new RewardAccountView.Overlay(base);
    }

    void apply(Transaction transaction) {
      overlay.applyValidated(transaction);
    }

    @Override
    public Accounts lookup(Collection<Credential> credentials) {
      Set<Credential> queried = new LinkedHashSet<>(credentials);
      Map<Credential, Long> balances = new LinkedHashMap<>();
      for (Credential credential : queried) {
        if (overlay.isRegistered(credential)) {
          balances.put(credential, overlay.balanceOf(credential));
        }
      }
      return new Accounts(queried, balances, base.version());
    }

    @Override
    public long accountsVersion() {
      return base.version();
    }
  }

  /** On-demand, read-only Map adapter over one immutable candidate handle. */
  private static final class HandleUtxoMap extends AbstractMap<Transaction.Input, UtxoEntry> {
    private final LedgerHandle handle;

    HandleUtxoMap(LedgerHandle handle) {
      this.handle = handle;
    }

    @Override
    public UtxoEntry get(Object key) {
      if (!(key instanceof Transaction.Input input)) {
        return null;
      }
      return handle.get(input.txId(), input.index()).map(ConwayTx::decodeTxOutEntry).orElse(null);
    }

    @Override
    public boolean containsKey(Object key) {
      return get(key) != null;
    }

    @Override
    public int size() {
      throw new UnsupportedOperationException("candidate LedgerHandle view is lookup-only");
    }

    @Override
    public boolean isEmpty() {
      throw new UnsupportedOperationException("candidate LedgerHandle view is lookup-only");
    }

    @Override
    public Set<Entry<Transaction.Input, UtxoEntry>> entrySet() {
      throw new UnsupportedOperationException("candidate LedgerHandle view is lookup-only");
    }
  }
}
