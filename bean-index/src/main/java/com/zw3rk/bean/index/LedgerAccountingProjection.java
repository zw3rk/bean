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

import com.zw3rk.bean.ledger.conway.ConwayBlockBody.BlockTransaction;
import com.zw3rk.bean.ledger.conway.Credential;
import com.zw3rk.bean.ledger.conway.Enact;
import com.zw3rk.bean.ledger.conway.GovState;
import com.zw3rk.bean.ledger.conway.Governance.GovAction;
import com.zw3rk.bean.ledger.conway.Governance.GovActionId;
import com.zw3rk.bean.ledger.conway.Governance.ProposalProcedure;
import com.zw3rk.bean.ledger.conway.GovernanceEnactment;
import com.zw3rk.bean.ledger.conway.LedgerPoint;
import com.zw3rk.bean.ledger.conway.LedgerState;
import com.zw3rk.bean.ledger.conway.PoolDistribution;
import com.zw3rk.bean.ledger.conway.Pots;
import com.zw3rk.bean.ledger.conway.ProtocolParams;
import com.zw3rk.bean.ledger.conway.RatifyLoop;
import com.zw3rk.bean.ledger.conway.RatifyRules.GovRelation;
import com.zw3rk.bean.ledger.conway.RewardsCalculator;
import com.zw3rk.bean.ledger.conway.SnapshotLoader;
import com.zw3rk.bean.ledger.conway.StakeDelegationCerts;
import com.zw3rk.bean.ledger.conway.StakeDelegationCerts.TxStakeCerts;
import com.zw3rk.bean.ledger.conway.UpdateProposals;
import com.zw3rk.bean.ledger.conway.api.LedgerAccountingProvider.AccountView;
import com.zw3rk.bean.ledger.conway.api.LedgerAccountingProvider.CredentialRef;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Deque;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.OptionalLong;
import java.util.function.BiConsumer;
import java.util.function.LongUnaryOperator;

/**
 * The Tier-2.5 <b>ledger-accounting</b> projection — the reward / stake-distribution (σ) / pots
 * state an explorer needs beyond the UTxO/cert history, which the epoch-boundary reward rules
 * produce. It drives {@code ledger-conway}'s {@link LedgerState} (the validating node's byte-exact
 * engine — we <em>reuse</em> it, per rule 3) as it folds the same blocks the index does, seeded
 * from a Conway snapshot: {@link LedgerState#applyTransaction}/{@link LedgerState#applyStakeCerts}
 * per tx, {@link LedgerState#accrueFees} per block, and {@link LedgerState#tickEpoch} at each epoch
 * boundary (detected from the block slot via {@code epochOf}). It mirrors the node's {@code
 * LedgerStateTracker} fold loop, but lives in {@code bean-index} (which cannot depend on {@code
 * node-app}).
 *
 * <p><b>Rollback</b> is delegated to {@link LedgerState}'s own bounded inverse-op journal ({@link
 * LedgerState#enableJournal}, {@code beginBlock}/{@code commitBlock}, {@link
 * LedgerState#rollbackTo}) — no separate journal here. Each block (including any epoch tick it
 * crosses) is bracketed, so a reorg undoes the tick too.
 *
 * <p>Two boundary modes (constructor-selected): plain <b>σ-rotation</b> ({@code tickEpoch(null)} —
 * snapshots rotate + retired pools reap, reward balances/pots stay at seed) and <b>reward
 * evolution</b> (the reward update is computed from the per-pool blocks produced — via {@link
 * LedgerState#recordBlock} on each folded block's issuer — and applied, so reward balances +
 * treasury/reserves evolve exactly like the node). Per-epoch snapshot <em>retention</em> for the
 * historical pages is a follow-up. Thread-confined: like {@link LedgerProjection} it runs on the
 * single index-writer thread (or is externally synchronized).
 */
public final class LedgerAccountingProjection {

  private static final java.util.HexFormat HEX = java.util.HexFormat.of();

  private final LedgerState ledger;
  private final LongUnaryOperator epochOf; // absolute slot → epoch (boundary detection)
  private final long maxLovelaceSupply; // for circulation = maxLovelaceSupply − reserves
  private final long slotCoeffInverse; // 1/f for the reward calc (0 ⇒ reward evolution disabled)
  private final long epochLength; // slots per epoch, for the reward calc
  private final boolean rewardEvolution; // tick with a computed reward update vs a plain σ rotation
  private final int maxRollbackDepth; // bounds the projection-local aggregate reversal journal
  private LedgerAccountingHistory
      history; // nullable — per-epoch retention for the historical pages
  private EpochTime epochTime; // nullable — genesis-derived epoch wall-clock (task #21)
  private DecentralisationSchedule decentralisation; // nullable — per-epoch d feed (task #20/#42)
  // Task #57/#59: the decoded pparams served on /network. VOLATILE because the #71 boundary
  // enactment (below) may REPLACE it on the writer thread under enforce while the HTTP query thread
  // reads it — the pre-#71 value was written once at wiring time (safely published), so this only
  // strengthens visibility for the new enacted-update path.
  private volatile ProtocolParams protocolParams; // nullable — decoded pparams for /network
  // Task #68: the RAW positional-array Conway PParams CBOR (SnapshotLoader.rawProtocolParams) the
  // decoded protocolParams above was decoded from. Retained (not discarded) because the governance
  // parameter-change enactment (#71) applies a ParameterChange to this exact array via
  // Enact.applyParameterChange — the decoded ProtocolParams record cannot round-trip to the
  // canonical wire form the enactor needs. Nullable: only the snapshot seed path installs it (the
  // from-genesis / checkpoint-restore paths leave it absent). Defensively cloned in/out (byte[]).
  private byte[] rawProtocolParams;
  // Task #59: whether protocolParams is the FULL Conway pparams set (snapshot-decoded) or a PARTIAL
  // genesis seed (only the Shelley-era fields the shelley-genesis carries — the later-era fields
  // are
  // absent and must be served as documented null stubs, not zeros). Meaningful only when
  // protocolParams != null; the snapshot path installs it complete, the from-genesis path partial.
  // Volatile for the same reason as protocolParams (the #71 enact path re-reads it cross-thread).
  private volatile boolean protocolParamsComplete;

  // Task #71: the epoch-boundary Conway RATIFY/ENACT source, installed via withRatifyEnactment.
  // When
  // present, the boundary tick runs GovernanceEnactment.enactForEpoch over the retained raw pparams
  // array (rawProtocolParams above) and logs the candidate enacted pparams; under ENFORCE it also
  // re-decodes + installs them as the served protocolParams (so ScanNetworkApi serves the CURRENT
  // enacted values, not the genesis/snapshot-initial ones — fixing #59's from-genesis residual for
  // later-era fields). Null ⇒ no enactment (the shipped default; #57/#59 serve the seed value).
  private RatifyEnactment ratifyEnactment;
  // The enacted-action chain (GovRelation) threaded forward across boundaries — the prev-action
  // gate
  // input, advanced every boundary the enactment runs (in BOTH monitor and enforce modes, matching
  // node-app's RatifyMonitor). Null until an enactment source is installed. Writer-confined;
  // restored
  // on rollback via the per-block EnactmentSnapshot in the aggregate journal.
  private GovRelation relation;

  // Task #80 (COV-R4): the enacted committee-affecting-action sink. When an enactment source is
  // installed, at each boundary enactAtBoundary resolves the enacted UpdateCommittee/NoConfidence
  // actions (from the enactment source's GovState) and hands them to this sink together with the
  // boundary block's point, so the CommitteeStateTracker can ENACT the membership change through
  // its
  // OWN rollback-aware apply(block, enactedActions) — the whole reason the actions flow through the
  // sink rather than a side channel is that snapshotForUndo then reverts them on a reorg across the
  // boundary. Under MONITOR the sink is handed an EMPTY list (the served committee stays exactly
  // the
  // seed + auth/resign certs #75 already folds); under ENFORCE (-Dcardano.bean.ratify.enact) the
  // real enacted actions flow — the same monitor→enforce gate the pparams install uses. Nullable:
  // only the production wiring installs it (BeanIndexMain.installRatifyEnactment); tests drive it
  // directly. Writer-confined (read on the single fold thread inside enactAtBoundary).
  private BiConsumer<IndexPoint, List<GovAction>> enactedActionSink;

  // Task T5.4-F: the from-genesis pre-Conway update fold. When installed, each boundary the
  // projection crosses runs the PPUP/UPEC tally over the pre-Conway `update` proposals the folded
  // blocks carried and walks a Shelley-seeded pparams array forward across each era hard fork
  // (Enact.applyPreConwayUpdateInShape + HardForkPParams), producing the deployed pparams the same
  // way the node's cross-era translatePParams + UPEC rule does. MONITOR-ONLY by default: it
  // computes
  // + logs the evolved array (and its divergence vs #78's launch-default served array), leaving the
  // served pparams byte-exact; under enforce it installs the evolved Conway array as the served
  // value and hands it to #71 (which owns Conway-era ParameterChange). Nullable: only the
  // from-genesis wiring with an alonzo + conway genesis installs it (tests drive it directly).
  // Writer-confined; restored on rollback via the per-block PreConwayUpdateFold.Snapshot.
  private PreConwayUpdateFold preConwayFold;
  private boolean preConwayEnforce; // install the evolved array (else monitor-only log)
  private byte[] preConwayBaselineArray; // #78 launch-default Conway array, for the divergence log

