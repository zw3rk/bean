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
package com.zw3rk.bean.ledger.conway;

import java.util.HashMap;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

/**
 * The live <b>certificate / stake / pool state</b> maintained from the followed chain — the part of
 * the ledger beyond the UTxO that Praos leader election and epoch transitions need (plan 1b/1c,
 * {@code lode/plan/block-producer-readiness.md}). Today only the UTxO is tracked live ({@link
 * LedgerDb}); this is the sibling subsystem that tracks who is registered, who delegates to which
 * pool, and which pools exist — so the per-epoch stake-pool distribution {@link PoolDistribution}
 * can be derived from the chain instead of frozen at the bootstrap snapshot.
 *
 * <p><b>Scope landed.</b> The certificate effects on the delegation map, the
 * registered-stake-credential set, and the registered-pool set ({@code poolId → VRF key hash}); the
 * live <b>incremental stake</b> ({@link IncrementalStake}) — each staking credential's
 * UTxO-controlled lovelace, maintained as outputs are produced/consumed (staking part via {@link
 * Addresses}); and the <b>mark/set/go snapshot rotation</b> ({@link StakeSnapshots}) that derives
 * the per-epoch {@link PoolDistribution} from the {@code set} snapshot — so {@link
 * #poolDistributionForEpoch} returns real data once seeded. What is <em>not</em> yet here:
 *
 * <ul>
 *   <li><b>Live reward computation</b> — the pots (treasury/reserves/fees) and per-credential
 *       reward balances are now maintained ({@link #seedPots}/{@link #seedRewards}/{@link
 *       #accrueFees}/{@link #applyRewardUpdate}) and the reward balance is folded into the active
 *       stake a {@code mark} freezes. What remains is computing the reward update from
 *       <em>live</em> inputs — per-pool block counts ({@code nesBprev}) and full pool parameters —
 *       to feed {@link RewardsCalculator} at the boundary; until then a self-frozen {@code mark}
 *       grows only by UTxO movement + seeded reward balances. Bit-exactness is the live cross-check
 *       (§4.3). (1c.)
 *   <li><b>Pool retirement at the boundary</b> — {@link #applyStakeCerts} records retirements but
 *       does not yet drop a retiring pool's stake at the epoch it takes effect. (Refinement, caught
 *       by the live distribution cross-check.)
 *   <li><b>is_valid=false collateral</b> — a phase-2-failed transaction consumes its collateral
 *       (not its inputs) and produces its collateral-return output; {@link #applyTransaction} folds
 *       only the valid-transaction input/output flow today. A small, documented stake gap until
 *       phase-2 (M5), caught by the live distribution cross-check.
 * </ul>
 *
 * <p><b>Mutable state behind a synchronization contract.</b> Unlike the small immutable governance
 * accumulators, the cert/stake maps are large (≈1M stake credentials on mainnet) so copy-on-write
 * per block is impractical; this mirrors {@link LedgerDb}'s in-place mutation. The single writer is
 * the follow loop; this class itself is <em>not</em> synchronized — confinement and locking are the
 * caller's responsibility (the {@code LedgerStateTracker} holds it under its monitor).
 *
 * <p><b>Rollback (open design decision).</b> A reorg within {@code k} can change which certificates
 * are in effect, which changes leadership — so unlike the forward-only governance accumulators, the
 * cert/stake state needs <em>precise</em> undo before it feeds leader-election validation. The
 * intended mechanism is a bounded per-block diff history (as {@link LedgerDb} keeps for the UTxO);
 * it is not built yet. Until then {@link #note} is a no-op placeholder and callers must treat a
 * rolled-back range as state they cannot yet trust.
 */
public final class LedgerState {

  private static final HexFormat HEX = HexFormat.of();

  /** staking credential → pool id it delegates to (28-byte cold-key hash). */
  private final Map<Credential, byte[]> delegations = new HashMap<>();

  /** the set of currently-registered staking credentials. */
  private final Set<Credential> registeredStake = new HashSet<>();

  /** registered pools: pool id (hex) → VRF key hash. */
  private final Map<String, byte[]> registeredPools = new HashMap<>();

  /**
   * each staking credential's UTxO-controlled lovelace, maintained per produced/consumed output.
   */
  private final IncrementalStake stake = new IncrementalStake();

