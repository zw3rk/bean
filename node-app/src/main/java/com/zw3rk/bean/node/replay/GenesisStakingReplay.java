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
package com.zw3rk.bean.node.replay;

import com.zw3rk.bean.consensus.SegwitBlock;
import com.zw3rk.bean.consensus.runtime.EpochSchedule;
import com.zw3rk.bean.consensus.runtime.GovernanceTracker;
import com.zw3rk.bean.ledger.byron.ByronTx;
import com.zw3rk.bean.ledger.conway.Addresses;
import com.zw3rk.bean.ledger.conway.ConwayTx;
import com.zw3rk.bean.ledger.conway.Credential;
import com.zw3rk.bean.ledger.conway.DRepStakeDistribution;
import com.zw3rk.bean.ledger.conway.GovState;
import com.zw3rk.bean.ledger.conway.Governance.GovAction;
import com.zw3rk.bean.ledger.conway.Governance.GovActionId;
import com.zw3rk.bean.ledger.conway.GovernanceEnactment;
import com.zw3rk.bean.ledger.conway.GovernanceEnactment.CommitteeMember;
import com.zw3rk.bean.ledger.conway.GovernanceEnactment.CommitteeState;
import com.zw3rk.bean.ledger.conway.GovernanceEnactment.Inputs;
import com.zw3rk.bean.ledger.conway.LedgerPoint;
import com.zw3rk.bean.ledger.conway.LedgerState;
import com.zw3rk.bean.ledger.conway.LeiosPrototype;
import com.zw3rk.bean.ledger.conway.LiveRatifyInputs;
import com.zw3rk.bean.ledger.conway.PParamsScalars;
import com.zw3rk.bean.ledger.conway.PoolDistribution;
import com.zw3rk.bean.ledger.conway.Pots;
import com.zw3rk.bean.ledger.conway.RatifyLoop;
import com.zw3rk.bean.ledger.conway.RatifyRules.GovRelation;
import com.zw3rk.bean.ledger.conway.Ratio;
import com.zw3rk.bean.ledger.conway.RewardParams;
import com.zw3rk.bean.ledger.conway.RewardsCalculator;
import com.zw3rk.bean.ledger.conway.StakeSnapshot;
import com.zw3rk.bean.ledger.conway.TxLevelProjection;
import com.zw3rk.bean.ledger.conway.VoteTally;
import com.zw3rk.bean.network.protocols.blockfetch.BlockView;
import com.zw3rk.bean.node.RatifyMonitor;
import com.zw3rk.bean.node.genesis.ShelleyGenesis;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.NavigableMap;
import java.util.Optional;
import java.util.Set;
import java.util.TreeMap;
import java.util.function.Supplier;

/**
 * The from-genesis staking-ledger driver — the composition keystone of
 * lode/plan/staking-ledger-from-genesis.md (task #46). It drives, per block and in chain order, the
 * three state-builders the recurring-RATIFY certification needs from genesis:
 *
 * <ol>
 *   <li><b>epoch boundaries</b> — crossing each one rotates the stake snapshots (mark/set/go) so
 *       the per-epoch leadership/voting distribution is frozen from the prior epoch's final state;
 *   <li><b>stake</b> — {@link MultiEraStakingReplay} folds the block's producer, UTxO/stake flow,
 *       and stake/delegation/pool certificates into the {@link LedgerState};
 *   <li><b>governance</b> — {@link GovernanceTracker} folds the Conway proposals/votes/DRep
 *       registrations + vote-delegations (it skips pre-Conway blocks itself).
 * </ol>
 *
 * <p>This is the multi-era, snapshot-free counterpart of the live-follow wiring in {@code
 * FullNodeMain}; the consensus-critical live path is left untouched. The {@link
 * com.zw3rk.bean.node.RatifyMonitor} is armed on top of the state this builds (the next step),
 * and the ImmutableDb iteration that feeds {@link #applyBlock} is the certification driver (#47).
 *
 * <p><b>Boundary rotation modes:</b> the default is the <em>non-reward</em> {@code tickEpoch()} —
 * it rotates the stake snapshots correctly (era-agnostic, already tested) but does not credit
 * rewards. Arming {@link #enableRewards} switches to the reward-crediting mode: each boundary then
 * computes the epoch's reward update ({@code computeRewardUpdate} + {@code tickEpoch(update)},
 * monetary expansion plus pool/member rewards and treasury/reserve deltas) and credits it, so the
 * new mark reflects credited rewards (stake = UTxO + rewards). Stake-fold era scope follows {@link
 * MultiEraStakingReplay} (Praos eras today).
 *
 * <p>Holds mutable {@link LedgerState} + {@link GovernanceTracker} (the documented replay exception
 * to the immutable default); not thread-safe — drive from a single replay thread.
 *
 * <p><b>QUARANTINE — off the production path (Bean Hardening Plan T11, finding F3).</b> Nothing
 * reachable from {@code FullNodeMain} calls this class; it is driven by {@link
 * GenesisStakingReplayMain} and {@link Phase2CostModelTracker} — {@code main()} drivers both. Its
 * output is a replayed ledger state for those drivers — a <b>harness result, not consensus
 * evidence</b>: the node never consults it to accept, reject, forge or serve anything, and a
 * divergence here cannot by itself corrupt node state.
 *
 * <p>Keep it that way. This package is a <em>second</em> implementation of ledger semantics that
 * has to track Conway/Dijkstra rule changes by hand, in the module with no ledger test depth, so
 * wiring it into a follow or resume path puts a shadow ledger on the consensus path — the exact
 * hazard F3 names. If a production path needs this rule, take it from {@code ledger-conway} (or
 * {@code ledger-dijkstra}) instead of reaching in here.
 */
public final class GenesisStakingReplay {

  private static final StakeSnapshot EMPTY_SNAPSHOT = new StakeSnapshot(Map.of(), Map.of());

  // Diagnostic flag (constant, read once): print the per-proposal RATIFY gate breakdown each
  // boundary. Off by default; enable with -Dcardano.bean.ratify.explain=true to debug enactment.
  private static final boolean RATIFY_EXPLAIN = Boolean.getBoolean("cardano.bean.ratify.explain");

  // Pre-Conway protocol_param_update map key → the PParamsState cli-key name (the scalar pparams
  // the
  // self-contained seed tracks). The early keys (0–6) are stable across Shelley→Babbage;
  // min_pool_cost
  // (16) + ada_per_utxo_byte (17) + the Alonzo execution params are added from Alonzo on. Only the
  // scalar pparams the seed serializes (PParamsSerializer.KEY_INDEX) need a mapping.
  private static final Map<Integer, String> PRECONWAY_UPDATE_KEY =
      Map.ofEntries(
          Map.entry(0, "txFeePerByte"),
          Map.entry(1, "txFeeFixed"),
          Map.entry(2, "maxBlockBodySize"),
          Map.entry(3, "maxTxSize"),
          Map.entry(4, "maxBlockHeaderSize"),
          Map.entry(5, "stakeAddressDeposit"),
          Map.entry(6, "stakePoolDeposit"),
          Map.entry(16, "minPoolCost"),
          Map.entry(22, "maxValueSize"),
          Map.entry(23, "collateralPercentage"),
          Map.entry(24, "maxCollateralInputs"));

  private final LedgerState ledgerState;
  private final GovernanceTracker governance;
  private final EpochSchedule epochs;

  // The epoch each currently-tabled gov proposal was first seen tabled — its expiry is
  // tablingEpoch + govActionLifetime (a RATIFY best-effort input, #48). Pruned to the live tabled
  // set so it stays bounded over a long replay.
  private final Map<GovActionId, Long> tablingEpoch = new HashMap<>();
  // The expiry recorded for each currently-tabled proposal at tabling time (tabling epoch + the
  // then-current govActionLifetime), so a later lifetime change does not retroactively move the
  // expiry of already-tabled proposals. Pruned alongside tablingEpoch. First-seen wins.
  private final Map<GovActionId, Long> proposalExpiresAfter = new HashMap<>();

  // LED16-1: the proposal/vote set frozen at the previous epoch boundary — the DRep-pulser
  // snapshot upstream RATIFY judges (Conway/Rules/Epoch.hs:308-318,376, DRepPulser.hs:417). A
  // proposal tabled, or a vote cast, during the epoch that just ended is NOT ratified until the
  // next boundary. Snapshotted at the end of each boundary iteration in {@link #advanceEpochTo};
  // null until the first boundary is crossed (a direct runEnactment call before any boundary, or
  // the first boundary after seedGenesis, falls back to the live tracker).
  private GovState frozenProposals = null;
  private long frozenProposalsEpoch = -1L;

  // Recurring-enactment tracking (#42, the flip's behavior): when enabled, every epoch boundary
  // runs RATIFY and APPLIES the result, threading the served pparams + the per-purpose enacted-id
  // chain forward. servedPParams == null means disabled (the driver only folds stake/gov).
  private byte[] servedPParams; // null = recurring enactment disabled
  private GovRelation enactRelation = GovRelation.ROOT;
  private long ratifyGovActionLifetime;
  private long firstRatifyEpoch = Long.MAX_VALUE;