  private IndexPoint tip;

  // ---- contiguity + degraded (BUG-1 guard) ---------------------------------------------------
  //
  // This projection is BOTH the bootstrap catch-up fold target AND the live-bus subscriber. If a
  // catch-up lands SHORT of the persisted index tip (the settled store lags, or the relay stage
  // returns a non-REACHED_TIP outcome) the projection sits at some T' < T_idx, yet the live follow
  // then resumes from index.tip() == T_idx and delivers T_idx+1. The monotonicity check below only
  // rejects a block AT-OR-BEFORE the tip, NOT a forward GAP — so folding T_idx+1 at T' would
  // silently skip the (T', T_idx] blocks' per-pool counts / fees / σ, and advance the tip in
  // lockstep with the index so the tip-equality checkpoint gate PASSES and persists a CORRUPT
  // checkpoint (restored permanently next start). We guard against that by tracking the last-folded
  // block number and refusing a non-contiguous forward block, freezing the projection instead.
  //
  // lastBlockNo: block number of the last folded block (-1 before any block). Thread-confined to
  // the
  // single index-writer thread; restored on rollback via the aggregate journal (like txThisEpoch).
  private long lastBlockNo = -1;

  // Ahead-checkpoint realign (task #73, edge case c): a restored from-genesis checkpoint whose tip
  // is AHEAD of the persisted index tip. The main backfill / live follow then re-delivers the
  // settled blocks (indexTip, cpTip] the checkpoint already folded — immutable, > k deep — before
  // it
  // reaches cpTip+1. While set, apply() SKIPS (does not throw on) a forward block at or below the
  // restored tip, and clears the flag once the first block PAST the tip realigns the projection
  // forward. This lets an ahead checkpoint realign without re-folding from genesis (never a reset).
  private boolean skipReDeliveredBelowTip;

  // holdsCompleteStake (task #81): whether this projection carries the COMPLETE from-genesis live
  // incremental stake — the full per-output index, not just a post-snapshot tail. Set by the wiring
  // for the two states #73 treats as complete: a from-genesis seed folded forward to the tip, or a
  // restore of a complete (v2) checkpoint. It governs the PERIODIC / SHUTDOWN checkpoint write
  // (BeanIndexMain#persistAccountingCheckpoint): a complete projection writes a complete (v2)
  // checkpoint so the next restart folds only the settled delta; otherwise the write stays the
  // snapshot-style (v1) checkpoint whose incremental stake the restore re-derives from the index.
  // Before #81 the periodic/shutdown write ALWAYS wrote v1, silently downgrading the complete
  // checkpoint #73's bootstrap fold produced — so a boundary-crossing restart re-folded from
  // genesis. Writer/catch-up-thread only (never mutated during the concurrent live-follow fold).
  private boolean holdsCompleteStake;

  // degraded: once a gap is detected (or the wiring marks a short catch-up) the projection FREEZES
  // at its last consistent tip T' — it folds no further block, applies no rollback, and is NEVER
  // checkpointed. Its accounting fields keep serving AS-OF T' (correct there, merely stale — we do
  // NOT null-stub, since the frozen state is internally consistent and more useful than nulls; the
  // flag lets the checkpoint gate + the serving surface detect the stall via isDegraded()). This is
  // the sole cross-thread field — written on the writer/catch-up thread, read by the shutdown-hook
  // checkpoint gate and the server surface — so it is volatile for visibility.
  private volatile boolean degraded;
  private String degradedReason; // set once, alongside `degraded` (writer-thread only)

  // ---- projection-local aggregates the ledger's own journal does not cover (tasks #21, #22) -----
  //
  // The reused LedgerState journals its own state (UTxO, σ snapshots, per-pool block counts, pots),
  // but not these explorer aggregates. They live here and are rolled back in lock-step via a small
  // per-block journal (aggregateJournal), bounded like the ledger's own journal (maxRollbackDepth).

  /** Running transaction count of the in-progress epoch (#21); reset at each boundary tick. */
  private long txThisEpoch;

  /**
   * Monotone per-pool lifetime block-production count (#22): pool-id hex → total blocks produced
   * across <em>all</em> completed epochs. Unlike {@link LedgerAccountingHistory} this never evicts
   * — it is a running total. Updated at each boundary by adding the just-completed epoch's {@code
   * nesBcur}; a rollback that reverts a boundary tick subtracts the same contribution back out.
   */
  private final Map<String, Long> lifetimeBlocks = new HashMap<>();

  /**
   * Monotone per-pool lifetime <em>rewards</em> total (#76): pool-id hex → total lovelace (leader +
   * member) credited to the pool across <em>all</em> completed epochs. Accumulated exactly like
   * {@link #lifetimeBlocks} — at each boundary it adds the just-computed reward update's per-pool
   * breakdown ({@link RewardsCalculator.Result#poolRewards()}); a rollback that reverts the
   * boundary subtracts the same contribution back out. Populated only in reward-evolution mode; in
   * σ-rotation mode no reward update is computed, so this stays empty (every pool reads {@code 0}).
   * Unlike the go-snapshot delegation graph this never needs to be retained: the pool identity is
   * already known at reward-credit time inside {@code RewardsCalculator}.
   */
  private final Map<String, Long> lifetimePoolRewards = new HashMap<>();

  /**
   * A per-committed-block reversal record for the projection-local aggregates above: the point (the
   * rollback key), the {@link #txThisEpoch} value <em>before</em> the block was folded (so a
   * rollback restores it, boundary reset included), the per-pool blocks this block added to {@link
   * #lifetimeBlocks} and the per-pool rewards it added to {@link #lifetimePoolRewards} at any
   * boundary it crossed (both empty for a non-boundary block).
   */
  private record BlockAggregateDelta(
      IndexPoint point,
      long txThisEpochBefore,
      Map<String, Long> lifetimeAdded,
      Map<String, Long> lifetimeRewardsAdded,
      EnactmentSnapshot enactmentBefore,
      PreConwayUpdateFold.Snapshot preConwayBefore) {}

  /**
   * The #71 governance-enactment state as of <em>before</em> a folded block: the enacted-action
   * chain + served pparams the block (and any boundary tick it crosses) may advance. Captured for
   * every block while an enactment source is installed and restored on rollback — the same
   * last-write-wins reversal the tx counter uses, so a reorg across a boundary undoes the enacted
   * pparams change too. {@code null} when no enactment source is installed (no overhead otherwise).
   * The {@code byte[]} is held by reference, not cloned: {@code rawProtocolParams} is always
   * REPLACED wholesale (never mutated in place), so the captured reference stays a valid snapshot.
   */
  private record EnactmentSnapshot(
      GovRelation relation,
      ProtocolParams protocolParams,
      boolean protocolParamsComplete,
      byte[] rawProtocolParams) {}

  private final Deque<BlockAggregateDelta> aggregateJournal = new ArrayDeque<>();

  /**
   * σ-rotation only: at the epoch boundary the stake snapshots rotate and retired pools are reaped,
   * but reward balances + pots stay at their seeded values (no reward update). Use when the
   * blocks-produced-per-pool input (the block issuer) or the reward-calc constants are not
   * available.
   *
   * @param ledger a {@link LedgerState} already seeded from the bootstrap snapshot; journaling is
   *     enabled here
   * @param epochOf maps an absolute slot to its epoch (Byron-prefix aware on mainnet)
   * @param maxLovelaceSupply the network's max lovelace supply (circulation denominator)
   * @param maxRollbackDepth how many blocks the rollback journal retains (≥ the security param k)
   */
  public LedgerAccountingProjection(
      LedgerState ledger, LongUnaryOperator epochOf, long maxLovelaceSupply, int maxRollbackDepth) {
    this(ledger, epochOf, maxLovelaceSupply, maxRollbackDepth, 0, 0);
  }

  /**
   * Reward-evolution mode: at each epoch boundary the reward update is computed (from the per-pool
   * blocks produced — {@link LedgerState#recordBlock} per folded block via the block issuer — the
   * go snapshot, the pots and the reward params) and applied, so reward balances +
   * treasury/reserves evolve exactly like the node's boundary. Enabled when {@code slotCoeffInverse
   * > 0}.
   *
   * @param slotCoeffInverse {@code 1/f} (the active-slot-coefficient inverse; {@code 20} on
   *     Cardano)
   * @param epochLength slots per epoch (86400 testnet / 432000 mainnet Shelley)
   */
  public LedgerAccountingProjection(
      LedgerState ledger,
      LongUnaryOperator epochOf,
      long maxLovelaceSupply,
      int maxRollbackDepth,
      long slotCoeffInverse,
      long epochLength) {
    this.ledger = Objects.requireNonNull(ledger, "ledger");
    this.epochOf = Objects.requireNonNull(epochOf, "epochOf");
    this.maxLovelaceSupply = maxLovelaceSupply;
    this.slotCoeffInverse = slotCoeffInverse;
    this.epochLength = epochLength;
    this.rewardEvolution = slotCoeffInverse > 0 && epochLength > 0;
    if (maxRollbackDepth < 1) {
      throw new IllegalArgumentException("maxRollbackDepth must be >= 1");
    }
    this.maxRollbackDepth = maxRollbackDepth;
    ledger.enableJournal(maxRollbackDepth);
  }