  /**
   * the rotating mark/set/go snapshots; {@code null} until {@link #seedSnapshots} from bootstrap.
   */
  private StakeSnapshots snapshots;

  /** the pots (treasury, reserves, fees); {@code null} until {@link #seedPots} from bootstrap. */
  private Pots pots;

  /** the reward formula params (ρ, τ, a0, nOpt); {@code null} until {@link #seedRewardParams}. */
  private RewardParams rewardParams;

  /** each staking credential's reward balance (the non-UTxO half of its active stake). */
  private final Map<Credential, Long> rewardBalances = new HashMap<>();

  /** Start from empty state (a fresh chain). A snapshot-seeded constructor follows in 1b step 2. */
  public LedgerState() {}

  /**
   * Fold one transaction's stake-side certificates into the running state, in {@code register →
   * delegate → pool-register} order. For a chain-valid transaction this yields the same end state
   * as strict per-certificate ordering (you cannot delegate an unregistered credential), so the
   * split is safe here; strict ordering only matters once we <em>validate</em> certificate
   * preconditions (plan TX-5). Pool retirements are recorded by id but only take effect at the
   * epoch boundary, applied by the snapshot rotation (not yet built), so they are ignored here.
   */
  public void applyStakeCerts(StakeDelegationCerts.TxStakeCerts certs) {
    for (Credential c : certs.stakeRegistrations()) {
      registeredStake.add(c);
    }
    for (StakeDelegationCerts.PoolDelegation d : certs.poolDelegations()) {
      delegations.put(d.staker(), d.poolId());
    }
    for (StakeDelegationCerts.PoolRegistration p : certs.poolRegistrations()) {
      registeredPools.put(HEX.formatHex(p.poolId()), p.vrfKeyHash());
    }
    for (Credential c : certs.stakeDeregistrations()) {
      registeredStake.remove(c);
      delegations.remove(c); // a deregistered credential no longer delegates
    }
  }

  /**
   * Fold one <em>valid</em> transaction's input/output flow into the incremental stake: each spent
   * input leaves the UTxO (subtracting its staking credential's stake), each output enters it
   * (adding to the staking credential in its address). The produced output's ref is {@code (txId,
   * index)} where {@code txId} is the transaction-body hash ({@link Transaction#txId()}). A
   * transaction never spends its own outputs, so the within-transaction order of consume vs produce
   * is immaterial; across a block, transactions must be applied in block order so a later
   * transaction can spend an earlier one's output.
   */
  public void applyTransaction(Transaction tx) {
    for (Transaction.Input in : tx.inputs()) {
      stake.consume(in);
    }
    List<Transaction.Output> outs = tx.outputs();
    for (int i = 0; i < outs.size(); i++) {
      Transaction.Output o = outs.get(i);
      stake.produce(new Transaction.Input(tx.txId(), i), o.address(), o.value().coin());
    }
  }

  /**
   * Seed one snapshot UTxO output into the incremental stake (the bootstrap-resume path): replay
   * every entry of the loaded snapshot UTxO through this so a later {@link #applyTransaction} that
   * spends a pre-snapshot output can subtract its stake. A no-op for outputs without a staking
   * credential.
   */
  public void seedUtxo(Transaction.Input outRef, byte[] address, long coin) {
    stake.produce(outRef, address, coin);
  }

  /** The UTxO-controlled lovelace of {@code stakeCredential} (the reward half is added in 1c). */
  public long utxoStakeOf(Credential stakeCredential) {
    return stake.stakeOf(stakeCredential);
  }

  /** The number of distinct staking credentials currently controlling UTxO stake. */
  public int stakeCredentialCount() {
    return stake.credentialCount();
  }

  /** The number of staking credentials currently delegating to some pool. */
  public int delegationCount() {
    return delegations.size();
  }

  /** The pool {@code poolId} (hex) that {@code staker} delegates to, if any. */
  public Optional<String> delegatedPool(Credential staker) {
    byte[] pool = delegations.get(staker);
    return pool == null ? Optional.empty() : Optional.of(HEX.formatHex(pool));
  }

  /** Whether {@code staker} is currently a registered staking credential. */
  public boolean isRegistered(Credential staker) {
    return registeredStake.contains(staker);
  }