  /**
   * BEAN-AR-20260818-30 — the epoch of the FIRST Conway-era block this replay folded, i.e. the hard
   * fork, or {@code Long.MAX_VALUE} until one is seen.
   *
   * <p>Deliberately separate from {@link #firstRatifyEpoch}. That field means "the epoch Conway
   * enactment is ARMED from"; the production driver aligns it with the fork, but callers also use
   * it purely as a seeding cursor, so gating the hard-fork rule on it discarded a legitimately
   * in-force update. The era is on the block itself, which is the honest source.
   */
  private long conwayFirstEpoch = Long.MAX_VALUE;

  private RatifyLoop.Outcome lastCandidate;

  // The constitutional committee for RATIFY, assembled from genesis (not from a snapshot's VState):
  // the genesis cold membership (cold credential → term-expiry epoch) + acceptance quorum, plus the
  // hot-key authorizations folded from the replayed blocks (cert tags 14/15). Without the hot keys
  // the committee cannot vote (votes are keyed by hot credential), so no committee-driven
  // (bootstrap)
  // enactment could ever ratify. UpdateCommittee enactments are not folded yet (they cannot enact
  // in
  // the bootstrap phase; a post-bootstrap refinement).
  private Map<Credential, Long> committeeMembers = Map.of(); // cold credential → term-expiry epoch
  private Ratio committeeThreshold = Ratio.ZERO;
  private final Map<Credential, Credential> committeeHotKeys =
      new HashMap<>(); // cold → authorized hot

  // Pre-Conway pparam updates (P2): accumulate update_proposals by the epoch they take EFFECT in
  // (the update's `epoch` field + 1 — see foldPreConwayUpdates) across the pre-Conway replay; at
  // each epoch boundary apply the genesis-quorum winner's scalar delta into preConwayScalarUpdates
  // (last-write-wins). The self-contained Conway seed is then finalized from the genesis-derived
  // state PLUS these updates at the first recurring-enactment boundary — so it reflects the
  // deployed Babbage-era values (e.g. maxBlockBodySize 90112, minPoolCost 170000000), not the
  // Shelley-genesis defaults that no Conway gov action ever changes. Sorted so a boundary can drain
  // everything due at/before it in ascending order (a later adoption wins over an earlier one).
  private final NavigableMap<Long, Map<String, byte[]>> pendingPreConwayUpdates = new TreeMap<>();
  private final Map<String, Long> preConwayScalarUpdates = new HashMap<>();
  private long updateQuorum; // ShelleyGenesis update quorum (genesis-key threshold for adoption)
  private PParamsState seedState; // genesis-derived base seed, before pre-Conway updates
  private boolean
      seedFinalized; // servedPParams finalized w/ pre-Conway updates at the 1st boundary

  // The Conway pparams base array onto which the genesis-derived scalars are overlaid (P3b). The
  // non-scalar fields the seed does not track — cost_models (idx 15), execution prices/units,
  // voting
  // thresholds — come from this base; the from-genesis ratify then evolves them via enacted
  // ParameterChange actions. Defaults to null (PParamsSerializer's built-in deployed-Conway base,
  // whose cost_models map is EMPTY). The phase-2 cost-model tracker (ADR-0027 Incr 2.5) supplies a
  // base carrying the deployed V3 cost model (from conway-genesis / a snapshot), so
  // currentPParams()
  // — re-parsed by the soak per epoch — carries the cost model active at each epoch.
  private byte[] seedBaseArray; // null = PParamsSerializer's built-in ConwayProtocolParams base

  // Reward-bearing tick (#42): when maxSupply > 0, each boundary computes the epoch's reward update
  // (monetary expansion, pool/member rewards, treasury/reserve deltas) and credits it — so the new
  // mark reflects credited rewards (stake = UTxO + rewards). maxSupply == 0 ⇒ no-reward rotation.
  private long rewardSlotCoeffInverse;
  private long rewardEpochLength;
  private long rewardMaxSupply; // 0 = reward-bearing tick disabled

  // The reward parameters across the eras (N28). The reward update applied at the boundary out of
  // epoch e is computed under the parameters of epoch e - 1 (upstream's prevPParams), so the five
  // values seeded from the Shelley genesis have to follow the chain:
  //   - an adopted pre-Conway update sets nOpt/a0/rho/tau/d (keys 8-12) from its effect epoch on.
  //     rho, tau, a0 and nOpt are staged in the ledger for that epoch (stageRewardParams, which
  //     keeps the ledger's d); d is kept here by the epoch it is in force from and handed to the
  //     ledger before each reward update (decentralisationRewarding).
  //   - from the first Babbage-or-later epoch on there is no d: it is 0.
  // chainRewardParams is the seed with every adopted update overlaid: the full set that
  // stageRewardParams takes. null = the reward tick is disabled. decentralisationFrom holds one
  // entry per adopted change of d plus the seed's (at Long.MIN_VALUE), so it is bounded by the
  // chain's own updates.
  private RewardParams chainRewardParams;
  private final NavigableMap<Long, Ratio> decentralisationFrom = new TreeMap<>();

  /**
   * The epoch of the first block of the Babbage era or a later one that this replay folded, or
   * {@code Long.MAX_VALUE} until one is seen. Read off the block, like {@link #conwayFirstEpoch}.
   */
  private long babbageFirstEpoch = Long.MAX_VALUE;

  /**
   * Whether {@link #updateQuorum} is known, so a block's pre-Conway update proposals can be
   * tallied: set by the self-contained seed and by {@link #enableRewards(ShelleyGenesis, Pots)}.
   */
  private boolean updateQuorumKnown;

  // P37: the coin of every output the replay has folded, in the import fold's coin map. It prices
  // the collateral a phase-2-invalid transaction forfeits (MultiEraStakingReplay). It holds the
  // whole UTxO when the driver seeds the genesis outputs (seedGenesisUtxo) and folds the Byron
  // blocks (applyByronBlock); otherwise an output from before the first folded block is missing,
  // and a collateral that spends one is priced from its declared total_collateral or not at all
  // (unpricedCollateral). Grows on demand; 48 bytes a slot, off-heap.
  private final CoinUtxoMap utxoCoins = new CoinUtxoMap(1 << 10);
  private GenesisFoldSeed genesisUtxo; // seeds utxoCoins at the first folded block; null = none
  private boolean utxoStarted; // a block was folded: the genesis outputs are in (or never will be)
  private long unpricedCollateral;

  public GenesisStakingReplay(
      LedgerState ledgerState, GovernanceTracker governance, EpochSchedule epochs) {
    this.ledgerState = ledgerState;
    this.governance = governance;
    this.epochs = epochs;
  }

  /**
   * Seed the empty genesis epoch state: the epoch of the Byron to Shelley hard fork with empty
   * mark/set/go snapshots, so {@link #applyBlock} can rotate snapshots across boundaries from the
   * very first block. (A from-genesis replay starts with no stake; the snapshots fill as blocks are
   * folded and boundaries rotate.)
   *
   * <p>X24: the epoch is the schedule's first Shelley epoch, not 0. The drivers skip the Byron
   * blocks, and a Byron ledger state has no pots and no reward update: the node builds the first
   * Shelley state in the epoch the fork enters, with {@code nesEL = epochNo}, {@code nesRu =
   * SNothing}, empty snapshots, treasury 0 and the reserves left by the UTxO (cardano-ledger {@code
   * a8202cd7f3}, {@code Shelley/API/ByronTranslation.hs:103-109, :137-149}; the same text in {@code
   * cardano-ledger-conway-1.22.1.0}), and a boundary with no update applies none ({@code
   * Shelley/Rules/NewEpoch.hs:158-159}; {@code :161-162}). Seeded at 0, the first Shelley block
   * crossed every Byron boundary as a Shelley one, each with a reward update under the genesis
   * {@code d}. A network without a Byron prefix (Preview) still starts at 0.
   */
  public void seedGenesis() {
    long shelleyFirstEpoch = epochs == null ? 0L : epochs.shelleyFirstEpoch();
    ledgerState.seedSnapshots(EMPTY_SNAPSHOT, EMPTY_SNAPSHOT, EMPTY_SNAPSHOT, shelleyFirstEpoch);
  }

  /**
   * Fold one block (in chain order): first cross any epoch boundary it passes (freezing the new
   * mark from the prior epoch's final state — the ledger's TICK order, before this block's
   * transactions), then fold its stake and governance state.
   */
  public void applyBlock(LedgerPoint point, byte[] rawBlock) {
    startUtxo(false);
    // BEAN-AR-20260818-30: observe the era BEFORE crossing the boundary. advanceEpochTo is what
    // drains the pending pre-Conway updates, so learning "this is a Conway block" afterwards is too
    // late — the update the hard fork should have dropped has already been applied. N28: the same
    // holds for Babbage, whose first epoch is where the reward tick stops reading a d.
    observeEraTransitions(point, rawBlock);
    advanceEpochTo(point.slot(), crossingBlockIsDijkstra(point, rawBlock));
    unpricedCollateral +=
        MultiEraStakingReplay.applyBlock(
            ledgerState,
            rawBlock,
            committeeAuthSink(),
            TxLevelProjection.active(),
            utxoCoins,
            !isOverlaySlot(point.slot()));
    governance.applyBlock(point, rawBlock);
    recordProposalTabling(point.slot());
    // Fold pre-Conway pparam updates only while still pre-Conway (the `update` field is gone from
    // Conway on). Gating on the epoch avoids the extra block decode foldPreConwayUpdates does on
    // every Conway+ block — which otherwise ~doubles the (Conway-heavy) replay's decode cost.
    // The gate is the ERA (observeEraTransitions ran above, so a Conway block has already set
    // conwayFirstEpoch), not the arming epoch: a replay armed from the first boundary
    // (bootstrapEpoch -1, firstRatifyEpoch 0) must still record every pre-Conway update.
    if (updateQuorumKnown && epochs != null && conwayFirstEpoch == Long.MAX_VALUE) {
      foldPreConwayUpdates(rawBlock);
    }
  }