  /**
   * Retain a per-epoch {@link EpochHistory} snapshot in {@code store} at every epoch boundary this
   * projection crosses, so the cardanoscan historical pages serve real past-epoch data. Off by
   * default (no retention). Returns {@code this} for wiring convenience.
   *
   * <p>Safe to install once at wiring time; the projection captures on the ingest-writer thread and
   * the store is concurrent-read-safe. See {@link EpochHistory}/{@link LedgerAccountingHistory} for
   * why already-retained (settled) epochs need no rollback awareness.
   */
  public LedgerAccountingProjection retainHistoryIn(LedgerAccountingHistory store) {
    this.history = Objects.requireNonNull(store, "store");
    return this;
  }

  /** The per-epoch retention store, if one is installed. */
  public Optional<LedgerAccountingHistory> history() {
    return Optional.ofNullable(history);
  }

  /**
   * Install the genesis-derived {@link EpochTime} (task&nbsp;#21) so the epoch reshaper can serve
   * real {@code startTime}/{@code endTime}. Absent ⇒ those fields stay stubbed. Set once at wiring
   * time; returns {@code this} for convenience (mirrors {@link #retainHistoryIn}).
   */
  public LedgerAccountingProjection withEpochTime(EpochTime epochTime) {
    this.epochTime = Objects.requireNonNull(epochTime, "epochTime");
    return this;
  }

  /** The genesis-derived epoch wall-clock, if one is installed (task&nbsp;#21). */
  public Optional<EpochTime> epochTime() {
    return Optional.ofNullable(epochTime);
  }

  /**
   * Install the deployed {@link ProtocolParams} (task&nbsp;#57) so the {@code
   * /api/v1/network/protocolParams} reshaper serves the real minFee / deposits / sizes / gov-action
   * deposit under cardanoscan's field names instead of an all-null hole. Sourced from the bootstrap
   * snapshot's Conway PParams array ({@code SnapshotLoader.loadProtocolParams}) at wiring time;
   * absent ⇒ that surface stays stubbed (documented in {@code ScanStubs}). The value is as-of the
   * bootstrap snapshot — protocol parameters change only on governance enactment (rare), which this
   * projection does not re-decode, so a post-bootstrap ParameterChange is not reflected until the
   * next re-seed. Set once at wiring time; returns {@code this} (mirrors {@link #withEpochTime}).
   *
   * <p>This is the <b>complete</b> (full Conway pparams) form — the snapshot path. The from-genesis
   * path installs a <em>partial</em> genesis seed via {@link #withProtocolParams(ProtocolParams,
   * boolean)}.
   */
  public LedgerAccountingProjection withProtocolParams(ProtocolParams protocolParams) {
    return withProtocolParams(protocolParams, true);
  }

  /**
   * Install the deployed {@link ProtocolParams} (task&nbsp;#57/#59), recording whether it is the
   * <b>complete</b> Conway pparams set ({@code complete = true}, the snapshot path — every
   * cardanoscan field is served) or a <b>partial</b> from-genesis seed ({@code complete = false} —
   * only the Shelley-era fields the {@code shelley-genesis} carries are authoritative; the
   * later-era fields — coins-per-UTxO-byte, collateral-percentage, max-value-size,
   * max-collateral-inputs, execution prices, gov-action deposit — are absent, so the reshaper
   * serves them as documented null stubs rather than the zero placeholder they hold). A partial
   * value is <em>as-of genesis</em> and may lag later governance parameter changes (documented in
   * {@code ScanStubs}). Set once at wiring time; returns {@code this}.
   */
  public LedgerAccountingProjection withProtocolParams(
      ProtocolParams protocolParams, boolean complete) {
    this.protocolParams = Objects.requireNonNull(protocolParams, "protocolParams");
    this.protocolParamsComplete = complete;
    return this;
  }

  /** The deployed protocol parameters, if installed (task&nbsp;#57/#59). */
  public Optional<ProtocolParams> protocolParams() {
    return Optional.ofNullable(protocolParams);
  }

  /**
   * Whether the installed {@link #protocolParams()} is the <b>complete</b> Conway pparams set
   * (snapshot-decoded) rather than a <b>partial</b> from-genesis seed (task&nbsp;#59). {@code
   * false} when no params are installed. Drives whether the reshaper serves the later-era fields or
   * stubs them.
   */
  public boolean protocolParamsComplete() {
    return protocolParams != null && protocolParamsComplete;
  }

  /**
   * Retain the <b>raw positional-array Conway PParams CBOR</b> (task&nbsp;#68) — the exact bytes
   * {@link #protocolParams()} was decoded from ({@code SnapshotLoader.rawProtocolParams}).
   * Installed on the snapshot seed path alongside {@link #withProtocolParams}; the governance
   * parameter-change enactment (#71) applies a {@code ParameterChange} to this array via {@code
   * Enact.applyParameterChange}, which needs the canonical wire form (the decoded record does not
   * round-trip to it). Absent on the from-genesis / checkpoint-restore paths. The array is
   * defensively cloned. Set once at wiring time; returns {@code this} (mirrors {@link
   * #withProtocolParams}).
   */
  public LedgerAccountingProjection withRawProtocolParams(byte[] rawProtocolParams) {
    Objects.requireNonNull(rawProtocolParams, "rawProtocolParams");
    this.rawProtocolParams = rawProtocolParams.clone();
    return this;
  }

  /**
   * The raw positional-array Conway PParams CBOR the projection was seeded with (task&nbsp;#68), if
   * one is installed — the input {@code Enact.applyParameterChange} needs to enact a governance
   * {@code ParameterChange} (#71). <b>Returns a defensive copy.</b>
   */
  public Optional<byte[]> rawProtocolParams() {
    return rawProtocolParams == null ? Optional.empty() : Optional.of(rawProtocolParams.clone());
  }

  // ---- #71: epoch-boundary Conway RATIFY/ENACT (WIRE the existing engine) ----------------------
  //
  // The enactment SOURCE (the gov state supplier + per-epoch Inputs + the monitor/enforce gate) is
  // the standalone RatifyEnactment record (RatifyEnactment.java, with its BeanRatifyInputs-backed
  // fromIndexState factory); the boundary TRIGGER + re-decode + rollback reversal live here.

  /**
   * Install the epoch-boundary governance-enactment source (task&nbsp;#71). At every boundary the
   * projection crosses it runs {@link GovernanceEnactment#enactForEpoch} over the retained raw
   * pparams array, logs the candidate enacted pparams, and threads the enacted-action chain
   * forward; under {@link RatifyEnactment#enforce()} it also re-decodes + installs the enacted
   * pparams as the served {@link #protocolParams()}. A no-op at any boundary where {@link
   * #rawProtocolParams()} is absent (from-genesis / checkpoint), so the decoded params are left
   * as-is. Set once at wiring time; returns {@code this} (mirrors {@link #withProtocolParams}).
   */
  public LedgerAccountingProjection withRatifyEnactment(RatifyEnactment enactment) {
    this.ratifyEnactment = Objects.requireNonNull(enactment, "enactment");
    this.relation = enactment.initialRelation();
    return this;
  }

  /**
   * Install the enacted committee-action sink (task&nbsp;#80, COV-R4). At every boundary the
   * projection crosses with an enactment source installed, {@link #enactAtBoundary} resolves the
   * boundary's enacted {@link GovAction.UpdateCommittee} / {@link GovAction.NoConfidence} actions
   * and invokes this sink with the boundary block's {@link IndexPoint} — so the {@link
   * CommitteeStateTracker} can fold the membership change into the served committee through its own
   * rollback-aware {@code apply(block, enactedActions)}. Under {@link RatifyEnactment#enforce()}
   * the real actions flow; under monitor an <em>empty</em> list flows (the served committee stays
   * the seed&nbsp;+&nbsp;certs), the same monitor→enforce gate as the served-pparams install. Set
   * once at wiring time; returns {@code this} (mirrors {@link #withRatifyEnactment}).
   */
  public LedgerAccountingProjection withEnactedActionSink(
      BiConsumer<IndexPoint, List<GovAction>> sink) {
    this.enactedActionSink = Objects.requireNonNull(sink, "sink");
    return this;
  }

  /**
   * The enacted-action chain (task&nbsp;#71) the projection has threaded forward, if an enactment
   * source is installed — advanced at each boundary in both monitor and enforce modes.
   */
  public Optional<GovRelation> enactedRelation() {
    return Optional.ofNullable(relation);
  }

  /**
   * Install the from-genesis <b>pre-Conway update fold</b> (task&nbsp;T5.4-F). At every boundary
   * the projection crosses it runs the PPUP/UPEC tally over the {@code update} proposals the folded
   * blocks carried (collected per tx via {@link UpdateProposals#fromTxBody}) and walks the fold's
   * Shelley-seeded pparams array forward across each era hard fork, in the byte-exact order
   * <b>update → hard fork → #71</b>. It computes + logs the evolved array and its divergence vs the
   * {@code launchBaselineArray} (#78's launch-default served array); under {@code enforce} it also
   * installs the evolved Conway array as the served {@link #protocolParams()} (once the fold
   * reaches Conway shape) and hands it to the #71 RATIFY/ENACT path. MONITOR-ONLY by default: the
   * served pparams stay byte-exact. Set once at wiring time; returns {@code this}.
   *
   * @param fold the seeded fold ({@link PreConwayUpdateFold#seed})
   * @param launchBaselineArray the #78 launch-default Conway pparams array (for the divergence
   *     log), or {@code null} if none is served
   * @param enforce install the evolved array as the served value (else monitor-only)
   */
  public LedgerAccountingProjection withPreConwayUpdateFold(
      PreConwayUpdateFold fold, byte[] launchBaselineArray, boolean enforce) {
    this.preConwayFold = Objects.requireNonNull(fold, "fold");
    this.preConwayBaselineArray = launchBaselineArray == null ? null : launchBaselineArray.clone();
    this.preConwayEnforce = enforce;
    return this;
  }