  /** The number of currently-registered pools. */
  public int registeredPoolCount() {
    return registeredPools.size();
  }

  /** Whether a pool with id {@code poolIdHex} is currently registered. */
  public boolean isPoolRegistered(String poolIdHex) {
    return registeredPools.containsKey(poolIdHex);
  }

  /**
   * Seed the rotating mark/set/go snapshots loaded from the bootstrap snapshot ({@link
   * SnapshotLoader#loadStakeSnapshot} indices 0/1/2) for operating in {@code currentEpoch}. {@code
   * poolDistributionForEpoch(currentEpoch)} then aggregates the {@code set} snapshot — which
   * reproduces the snapshot's stored {@code nesPd} (verified, snapshot-format.md).
   */
  public void seedSnapshots(
      StakeSnapshot mark, StakeSnapshot set, StakeSnapshot go, long currentEpoch) {
    this.snapshots = new StakeSnapshots(mark, set, go, currentEpoch);
  }

  /**
   * Seed the pool → VRF-key-hash map from the bootstrap snapshot's {@code nesPd} so the
   * snapshot-derived distribution carries VRF keys for pools registered <em>before</em> the
   * snapshot (post-snapshot registrations populate it from their certificates via {@link
   * #applyStakeCerts}).
   */
  public void seedPoolVrf(PoolDistribution nesPd) {
    for (PoolDistribution.PoolStake p : nesPd.pools()) {
      registeredPools.put(HEX.formatHex(p.poolId()), p.vrfKeyHash());
    }
  }

  /**
   * Seed the pots (treasury/reserves/fees) from the bootstrap snapshot ({@code
   * SnapshotLoader#loadPots}).
   */
  public void seedPots(Pots seed) {
    this.pots = seed;
  }

  /** Seed the reward-formula params (ρ, τ, a0, nOpt) from the bootstrap snapshot. */
  public void seedRewardParams(RewardParams params) {
    this.rewardParams = params;
  }

  /**
   * Seed the per-credential reward balances from the bootstrap snapshot's accounts ({@code
   * SnapshotLoader#loadAccounts}) — the non-UTxO half of each credential's active stake.
   */
  public void seedRewards(Map<Credential, Long> balances) {
    rewardBalances.putAll(balances);
  }

  /** Accrue a block's transaction fees into the fees pot (consumed by the next reward update). */
  public void accrueFees(long fees) {
    if (pots != null && fees != 0) {
      pots = new Pots(pots.treasury(), pots.reserves(), pots.fees() + fees);
    }
  }

  /**
   * Apply an epoch-boundary reward update ({@code nesRu}, as {@link RewardsCalculator} computes
   * it): move the pot deltas (treasury {@code += ΔT}, reserves {@code += ΔR} with {@code ΔR ≤ 0};
   * the fees pot is fully consumed into the reward pot, so it resets to 0) and credit each
   * credential's reward. Sign convention verified bit-exact against {@code nesRu}
   * (SnapshotLoaderIT).
   */
  public void applyRewardUpdate(RewardsCalculator.Result update) {
    if (pots != null) {
      pots =
          new Pots(
              pots.treasury() + update.deltaTreasury(),
              pots.reserves() + update.deltaReserves(),
              0);
    }
    for (Map.Entry<Credential, Long> e : update.rewards().entrySet()) {
      rewardBalances.merge(e.getKey(), e.getValue(), Long::sum);
    }
  }

  /** The pots (treasury/reserves/fees), or empty if not seeded. */
  public Optional<Pots> pots() {
    return Optional.ofNullable(pots);
  }

  /** The reward balance of {@code stakeCredential} (the non-UTxO half of its active stake). */
  public long rewardBalanceOf(Credential stakeCredential) {
    return rewardBalances.getOrDefault(stakeCredential, 0L);
  }