  /**
   * P37: the genesis outputs the replay's coin map starts with ({@link GenesisFoldSeed}, the import
   * fold's seed): the Byron balances, and the Shelley {@code initialFunds} when the chain does not
   * start in Byron. They go in at the first block folded, which says whether it does ({@link
   * #applyByronBlock} or {@link #applyBlock}). Without them a collateral that spends a genesis
   * output is not priced from the map.
   *
   * @throws IllegalStateException after a block was folded: the outputs would arrive too late
   */
  public void seedGenesisUtxo(GenesisFoldSeed seed) {
    if (utxoStarted) {
      throw new IllegalStateException("the genesis outputs seed the UTxO before the first block");
    }
    this.genesisUtxo = seed;
  }

  /**
   * P37: fold a Byron block into the replay's coin map, its transactions' inputs spent and outputs
   * created (Byron has no stake, no pots and no epoch tick here; {@link #seedGenesis}). A later
   * transaction may name a Byron output as its collateral (a bootstrap address is key-locked), so a
   * replay that skipped these blocks could not price it.
   */
  public void applyByronBlock(byte[] rawBlock) {
    startUtxo(true);
    for (ByronTx tx : ByronTx.decodeBlockTxs(rawBlock)) {
      for (ByronTx.Input in : tx.inputs()) {
        utxoCoins.remove(in.txId(), in.index());
      }
      List<ByronTx.Output> outputs = tx.outputs();
      for (int j = 0; j < outputs.size(); j++) {
        utxoCoins.put(tx.txId(), j, outputs.get(j).coin());
      }
    }
  }

  /** Put the genesis outputs in at the first folded block, once. */
  private void startUtxo(boolean firstBlockIsByron) {
    if (utxoStarted) {
      return;
    }
    utxoStarted = true;
    if (genesisUtxo != null) {
      genesisUtxo.seedInto(utxoCoins, firstBlockIsByron);
    }
  }

  /**
   * The phase-2-invalid transactions whose forfeited collateral the replay could not price (P37): a
   * collateral input not in its coin map and no declared {@code total_collateral}. Each accrued
   * nothing to the fees pot. 0 on a replay seeded with the genesis outputs that folds every block.
   */
  public long unpricedCollateral() {
    return unpricedCollateral;
  }

  /** The outputs in the replay's coin map. */
  public int utxoSize() {
    return utxoCoins.size();
  }

  /** The off-heap bytes of the replay's coin map (48 a slot). */
  public long utxoOffHeapBytes() {
    return utxoCoins.offHeapBytes();
  }

  /**
   * Accumulate a pre-Conway block's {@code update_proposals} (tx body key 6) by the epoch they take
   * <b>effect</b> in (the genesis-key → proposed-pparam-update map, merged across the blocks that
   * share an effective epoch). The genesis-quorum winner is applied at that epoch's boundary
   * ({@link #advanceEpochTo}). A no-op for Conway+ blocks (which carry no {@code update} field —
   * governance replaced it) and while the genesis quorum is not known: neither the self-contained
   * seed nor {@link #enableRewards(ShelleyGenesis, Pots)} armed it.
   *
   * <p><b>Effective epoch = {@code voteEpoch + 1}, in both submission windows.</b> The update's
   * {@code epoch} field is the epoch the proposal <em>votes in</em>, not the epoch it takes effect
   * in ({@link PreConwayPParamUpdate.Proposals#voteEpoch()}). Upstream {@code Shelley.Rules.Ppup}
   * admits exactly two windows — before {@code firstSlotNextEpoch - 2*stabilityWindow} the field
   * must equal the current epoch and the proposal joins {@code proposals}; after it the field must
   * equal the next epoch and the proposal waits in {@code futureProposals}, which {@code
   * Newpp.updatePpup} promotes into {@code proposals} at the next boundary. UPEC ({@code
   * Upec.votedValue}) therefore tallies it at the boundary that <em>ends</em> epoch {@code
   * voteEpoch} in either case, and {@code Shelley.Rules.Epoch} installs the winner as the new
   * {@code curPParams} for {@code voteEpoch + 1}. Keying by {@code voteEpoch + 1} thus needs no
   * {@code stabilityWindow} and no window discrimination: the two windows differ only in how long
   * the proposal waits, not in when it lands.
   */
  private void foldPreConwayUpdates(byte[] rawBlock) {
    if (!updateQuorumKnown) {
      return; // no genesis quorum to tally with: no seed to refine, no reward parameters to follow
    }
    SegwitBlock block = SegwitBlock.decode(rawBlock);
    if (block.blockArm() >= 7) {
      return; // Conway+: the `update` mechanism is gone (replaced by governance actions)
    }
    // Phase-2-invalid transactions never ran their scripts, so the ledger drops them before the
    // PPUP rule ever sees them — their `update` proposals must not join the quorum tally.
    List<byte[]> segments = block.segments();
    Set<Integer> invalid =
        segments.size() > 3 ? ConwayTx.decodeInvalidTransactions(segments.get(3)) : Set.of();
    List<byte[]> bodies = block.transactionBodies();
    for (int i = 0; i < bodies.size(); i++) {
      if (invalid.contains(i)) {
        continue;
      }
      PreConwayPParamUpdate.decode(bodies.get(i))
          .ifPresent(
              p ->
                  pendingPreConwayUpdates
                      .computeIfAbsent(p.voteEpoch() + 1, k -> new HashMap<>())
                      .putAll(p.byGenesisKey()));
    }
  }

  /**
   * A sink that folds the block's committee hot-key authorizations into {@link #committeeHotKeys}.
   * Package-visible (not private) as a test seam: WS49's regression seeds a hot key directly,
   * without decoding a real {@code auth_committee_hot} certificate from a block fixture.
   */
  MultiEraStakingReplay.CommitteeAuthSink committeeAuthSink() {
    return new MultiEraStakingReplay.CommitteeAuthSink() {
      @Override
      public void authorize(Credential cold, Credential hot) {
        committeeHotKeys.put(cold, hot);
      }

      @Override
      public void resign(Credential cold) {
        committeeHotKeys.remove(cold);
      }
    };
  }

  /**
   * The constitutional committee for the current epoch, assembled from the genesis cold membership
   * and the folded hot-key authorizations: a member is active while its term has not expired and
   * carries its authorized hot credential (absent until it authorizes one). {@code elected} is
   * whether any member exists; {@code healthy} (the min-size gate) is left {@code true} here — the
   * bootstrap phase bypasses it anyway, and the genesis committee is at full size at the boundary
   * the cert begins from.
   */
  CommitteeState liveCommittee() {
    // BEAN-AR2-20260818-10: the COMPLETED epoch, not the entering one. This is upstream's committee
    // term rule, evaluated against `reCurrentEpoch`, which lags the boundary being entered by one —
    // the pulser that supplies it is created at the boundary INTO eNo (Conway/Rules/Epoch.hs:372)
    // and consumed one boundary later (DRepPulser.hs:404). runEnactment is called with
    // ledgerState.currentEpoch() immediately after tickEpoch, so that value IS the entering epoch.
    //
    // The sibling sites (SnapshotGovStateLoader.buildInputs,
    // LedgerAccountingGovernanceState.inputs)
    // were corrected with the rest of the family; this genesis-replay path was missed, and retired
    // the genesis committee one boundary early — after which no committee-gated action can ratify.
    long epoch = ledgerState.currentEpoch() - 1;
    List<CommitteeMember> members = new ArrayList<>(committeeMembers.size());
    // L5: committeeMembers is a hash map (Map.copyOf), so its order varies from run to run; seat
    // the members in the ledger's Map Credential order for a deterministic committee.
    for (Map.Entry<Credential, Long> e :
        committeeMembers.entrySet().stream()
            .sorted(Map.Entry.comparingByKey(Credential.LEDGER_ORDER))
            .toList()) {
      boolean active = e.getValue() >= epoch; // term not yet expired
      members.add(
          new CommitteeMember(Optional.ofNullable(committeeHotKeys.get(e.getKey())), active));
    }
    return new CommitteeState(members, committeeThreshold, !members.isEmpty(), true);
  }

  /** The committee hot-key authorizations folded so far (cold → hot; a defensive copy). */
  public Map<Credential, Credential> committeeHotKeys() {
    return Map.copyOf(committeeHotKeys);
  }