  /** The pre-Conway update fold, if one is installed (task&nbsp;T5.4-F). */
  public Optional<PreConwayUpdateFold> preConwayUpdateFold() {
    return Optional.ofNullable(preConwayFold);
  }

  /**
   * Compute the candidate RATIFY/ENACT outcome for the boundary <em>entering</em> {@code
   * enteredEpoch} without applying it (task&nbsp;#71) — pure w.r.t. the served state. Empty when no
   * enactment source is installed or no raw pparams array is retained (from-genesis / checkpoint).
   * Package-visible so a test can drive the computation without folding a block; {@link
   * #enactAtBoundary} calls it at the boundary. Does <em>not</em> advance {@link #relation}.
   */
  Optional<RatifyLoop.Outcome> candidateEnactmentForEpoch(long enteredEpoch) {
    if (ratifyEnactment == null || rawProtocolParams == null) {
      return Optional.empty();
    }
    GovernanceEnactment.Inputs inputs = ratifyEnactment.inputsFor().apply(enteredEpoch);
    return Optional.of(
        GovernanceEnactment.enactForEpoch(
            ratifyEnactment.govState().get(), rawProtocolParams, relation, enteredEpoch, inputs));
  }

  /**
   * Install the per-epoch <b>decentralisation parameter {@code d}</b> feed (tasks&nbsp;#20/#42) so
   * the from-genesis reward calculation applies the correct {@code (1 − d)} factor for each
   * pre-Conway epoch instead of the single frozen genesis {@code d}. At every reward-evolution
   * boundary the projection sets {@code d} for the just-completed epoch (via {@link
   * com.zw3rk.bean.ledger.conway.LedgerState#setDecentralisation}) <em>before</em> computing
   * that boundary's reward update. Absent ⇒ the seeded genesis {@code d} is used unchanged (the
   * prior behaviour). Only effective in reward-evolution mode ({@code slotCoeffInverse > 0}); a
   * plain σ-rotation projection ignores it (there is no reward calc to feed). Set once at wiring
   * time; returns {@code this} (mirrors {@link #withEpochTime}/{@link #retainHistoryIn}).
   */
  public LedgerAccountingProjection withDecentralisationSchedule(
      DecentralisationSchedule schedule) {
    this.decentralisation = Objects.requireNonNull(schedule, "schedule");
    return this;
  }

  /**
   * The per-epoch decentralisation {@code d} schedule, if one is installed (tasks&nbsp;#20/#42).
   */
  public Optional<DecentralisationSchedule> decentralisationSchedule() {
    return Optional.ofNullable(decentralisation);
  }