  /**
   * Compute the epoch reward update from the maintained state, delegating to the (offline-verified)
   * {@link RewardsCalculator}: the {@code go} snapshot is the stake distribution, the supplied
   * {@code pools} their parameters and {@code blocksByPool} the per-pool blocks made last epoch
   * ({@code nesBprev}), against the live pots and reward params. Empty unless the snapshots, pots
   * and reward params are all seeded. <b>The {@code pools} and {@code blocksByPool} inputs must be
   * maintained live</b> (full pool parameters + per-pool block counts) — until that lands, this is
   * the dormant computation the boundary will call; bit-exactness is the live cross-check (§4.3).
   */
  public Optional<RewardsCalculator.Result> computeRewardUpdate(
      Map<String, PoolParameters> pools,
      Map<String, Long> blocksByPool,
      long slotCoeffInverse,
      long epochLength,
      long maxSupply) {
    if (snapshots == null || pots == null || rewardParams == null) {
      return Optional.empty();
    }
    return Optional.of(
        RewardsCalculator.compute(
            snapshots.go(),
            pools,
            blocksByPool,
            pots,
            rewardParams,
            slotCoeffInverse,
            epochLength,
            maxSupply));
  }

  /**
   * Cross an epoch boundary: freeze a new {@code mark} from the live state and rotate {@code go ←
   * set ← mark}. Requires {@link #seedSnapshots} first. Apply the epoch's reward update
   * <em>before</em> ticking ({@link #applyRewardUpdate}) so the frozen {@code mark} reflects the
   * credited rewards. The frozen {@code mark} governs leader election two epochs later.
   * <b>Remaining (1c):</b> bean does not yet compute the reward update from live inputs (per-pool
   * blocks + full pool params), so a self-frozen {@code mark} (epoch {@code E0+2} onward) grows
   * only by UTxO movement and seeded reward balances until that lands — bit-exactness is the live
   * distribution cross-check (§4.3).
   */
  public void tickEpoch() {
    tickEpoch(null);
  }

  /**
   * Cross an epoch boundary applying {@code rewardUpdate} first (may be {@code null} when no update
   * is available): credit rewards + move the pots, then freeze the new {@code mark} (now reflecting
   * the credited rewards) and rotate.
   */
  public void tickEpoch(RewardsCalculator.Result rewardUpdate) {
    if (snapshots == null) {
      throw new IllegalStateException("snapshots not seeded; cannot tick the epoch");
    }
    if (rewardUpdate != null) {
      applyRewardUpdate(rewardUpdate);
    }
    snapshots.rotate(freezeLiveSnapshot());
  }

  /**
   * Freeze the live delegated stake into a {@link StakeSnapshot}: every delegating credential's
   * pool and its current <b>active</b> stake — UTxO-controlled lovelace plus its reward balance
   * (the two halves the bootstrap snapshot's stake folds together).
   */
  private StakeSnapshot freezeLiveSnapshot() {
    Map<Credential, Long> frozenStake = new HashMap<>(delegations.size());
    Map<Credential, byte[]> frozenDelegations = new HashMap<>(delegations.size());
    for (Map.Entry<Credential, byte[]> d : delegations.entrySet()) {
      Credential c = d.getKey();
      frozenStake.put(c, stake.stakeOf(c) + rewardBalances.getOrDefault(c, 0L));
      frozenDelegations.put(c, d.getValue());
    }
    return new StakeSnapshot(frozenStake, frozenDelegations);
  }

  /** The epoch this state operates in, or {@code -1} if the snapshots have not been seeded. */
  public long currentEpoch() {
    return snapshots == null ? -1 : snapshots.currentEpoch();
  }

  /**
   * The stake-pool distribution governing leader election in {@code epoch} — the aggregate of the
   * {@code set} snapshot, with each pool's VRF key from the registered-pool map. Present only for
   * the epoch this state currently operates in (the forward-follow case the header validator
   * needs); empty otherwise, so a consumer falls back to its prior behaviour ({@link
   * PoolDistributionSource}) — including for any epoch before the snapshots are seeded, and (until
   * precise rollback, plan item 4) for an epoch the follower has rolled back into.
   */
  public Optional<PoolDistribution> poolDistributionForEpoch(long epoch) {
    if (snapshots == null || epoch != snapshots.currentEpoch()) {
      return Optional.empty();
    }
    return Optional.of(StakeSnapshots.distributionOf(snapshots.set(), registeredPools));
  }

  /**
   * Placeholder for the rollback diff history (see the class note): records a chain point a reorg
   * rewound to. A no-op until precise per-block undo is built.
   */
  public void note(LedgerPoint point) {
    // intentionally empty until the diff-history rollback mechanism is implemented
  }
}