  /** The tracked committee membership (cold credential → term-expiry epoch); a defensive copy. */
  Map<Credential, Long> committeeMembers() {
    return Map.copyOf(committeeMembers);
  }

  /** The tracked committee acceptance quorum (updated by enacted {@code UpdateCommittee}). */
  Ratio committeeThreshold() {
    return committeeThreshold;
  }

  /**
   * Record the tabling epoch of every currently-tabled proposal (first-seen wins, so a proposal
   * keeps the epoch it was tabled in across the epochs it stays open), then prune entries for
   * proposals no longer tabled (enacted/expired/withdrawn) so the map stays bounded. A no-op
   * without an epoch schedule.
   */
  private void recordProposalTabling(long slot) {
    if (epochs == null) {
      return;
    }
    long epoch = epochs.epochOf(slot);
    // Freeze each newly-tabled proposal's expiry under the lifetime in force NOW: a later
    // ParameterChange must not retroactively move it (upstream's Gov.addAction reads the current
    // pp at tabling time).
    long lifetime = ratifyExpiryLifetime();
    var tabled = governance.govState().tabledProposals().keySet();
    for (GovActionId id : tabled) {
      tablingEpoch.putIfAbsent(id, epoch);
      if (lifetime > 0) {
        proposalExpiresAfter.putIfAbsent(id, epoch + lifetime);
      }
    }
    tablingEpoch.keySet().retainAll(tabled);
    proposalExpiresAfter.keySet().retainAll(tabled);
  }

  /**
   * The epoch after which proposal {@code id} expires unenacted (the RATIFY {@code expiresAfter}
   * best-effort input). The ledger's tracked deposit expiry wins when the ledger knows the
   * proposal; otherwise the expiry frozen at tabling time; otherwise {@code tablingEpoch +
   * govActionLifetime} (preserving the pre-freeze behaviour while no lifetime was ever in force). 0
   * for an unknown id.
   */
  public long expiresAfter(GovActionId id, long govActionLifetime) {
    var deposit = ledgerState.proposalDeposits().get(id);
    if (deposit != null) {
      return deposit.expiresAfter();
    }
    Long recorded = proposalExpiresAfter.get(id);
    if (recorded != null) {
      return recorded;
    }
    Long tabledAt = tablingEpoch.get(id);
    return tabledAt == null ? 0L : tabledAt + govActionLifetime;
  }

  /** The recorded tabling epoch per currently-tabled proposal (a defensive copy). */
  public Map<GovActionId, Long> tablingEpochs() {
    return Map.copyOf(tablingEpoch);
  }

  /**
   * Arm a {@link RatifyMonitor} on this from-genesis state — the genesis counterpart of the
   * snapshot wiring in {@code FullNodeMain}. The monitor's live inputs are the gov + delegation
   * state ({@link GovernanceTracker}), per-credential stake (UTxO + rewards) and per-pool stake
   * (the {@link LedgerState} snapshot distribution), and the best-effort committee/expiry from
   * {@link #bestEffortInputs}. {@code currentPParams} is supplied by the caller (the chain's served
   * pparams — tracked by the recurring enactment, the cert's subject). Proves RATIFY is armed from
   * a genesis bootstrap, not a snapshot.
   */
  public RatifyMonitor ratifyMonitor(
      EpochSchedule epochSchedule,
      long bootstrapEpoch,
      Supplier<byte[]> currentPParams,
      CommitteeState committee,
      long govActionLifetime) {
    return new RatifyMonitor(
        epochSchedule,
        bootstrapEpoch,
        GovRelation.ROOT,
        governance::govState,
        governance::delegationState,
        c -> ledgerState.utxoStakeOf(c) + ledgerState.rewardBalanceOf(c),
        () -> livePoolStakes(ledgerState),
        currentPParams,
        epoch -> bestEffortInputs(govActionLifetime, committee));
  }

  /** Per-pool active stake for the current epoch, from the {@link LedgerState} set snapshot. */
  private static Map<Credential, Long> livePoolStakes(LedgerState ls) {
    return ls.poolDistributionForEpoch(ls.currentEpoch())
        .map(
            pd -> {
              Map<Credential, Long> m = new HashMap<>();
              for (PoolDistribution.PoolStake p : pd.pools()) {
                m.put(Credential.keyHash(p.poolId()), p.totalStake());
              }
              return m;
            })
        .orElseGet(Map::of);
  }

  /**
   * A pool's <em>default</em> governance vote (upstream {@code defaultStakePoolVote}): a pool that
   * does not vote on an action falls back to what its reward account is delegated to — an
   * always-abstain DRep ⇒ {@code ABSTAIN} (its stake leaves the SPO denominator), an
   * always-no-confidence DRep ⇒ {@code NO_CONFIDENCE}, anything else (or no delegation) ⇒ {@code
   * NO}. Without this every non-voting pool defaulted to {@code NO}, diluting the SPO yes-ratio far
   * below the chain's (most pools delegate-to-abstain) — so no SPO-gated action (UpdateCommittee,
   * security ParameterChange, HardForkInitiation) could be ratified.
   */
  private VoteTally.DefaultVote poolDefaultVote(Credential poolId) {
    // The one mapping every tally shares (LiveRatifyInputs.defaultVote).
    return LiveRatifyInputs.defaultVote(
        ledgerState
            .poolRewardAccount(HexFormat.of().formatHex(poolId.hash()))
            .flatMap(governance.delegationState()::delegationOf));
  }

  /**
   * Assemble the best-effort RATIFY inputs from the genesis-folded state — the genesis counterpart
   * of {@code SnapshotGovStateLoader.buildInputs}. It carries the parts {@code RatifyMonitor} reads
   * from the best-effort base: the {@code committee} (caller-supplied — seeded from the Conway
   * genesis and advanced by enacted {@code UpdateCommittee} actions), the per-proposal {@code
   * expiresAfter} (tracked here), and a best-effort {@code dRepExpired} (none expired — the soak
   * verifies it). The live DRep/SPO distributions are placeholders; {@code RatifyMonitor} replaces
   * them via {@code LiveRatifyInputs.assemble} using {@code
   * base.dRepExpired/committee/expiresAfter}.
   */
  public Inputs bestEffortInputs(long govActionLifetime, CommitteeState committee) {
    return new Inputs(
        new DRepStakeDistribution(Map.of()), // placeholder — replaced by LiveRatifyInputs.assemble
        credential -> false, // best-effort: no DRep treated as expired
        List.of(), // spoStakes — placeholder, replaced by assemble
        0L, // totalActiveStake — placeholder, replaced by assemble
        committee,
        id -> expiresAfter(id, govActionLifetime),
        // L-RAT: the real treasury pot travels on the base inputs (RatifyMonitor reads
        // base.treasury() when it assembles the live inputs). Fail closed to 0 before pots are
        // seeded: a stalled withdrawal is re-ratified next boundary, an over-draw is not.
        ledgerState.pots().map(Pots::treasury).orElse(0L));
  }

  /**
   * Rotate the stake snapshots for every epoch boundary between the current epoch and the epoch of
   * {@code slot}. A no-op without an epoch schedule or before genesis is seeded ({@code
   * currentEpoch < 0}); the loop also spans a multi-epoch gap. Package-visible for unit testing
   * without a full block. No-reward rotation by default; when {@link #enableRewards} armed the same
   * boundaries credit the epoch reward update (see the class doc).
   */
  void advanceEpochTo(long slot) {
    advanceEpochTo(slot, true);
  }

  /**
   * As {@link #advanceEpochTo(long)}, knowing whether the block that crosses the boundary is a
   * Dijkstra block — WS94, the twin of {@code LedgerStateTracker.advanceEpochTo(long, boolean)}
   * (WS92 C). Upstream the EPOCH rule is the era's (cardano-ledger {@code d93c6546} {@code
   * Conway/Rules/Epoch.hs:290,333} vs {@code Dijkstra/Rules/Epoch.hs:194-195,233-239}) and the
   * first block of an epoch is in that epoch's era, so Dijkstra's order applies only on a W36
   * network AND for a Dijkstra block; magic-164 crosses its Conway epochs 0-3 with Conway's order.
   * {@code dijkstraBlock = true} (the one-argument form) leaves the prototype generation alone to
   * decide, as before.
   */
  void advanceEpochTo(long slot, boolean dijkstraBlock) {
    if (epochs == null || ledgerState.currentEpoch() < 0) {
      return;
    }
    boolean dijkstraEpochRule =
        ledgerState.leiosPrototype().atLeast(LeiosPrototype.W42) && dijkstraBlock;
    long target = epochs.epochOf(slot);
    while (ledgerState.currentEpoch() < target) {
      if (rewardMaxSupply > 0) {
        // Reward-bearing tick: compute the epoch's reward update from the pre-tick state (go
        // snapshot + nesBprev + pots), then tick — applying it and freezing the new mark with the
        // credited rewards. computeRewardUpdate returns empty before the pots/params are seeded.
        if (chainRewardParams != null) {
          // N28: the d this update is computed under, in place of the genesis d for ever.
          ledgerState.setDecentralisation(decentralisationRewarding(ledgerState.currentEpoch()));
        }
        RewardsCalculator.Result update =
            ledgerState
                .computeRewardUpdate(rewardSlotCoeffInverse, rewardEpochLength, rewardMaxSupply)
                .orElse(null);
        ledgerState.tickEpoch(update, Map.of(), List.of(), dijkstraEpochRule);
      } else {
        // no-reward rotation (snapshots only)
        ledgerState.tickEpoch(null, Map.of(), List.of(), dijkstraEpochRule);
      }
      applyPreConwayUpdatesAt(ledgerState.currentEpoch());
      if (servedPParams != null && ledgerState.currentEpoch() >= firstRatifyEpoch) {
        runEnactment(ledgerState.currentEpoch());
      }
      // #6379 (W51A): Dijkstra POOLREAP drops the retiring pools' stake-pool votes from every
      // proposal. AFTER runEnactment (which tallies the epoch just ended — on the first boundary
      // after seeding its fallback reads the LIVE tracker, whose retiring-pool vote must still
      // count for that tally) and immediately before the frozenProposals snapshot below — the set
      // the NEXT boundary ratifies by — so that snapshot never carries a retired pool's vote. The
      // priors land in the tracker's pending undo delta and seal with the crossing block.
      dropRetiredPoolVotesAtBoundary(new LedgerPoint(slot, new byte[32]));
      // LED16-1: freeze the post-boundary proposal/vote set (after runEnactment pruned what this
      // boundary enacted/expired from the live tracker) for the NEXT boundary's RATIFY.
      frozenProposals = governance.govState();
      frozenProposalsEpoch = ledgerState.currentEpoch();
    }
  }

