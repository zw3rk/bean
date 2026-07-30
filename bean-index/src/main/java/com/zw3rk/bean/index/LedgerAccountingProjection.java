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
package com.zw3rk.bean.index;

import com.zw3rk.bean.index.http.scan.ScanGovApi;
import com.zw3rk.bean.index.http.scan.ScanGovApi.ActionVotingPower;
import com.zw3rk.bean.index.http.scan.ScanGovApi.CommitteeMemberSnapshot;
import com.zw3rk.bean.index.http.scan.ScanGovApi.CommitteeSnapshot;
import com.zw3rk.bean.ledger.conway.api.LedgerAccountingProvider;
import com.zw3rk.bean.ledger.conway.api.LedgerAccountingProvider.AccountView;
import com.zw3rk.bean.ledger.conway.api.LedgerAccountingProvider.ActionTallyView;
import com.zw3rk.bean.ledger.conway.api.LedgerAccountingProvider.ApplyResult;
import com.zw3rk.bean.ledger.conway.api.LedgerAccountingProvider.Block;
import com.zw3rk.bean.ledger.conway.api.LedgerAccountingProvider.BodyTransaction;
import com.zw3rk.bean.ledger.conway.api.LedgerAccountingProvider.BoundaryResult;
import com.zw3rk.bean.ledger.conway.api.LedgerAccountingProvider.ByronTransaction;
import com.zw3rk.bean.ledger.conway.api.LedgerAccountingProvider.CommitteeView;
import com.zw3rk.bean.ledger.conway.api.LedgerAccountingProvider.CurrentPoolView;
import com.zw3rk.bean.ledger.conway.api.LedgerAccountingProvider.EpochView;
import com.zw3rk.bean.ledger.conway.api.LedgerAccountingProvider.Frontier;
import com.zw3rk.bean.ledger.conway.api.LedgerAccountingProvider.Point;
import com.zw3rk.bean.ledger.conway.api.LedgerAccountingProvider.PoolDistributionView;
import com.zw3rk.bean.ledger.conway.api.LedgerAccountingProvider.PotsView;
import com.zw3rk.bean.ledger.conway.api.LedgerAccountingProvider.ProtocolView;
import com.zw3rk.bean.ledger.conway.api.LedgerAccountingProvider.RationalView;
import com.zw3rk.bean.ledger.conway.api.LedgerAccountingProvider.StateView;
import com.zw3rk.bean.ledger.conway.api.LedgerDryRun.InputRef;
import com.zw3rk.bean.ledger.conway.api.LedgerGovernanceProjection.ActionId;
import com.zw3rk.bean.ledger.conway.api.LedgerGovernanceProjection.Rational;
import com.zw3rk.bean.ledger.conway.api.LedgerStateEventProjection.BodyFormat;
import com.zw3rk.bean.ledger.conway.api.LedgerStateEventProjection.Credential;
import com.zw3rk.bean.ledger.conway.api.LedgerTransactionProjection.Output;
import com.zw3rk.bean.ledger.conway.api.LedgerTransactionProjection.Value;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.OptionalLong;
import java.util.function.LongUnaryOperator;

/**
 * Bitgongjakso's temporary index-facing wrapper around the zw3rk-owned accounting provider.
 *
 * <p>The provider is the only ledger/accounting fold. This class maps the index's ordered block
 * stream into the public provider boundary, records owner-local history and withdrawals only after
 * a successful provider fold, and translates neutral query values for the HTTP layer. It never
 * exposes the provider instance or an implementation ledger type.
 *
 * <p>Thread-confined for mutations. Query values returned by the provider are immutable.
 */
public final class LedgerAccountingProjection implements ScanGovApi.GovernanceQueryService {

  private final LedgerAccountingProvider accounting;
  private final LongUnaryOperator epochOf;
  private final int maxRollbackDepth;
  private final Frontier sidecarBaseline;
  private final Deque<Frontier> frontierJournal = new ArrayDeque<>();

  private LedgerAccountingHistory history;
  private WithdrawalTracker withdrawals;
  private EpochTime epochTime;
  private volatile boolean degraded;
  private String degradedReason;

  private LedgerAccountingProjection() {
    this.accounting = null;
    this.epochOf = ignored -> -1L;
    this.maxRollbackDepth = 1;
    this.sidecarBaseline = Frontier.origin();
  }

  /**
   * An honest no-genesis/no-checkpoint accounting surface. It owns no provider, ignores bus
   * mutations, returns only explicit absence/neutral counters, and rejects checkpoint/state access.
   */
  public static LedgerAccountingProjection unavailable() {
    return new LedgerAccountingProjection();
  }

