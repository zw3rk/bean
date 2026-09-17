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
import com.zw3rk.bean.consensus.utxo.UtxoBlockDiff;
import com.zw3rk.bean.ledger.conway.Addresses;
import com.zw3rk.bean.ledger.conway.Cert;
import com.zw3rk.bean.ledger.conway.CertState;
import com.zw3rk.bean.ledger.conway.ConwayBlockBody;
import com.zw3rk.bean.ledger.conway.ConwayTx;
import com.zw3rk.bean.ledger.conway.Credential;
import com.zw3rk.bean.ledger.conway.GovState;
import com.zw3rk.bean.ledger.conway.LedgerPoint;
import com.zw3rk.bean.ledger.conway.ProtocolParams;
import com.zw3rk.bean.ledger.conway.RewardAccountView;
import com.zw3rk.bean.ledger.conway.Transaction;
import com.zw3rk.bean.ledger.conway.UtxoEntry;
import com.zw3rk.bean.network.protocols.blockfetch.BlockView;
import com.zw3rk.bean.network.protocols.chainsync.BlockHeader;
import com.zw3rk.bean.storage.ChainExtension;
import com.zw3rk.bean.storage.LedgerHandle;
import java.util.AbstractMap;
import java.util.Arrays;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

/**
 * Exact, bounded validation of a buffered single-peer branch before it becomes canonical. Candidate
 * UTxO/header/reward/cert/governance state is isolated and discarded on rejection; only the header
 * state has an explicit post-switch commit because the other live trackers are advanced by {@link
 * ReorgCoordinator} after the store switch.
 */
public final class SinglePeerValidationWindow {

  public enum Verdict {
    VALID,
    INVALID,
    STATE_UNAVAILABLE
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
  }

  private final HeaderMonitor headers;
  private final MultiForkUtxoSink utxo;
  private final BlockValidator blocks;
  private final LedgerStateTracker accounts;
  private final GovernanceTracker governance;

  public SinglePeerValidationWindow(
      HeaderMonitor headers,
      MultiForkUtxoSink utxo,
      BlockValidator blocks,
      LedgerStateTracker accounts,
      GovernanceTracker governance) {
    this.headers = headers;
    this.utxo = utxo;
    this.blocks = blocks;
    this.accounts = accounts;
    this.governance = governance;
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
    Optional<HeaderMonitor.Candidate> headerCandidate =
        headers.validateCandidate(anchor, candidateHeaders);
    if (headerCandidate.isEmpty()) {
      return Prepared.invalid();
    }

    List<ConwayBlockBody> bodies;
    try {
      bodies =
          branch.stream()
              .map(candidate -> BlockView.decode(candidate.block().rawBlock()))
              .map(ConwayShapedBody::of)
              .toList();
    } catch (RuntimeException malformed) {
      return Prepared.invalid();
    }

    Set<Credential> touchedAccounts = collectAccounts(bodies);
    Set<String> touchedPools = collectPools(bodies);
    Optional<RewardAccountView.Accounts> accountBase =
        touchedAccounts.isEmpty()
            ? Optional.of(new RewardAccountView.Accounts(Set.of(), Map.of(), 0L))
            : accounts == null ? Optional.empty() : accounts.lookupAt(anchor, touchedAccounts);
    if (accountBase.isEmpty()) {
      return Prepared.unavailable();
    }

    boolean touchesGovernance =
        bodies.stream()
            .flatMap(body -> body.transactions().stream())
            .anyMatch(bt -> bt.valid() && bt.decoded() && !bt.tx().governance().isEmpty());
    Optional<GovState> candidateGov =
        governance == null ? Optional.empty() : governance.govStateAt(anchor);
    if (touchesGovernance && candidateGov.isEmpty()) {
      return Prepared.unavailable();
    }

    boolean touchesCertState = !touchedPools.isEmpty() || !touchedAccounts.isEmpty();
    Optional<CertState> candidateCerts =
        accounts == null
            ? Optional.empty()
            : accounts.certStateAt(anchor, touchedAccounts, touchedPools);
    if (touchesCertState && candidateCerts.isEmpty()) {
      return Prepared.unavailable();
    }

    Optional<LedgerHandle> exactAnchor = utxo.handleAt(anchor);
    if (exactAnchor.isEmpty()) {
      return Prepared.unavailable();
    }
    LedgerHandle handle = exactAnchor.orElseThrow();
    CandidateAccounts candidateAccounts = new CandidateAccounts(accountBase.orElseThrow());
    GovState gov = candidateGov.orElse(null);
    CertState certState = candidateCerts.orElse(null);
    for (int i = 0; i < bodies.size(); i++) {
      ConwayBlockBody body = bodies.get(i);
      long epoch = headers.epochOfSlot(branch.get(i).header().slot());
      Optional<ProtocolParams> effectiveParams = blocks.protocolParamsForEpoch(epoch);
      if (effectiveParams.isEmpty()) {
        return Prepared.unavailable();
      }
      ProtocolParams params = effectiveParams.orElseThrow();
      BlockValidator validator =
          blocks.forkFor(new HandleUtxoMap(handle), candidateAccounts, gov, certState, params);
      try {
        if (!validator.check(branch.get(i).header().slot(), body)) {
          return Prepared.invalid();
        }
      } catch (RuntimeException rejected) {
        return Prepared.invalid();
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
      handle = handle.apply(UtxoBlockDiff.of(body), branch.get(i).header().slot());
    }
    HeaderMonitor.Candidate validatedHeaders = headerCandidate.orElseThrow();
    HeaderMonitor.LiveSnapshot previousHeaders = headers.snapshotLiveState();
    return Prepared.valid(
        () -> headers.commitCandidate(validatedHeaders),
        () -> headers.restoreLiveState(previousHeaders));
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