  /**
   * #6379: drop the stake-pool votes of the pools the boundary just crossed retired, from the live
   * governance tracker — the replay twin of the production boundary wiring ({@code
   * GovernanceBoot}). Only the Dijkstra POOLREAP under {@code W51A} records a reaped set (and
   * cleans the votes); every other boundary leaves the votes tabled, as the rc-2026w51 and Conway
   * pins do.
   */
  private void dropRetiredPoolVotesAtBoundary(LedgerPoint point) {
    if (!ledgerState.leiosPrototype().cleansRetiredStakePoolVotesAtBoundary()) {
      return;
    }
    java.util.Set<String> reaped = ledgerState.lastReapedPoolIds();
    if (reaped.isEmpty()) {
      return;
    }
    List<byte[]> ids = new ArrayList<>(reaped.size());
    for (String hex : reaped) {
      ids.add(HexFormat.of().parseHex(hex));
    }
    governance.dropRetiredStakePoolVotes(point, ids);
  }

  /**
   * Whether {@code rawBlock}, about to cross an epoch boundary on a Leios network, is a Dijkstra
   * block. Decoded only there (elsewhere the answer cannot change the order); an undecodable block
   * answers {@code true}, the generation-only choice of before.
   */
  private boolean crossingBlockIsDijkstra(LedgerPoint point, byte[] rawBlock) {
    if (epochs == null
        || !ledgerState.leiosPrototype().atLeast(LeiosPrototype.W42)
        || epochs.epochOf(point.slot()) <= ledgerState.currentEpoch()) {
      return true;
    }
    try {
      return BlockView.decode(rawBlock).isDijkstra();
    } catch (RuntimeException undecodable) {
      return true;
    }
  }

  /**
   * BEAN-AR-20260818-30 — record the hard fork the first time a Conway-era block is folded.
   *
   * <p>The era is carried by the block itself ({@code SegwitBlock.era()}), so this needs no
   * configuration and cannot be confused with an operator's arming choice. Cheap: only consulted
   * until the first Conway block is seen.
   */
  private void observeEraTransitions(LedgerPoint point, byte[] rawBlock) {
    if (conwayFirstEpoch != Long.MAX_VALUE || epochs == null) {
      return; // Conway seen: Babbage, which precedes it, was recorded no later than then
    }
    try {
      com.zw3rk.bean.network.protocols.era.Era era =
          com.zw3rk.bean.consensus.SegwitBlock.decode(rawBlock).era().orElse(null);
      if (era == null) {
        return;
      }
      // N28: the first Babbage-or-later epoch, from which the reward tick has no d to read. A
      // network that starts in Conway records both forks on its first block.
      if (babbageFirstEpoch == Long.MAX_VALUE
          && era.protocolMajorLow()
              >= com.zw3rk.bean.network.protocols.era.Era.BABBAGE.protocolMajorLow()) {
        babbageFirstEpoch = epochs.epochOf(point.slot());
      }
      if (era.protocolMajorLow()
          >= com.zw3rk.bean.network.protocols.era.Era.CONWAY.protocolMajorLow()) {
        conwayFirstEpoch = epochs.epochOf(point.slot());
      }
    } catch (RuntimeException undecodable) {
      // Not a reason to fail the replay: leaving the fork epochs unset simply keeps the previous
      // behaviour for this block rather than guessing a fork epoch.
    }
  }

  /**
   * The decentralisation parameter {@code d} of the reward update computed while {@code
   * operatingEpoch} is the current epoch, the one applied at the boundary out of it (N28).
   *
   * <p>That update reads the <em>previous</em> protocol parameters, those of {@code operatingEpoch
   * - 1} (cardano-ledger {@code a8202cd7f3}, {@code Shelley/LedgerState/PulsingReward.hs:120-138}:
   * {@code pr = es ^. prevPParamsEpochStateL}, {@code d = unboundRational (pr ^. ppDG)}; a boundary
   * sets them with {@code prevPParamsEpochStateL .~ pp}, {@code Shelley/Rules/Epoch.hs:182-183}).
   * So it is the {@code d} in force during {@code operatingEpoch - 1}: the seed's, or the one the
   * latest pre-Conway update adopted at or before that epoch set (key 12, {@code
   * Shelley/PParams.hs:462}).
   *
   * <p>In a Babbage or later epoch it is 0, whatever the Alonzo value was: Babbage's parameters
   * have no {@code d} ({@code ppDG = to (const minBound)}, {@code Babbage/PParams.hs:199}, the same
   * in Conway and Dijkstra), and the hard fork translates the previous parameters with the current
   * ones ({@code Babbage/Translation.hs:161-162}). The boundary of the hard fork itself is not such
   * an epoch's: its update was computed in the last epoch of the old era and is carried over
   * ({@code nesRu = nesRu nes}, {@code Babbage/Translation.hs:56}).
   *
   * <p>The same in {@code cardano-ledger-conway-1.22.1.0}: {@code PulsingReward.hs:120-138}, {@code
   * Epoch.hs:183-184}, {@code Shelley/PParams.hs:446}, {@code Babbage/PParams.hs:198}, {@code
   * Babbage/Translation.hs:158-159, :56}.
   */
  private Ratio decentralisationRewarding(long operatingEpoch) {
    if (operatingEpoch >= babbageFirstEpoch) {
      return Ratio.ZERO;
    }
    return decentralisationFrom.floorEntry(operatingEpoch - 1).getValue();
  }

  /**
   * Whether {@code slot} is an overlay slot of its epoch, so a block in it is not a block made
   * (X25). The node tests {@code isOverlaySlot firstSlot (pp ^. ppDG) slot} with the parameters of
   * the block's own epoch and leaves {@code BlocksMade} alone for an overlay block (cardano-ledger
   * {@code a8202cd7f3}, {@code Shelley/Rules/Bbody.hs:239, :249}, {@code
   * Shelley/BlockBody/Internal.hs:294-308}, {@code Slot.hs:117-130}; {@code
   * cardano-ledger-conway-1.22.1.0}: {@code Shelley/Rules/Bbody.hs:260-261}, {@code
   * Internal.hs:289-296}, {@code BHeaderView.hs:45-58}). The {@code d} in force for the epoch is
   * the one an update adopted for it or before, 0 from Babbage on ({@link
   * #decentralisationRewarding}'s sources). Without the reward tick no {@code d} is tracked and
   * nothing reads the count: every block counts, as before.
   */
  private boolean isOverlaySlot(long slot) {
    if (chainRewardParams == null || epochs == null) {
      return false;
    }
    long epoch = epochs.epochOf(slot);
    if (epoch >= babbageFirstEpoch) {
      return false;
    }
    Ratio d = decentralisationFrom.floorEntry(epoch).getValue();
    return d.numerator().signum() > 0
        && OverlayLeadership.isOverlaySlot(slot, epochs.firstSlotOf(epoch), d);
  }

  /**
   * Put the reward-formula half of a pre-Conway update adopted for {@code epochInForce} in force
   * (N28): {@code nOpt}, {@code a0}, {@code rho}, {@code tau} and {@code d}, update keys 8 to 12
   * ({@link PreConwayPParamUpdate.RewardParamDelta}). An update that sets none of them, and a
   * replay without the reward tick, change nothing.
   *
   * <p>{@code rho}, {@code tau}, {@code a0} and {@code nOpt} are staged in the ledger for {@code
   * epochInForce} ({@link LedgerState#stageRewardParams}), which is what makes the update of the
   * boundary out of {@code epochInForce} still read the old values and the next one the new; the
   * ledger keeps its own {@code d} there, so {@code d} is recorded for {@link
   * #decentralisationRewarding}.
   */
  private void adoptRewardParams(long epochInForce, byte[] ppupdate) {
    if (chainRewardParams == null) {
      return; // no reward tick: nothing reads them
    }
    PreConwayPParamUpdate.RewardParamDelta delta = PreConwayPParamUpdate.rewardParamDelta(ppupdate);
    if (delta.isEmpty()) {
      return;
    }
    chainRewardParams = delta.overlay(chainRewardParams);
    ledgerState.stageRewardParams(epochInForce, chainRewardParams);
    delta.decentralisation().ifPresent(d -> decentralisationFrom.put(epochInForce, d));
  }