  public LedgerAccountingProjection(
      LedgerAccountingProvider accounting, LongUnaryOperator epochOf, int maxRollbackDepth) {
    this.accounting = Objects.requireNonNull(accounting, "accounting");
    this.epochOf = Objects.requireNonNull(epochOf, "epochOf");
    if (maxRollbackDepth < 1) {
      throw new IllegalArgumentException("maxRollbackDepth must be >= 1");
    }
    this.maxRollbackDepth = maxRollbackDepth;
    this.sidecarBaseline = accounting.state().frontier();
    if (!sidecarBaseline.atOrigin()) {
      frontierJournal.addLast(sidecarBaseline);
    }
  }

  public LedgerAccountingProjection retainHistoryIn(LedgerAccountingHistory history) {
    this.history = Objects.requireNonNull(history, "history");
    return this;
  }

  public Optional<LedgerAccountingHistory> history() {
    return Optional.ofNullable(history);
  }

  public LedgerAccountingProjection withWithdrawalTracker(WithdrawalTracker withdrawals) {
    this.withdrawals = Objects.requireNonNull(withdrawals, "withdrawals");
    return this;
  }

  public LedgerAccountingProjection withEpochTime(EpochTime epochTime) {
    this.epochTime = Objects.requireNonNull(epochTime, "epochTime");
    return this;
  }

  public Optional<EpochTime> epochTime() {
    return Optional.ofNullable(epochTime);
  }

  /**
   * Fold one ordered index block. Re-delivered settled overlap is skipped before mapping. Every
   * other contiguity, parent, era, Byron-EBB, transaction, and rollback invariant is decided by the
   * provider.
   */
  public void apply(IngestBlock block) {
    Objects.requireNonNull(block, "block");
    if (accounting == null || degraded) {
      return;
    }

    StateView beforeState = accounting.state();
    Frontier before = beforeState.frontier();
    if (before.blockNo().isPresent() && block.blockNo() <= before.blockNo().orElseThrow()) {
      return;
    }

    boolean withdrawalsApplied = false;
    try {
      ApplyResult result = accounting.apply(providerBlock(block, beforeState));
      if (withdrawals != null) {
        withdrawals.apply(block.point(), result.withdrawals());
        withdrawalsApplied = true;
      }
      retainBoundaries(result.boundaries());
      remember(result.state().frontier());
    } catch (RuntimeException | Error failure) {
      if (!accounting.state().frontier().equals(before)) {
        accounting.rollbackTo(before);
      }
      if (withdrawalsApplied) {
        rollbackWithdrawals(before);
      }
      markDegraded(
          "provider fold failed at block "
              + block.blockNo()
              + " ("
              + block.point()
              + "): "
              + failure.getMessage());
      throw failure;
    }
  }

  /**
   * Roll back to an exact retained point. The provider moves first; owner-local sidecars follow
   * only after the provider accepts the exact point-to-frontier mapping.
   */
  public void rollbackTo(IndexPoint target) {
    Objects.requireNonNull(target, "target");
    if (accounting == null || degraded) {
      return;
    }
    Frontier frontier = resolveFrontier(target);
    accounting.rollbackTo(frontier);
    try {
      rollbackWithdrawals(frontier);
      while (!frontierJournal.isEmpty() && !frontierJournal.peekLast().equals(frontier)) {
        frontierJournal.removeLast();
      }
    } catch (RuntimeException | Error failure) {
      markDegraded("owner-local rollback failed after provider accepted " + target);
      throw failure;
    }
  }

  /** Roll a from-genesis provider and its owner-local sidecars to origin. */
  public void rollbackToOrigin() {
    if (accounting == null || degraded) {
      return;
    }
    accounting.rollbackTo(Frontier.origin());
    try {
      if (withdrawals != null) {
        withdrawals.rollbackToOrigin();
      }
      frontierJournal.clear();
    } catch (RuntimeException | Error failure) {
      markDegraded("owner-local rollback failed after provider accepted origin");
      throw failure;
    }
  }

  private Block providerBlock(IngestBlock source, StateView before) {
    int major = source.hasProtoVersion() ? source.protoMajor() : -1;
    int minor = source.hasProtoVersion() ? source.protoMinor() : -1;
    long epoch = epochOf.applyAsLong(source.slot());
    if (epoch < 0) {
      throw new IllegalArgumentException("block epoch must be non-negative: " + epoch);
    }
    return new Block(
        before.chain(),
        source.blockNo(),
        before.frontier().point(),
        point(source.point()),
        epoch,
        major,
        minor,
        source.hasIssuer() ? source.issuerPoolId() : null,
        transactions(source, before.era(), major));
  }