  /**
   * Fold one block: cross any epoch boundary first (freezing σ into the new snapshot), then apply
   * the block's transactions to the ledger. Bracketed by {@code beginBlock}/{@code commitBlock} so
   * the whole block — tick included — is a single rollback unit.
   */
  public void apply(IngestBlock block) {
    // A degraded projection is FROZEN at its last consistent tip T': drop every subsequent bus
    // event
    // (fold and rollback alike) so it stays consistent and is never advanced past the detected gap.
    if (degraded) {
      return;
    }
    // Re-delivery skip (#58): a forward-applied block whose number is AT OR BEFORE the last folded
    // block is an ALREADY-APPLIED block re-sent by a relay catch-up whose chain-sync intersect
    // landed BEHIND the projection tip. The relay streams the whole overlap (T', T_idx] again
    // before
    // it delivers T_idx+1, so blocks N-m..N arrive a second time. In the settled / catch-up range
    // this overlap is IMMUTABLE — every block is > k deep, so no reorg can rewrite it; a genuine
    // reorg arrives via the explicit rollbackTo path, NEVER as a forward apply — so the block we
    // already folded at this height is canonical and re-folding it would double-apply. SKIP it
    // (return without folding, leaving tip / lastBlockNo unchanged) instead of throwing on the
    // now-non-monotonic point (the check just below) or degrading on the backward block-number jump
    // (the contiguity guard below). This extends the single-block intersection-overlap skip to a
    // MULTI-block relay overlap: the #34 catch-up wiring skips only the leading intersection block
    // by
    // point, so a multi-block overlap reached apply() and the contiguity guard froze accounting one
    // block short of the live tip (observed folding real mainnet: a catch-up intersected ~174
    // blocks
    // before the settled tip and re-delivered them).
    //
    // Safety: a plain blockNo-based skip is sound because the overlap is immutable (above). We
    // retain
    // only the last folded POINT (tip), not the whole folded chain, so a per-overlap-block hash
    // cross-check is not cheaply available; the immutability argument makes it unnecessary. The
    // skip
    // is disabled before the first fold and just after a rollback / checkpoint reposition
    // (lastBlockNo < 0 — the frontier re-numbers and contiguity is re-established afresh; see
    // rollbackTo / positionAtRestoredCheckpoint), so it never masks those legitimately-lower
    // frontier
    // numbers.
    if (lastBlockNo >= 0 && block.blockNo() <= lastBlockNo) {
      return;
    }
    if (tip != null && block.point().compareTo(tip) <= 0) {
      // Ahead-checkpoint realign (task #73, edge case c): the restored checkpoint tip is ahead of
      // the index, so the backfill re-delivers the settled (immutable, > k deep) blocks the
      // checkpoint already folded. SKIP them rather than throw — the restored state already
      // reflects
      // them — until the first block past the tip carries the projection forward.
      if (skipReDeliveredBelowTip) {
        return;
      }
      throw new IllegalArgumentException(
          "non-monotonic block " + block.point() + " at or before tip " + tip);
    }
    // The first block strictly past the restored (ahead) tip realigns the projection forward; the
    // re-delivery window is closed, so resume the ordinary non-monotonic guard.
    skipReDeliveredBelowTip = false;
    // Contiguity guard (BUG-1): a forward block must be exactly lastBlockNo+1 — with ONE tolerated
    // exception, the dropped Byron epoch-boundary block (EBB, see isByronEbbGap). A re-delivered
    // block (blockNo <= lastBlockNo) is already skipped above (#58), so this guard now sees only
    // blocks AHEAD of the frontier and fires on a genuine forward GAP: the block number skips
    // ahead,
    // which normally means an earlier catch-up landed short and the live follow resumed from a
    // higher
    // index tip — folding it would silently skip the intervening blocks and corrupt a later
    // checkpoint. Freeze the projection instead of folding it. We deliberately do
    // NOT throw: a throw into the ingest thread could tear down the whole ingest loop. The check is
    // disabled while lastBlockNo < 0 — before the first block, and for the single block right after
    // a rollback (a reorg re-numbers the frontier; see rollbackTo), where contiguity is
    // re-established afresh. The BUG-1 gap has no preceding rollback, so it is always caught; the
    // catch-up wiring also marks a short catch-up degraded directly (belt-and-suspenders).
    //
    // Byron-EBB exception (#53): a Byron EBB carries no transactions and sits at the first slot of
    // its epoch, so MultiEraBlockDecoder DROPS it (Optional.empty) to keep the index strictly
    // monotone by slot. The fold then legitimately sees block N then N+2 across a Byron epoch
    // boundary — a +2 gap that skips exactly the (empty) EBB, NOT a catch-up landing short. Mainnet
    // has one EBB per Byron epoch; testnets have little/no Byron, so only the mainnet from-genesis
    // fold ever hit it (it degraded accounting at genesis before this exception). isByronEbbGap
    // recognises that precise signature; any other gap still degrades, preserving the BUG-1 guard.
    if (lastBlockNo >= 0
        && block.blockNo() != lastBlockNo + 1
        && !(tip != null
            && isByronEbbGap(lastBlockNo, tip.slot(), block.blockNo(), block.slot(), epochOf))) {
      markDegraded(
          "non-contiguous block "
              + block.blockNo()
              + " after "
              + lastBlockNo
              + " (a catch-up landed short of the index tip; freezing accounting at "
              + tip
              + ")");
      return;
    }
    ledger.beginBlock(new LedgerPoint(block.slot(), block.point().hash()));
    // The txThisEpoch value before this block: a rollback that undoes this block restores it (the
    // per-epoch tx counter reset at a boundary is captured in this snapshot, so it round-trips).
    long txThisEpochBefore = txThisEpoch;
    // The #71 enactment state before this block (relation + served pparams): captured only while an
    // enactment source is installed, so a rollback across a boundary undoes any enacted pparams
    // change (last-write-wins, exactly like txThisEpoch). Null ⇒ no enactment installed (no cost).
    EnactmentSnapshot enactmentBefore =
        ratifyEnactment == null
            ? null
            : new EnactmentSnapshot(
                relation, protocolParams, protocolParamsComplete, rawProtocolParams);
    // The T5.4-F pre-Conway fold state before this block: captured only while a fold is installed,
    // so a rollback across a boundary undoes the applied update + hard-fork translation (the same
    // last-write-wins reversal as the #71 enactment snapshot). Null ⇒ no fold installed (no cost).
    PreConwayUpdateFold.Snapshot preConwayBefore =
        preConwayFold == null ? null : preConwayFold.snapshot();
    // Observe the block's era (T5.4-E) BEFORE the boundary loop, so a boundary that enters a new
    // era
    // applies the matching hard-fork translation. No-op without a captured proto version.
    if (preConwayFold != null && block.hasProtoVersion()) {
      preConwayFold.observeBlockEra(block.protoMajor());
    }
    // Per-pool blocks this block adds to the monotone lifetime total at any boundary it crosses;
    // lazily created (empty for a non-boundary block ⇒ Map.of(), no allocation).
    Map<String, Long> lifetimeAddedThisBlock = null;
    // Per-pool rewards this block adds to the monotone lifetime rewards total at any boundary it
    // crosses (#76) — the parallel of lifetimeAddedThisBlock; null (⇒ Map.of()) unless a reward
    // update credited a pool (reward-evolution mode only).
    Map<String, Long> lifetimeRewardsAddedThisBlock = null;
    // 1) Tick every epoch boundary crossed since the last block, BEFORE folding this block's txs
    //    (matching the node's LedgerStateTracker.advanceEpochTo). Only when the ledger is seeded
    //    (currentEpoch ≥ 0) — an unseeded ledger has no snapshots to rotate.
    long targetEpoch = epochOf.applyAsLong(block.slot());
    while (ledger.currentEpoch() >= 0 && ledger.currentEpoch() < targetEpoch) {
      long completedEpoch = ledger.currentEpoch();
      // Feed the decentralisation parameter d in force for the epoch being rewarded BEFORE
      // computing
      // this boundary's reward update, so the reward formula applies the correct (1 − d) factor for
      // each pre-Conway epoch (tasks #20/#42). No-op without a schedule (the seeded genesis d
      // stays)
      // or outside reward-evolution mode. Journaled by setDecentralisation, and re-applied here
      // deterministically on every re-crossing, so a rollback across this boundary stays exact.
      if (decentralisation != null && rewardEvolution) {
        ledger.setDecentralisation(decentralisation.decentralisationForEpoch(completedEpoch));
      }
      // The just-completed epoch's per-pool block counts (nesBcur) — read once from the pre-tick
      // state, since tickEpoch rotates nesBcur → nesBprev and clears it.
      Map<String, Long> blocksOfEpoch = ledger.blocksThisEpoch();
      // Compute the boundary's reward update once, capture the just-completed epoch's snapshot from
      // the pre-tick state (its set distribution, block counts, pots and this epoch's tx count —
      // none of which survive the tick), then apply the very same update. Last-write-wins keying by
      // epoch makes a re-crossing after a rollback self-correcting (see EpochHistory / history).
      RewardsCalculator.Result update = rewardUpdate();
      captureCompletedEpoch(completedEpoch, update, blocksOfEpoch, txThisEpoch);
      // Monotone lifetime block accumulation (#22): add this epoch's counts, and record the same
      // addition for reversal so a rollback that undoes this boundary can subtract it back out.
      if (!blocksOfEpoch.isEmpty()) {
        if (lifetimeAddedThisBlock == null) {
          lifetimeAddedThisBlock = new HashMap<>();
        }
        for (Map.Entry<String, Long> e : blocksOfEpoch.entrySet()) {
          lifetimeBlocks.merge(e.getKey(), e.getValue(), Long::sum);
          lifetimeAddedThisBlock.merge(e.getKey(), e.getValue(), Long::sum);
        }
      }
      // Monotone lifetime reward accumulation (#76): add this boundary's per-pool reward breakdown
      // (leader + member, from the reward update), recording the same addition for rollback
      // reversal.
      // `update` is null in σ-rotation mode (no reward update), so this contributes nothing there.
      if (update != null && !update.poolRewards().isEmpty()) {
        if (lifetimeRewardsAddedThisBlock == null) {
          lifetimeRewardsAddedThisBlock = new HashMap<>();
        }
        for (Map.Entry<String, Long> e : update.poolRewards().entrySet()) {
          lifetimePoolRewards.merge(e.getKey(), e.getValue(), Long::sum);
          lifetimeRewardsAddedThisBlock.merge(e.getKey(), e.getValue(), Long::sum);
        }
      }
      txThisEpoch = 0; // the tx counter restarts for the new epoch (#21)
      ledger.tickEpoch(update);
      // T5.4-F: run the pre-Conway update fold for this boundary (update → hard fork) BEFORE #71,
      // so the pre-Conway mechanism owns the array up to the Conway hard fork and then hands the
      // Conway-shaped array to #71's ParameterChange path. No-op without a fold installed.
      if (preConwayFold != null) {
        foldPreConwayBoundary(completedEpoch);
      }
      // #71: run Conway RATIFY/ENACT for the epoch just entered (completedEpoch + 1 == the ledger's
      // now-current epoch), AFTER the tick. Monitor-only by default (logs the candidate, leaves the
      // served pparams byte-exact); under enforce it re-decodes + installs the enacted pparams. The
      // boundary block's point (#80) tags the enacted committee actions handed to the sink, so the
      // committee tracker folds them into the SAME block (rollback-aware).
      enactAtBoundary(completedEpoch + 1, block.point());
    }
    // 2) Count this block for its producer pool (the reward-calc input), after any boundary tick.
    if (block.hasIssuer()) {
      ledger.recordBlock(HEX.formatHex(block.issuerPoolId()));
    }
    // 3) Count this block's transactions toward the (post-boundary) epoch (#21). All on-chain
    //    transactions count, including phase-2-invalid ones (they consume collateral on-chain).
    txThisEpoch += block.transactions().size();
    // 4) Fold the transactions: valid → apply + fees + stake certs; invalid → collateral only.
    for (BlockTransaction btx : block.transactions()) {
      if (btx.valid()) {
        ledger.applyTransaction(btx.tx());
        ledger.accrueFees(btx.tx().fee());
        byte[] body = btx.bodyBytes();
        if (body != null && body.length > 0) {
          TxStakeCerts certs = StakeDelegationCerts.fromTxBody(body);
          if (!certs.isEmpty()) {
            ledger.applyStakeCerts(certs);
          }
          // T5.4-F: collect the tx's pre-Conway `update` proposal (tx-body key 6), if any, into the
          // fold's UPEC tally for this epoch. currentEpoch() == this block's epoch here (post any
          // boundary tick above). A no-op once the fold has reached Conway shape.
          if (preConwayFold != null) {
            UpdateProposals.fromTxBody(body)
                .ifPresent(u -> preConwayFold.collect(u, block.slot(), ledger.currentEpoch()));
          }
        }
      } else {
        ledger.applyInvalidTransactionCollateral(btx.tx());
      }
    }
    ledger.commitBlock();
    // Record the projection-local reversal delta and bound the journal like the ledger's own.
    aggregateJournal.addLast(
        new BlockAggregateDelta(
            block.point(),
            txThisEpochBefore,
            lifetimeAddedThisBlock == null ? Map.of() : Map.copyOf(lifetimeAddedThisBlock),
            lifetimeRewardsAddedThisBlock == null
                ? Map.of()
                : Map.copyOf(lifetimeRewardsAddedThisBlock),
            enactmentBefore,
            preConwayBefore));
    while (aggregateJournal.size() > maxRollbackDepth) {
      aggregateJournal.removeFirst(); // settled beyond the rollback window; drop the reversal info
    }
    tip = block.point();
    lastBlockNo = block.blockNo();
  }

  /**
   * Whether a forward block-number discontinuity is the one legitimate gap the fold tolerates: a
   * dropped Byron <b>epoch-boundary block (EBB)</b>. A Byron EBB carries no transactions and sits
   * at the first slot of its epoch, so {@code MultiEraBlockDecoder} drops it (keeping the index
   * strictly monotone by slot). The fold therefore legitimately sees block {@code N} then {@code
   * N+2} across a Byron epoch boundary. Because the EBB has no txs / fees / stake-certs / pool
   * issuer, skipping it loses nothing accounting-relevant. Its signature, recognised here: the
   * block number advances by exactly <b>two</b> AND the block crosses into the immediately-next
   * epoch (the EBB being the first block of that new epoch, the pre-EBB block is the last of the
   * previous one — confirmed by {@code ByronBlock.absoluteSlot = epoch * byronSlotsPerEpoch + (ebb
   * ? 0 : slotInEpoch)}). Any other gap — a larger skip, or a {@code +2} skip WITHIN one epoch (a
   * genuine mid-chain dropped block) — is NOT this and still degrades the projection (the BUG-1
   * guard).
   *
   * <p>Pure and side-effect-free (drives only {@code epochOf}), so it is unit-tested directly. Note
   * the guarded residual: a short catch-up that dropped exactly ONE real block straddling an epoch
   * boundary would also match — but a short catch-up almost always drops a whole contiguous range
   * (a far larger gap that fails this), and it is independently caught by the catch-up wiring's
   * belt-and-suspenders degrade mark. In Byron the single straddling block IS the empty EBB, so
   * tolerating it is exactly correct there.
   *
   * @param lastSlot the slot of the last folded block (the block before the dropped EBB)
   * @param blockSlot the slot of the current block (the first block of the new epoch)
   */
  static boolean isByronEbbGap(
      long lastBlockNo, long lastSlot, long blockNo, long blockSlot, LongUnaryOperator epochOf) {
    return blockNo == lastBlockNo + 2
        && epochOf.applyAsLong(blockSlot) == epochOf.applyAsLong(lastSlot) + 1;
  }