  /**
   * Apply the pre-Conway pparam updates that take effect entering {@code epoch} — i.e. those the
   * chain adopted at the boundary just crossed: the genesis-quorum winner among the proposals that
   * voted in {@code epoch - 1} (≥ {@link #updateQuorum} genesis keys submitting an identical {@code
   * protocol_param_update}), folded as a scalar delta into {@link #preConwayScalarUpdates}
   * (last-write-wins across epochs). The seed picks these up at the first recurring-enactment
   * boundary ({@link #runEnactment}).
   *
   * <p>Drains everything due at <em>or before</em> {@code epoch}, oldest first, so the map stays
   * bounded even if a chain were to carry a proposal whose effective epoch has already passed
   * (which upstream's {@code PPUpdateWrongEpoch} check makes impossible on a valid chain) and so a
   * later adoption always wins over an earlier one.
   *
   * <p>Applied <b>after</b> the snapshot rotation in {@link #advanceEpochTo}, matching upstream
   * {@code Shelley.Rules.Epoch}: SNAP runs with the pre-adoption {@code pp} ({@code SnapEnv ls pp})
   * and only then does UPEC install {@code pp'}, so the boundary's snapshot never sees the new
   * values.
   */
  private void applyPreConwayUpdatesAt(long epoch) {
    NavigableMap<Long, Map<String, byte[]>> due = pendingPreConwayUpdates.headMap(epoch, true);
    while (!due.isEmpty()) {
      Map.Entry<Long, Map<String, byte[]>> adopted = due.pollFirstEntry();
      // BEAN-AR-20260818-30: a pre-Conway proposal that would only take effect AT OR AFTER the hard
      // fork never takes effect at all. Upstream's translateGovState builds the Conway gov-state
      // from
      // `emptyGovState`, carrying across only curPParams/prevPParams/futurePParams (cardano-ledger
      // 9edd1c66, Conway/Translation.hs:162-172) — the pending PROPOSAL MAPS are not translated, so
      // anything still in flight at the fork is dropped.
      //
      // BEAN-AR2-20260818-11: `>` and not `>=`. The distinction is which of the two pre-Conway
      // buckets this is. `futurePParams` is NOT a pending proposal — it is the already-decided
      // outcome, and translateGovState carries it across explicitly:
      //
      //     & cgsFuturePParamsL .~ futurePParams          -- Conway/Translation.hs:172
      //
      // Conway's very first epoch boundary then adopts it:
      //
      //     & cgsCurPParamsL .~ nextEpochPParams govState0   -- Conway/Rules/Epoch.hs:323
      //
      // and `nextEpochPParams` reads `knownFuturePParams` off that same carried field
      // (State/Governance.hs:131-133). This is the mechanism by which the fork's OWN protocol
      // version update takes effect at all, so it cannot be the dropped bucket.
      //
      // A main-window pre-Conway update (`te == curEpoch`) is materialised into futurePParams at
      // submission (Shelley/Rules/Ppup.hs:190-191) and solidified two stability windows before the
      // epoch end (Shelley/Rules/Tick.hs solidifyNextEpochPParams). So effective-at-C is ADOPTED;
      // only the late-window bucket, effective at C+1 or later, is still a bare proposal at the
      // fork and dies with the untranslated maps.
      //
      // Gated on the epoch of the first CONWAY-ERA BLOCK, never on firstRatifyEpoch — see
      // #conwayFirstEpoch for why that distinction is the whole difficulty here.
      if (adopted.getKey() > conwayFirstEpoch) {
        continue; // dropped at the hard fork, exactly as upstream drops it
      }
      // Superseded note:
      //
      // Upstream drops pending proposals at the Conway hard fork: translateGovState builds the
      // Conway gov-state from `emptyGovState` and carries across only
      // curPParams/prevPParams/futurePParams (cardano-ledger 9edd1c66,
      // Conway/Translation.hs:162-172), so a PPU voted in the LAST pre-Conway epoch never takes
      // effect. bean applies it, which is the divergence.
      //
      // Gating this on `firstRatifyEpoch` looks right and is wrong: that field means "the epoch
      // from
      // which Conway enactment is ARMED", which the production driver happens to align with the
      // hard
      // fork but which callers also use purely as a seeding cursor —
      // Regression_amed09_preconway_ppu_adoption_boundary arms it at `epoch - 1` just to advance to
      // `epoch`, so the gate discarded a main-window update that is legitimately in force and broke
      // that test. Closing this needs a hard-fork epoch modelled separately from the arming epoch,
      // which this replay does not have.
      PreConwayPParamUpdate.quorumWinner(
              new PreConwayPParamUpdate.Proposals(adopted.getValue(), adopted.getKey() - 1),
              updateQuorum)
          .ifPresent(
              ppupdate -> {
                preConwayScalarUpdates.putAll(
                    PreConwayPParamUpdate.scalarDelta(ppupdate, PRECONWAY_UPDATE_KEY));
                adoptRewardParams(adopted.getKey(), ppupdate);
              });
    }
  }

  /**
   * Enable the reward-bearing epoch tick (#42): each boundary credits the epoch's staking rewards
   * (monetary expansion + pool/member rewards + treasury/reserve deltas) into the new mark, so the
   * per-credential stake reflects {@code UTxO + rewards} — the distribution RATIFY consumes. Seeds
   * the genesis money pots + reward parameters (rho/tau/a0/nOpt/d). Without this the tick rotates
   * snapshots only (rewards stay zero). The reward constants are the network's {@code 1/f}, epoch
   * length, and max ADA supply.
   *
   * <p>The seeded parameters are those of the first epoch only (N28): {@code d} is 0 from the first
   * Babbage-or-later epoch on, and an adopted pre-Conway update replaces the values it sets. This
   * form does not know the genesis quorum, so it follows those updates only when the self-contained
   * seed ({@link #enableSelfContainedRatify}) arms their fold; {@link
   * #enableRewards(ShelleyGenesis, Pots)} arms it by itself.
   */
  public void enableRewards(
      long slotCoeffInverse,
      long epochLength,
      long maxSupply,
      RewardParams rewardParams,
      Pots genesisPots) {
    ledgerState.seedRewardParams(rewardParams);
    ledgerState.seedPots(genesisPots);
    this.rewardSlotCoeffInverse = slotCoeffInverse;
    this.rewardEpochLength = epochLength;
    this.rewardMaxSupply = maxSupply;
    this.chainRewardParams = rewardParams;
    decentralisationFrom.clear();
    if (rewardParams != null) {
      decentralisationFrom.put(Long.MIN_VALUE, rewardParams.d()); // in force until an update
    }
  }

  /**
   * As {@link #enableRewards(long, long, long, RewardParams, Pots)} with the reward constants and
   * the first epoch's reward parameters of {@code shelley}, and with its update quorum: the replay
   * then tallies the pre-Conway update proposals of the blocks it folds, so the reward parameters
   * follow every update the genesis keys adopted (N28), with or without the self-contained seed.
   */
  public void enableRewards(ShelleyGenesis shelley, Pots genesisPots) {
    enableRewards(
        shelley.slotCoeffInverse(),
        shelley.epochLength(),
        shelley.maxLovelaceSupply(),
        shelley.rewardParams(),
        genesisPots);
    this.updateQuorum = shelley.updateQuorum();
    this.updateQuorumKnown = true;
  }

  /**
   * Enable the recurring-enactment tick (#42 — the flip's behavior): from {@code bootstrapEpoch +
   * 1}, every epoch boundary runs RATIFY ({@link GovernanceEnactment#enactForEpoch}) on the live
   * state and <b>applies</b> the result, threading the served pparams + enacted-id chain forward.
   * Seed with the genesis-era served pparams + initial committee; {@link #currentPParams} then
   * reflects every enacted {@code ParameterChange}. This is exactly what the live flip does — the
   * cert compares the per-boundary served pparams to a node oracle.
   */
  public void enableRatify(
      byte[] genesisPParams,
      Map<Credential, Long> committeeMembers,
      Ratio committeeThreshold,
      long govActionLifetime,
      long bootstrapEpoch) {
    this.servedPParams = genesisPParams.clone();
    this.enactRelation = GovRelation.ROOT;
    this.committeeMembers = Map.copyOf(committeeMembers);
    this.committeeThreshold = committeeThreshold;
    this.ratifyGovActionLifetime = govActionLifetime;
    // The ledger records a replayed proposal's deposit (and its expiry) only once it knows the
    // lifetime; unseeded, the deposit leaves the UTxO and is never returned.
    ledgerState.seedGovActionLifetime(govActionLifetime);
    this.firstRatifyEpoch = bootstrapEpoch + 1;
    seedPoolDepositFrom(genesisPParams);
  }