  private static List<LedgerAccountingProvider.BlockTransaction> transactions(
      IngestBlock source, String currentEra, int protocolMajor) {
    List<LedgerAccountingProvider.BlockTransaction> mapped =
        new ArrayList<>(source.transactions().size());
    for (int index = 0; index < source.transactions().size(); index++) {
      var transaction = source.transactions().get(index);
      if (protocolMajor >= 0 && protocolMajor <= 1) {
        List<InputRef> inputs =
            transaction.transaction().inputs().stream()
                .map(input -> new InputRef(input.txId(), input.index()))
                .toList();
        List<Output> outputs =
            transaction.transaction().outputs().stream()
                .map(
                    output -> {
                      if (!output.value().assets().isEmpty()) {
                        throw new IllegalArgumentException(
                            "Byron transaction output cannot contain native assets");
                      }
                      return new Output(
                          output.address(), new Value(output.value().lovelace(), List.of()));
                    })
                .toList();
        mapped.add(new ByronTransaction(transaction.transaction().txId(), inputs, outputs));
      } else {
        byte[] body = transaction.transaction().components().bodyCbor();
        if (body == null || body.length == 0) {
          throw new IllegalArgumentException(
              "Shelley-family transaction " + index + " has no exact body bytes");
        }
        mapped.add(
            new BodyTransaction(
                body,
                transaction.transaction().phase2Valid(),
                bodyFormat(currentEra, protocolMajor)));
      }
    }
    return List.copyOf(mapped);
  }

  private static BodyFormat bodyFormat(String currentEra, int protocolMajor) {
    if (protocolMajor >= 0) {
      return protocolMajor <= 8 ? BodyFormat.PRE_CONWAY : BodyFormat.CONWAY;
    }
    return switch (currentEra) {
      case "BYRON" ->
          throw new IllegalArgumentException(
              "unknown protocol cannot safely identify a Byron transaction");
      case "CONWAY" -> BodyFormat.CONWAY;
      default -> BodyFormat.PRE_CONWAY;
    };
  }

  private void retainBoundaries(List<BoundaryResult> boundaries) {
    if (history == null) {
      return;
    }
    for (BoundaryResult boundary : boundaries) {
      EpochView epoch = boundary.completedEpoch();
      Map<Credential, Long> rewards = new LinkedHashMap<>();
      boundary
          .rewardDeltas()
          .forEach(delta -> rewards.merge(delta.credential(), delta.amount(), Math::addExact));
      history.record(
          new EpochHistory(
              epoch.epoch(),
              epoch.pots(),
              epoch.totalActiveStake(),
              epoch.poolCount(),
              epoch.rewardsPaid(),
              epoch.activeStakePerPool(),
              epoch.blocksPerPool(),
              epoch.transactions()),
          rewards);
    }
  }

  private void remember(Frontier frontier) {
    if (!frontierJournal.isEmpty() && frontierJournal.peekLast().equals(frontier)) {
      return;
    }
    frontierJournal.addLast(frontier);
    while (frontierJournal.size() > maxRollbackDepth + 1) {
      frontierJournal.removeFirst();
    }
  }

  private Frontier resolveFrontier(IndexPoint target) {
    Point point = point(target);
    for (Frontier candidate : frontierJournal) {
      if (candidate.point().map(point::equals).orElse(false)) {
        return candidate;
      }
    }
    throw new IllegalArgumentException("cannot roll accounting back to unretained point " + target);
  }

  private void rollbackWithdrawals(Frontier target) {
    if (withdrawals == null || withdrawals.tip().isEmpty()) {
      return;
    }
    if (target.atOrigin() || target.equals(sidecarBaseline)) {
      withdrawals.rollbackToOrigin();
      return;
    }
    withdrawals.rollbackTo(indexPoint(target.point().orElseThrow()));
  }

  private static Point point(IndexPoint point) {
    return new Point(point.slot(), point.hash());
  }

  private static IndexPoint indexPoint(Point point) {
    return new IndexPoint(point.slot(), point.hash());
  }

  public StateView state() {
    requireAvailable();
    return accounting.state();
  }

  public byte[] checkpoint() {
    requireAvailable();
    if (degraded) {
      throw new IllegalStateException("cannot checkpoint degraded accounting: " + degradedReason);
    }
    return accounting.checkpoint();
  }

  public int maxRollbackDepth() {
    return maxRollbackDepth;
  }

  public void markDegraded(String reason) {
    Objects.requireNonNull(reason, "reason");
    if (!degraded) {
      degradedReason = reason;
      degraded = true;
    }
  }

  public boolean isDegraded() {
    return degraded;
  }

  public Optional<String> degradedReason() {
    return degraded ? Optional.of(degradedReason) : Optional.empty();
  }