  /**
   * The reward update to apply at an epoch boundary: computed from the current state in
   * reward-evolution mode (so reward balances + pots evolve), or {@code null} for a plain σ
   * rotation.
   */
  private RewardsCalculator.Result rewardUpdate() {
    if (!rewardEvolution) {
      return null;
    }
    return ledger
        .computeRewardUpdate(slotCoeffInverse, epochLength, maxLovelaceSupply)
        .orElse(null);
  }

  /**
   * Run one epoch boundary's Conway RATIFY/ENACT (task&nbsp;#71) for the epoch just
   * <em>entered</em> ({@code enteredEpoch}). Computes the candidate enacted pparams over the
   * retained raw pparams array via {@link GovernanceEnactment#enactForEpoch}, logs it, and threads
   * the enacted-action chain ({@link #relation}) forward — in <b>both</b> monitor and enforce
   * modes, matching {@code node-app}'s {@code RatifyMonitor}. Under {@link
   * RatifyEnactment#enforce()} it additionally <b>installs</b> the enacted pparams as the served
   * value: it replaces {@link #rawProtocolParams} and re-decodes it via {@link
   * SnapshotLoader#protocolParamsFromArray} into {@link #protocolParams}, so {@code
   * ScanNetworkApi.protocolParameters()} serves the CURRENT enacted values. Monitor-only is the
   * shipped default: it leaves the served pparams byte-exact.
   *
   * <p>No-op when no enactment source is installed or {@link #rawProtocolParams()} is absent
   * (from-genesis / checkpoint retains no raw array to enact over — the decoded params are left
   * as-is). Any input-assembly / enactment error is logged and swallowed (monitor discipline: a
   * governance-input hiccup must never stall the fold), leaving {@link #relation} unadvanced for
   * that boundary.
   *
   * <p>Task&nbsp;#80 (COV-R4): after computing the outcome it hands the boundary's enacted
   * committee-affecting actions to the {@linkplain #withEnactedActionSink installed sink} (tagged
   * with {@code boundaryBlock}), so the {@link CommitteeStateTracker} folds the membership change
   * into the same block. Empty under monitor, the real enacted actions under enforce.
   *
   * @param boundaryBlock the point of the block that crossed this boundary — the key the committee
   *     tracker folds the enacted actions under (so a reorg of that block reverts them)
   */
  private void enactAtBoundary(long enteredEpoch, IndexPoint boundaryBlock) {
    if (ratifyEnactment == null || rawProtocolParams == null) {
      return; // no source, or from-genesis / checkpoint (no raw array to enact over) — no-op
    }
    RatifyLoop.Outcome outcome;
    try {
      outcome = candidateEnactmentForEpoch(enteredEpoch).orElseThrow();
    } catch (RuntimeException e) {
      System.err.println("[bean-index] RATIFY-enact skipped epoch " + enteredEpoch + ": " + e);
      return;
    }
    byte[] before = rawProtocolParams;
    byte[] candidate = outcome.pparams();
    boolean changed = !Arrays.equals(candidate, before);
    relation = outcome.enacted(); // thread the enacted-action chain forward (monitor AND enforce)
    var pv = Enact.protocolVersionOf(candidate);
    System.out.printf(
        "🔬 RATIFY-enact epoch %d (#71 %s): %d enacted action(s), protocol version %d.%d,"
            + " candidate pparams %s%n",
        enteredEpoch,
        ratifyEnactment.enforce() ? "ENFORCE" : "monitor-only",
        outcome.enactedIds().size(),
        pv.major(),
        pv.minor(),
        changed ? "CHANGED" : "unchanged");
    if (ratifyEnactment.enforce() && changed) {
      // ENFORCE: install the enacted pparams as the served value. Re-decode the positional array to
      // the ProtocolParams record; a re-decoded full array is the complete Conway set.
      rawProtocolParams = candidate;
      protocolParams = SnapshotLoader.protocolParamsFromArray(candidate);
      protocolParamsComplete = true;
    }
    // #80: deliver the enacted committee-affecting actions for this boundary block to the sink.
    notifyEnactedCommitteeActions(boundaryBlock, outcome);
  }

  /**
   * Run the T5.4-F pre-Conway update fold for one epoch boundary (leaving {@code completedEpoch}):
   * tally the genesis-quorum winner, overlay it onto the fold's era-shape array, apply any
   * hard-fork translation the entered era requires ({@link PreConwayUpdateFold#atEpochBoundary}),
   * log the evolved array + its divergence vs #78's launch-default served array, and — under
   * enforce, once the array reaches Conway shape — install it as the served {@link #protocolParams}
   * and hand it to #71 (by replacing {@link #rawProtocolParams}). Monitor-only leaves the served
   * pparams untouched.
   */
  private void foldPreConwayBoundary(long completedEpoch) {
    PreConwayUpdateFold.BoundaryResult r = preConwayFold.atEpochBoundary(completedEpoch);
    if (!r.changed()) {
      return; // nothing enacted or translated this boundary (the common case)
    }
    byte[] evolved = preConwayFold.currentArray();
    boolean conway = preConwayFold.arrayIsConway();
    // The divergence vs #78's launch default is only a byte comparison once the fold has reached
    // Conway shape (both are then the 30/31-slot Conway array); pre-Conway the shapes differ.
    String divergence =
        !conway
            ? "pre-Conway shape (" + evolved.length + "B)"
            : preConwayBaselineArray == null
                ? "no #78 baseline to compare"
                : Arrays.equals(evolved, preConwayBaselineArray)
                    ? "matches #78 launch default"
                    : "DIVERGES from #78 launch default (" + evolved.length + "B)";
    System.out.printf(
        "🔬 pre-Conway update fold epoch %d→%d (T5.4-F %s): winner=%s hardFork=%s conwayReached=%s;"
            + " evolved pparams %s%n",
        completedEpoch,
        completedEpoch + 1,
        preConwayEnforce ? "ENFORCE" : "monitor-only",
        r.winnerApplied(),
        r.hardForkApplied(),
        conway,
        divergence);
    if (preConwayEnforce && conway) {
      // ENFORCE: install the fold's Conway array as the served value and hand it to #71 (which owns
      // the Conway-era ParameterChange path from here). Re-decode the positional array like the
      // snapshot path — a full Conway array is the complete set.
      rawProtocolParams = evolved;
      protocolParams = SnapshotLoader.protocolParamsFromArray(evolved);
      protocolParamsComplete = true;
    }
  }

  /**
   * Task&nbsp;#80 (COV-R4): hand the boundary's enacted committee-affecting actions to the
   * {@linkplain #withEnactedActionSink installed sink}. Under {@link RatifyEnactment#enforce()} the
   * resolved {@link GovAction.UpdateCommittee} / {@link GovAction.NoConfidence} actions flow; under
   * monitor an <em>empty</em> list flows so the served committee is left byte-exact — the same gate
   * the served-pparams install uses. A no-op when no sink is installed (the default).
   */
  private void notifyEnactedCommitteeActions(IndexPoint boundaryBlock, RatifyLoop.Outcome outcome) {
    if (enactedActionSink == null) {
      return; // no sink installed: the committee tracker sees no enacted actions (the #75 baseline)
    }
    List<GovAction> committeeActions =
        ratifyEnactment.enforce() ? committeeEnactedActions(outcome.enactedIds()) : List.of();
    enactedActionSink.accept(boundaryBlock, committeeActions);
  }

  /**
   * Resolve the enacted gov-action ids to their tabled {@link GovAction}s (via the enactment
   * source's {@link GovState}) and keep only the two committee-affecting arms the {@link
   * CommitteeStateTracker} folds — {@link GovAction.UpdateCommittee} (add/remove members + set the
   * quorum) and {@link GovAction.NoConfidence} (dissolve the committee). Order-preserving (the
   * enactment order the RATIFY loop produced). An id whose proposal is no longer tabled is skipped
   * defensively; a just-enacted proposal is still present in the gov-state at the boundary the
   * outcome was computed over.
   */
  private List<GovAction> committeeEnactedActions(List<GovActionId> enactedIds) {
    if (enactedIds.isEmpty()) {
      return List.of();
    }
    GovState gov = ratifyEnactment.govState().get();
    List<GovAction> out = new ArrayList<>();
    for (GovActionId id : enactedIds) {
      gov.proposal(id)
          .map(ProposalProcedure::action)
          .filter(
              a -> a instanceof GovAction.UpdateCommittee || a instanceof GovAction.NoConfidence)
          .ifPresent(out::add);
    }
    return List.copyOf(out);
  }