  /**
   * Teach the ledger the {@code poolDeposit} the served pparams carry (idx 6), unless it already
   * has one: without it a pool registration records no deposit and POOLREAP refunds nothing ({@code
   * Shelley/Rules/PoolReap.hs:179-193}). A pparams blob that is not a full Conway array (a minimal
   * test seed) carries no readable deposit and seeds nothing.
   */
  private void seedPoolDepositFrom(byte[] pparams) {
    if (ledgerState.poolDeposit() > 0) {
      return;
    }
    try {
      Long deposit = PParamsScalars.decode(pparams).scalars().get("stakePoolDeposit");
      if (deposit != null && deposit > 0) {
        ledgerState.seedPoolDeposit(deposit);
      }
    } catch (RuntimeException notAFullConwayArray) {
      // no readable deposit: leave the ledger unseeded, exactly as before
    }
  }

  /**
   * Enable the recurring enactment with a <b>self-contained</b> served-pparams seed derived from
   * the genesis files (P4 of #47/#52) — no external {@code --pparams}. The seed is the
   * Conway-boundary scalar surface built from genesis: the Shelley scalars (P1), plus the Alonzo +
   * Conway hard-fork scalar additions (P3a), serialized to the Conway array (P3b). The Conway
   * protocol version is supplied (the deployed PV at the seed epoch). The recurring enactment then
   * threads it forward exactly as {@link #enableRatify}. (Explicit pre-Conway updates (P2) and the
   * per-network voting thresholds are layered as refinements; on quiet testnets the genesis+HF
   * defaults dominate.)
   */
  public void enableSelfContainedRatify(
      ShelleyGenesis shelley,
      String alonzoGenesisJson,
      String conwayGenesisJson,
      long bootstrapEpoch,
      long conwayProtocolMajor) {
    enableSelfContainedRatify(
        shelley, alonzoGenesisJson, conwayGenesisJson, bootstrapEpoch, conwayProtocolMajor, null);
  }

  /**
   * As {@link #enableSelfContainedRatify(ShelleyGenesis, String, String, long, long)}, but overlays
   * the genesis-derived scalars onto a caller-supplied Conway pparams <b>base array</b> rather than
   * {@link PParamsSerializer}'s built-in {@link
   * com.zw3rk.bean.ledger.conway.ConwayProtocolParams} base. The base carries the non-scalar
   * fields the genesis seed does not track — in particular {@code cost_models} (positional index
   * 15). The phase-2 cost-model tracker (ADR-0027 Incr 2.5) passes a base whose idx-15 carries the
   * deployed V3 cost model (from {@code conway-genesis.json}'s {@code plutusV3CostModel}, or a
   * Conway snapshot's pparams), so {@link #currentPParams()} — re-parsed by {@link
   * Phase2GenesisSoak} per epoch — reflects the cost model active at each epoch, evolving via
   * enacted {@code cost_models} ParameterChange actions ({@link
   * com.zw3rk.bean.ledger.conway.Enact}).
   *
   * @param baseArray the Conway pparams positional-array CBOR to overlay onto, or {@code null} for
   *     the built-in deployed-Conway default (empty cost models)
   */
  public void enableSelfContainedRatify(
      ShelleyGenesis shelley,
      String alonzoGenesisJson,
      String conwayGenesisJson,
      long bootstrapEpoch,
      long conwayProtocolMajor,
      byte[] baseArray) {
    PParamsState derived =
        PParamsState.fromShelley(shelley)
            .withScalars(EraPParamDefaults.alonzoScalars(alonzoGenesisJson))
            .withScalars(EraPParamDefaults.conwayScalars(conwayGenesisJson))
            .withProtocolVersion(conwayProtocolMajor, 0);
    // Remember the base state + the genesis update quorum: the served seed is FINALIZED at the
    // first
    // recurring-enactment boundary as `derived` with the folded pre-Conway updates applied on top
    // (so it carries the deployed Babbage values, not the Shelley-genesis defaults).
    this.seedState = derived;
    this.seedBaseArray = baseArray == null ? null : baseArray.clone();
    this.updateQuorum = shelley.updateQuorum();
    this.updateQuorumKnown = true;
    byte[] seed = serializeSeed(derived);
    long govActionLifetime = derived.scalar("govActionLifetime").orElse(30L);
    // The committee membership + quorum come from the same conway-genesis; the hot keys are folded
    // from the replayed blocks (a from-genesis replay has no snapshot VState to read them from).
    ConwayGenesisCommittee committee = ConwayGenesisCommittee.parse(conwayGenesisJson);
    enableRatify(
        seed, committee.members(), committee.threshold(), govActionLifetime, bootstrapEpoch);
  }

  /**
   * Serialize the genesis-derived scalar state to the Conway pparams array, overlaying onto the
   * caller-supplied {@link #seedBaseArray} (cost-model-bearing) when set, else {@link
   * PParamsSerializer}'s built-in deployed-Conway base. Used for both the initial seed and the
   * first-boundary finalization so a non-default base carries through unchanged.
   */
  private byte[] serializeSeed(PParamsState state) {
    return seedBaseArray == null
        ? PParamsSerializer.toConwayArray(state)
        : PParamsSerializer.toConwayArray(state, seedBaseArray);
  }

  /**
   * The {@code govActionLifetime} the RATIFY expiry inputs use (X32): the one in force in the
   * ledger, which follows an enacted {@code ParameterChange}, else the seeded one. Package-visible
   * as a test seam.
   */
  long ratifyExpiryLifetime() {
    long inForce = ledgerState.govActionLifetime();
    return inForce >= 0 ? inForce : ratifyGovActionLifetime;
  }

  /**
   * Run RATIFY for {@code epoch} on the live state and apply it: assemble the inputs (live DRep/SPO
   * distributions + best-effort committee/expiry), enact, then thread the new served pparams + the
   * enacted-id chain forward. Recorded as {@link #lastCandidate} for the oracle comparison.
   */
  private void runEnactment(long epoch) {
    // Finalize the self-contained seed at the first recurring-enactment boundary: re-derive the
    // served pparams as the genesis-derived base PLUS the pre-Conway updates folded over the whole
    // pre-Conway replay (all complete by now — they only occur pre-Conway). This is what gives the
    // seed the deployed Babbage-era values (maxBlockBodySize, minPoolCost, …) no Conway gov action
    // changes. (External --pparams seeds have no seedState and keep their supplied value.)
    //
    // A replay armed from the first boundary (firstRatifyEpoch 0) crosses boundaries while the
    // pre-Conway updates are still arriving, so it re-derives the seed at each boundary and
    // finalizes only once the first Conway epoch is reached (or an action was enacted, after which
    // the served value is no longer a pure seed). Armed later, the first boundary finalizes as
    // before.
    if (!seedFinalized && seedState != null) {
      servedPParams = serializeSeed(seedState.withScalars(preConwayScalarUpdates));
      seedFinalized = firstRatifyEpoch > 0 || epoch >= conwayFirstEpoch;
    }
    Inputs base = bestEffortInputs(ratifyExpiryLifetime(), liveCommittee());
    Inputs live =
        LiveRatifyInputs.assemble(
            governance.delegationState(),
            // Weight the DRep distribution by the SAME `set` snapshot the SPO distribution uses
            // (and
            // the chain uses for ratification) — not the live incremental stake — so bean's DRep
            // accepted-ratios match the chain's.
            ledgerState::setSnapshotStakeOf,
            livePoolStakes(ledgerState),
            this::poolDefaultVote,
            base.dRepExpired(),
            base.committee(),
            base.expiresAfter(),
            base.treasury());
    // LED16-1: RATIFY judges the proposals and votes frozen at the PREVIOUS boundary (the DRep
    // pulser upstream creates at the boundary into epoch - 1 and consumes one boundary later), not
    // the live tracker — which already holds what was tabled and voted during the epoch that just
    // ended. Without a frozen snapshot (the first boundary after seedGenesis, or a direct unit-test
    // call) fall back to the live state. Either way, exclude proposals tabled during epoch - 1 or
    // later: they are not ratified until the next boundary, and stay tabled for it.
    GovState tallyGov = governance.govState();
    if (frozenProposals != null && frozenProposalsEpoch == epoch - 1) {
      tallyGov = frozenProposals;
    }
    List<GovActionId> justTabled = new ArrayList<>();
    for (Map.Entry<GovActionId, Long> e : tablingEpoch.entrySet()) {
      if (e.getValue() >= epoch - 1) {
        justTabled.add(e.getKey());
      }
    }
    if (!justTabled.isEmpty()) {
      tallyGov = tallyGov.removeProposals(justTabled);
    }
    // Diagnostic (-Dcardano.bean.ratify.explain): print per-tabled-proposal which RATIFY gate fails
    // (DRep / SPO / committee ratio vs threshold, prev-action chain) — to pin down why a
    // chain-ratified
    // proposal is not ratified by bean. Read-only; off unless the flag is set.
    if (RATIFY_EXPLAIN && !tallyGov.tabledProposals().isEmpty()) {
      System.out.printf(
          "[ratify-explain] epoch %d delegations=%d registeredDReps=%d dRepDist=%d"
              + " totalDRepStake=%d%n",
          epoch,
          governance.delegationState().delegations().size(),
          governance.delegationState().registeredDReps().size(),
          live.dRepDistribution().perDRep().size(),
          live.dRepDistribution().perDRep().values().stream().mapToLong(Long::longValue).sum());
      for (GovernanceEnactment.ProposalDiagnostic d :
          GovernanceEnactment.explain(tallyGov, servedPParams, enactRelation, live)) {
        System.out.printf(
            "[ratify-explain] epoch %d %s%s accept=%b prev=%b dRepVotes=%d/yes=%d dRep=%s(%b)"
                + " spo=%s(%b) cc=%s(%b)%n",
            epoch,
            d.action(),
            d.paramKeys().isEmpty() ? "" : d.paramKeys(),
            d.accept(),
            d.prevExpected(),
            d.dRepVoteCount(),
            d.dRepYesCount(),
            d.dRepRatio(),
            d.dRepOk(),
            d.spoRatio(),
            d.spoOk(),
            d.committeeRatio(),
            d.committeeOk());
      }
    }
    RatifyLoop.Outcome outcome =
        GovernanceEnactment.enactForEpoch(tallyGov, servedPParams, enactRelation, epoch, live);
    servedPParams = outcome.pparams();
    if (!outcome.enactedIds().isEmpty()) {
      seedFinalized = true; // an enacted action changed the served value: never re-derive over it
    }
    enactRelation = outcome.enacted();
    lastCandidate = outcome;
    // Committee evolution: fold any enacted UpdateCommittee into the live committee membership +
    // terms + threshold, so the committee stays current across the replay. Without it the genesis
    // committee expires at its term-end and no later committee-gated action (ParameterChange /
    // HardForkInitiation) can be ratified — the post-bootstrap enactment gap.
    List<GovAction> enacted = new ArrayList<>();
    for (GovActionId id : outcome.enactedIds()) {
      governance.govState().proposal(id).map(p -> p.action()).ifPresent(enacted::add);
    }
    enacted.forEach(this::foldIfUpdateCommittee);
    // Drop what this boundary removed from the tabled set — the enacted ids plus the expired
    // ones and the siblings/descendants upstream's enactment drops with them — from the live
    // tracker (so nothing removed is ever ratified twice) and from the tabling/expiry maps (so
    // they stay bounded), and return every removed proposal's deposit, not just the enacted ones'.
    Set<GovActionId> removed =
        governance.govState().idsRemovedByEnactment(outcome.enactedIds(), outcome.expiredIds());
    if (!removed.isEmpty()) {
      long pruneSlot =
          epochs != null
              ? epochs.firstSlotOf(epoch)
              : (governance.currentPoint() != null ? governance.currentPoint().slot() : epoch);
      if (governance.currentPoint() != null && pruneSlot <= governance.currentPoint().slot()) {
        pruneSlot = governance.currentPoint().slot();
      }
      governance.pruneRatified(
          new LedgerPoint(pruneSlot, new byte[32]), outcome.enactedIds(), outcome.expiredIds());
      tablingEpoch.keySet().removeAll(removed);
      proposalExpiresAfter.keySet().removeAll(removed);
    }
    List<GovActionId> depositRefundIds =
        removed.isEmpty() ? outcome.enactedIds() : new ArrayList<>(removed);
    settleEnacted(depositRefundIds, enacted);
  }