  public Optional<IndexPoint> tip() {
    if (accounting == null) {
      return Optional.empty();
    }
    return accounting.state().tip().map(LedgerAccountingProjection::indexPoint);
  }

  public long currentEpoch() {
    if (accounting == null) {
      return -1L;
    }
    return accounting.state().currentEpoch();
  }

  public long currentEpochTxCount() {
    if (accounting == null) {
      return 0L;
    }
    return accounting.state().transactionsThisEpoch();
  }

  public long currentEpochBlocksOf(String poolIdHex) {
    if (accounting == null) {
      return 0L;
    }
    return accounting.state().blocksThisEpoch().getOrDefault(poolIdHex, 0L);
  }

  public long lifetimeBlocksOf(String poolIdHex) {
    if (accounting == null) {
      return 0L;
    }
    return accounting.state().lifetimeBlocks().getOrDefault(poolIdHex, 0L);
  }

  public Map<String, Long> lifetimeBlocks() {
    if (accounting == null) {
      return Map.of();
    }
    return accounting.state().lifetimeBlocks();
  }

  public long lifetimePoolRewardsOf(String poolIdHex) {
    if (accounting == null) {
      return 0L;
    }
    return accounting.state().lifetimePoolRewards().getOrDefault(poolIdHex, 0L);
  }

  public Map<String, Long> lifetimePoolRewards() {
    if (accounting == null) {
      return Map.of();
    }
    return accounting.state().lifetimePoolRewards();
  }

  public Optional<PoolDistributionView> poolDistributionForEpoch(long epoch) {
    if (accounting == null) {
      return Optional.empty();
    }
    return accounting.poolDistribution(epoch);
  }

  public Optional<PotsView> pots() {
    if (accounting == null) {
      return Optional.empty();
    }
    return accounting.state().pots();
  }

  public OptionalLong circulation() {
    if (accounting == null) {
      return OptionalLong.empty();
    }
    return accounting.state().circulation().map(OptionalLong::of).orElseGet(OptionalLong::empty);
  }

  public AccountView account(Credential stakeCredential) {
    Objects.requireNonNull(stakeCredential, "stakeCredential");
    return accounting == null
        ? new AccountView(stakeCredential, false, 0L, 0L)
        : accounting.account(stakeCredential);
  }

  /** Cumulative withdrawals observed by the owner-local, non-persistent sidecar. */
  public long withdrawnBy(Credential stakeCredential) {
    Objects.requireNonNull(stakeCredential, "stakeCredential");
    return withdrawals == null ? 0L : withdrawals.withdrawnBy(stakeCredential);
  }

  public Optional<ProtocolView> protocol() {
    if (accounting == null) {
      return Optional.empty();
    }
    return accounting.protocol();
  }

  public Optional<CurrentPoolView> currentPool(byte[] poolId) {
    if (accounting == null) {
      return Optional.empty();
    }
    return accounting.currentPool(poolId);
  }

  public Optional<CommitteeView> committee() {
    if (accounting == null) {
      return Optional.empty();
    }
    return accounting.committee();
  }

  public Optional<ActionTallyView> actionTally(ActionId action) {
    if (accounting == null) {
      return Optional.empty();
    }
    return accounting.actionTally(action);
  }

  @Override
  public OptionalLong drepVotingPower(Credential drep) {
    if (accounting == null) {
      return OptionalLong.empty();
    }
    return accounting.drepVotingPower(drep);
  }

  @Override
  public Optional<ActionVotingPower> actionVotingPower(ActionId action) {
    if (accounting == null) {
      return Optional.empty();
    }
    return accounting
        .actionTally(action)
        .map(
            tally ->
                new ActionVotingPower(
                    rational(tally.drep()),
                    rational(tally.spo()),
                    tally.committee().map(LedgerAccountingProjection::rational)));
  }

  @Override
  public Optional<CommitteeSnapshot> committeeState() {
    if (accounting == null) {
      return Optional.empty();
    }
    return accounting
        .committee()
        .map(
            committee ->
                new CommitteeSnapshot(
                    committee.present(),
                    committee.currentEpoch(),
                    rational(committee.threshold()),
                    committee.members().stream()
                        .map(
                            member ->
                                new CommitteeMemberSnapshot(
                                    member.cold(),
                                    member.hot(),
                                    member.termEpoch(),
                                    member.resigned()))
                        .toList()));
  }

  private static Rational rational(RationalView value) {
    return new Rational(value.numerator(), value.denominator());
  }

  public boolean isAvailable() {
    return accounting != null;
  }

  private void requireAvailable() {
    if (accounting == null) {
      throw new IllegalStateException("ledger accounting is unavailable");
    }
  }
}