  /**
   * Retain a snapshot of the epoch that just completed, read from the ledger's <em>pre-tick</em>
   * state: the {@code set} distribution ({@link LedgerState#poolDistributionForEpoch} for the
   * current epoch), the block counts ({@code nesBcur}, passed in as {@code blocksOfEpoch}), the
   * pots, this boundary's reward update ({@code update}), and the epoch's transaction count ({@code
   * txCount}, the running per-epoch counter). A no-op unless a history store is installed. Skipped
   * (not retained) if the pots are not seeded — unreachable for a snapshot-seeded projection, where
   * pots are always seeded alongside the snapshots.
   */
  private void captureCompletedEpoch(
      long epoch, RewardsCalculator.Result update, Map<String, Long> blocksOfEpoch, long txCount) {
    if (history == null) {
      return;
    }
    Optional<Pots> pots = ledger.pots();
    if (pots.isEmpty()) {
      return; // no pots ⇒ cannot form a complete epoch snapshot (not a real snapshot-seeded config)
    }
    PoolDistribution dist = ledger.poolDistributionForEpoch(epoch).orElse(null);
    long totalActiveStake = dist == null ? 0L : dist.totalActiveStake();
    int poolCount = dist == null ? 0 : dist.pools().size();
    Map<String, Long> activeStakePerPool = new HashMap<>();
    if (dist != null) {
      for (PoolDistribution.PoolStake ps : dist.pools()) {
        activeStakePerPool.merge(HEX.formatHex(ps.poolId()), ps.totalStake(), Long::sum);
      }
    }
    long rewardsPaid = update == null ? 0L : update.effectiveRewards();
    Map<Credential, Long> rewardDeltas = update == null ? Map.of() : update.rewards();
    EpochHistory snapshot =
        new EpochHistory(
            epoch,
            pots.get(),
            totalActiveStake,
            poolCount,
            rewardsPaid,
            activeStakePerPool,
            blocksOfEpoch,
            txCount);
    history.record(snapshot, rewardDeltas);
  }

  /**
   * Roll the ledger back to {@code target} (undoing every block newer than it, tick included), then
   * revert the projection-local aggregates the ledger's own journal does not cover: restore the
   * in-progress epoch's tx counter and subtract any lifetime-block additions the undone blocks made
   * (tasks #21, #22). The retained {@link LedgerAccountingHistory} needs no reversal — a reverted
   * boundary drops the epoch back to <em>current</em> (served live) and a re-crossing overwrites
   * the entry last-write-wins (see {@link EpochHistory}).
   */
  public void rollbackTo(IndexPoint target) {
    // A degraded projection is frozen: it neither folds nor rolls back (see apply / the BUG-1
    // note).
    if (degraded) {
      return;
    }
    ledger.rollbackTo(new LedgerPoint(target.slot(), target.hash()));
    long restoredTxThisEpoch = txThisEpoch;
    EnactmentSnapshot restoredEnactment = null;
    PreConwayUpdateFold.Snapshot restoredPreConway = null;
    boolean anyUndone = false;
    // Pop newest-first every block strictly after the target; the oldest one undone carries the
    // txThisEpoch value + the #71 enactment snapshot to restore to (the state as of the target
    // point) — the loop's LAST iteration pops the oldest undone block, so both fields end holding
    // its before-state.
    while (!aggregateJournal.isEmpty()
        && aggregateJournal.peekLast().point().compareTo(target) > 0) {
      BlockAggregateDelta d = aggregateJournal.removeLast();
      restoredTxThisEpoch = d.txThisEpochBefore();
      restoredEnactment = d.enactmentBefore();
      restoredPreConway = d.preConwayBefore();
      anyUndone = true;
      for (Map.Entry<String, Long> e : d.lifetimeAdded().entrySet()) {
        long remaining = lifetimeBlocks.getOrDefault(e.getKey(), 0L) - e.getValue();
        if (remaining <= 0) {
          lifetimeBlocks.remove(e.getKey());
        } else {
          lifetimeBlocks.put(e.getKey(), remaining);
        }
      }
      // Subtract back this block's lifetime-rewards additions (#76), the parallel of the blocks
      // reversal above, so a reverted boundary leaves the monotone rewards total exact.
      for (Map.Entry<String, Long> e : d.lifetimeRewardsAdded().entrySet()) {
        long remaining = lifetimePoolRewards.getOrDefault(e.getKey(), 0L) - e.getValue();
        if (remaining <= 0) {
          lifetimePoolRewards.remove(e.getKey());
        } else {
          lifetimePoolRewards.put(e.getKey(), remaining);
        }
      }
    }
    if (anyUndone) {
      txThisEpoch = restoredTxThisEpoch;
      // Restore the #71 enactment state (relation + served pparams) to before the oldest undone
      // block, so a reorg across a boundary undoes any enacted pparams change. Non-null only when
      // an
      // enactment source was installed at fold time (the snapshot is captured per block then).
      if (restoredEnactment != null) {
        relation = restoredEnactment.relation();
        protocolParams = restoredEnactment.protocolParams();
        protocolParamsComplete = restoredEnactment.protocolParamsComplete();
        rawProtocolParams = restoredEnactment.rawProtocolParams();
      }
      // Restore the T5.4-F pre-Conway fold state to before the oldest undone block, so a reorg
      // across a boundary undoes the applied update + hard-fork translation. Non-null only when a
      // fold was installed at fold time (the snapshot is captured per block then).
      if (restoredPreConway != null) {
        preConwayFold.restore(restoredPreConway);
      }
      // Re-establish contiguity afresh from the block after the reorg: the new frontier's block
      // number need not be target.blockNo+1 (a reorg re-numbers), so leave the next forward block
      // unchecked (lastBlockNo unknown) and resume the guard from it (see the apply() note).
      lastBlockNo = -1;
    }
    tip = target;
  }

  /**
   * Position the projection at a restored checkpoint tip (task&nbsp;#52) <b>without folding a
   * block</b>. The caller has just {@link LedgerState#restore}d the σ / rewards / pots captured at
   * {@code checkpointTip} and will now catch the projection up over {@code (checkpointTip,
   * indexTip]} — the same two-stage bootstrap catch-up the genesis path uses, but resuming from the
   * checkpoint tip instead of genesis. Both catch-up stages resume from the projection tip (the
   * settled-store fold's lower bound and the relay stage's intersect floor), so this seeds it.
   *
   * <p>{@code lastBlockNo} is reset to {@code -1} — the checkpoint records the tip <em>point</em>,
   * not its block number — so the first folded gap block re-establishes contiguity afresh, exactly
   * as a post-rollback frontier does (see {@link #apply}/{@link #rollbackTo}). The gap fold stays
   * within one epoch by construction (the wiring only takes this path when the checkpoint and index
   * tips share an epoch), so no σ {@code mark} is frozen from the (checkpoint-excluded, hence
   * empty) incremental stake before it is re-derived from the persisted index.
   *
   * <p>Bootstrap-only seam: rejected on a degraded projection, or once any block has been folded
   * (the tip is already set) — this must run before the catch-up and the live follow begin.
   */
  public void positionAtRestoredCheckpoint(IndexPoint checkpointTip) {
    Objects.requireNonNull(checkpointTip, "checkpointTip");
    if (degraded) {
      throw new IllegalStateException("cannot position a degraded ledger-accounting projection");
    }
    if (tip != null) {
      throw new IllegalStateException(
          "cannot position a ledger-accounting projection already folded to " + tip);
    }
    this.tip = checkpointTip;
    this.lastBlockNo = -1;
  }

  /**
   * Position at a restored checkpoint whose tip is <b>ahead</b> of the persisted index
   * (task&nbsp;#73, edge case&nbsp;c) — realign, never reset to genesis. Like {@link
   * #positionAtRestoredCheckpoint} but arms the re-delivery skip: the main backfill / live follow
   * will re-deliver the settled blocks {@code (indexTip, checkpointTip]} the checkpoint already
   * folded (immutable, {@code > k} deep) before it reaches {@code checkpointTip + 1}, so {@link
   * #apply} silently skips a forward block at or below the restored tip until the first block past
   * it carries the projection forward.
   */
  public void positionAtRestoredCheckpointAheadOfIndex(IndexPoint checkpointTip) {
    positionAtRestoredCheckpoint(checkpointTip);
    this.skipReDeliveredBelowTip = true;
  }

  /**
   * Reinstate the projection-local monotone accumulators from a from-genesis checkpoint
   * (task&nbsp;#73): the in-progress epoch's tx count and the lifetime per-pool blocks + rewards
   * totals (none of which live in the {@link LedgerState} snapshot). Bootstrap-only, like {@link
   * #positionAtRestoredCheckpoint}: it must run before any block is folded (so the restored totals
   * are the base the settled-store delta then accumulates onto), and is rejected on a degraded
   * projection.
   */
  public void restoreAccumulators(
      long txThisEpoch, Map<String, Long> lifetimeBlocks, Map<String, Long> lifetimePoolRewards) {
    Objects.requireNonNull(lifetimeBlocks, "lifetimeBlocks");
    Objects.requireNonNull(lifetimePoolRewards, "lifetimePoolRewards");
    if (degraded) {
      throw new IllegalStateException("cannot restore accumulators on a degraded projection");
    }
    this.txThisEpoch = txThisEpoch;
    this.lifetimeBlocks.clear();
    this.lifetimeBlocks.putAll(lifetimeBlocks);
    this.lifetimePoolRewards.clear();
    this.lifetimePoolRewards.putAll(lifetimePoolRewards);
  }

  /**
   * Mark that this projection holds the COMPLETE from-genesis live incremental stake
   * (task&nbsp;#81) — the full per-output index. Called by the wiring for a from-genesis seed
   * folded forward, or a restore of a complete (v2) checkpoint. It makes the periodic / shutdown
   * checkpoint write a complete (v2) checkpoint (see {@link #holdsCompleteStake} and {@code
   * BeanIndexMain#persistAccountingCheckpoint}), so a next restart folds only the settled delta
   * rather than re-folding from genesis. Idempotent; writer/catch-up-thread only.
   */
  public void markHoldsCompleteStake() {
    this.holdsCompleteStake = true;
  }