  /**
   * The ledger-side effects of the actions enacted at a boundary, in EPOCH's order: the treasury
   * withdrawals are paid ({@code Conway/Rules/Epoch.hs:304}, cardano-ledger {@code a8202cd7f3};
   * {@code :307} at conway-1.22.1.0), then the enacted actions' deposits are returned to their
   * return accounts ({@code :333}). Package-visible as a test seam.
   *
   * <p>X25: then the {@code protocol_param_update} of every enacted {@code ParameterChange}, in
   * enactment order, goes to the ledger for the epoch just entered ({@link
   * LedgerState#applyEnactedParameterUpdates}, the call the node's tracker makes at the same
   * point). ENACT applies the update ({@code Conway/Rules/Enact.hs:89-91}, both trees), the
   * boundary puts it in force and keeps the old parameters as the previous ones ({@code
   * Conway/Rules/Epoch.hs:327-328}; {@code :330-331}), and the reward update reads the previous
   * ones ({@code Shelley/LedgerState/PulsingReward.hs:120-140}, both trees): an enacted {@code
   * nOpt}, {@code a0}, {@code rho} or {@code tau} reaches the update out of the next epoch. The
   * served parameters already carried it; the reward tick did not.
   */
  void settleEnacted(List<GovActionId> enactedIds, List<GovAction> enacted) {
    payEnactedTreasuryWithdrawals(enacted);
    ledgerState.returnEnactedProposalDeposits(enactedIds);
    List<byte[]> parameterUpdates = new ArrayList<>();
    for (GovAction action : enacted) {
      if (action instanceof GovAction.ParameterChange change) {
        parameterUpdates.add(change.protocolParamUpdate());
      }
    }
    if (!parameterUpdates.isEmpty()) {
      ledgerState.applyEnactedParameterUpdates(ledgerState.currentEpoch(), parameterUpdates);
    }
  }

  /**
   * Pay the {@code TreasuryWithdrawals} among the actions enacted at this boundary: each registered
   * account is credited and the treasury is debited by exactly what was credited; a withdrawal to
   * an unregistered account stays in the treasury. Upstream accumulates them as {@code
   * ensWithdrawals} (keyed by credential, amounts summed, {@code Conway/Rules/Enact.hs:97-103}) and
   * {@code applyEnactedWithdrawals} pays them in EPOCH ({@code Conway/Rules/Epoch.hs:213-246}, call
   * at {@code :304} at {@code a8202cd7f3}; {@code :307} at conway-1.22.1.0), after SNAP and
   * POOLREAP, which is where this replay runs enactment. Package-visible as a test seam.
   */
  void payEnactedTreasuryWithdrawals(List<GovAction> enacted) {
    Map<Credential, Long> withdrawals = new HashMap<>();
    for (GovAction action : enacted) {
      if (!(action instanceof GovAction.TreasuryWithdrawals tw)) {
        continue;
      }
      int n = Math.min(tw.rewardAccounts().size(), tw.coins().size());
      for (int i = 0; i < n; i++) {
        Credential c = Addresses.rewardAccountCredential(tw.rewardAccounts().get(i));
        Long coin = tw.coins().get(i);
        if (c != null && coin != null && coin > 0) {
          withdrawals.merge(c, coin, Math::addExact);
        } else if (c == null) {
          // HC43: upstream's keys are decoded RewardAccounts (Enact.hs:97-103), never malformed.
          System.getLogger(GenesisStakingReplay.class.getName())
              .log(
                  System.Logger.Level.WARNING,
                  "replay: enacted treasury withdrawal to a malformed reward account; the coin"
                      + " stays in the treasury — the replayed state diverged from the chain");
        }
      }
    }
    ledgerState.applyEnactedWithdrawals(withdrawals);
  }

  /**
   * Apply an enacted {@code UpdateCommittee} to the tracked committee: drop the {@code removed}
   * cold credentials, add/refresh the {@code added} members (cold credential → term-end epoch), and
   * set the new quorum threshold. A no-op for any other action. The new members' hot-key
   * authorizations are folded separately from the replayed {@code auth_committee_hot} certs.
   *
   * <p>WS49 item 3: also prunes {@link #committeeHotKeys} to the resulting membership, matching the
   * production rule ({@code GovernanceTracker.pruneCommitteeHotKeys}, WS48): upstream EPOCH
   * intersects the committee state with the committee just put in force (cardano-ledger {@code
   * a8202cd7f3} {@code Conway/Rules/Epoch.hs:325,345-347}), so a removed member's stale key does
   * not survive to be re-counted if the member is later re-added without a fresh authorization.
   * This harness has no {@code NoConfidence} handling of its own (class doc: quarantined, its own
   * committee map, no production rule taken from it), so that boundary's full-clear is out of scope
   * here.
   */
  void foldIfUpdateCommittee(GovAction action) {
    if (!(action instanceof GovAction.UpdateCommittee uc)) {
      return;
    }
    Map<Credential, Long> members = new HashMap<>(committeeMembers);
    for (Credential removed : uc.removed()) {
      members.remove(removed);
    }
    for (var added : uc.added()) {
      members.put(added.coldCredential(), added.epoch());
    }
    committeeMembers = Map.copyOf(members);
    committeeHotKeys.keySet().retainAll(members.keySet());
    committeeThreshold =
        Ratio.of(
            uc.quorum().numerator().longValueExact(), uc.quorum().denominator().longValueExact());
  }

  /**
   * The served protocol parameters after recurring enactment (a defensive copy), or null if the
   * tick is disabled. After each boundary this reflects every enacted ParameterChange.
   */
  public byte[] currentPParams() {
    return servedPParams == null ? null : servedPParams.clone();
  }

  /** The most recent epoch-boundary RATIFY outcome (enacted ids + served pparams), or null. */
  public RatifyLoop.Outcome lastCandidate() {
    return lastCandidate;
  }
}