  /**
   * Whether this projection holds the complete from-genesis live incremental stake (task&nbsp;#81),
   * so a checkpoint written from it can carry the complete stake (v2). {@code false} for a
   * snapshot-seeded projection (partial index) or a v1-checkpoint restore, whose checkpoint stays
   * snapshot-style (the restore re-derives the incremental stake from the persisted index).
   */
  public boolean holdsCompleteStake() {
    return holdsCompleteStake;
  }

  /**
   * Hand the projection off to the <b>live follow</b> after a bootstrap relay catch-up ended in a
   * near-tip divergence / short landing (task&nbsp;#60) — <em>instead of</em> {@link
   * #markDegraded}. The catch-up left the projection at its last folded point {@code T'} within the
   * volatile window of the persisted index tip (a normal tip reorg: the accounting's own relay
   * connection and the index's N2N follow saw different blocks at the tip). Rather than freeze it
   * one block short forever — a degraded projection drops every subsequent bus event, so the live
   * follow can never advance it — we leave it <b>non-degraded</b> and let the live follow (the same
   * {@code ChainEventBus} subscriber that folds forward blocks and reconciles reorgs via {@link
   * #rollbackTo}) carry it to the <em>index's</em> exact tip and then track it live. The index
   * chain is authoritative; the accounting must converge to it, not to the relay's fork.
   *
   * <p>Concretely this <b>re-establishes contiguity afresh</b> from the next live-follow event by
   * resetting {@code lastBlockNo} to {@code -1} (exactly as {@link #rollbackTo} does after undoing
   * a reorg, and as {@link #positionAtRestoredCheckpoint} does), so the BUG-1 contiguity guard does
   * NOT freeze the projection when the live follow reconciles the residual gap — either by a {@link
   * #rollbackTo} to the index tip (the observed case: the fold landed on a same-height relay-fork
   * block) or by a forward {@link #apply} of the index tip block (the fold landed one block short).
   * The tip is left in place; the live follow moves it. Because the residual is bounded by the
   * volatile window ({@code < k}), the one tolerated non-contiguous step is safe.
   *
   * <p>Rejected on a degraded projection: a genuine unrecoverable degrade (a fold exception — #55 —
   * or a divergence far below the tip) must stay frozen and must never be silently un-degraded.
   * Also requires a folded tip (nothing to hand off from an unfolded projection). Called on the
   * catch-up/writer thread before the live follow begins delivering events.
   */
  public void handOffToLiveFollow() {
    if (degraded) {
      throw new IllegalStateException(
          "cannot hand a degraded ledger-accounting projection off to the live follow");
    }
    if (tip == null) {
      throw new IllegalStateException(
          "cannot hand off an unfolded ledger-accounting projection to the live follow");
    }
    // Re-establish contiguity afresh: the live follow's first event reconciles the residual tip
    // reorg (a rollback to the index tip, or a forward apply of the index tip block), which need
    // not
    // be lastBlockNo+1 — leave it unchecked so the BUG-1 guard resumes from the reconciled frontier
    // instead of freezing the projection one block short of the live tip.
    this.lastBlockNo = -1;
    System.out.println(
        "[bean-index] ledger-accounting projection handed off to the live follow (tip "
            + tip
            + "): the live follow will converge it to the index tip and track it live"
            + " (task #60 — a near-tip relay divergence is reconciled, not frozen)");
  }

  /**
   * The rollback-journal depth ({@code k}-bound): the live follow can reconcile a reorg no deeper
   * than this many blocks (the {@link #rollbackTo} journal retains exactly this window). Used by
   * the bootstrap wiring to decide whether a non-{@code REACHED_TIP} relay catch-up landed within
   * the reconcilable window (⇒ {@link #handOffToLiveFollow}) or genuinely too far below the tip (⇒
   * {@link #markDegraded}).
   */
  public int maxRollbackDepth() {
    return maxRollbackDepth;
  }

  // ---- degraded (BUG-1) state --------------------------------------------------------------

  /**
   * Mark the projection <b>DEGRADED</b> (frozen at its last consistent tip {@code T'}). Idempotent
   * — the first reason wins. Two callers, belt-and-suspenders: the apply-time contiguity guard (a
   * live follow delivered a non-contiguous block) and the bootstrap wiring directly (a catch-up
   * returned short of the persisted index tip). Either path alone freezes the projection so no
   * corrupt checkpoint is ever written. Called on the writer/catch-up thread.
   */
  public void markDegraded(String reason) {
    if (!degraded) {
      degradedReason = reason;
      degraded = true; // publish the reason before the flag (volatile write is the release)
      System.err.println(
          "[bean-index] ledger-accounting projection DEGRADED (frozen at " + tip + "): " + reason);
    }
  }

  /**
   * Whether the projection is degraded (frozen at its last consistent tip). A degraded projection
   * folds no further block, applies no rollback, is <b>never checkpointed</b>, and keeps serving
   * its accounting fields <b>as-of that frozen tip</b> — the data is correct there, merely stale,
   * so we deliberately do not null-stub it (a consistent-but-stale σ/pots is more useful than
   * nulls, and this flag lets operators / the serving surface detect the stall). See the BUG-1
   * guard note.
   */
  public boolean isDegraded() {
    return degraded;
  }

  /** The reason the projection degraded, if it is degraded. */
  public Optional<String> degradedReason() {
    return degraded ? Optional.ofNullable(degradedReason) : Optional.empty();
  }

  // ---- query surface (delegates to the reused engine) ----------------------------------------

  /** The projection tip (the point of the last folded block), or empty before any block. */
  public Optional<IndexPoint> tip() {
    return Optional.ofNullable(tip);
  }

  /** The current epoch the ledger is in ({@code -1} until seeded). */
  public long currentEpoch() {
    return ledger.currentEpoch();
  }

  /**
   * The number of transactions folded into the <em>in-progress</em> epoch so far (#21) — the
   * running counter that is captured into {@link EpochHistory} and reset at each boundary tick.
   */
  public long currentEpochTxCount() {
    return txThisEpoch;
  }

  /**
   * The number of blocks pool {@code poolIdHex} has produced in the <em>current</em> epoch (#22),
   * i.e. the ledger's {@code nesBcur} count for the pool (rollback-tracked by the ledger journal).
   */
  public long currentEpochBlocksOf(String poolIdHex) {
    return ledger.blocksThisEpochOf(poolIdHex);
  }

  /**
   * The monotone lifetime block-production count of pool {@code poolIdHex} (#22) — the running
   * total over every completed epoch (never evicted), {@code 0} if the pool has completed no epoch
   * with blocks.
   */
  public long lifetimeBlocksOf(String poolIdHex) {
    return lifetimeBlocks.getOrDefault(poolIdHex, 0L);
  }

  /** An immutable copy of the full lifetime per-pool block totals (#22). */
  public Map<String, Long> lifetimeBlocks() {
    return Map.copyOf(lifetimeBlocks);
  }

  /**
   * The monotone lifetime <em>rewards</em> total of pool {@code poolIdHex} (#76) — the running sum
   * of every completed epoch's leader + member rewards credited to the pool (never evicted), {@code
   * 0} if the pool has been credited no rewards. In σ-rotation mode (no reward update is computed)
   * this is always {@code 0}. Like every projection aggregate this reflects the boundaries this
   * projection has folded: a snapshot-bootstrapped index counts only post-snapshot epochs, a
   * from-genesis fold counts them all.
   */
  public long lifetimePoolRewardsOf(String poolIdHex) {
    return lifetimePoolRewards.getOrDefault(poolIdHex, 0L);
  }

  /** An immutable copy of the full lifetime per-pool reward totals (#76). */
  public Map<String, Long> lifetimePoolRewards() {
    return Map.copyOf(lifetimePoolRewards);
  }

  /**
   * The stake distribution (σ) for {@code epoch}: {@code set} for the current epoch, {@code mark}
   * for +1.
   */
  public Optional<PoolDistribution> poolDistributionForEpoch(long epoch) {
    return ledger.poolDistributionForEpoch(epoch);
  }

  /** The pots (treasury / reserves / fees), or empty until seeded. */
  public Optional<Pots> pots() {
    return ledger.pots();
  }

  /**
   * Circulating supply = {@code maxLovelaceSupply − reserves}, or empty until the pots are seeded.
   */
  public OptionalLong circulation() {
    return ledger.circulation(maxLovelaceSupply).map(OptionalLong::of).orElse(OptionalLong.empty());
  }

  /** Immutable owner-neutral accounting data for one staking credential. */
  public AccountView account(CredentialRef stakeCredential) {
    Objects.requireNonNull(stakeCredential, "stakeCredential");
    Credential internal = new Credential(stakeCredential.script(), stakeCredential.hash());
    return new AccountView(
        stakeCredential,
        ledger.isRegistered(internal),
        ledger.utxoStakeOf(internal),
        ledger.rewardBalanceOf(internal));
  }

  /** The reward-account balance of a stake credential. */
  public long rewardBalanceOf(Credential stakeCredential) {
    return ledger.rewardBalanceOf(stakeCredential);
  }

  /** The live UTxO stake of a credential (the incremental-stake sum). */
  public long utxoStakeOf(Credential stakeCredential) {
    return ledger.utxoStakeOf(stakeCredential);
  }

  /** The underlying engine, for the reshapers that read a wider query surface directly. */
  public LedgerState ledger() {
    return ledger;
  }
}
