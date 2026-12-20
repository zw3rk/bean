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

import java.math.BigInteger;
import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Orchestrates a Conway epoch reward calculation ({@code d = 0}) from a frozen stake snapshot,
 * mirroring the ledger's {@code createRUpd} (and the Amaru reference {@code RewardsSummary::new}).
 *
 * <p>The inputs come from a single ledger snapshot: the stake distribution and pool parameters from
 * the {@code go} snapshot (the one being rewarded), the block counts from {@code nesBprev}, and the
 * money pots from the current {@code AccountState} / {@code ssFee}. The epoch pot is split into a
 * treasury tax and the available pool rewards; each pool earns a pot from its (apparent)
 * performance and saturation, split into a leader reward (to the operator's reward account) and
 * member rewards (to the delegators).
 */
public final class RewardsCalculator {

  private RewardsCalculator() {}

  /**
   * Per-credential rewards plus the boundary pot deltas, in the ledger's nesRu sign convention:
   * {@code deltaTreasury} is the positive lovelace INFLOW to the treasury, and {@code
   * deltaReserves} is the positive lovelace OUTFLOW from the reserves (see the derivation where it
   * is computed). Applied as {@code treasury += deltaTreasury; reserves -= deltaReserves}.
   *
   * <p>{@code poolRewards} is a per-pool (pool-id hex → lovelace) breakdown of the very same
   * rewards credited this epoch: for each pool, the leader reward credited to its operator's reward
   * account plus the member rewards credited to its delegators. It is an aggregate over {@code
   * rewards} (Σ poolRewards.values() == Σ rewards.values()) and is inert to {@link
   * LedgerState#applyRewardUpdate} — only {@code rewards}/{@code deltaTreasury}/{@code
   * deltaReserves} touch ledger state. It exists so a caller (a per-pool lifetime-rewards
   * accumulator, task&nbsp;#76) can attribute rewards to pools monotonically without retaining the
   * delegation graph.
   *
   * <p>{@code availableRewards} is the epoch's spendable reward pot ({@code totalRewards −
   * treasuryTax} = upstream {@code rewR}/{@code oldr}, {@code PulsingReward.hs:139-141, :251}):
   * the NonMyopic {@code rewardPotNM} the next boundary's {@code updateNonMyopic} stores. {@code
   * freshLikelihoods} is that call's {@code newLikelihoods} (pool-id hex → 100 log-weights,
   * upstream {@code makeLikelihoods}, {@code PulsingReward.hs:164-176}): one entry per pool in
   * the go-frozen universe, blockless pools from their leader probability alone. Both are inert
   * to {@link LedgerState#applyRewardUpdate}; the NonMyopic fold consumes them.
   */
  public record Result(
      Map<Credential, Long> rewards,
      long deltaTreasury,
      long deltaReserves,
      long feesConsumed,
      Map<String, Long> poolRewards,
      List<Share> shares,
      long availableRewards,
      Map<String, List<Float>> freshLikelihoods) {

    /** Without the per-share attribution ({@link #ATTRIBUTION_PROPERTY} off). */
    public Result(
        Map<Credential, Long> rewards,
        long deltaTreasury,
        long deltaReserves,
        long feesConsumed,
        Map<String, Long> poolRewards) {
      this(rewards, deltaTreasury, deltaReserves, feesConsumed, poolRewards, List.of());
    }

    /** Without the NonMyopic fold inputs (a synthetic update: no boundary ran to compute them). */
    public Result(
        Map<Credential, Long> rewards,
        long deltaTreasury,
        long deltaReserves,
        long feesConsumed,
        Map<String, Long> poolRewards,
        List<Share> shares) {
      this(rewards, deltaTreasury, deltaReserves, feesConsumed, poolRewards, shares, 0L, Map.of());
    }

    public long effectiveRewards() {
      return rewards.values().stream().mapToLong(Long::longValue).sum();
    }
  }

  /**
   * The first protocol major that computes a reward whether or not its credential was registered
   * when the reward pulser started. Below it such a reward is not computed at all ({@code
   * hardforkBabbageForgoRewardPrefilter pv = pvMajor pv > natVersion @6}, cardano-ledger {@code
   * a8202cd7f3}, {@code eras/shelley/impl/src/Cardano/Ledger/Shelley/Era.hs:256-257}; {@code
   * cardano-ledger-conway-1.22.1.0} {@code :154-155}).
   */
  public static final int FORGO_PREFILTER_MAJOR = 7;

  /**
   * One reward the update credits, attributed to the pool it is earned from: what {@link
   * Result#poolRewards} sums per pool. A diagnostic for reconciling the per-pool split with an
   * indexer's leader/member totals, which count only the rewards paid at the boundary.
   */
  public record Share(String poolId, Credential credential, boolean leader, long amount) {}

  /**
   * Default-off diagnostic: {@code -Dcardano.bean.rewards.attribution=true} fills {@link
   * Result#shares} (one entry per credited reward, ~1.3 M on mainnet). Off, the list is empty and
   * the calculation allocates nothing for it. Read once.
   */
  public static final String ATTRIBUTION_PROPERTY = "cardano.bean.rewards.attribution";

  private static final boolean ATTRIBUTION = Boolean.getBoolean(ATTRIBUTION_PROPERTY);

  /**
   * The first protocol major that pays every reward a credential earns. Below it a credential is
   * paid one of its rewards ({@code hardforkAllegraAggregatedRewards pv = pvMajor pv >
   * natVersion @2}, cardano-ledger {@code a8202cd7f3}, {@code
   * eras/shelley/impl/src/Cardano/Ledger/Shelley/Era.hs:231-232}; {@code
   * cardano-ledger-conway-1.22.1.0} {@code :129-130}).
   */
  public static final int AGGREGATED_REWARDS_MAJOR = 3;

  /**
   * HC18: whether an epoch has a reward update at all. RUPD runs at the tick of every block and
   * answers {@code RewardsTooEarly -> pure SNothing} while the block's slot is at or below the
   * epoch's first slot plus the randomness stabilisation window {@code ceiling (4k / f)}; any later
   * block starts the pulser (or completes it, past twice the window), cardano-ledger {@code
   * a8202cd7f3} {@code eras/shelley/impl/src/Cardano/Ledger/Shelley/Rules/Rupd.hs:101-105,
   * :112-116, :121-123}, run from TICK at the block's slot ({@code Shelley/Rules/Tick.hs:273-275}).
   * Slots only grow, so the pulser started iff the epoch's LAST block lies past the window. With no
   * pulser NEWEPOCH applies nothing ({@code ru = SNothing -> pure es0}, {@code
   * Conway/Rules/NewEpoch.hs:168-169}; Shelley {@code NewEpoch.hs:159}): the fee pot is not
   * consumed, there is no expansion and no reward, and the next SNAP freezes the whole pot.
   *
   * @param lastBlockSlot the slot of the last block folded in the epoch, or {@code Long.MIN_VALUE}
   *     when the epoch has none
   * @param epochFirstSlot the epoch's first slot
   * @param randomnessWindow {@code ceiling (4k / f)}, positive
   */
  /**
   * The randomness stabilisation window {@code ceiling (4k / f)}, exact ({@code
   * computeRandomnessStabilisationWindow}, cardano-ledger {@code a8202cd7f3} {@code
   * eras/shelley/impl/src/Cardano/Ledger/Shelley/StabilityWindow.hs:28-35}).
   */
  public static long randomnessStabilisationWindow(long securityParam, Ratio activeSlotCoeff) {
    if (securityParam <= 0) {
      throw new IllegalArgumentException("securityParam must be positive: " + securityParam);
    }
    if (activeSlotCoeff.numerator().signum() <= 0) {
      throw new IllegalArgumentException("activeSlotCoeff must be positive: " + activeSlotCoeff);
    }
    BigInteger fourK = BigInteger.valueOf(securityParam).shiftLeft(2);
    return new Ratio(fourK.multiply(activeSlotCoeff.denominator()), activeSlotCoeff.numerator())
        .ceiling()
        .longValueExact();
  }

  public static boolean rewardPulserStarted(
      long lastBlockSlot, long epochFirstSlot, long randomnessWindow) {
    if (randomnessWindow <= 0) {
      throw new IllegalArgumentException(
          "randomness stabilisation window must be positive: " + randomnessWindow);
    }
    return lastBlockSlot > Math.addExact(epochFirstSlot, randomnessWindow);
  }

  /**
   * {@link #compute(StakeSnapshot, Map, Map, Pots, long, RewardParams, long, long, long, int, Set)}
   * by the rules of Babbage and later: every reward is computed whoever is registered, and every
   * reward of a credential is paid.
   */
  public static Result compute(
      StakeSnapshot stakeDist,
      Map<String, PoolParameters> pools,
      Map<String, Long> blocksByPool,
      Pots pots,
      long feePot,
      RewardParams rp,
      long slotCoeffInverse,
      long epochLength,
      long maxSupply) {
    return compute(
        stakeDist,
        pools,
        blocksByPool,
        pots,
        feePot,
        rp,
        slotCoeffInverse,
        epochLength,
        maxSupply,
        FORGO_PREFILTER_MAJOR,
        null);
  }

  /**
   * Compute the per-credential rewards. {@code stakeDist} and {@code pools} are BOTH the {@code go}
   * snapshot's — upstream's {@code SnapShot stake delegs poolParams = ssStakeGo ss} — so {@code
   * pools} must be the parameters frozen with that stake, never the live registration map
   * (L-PPFREEZE); {@code blocksByPool} is {@code nesBprev}.
   *
   * <p><b>T3, the registration prefilter, through protocol major 6.</b> The protocol version is
   * that of the rewarded epoch, upstream's {@code prevPParams} ({@code pr = es ^.
   * prevPParamsEpochStateL}, cardano-ledger {@code a8202cd7f3}, {@code
   * eras/shelley/impl/src/Cardano/Ledger/Shelley/LedgerState/PulsingReward.hs:120}). Below major 7
   * a leader reward is computed only when the pool's reward account is registered when the reward
   * pulser starts ({@code collectLRs}, {@code PulsingReward.hs:177-182}), and a member reward only
   * when the delegator is ({@code prefilter = hardforkBabbageForgoRewardPrefilter pv || hk
   * `Set.member` addrsRew}, {@code Shelley/Rewards.hs:310-315}; {@code addrsRew} is the account set
   * read when the pulser starts, {@code PulsingReward.hs:118, :201}). A reward not computed is in
   * no update, so its coin stays in the reserves ({@code deltaR2 = oldr <-> sumRewards protVer
   * rs''}, {@code PulsingReward.hs:265}); this calculator draws only what it pays ({@code
   * totalRewardsPaid} below). A pool whose leader reward is dropped still pays its delegators. The
   * credential's registration at the boundary still decides between its account and the treasury
   * ({@link LedgerState#applyRewardUpdate}).
   *
   * <p><b>T4, one reward per credential, through protocol major 2.</b> {@code filterRewards} keeps
   * {@code Set.deleteFindMin} of each credential's rewards ({@code Shelley/Rewards.hs:170-181}),
   * and the update sums what it keeps ({@code sumRewards}, {@code :163}, {@code :186-191}; {@code
   * deltaR2} above), so the coin of the others stays in the reserves; the application filters the
   * same way ({@code Shelley/LedgerState/IncrementalStake.hs:111-117, :160-169}). The order of
   * {@code Reward} puts a leader reward before a member reward and then the smaller pool id first;
   * the amount takes no part ({@code
   * libs/cardano-ledger-core/src/Cardano/Ledger/Rewards.hs:80-83}), so a leader reward of zero is
   * kept before a positive member reward. The kept reward is attributed to the pool it was earned
   * from in {@code poolRewards}.
   *
   * <p>{@code cardano-ledger-conway-1.22.1.0} has both rules at the same lines.
   *
   * @param protocolMajor the protocol major in force during the rewarded epoch
   * @param registeredAtPulserStart the stake credentials registered when the reward pulser of this
   *     update started, read only below {@link #FORGO_PREFILTER_MAJOR}; {@code null} when the
   *     caller did not see the pulser start, and then no reward is dropped for its registration
   */
  public static Result compute(
      StakeSnapshot stakeDist,
      Map<String, PoolParameters> pools,
      Map<String, Long> blocksByPool,
      Pots pots,
      long feePot,
      RewardParams rp,
      long slotCoeffInverse,
      long epochLength,
      long maxSupply,
      int protocolMajor,
      Set<Credential> registeredAtPulserStart) {

    // T3: below major 7 a reward to a credential unregistered at the pulser start is not computed.
    boolean prefilter = protocolMajor < FORGO_PREFILTER_MAJOR && registeredAtPulserStart != null;
    // T4: below major 3, the one reward kept for each credential so far, by upstream's Ord Reward.
    Map<Credential, Kept> kept = protocolMajor < AGGREGATED_REWARDS_MAJOR ? new HashMap<>() : null;
    HexFormat hex = HexFormat.of();

    // Epoch-level pot: monetary expansion (capped by efficiency) plus fees, less
    // the treasury tax. Relative-stake terms divide by totalStake, not activeStake.
    long blocksCount = sum(blocksByPool.values());
    // η uses blocksMade directly — with no blocks the contribution is 0 (the ledger's eta), not
    // forced to one block. The max(1, …) guard belongs to apparent performance's beta, below.
    Ratio efficiency = Rewards.efficiency(blocksCount, slotCoeffInverse, epochLength, rp.d());
    long incentives = Rewards.incentives(efficiency, rp.rho(), pots.reserves());
    // sigma-7b: the reward pot consumes the FEE SNAPSHOT frozen at the previous boundary's SNAP
    // (upstream `rPot = ssFee ss <> deltaR1`, PulsingReward.hs:139), i.e. the fees of epoch e-1
    // when this update is applied at the boundary into e+1 -- NOT the live pot, which by then
    // already holds epoch e's fees. The caller passes that frozen value as `feePot`; the live pot
    // is debited by exactly this amount at application (upstream deltaF = -feesSS), never zeroed.
    long totalRewards = incentives + feePot;
    long treasuryTax = Rewards.treasuryTax(rp.tau(), totalRewards);
    long availableRewards = totalRewards - treasuryTax;
    long totalStake = maxSupply - pots.reserves();

    // Active stake per pool. sigma-7e: the apparent-performance denominator sigmaA divides by the
    // GO SNAPSHOT'S OWN total active stake -- every delegated credential frozen in it -- exactly as
    // upstream (ssTotalActiveStake = sum over all registered-and-delegated credentials,
    // SnapShots.hs:418 / State/Stake.hs:157-160). It is NOT filtered by the live pool set: a pool
    // reaped after the go freeze still contributes its frozen stake to the denominator upstream.
    // L-PPFREEZE closed the matching gap on the numerator side: `pools` is now the snapshot's OWN
    // frozen ssPoolParams, so the per-pool loop below iterates the pools frozen at the freeze --
    // a pool reaped or re-registered since then is paid its frozen row, as upstream pays it.
    // PERF-BYTES-1: each distinct pool id is hex-encoded once per compute (not once per
    // delegator per loop). Delegation byte arrays are distinct instances per credential (the
    // snapshot clones them), so the cache is keyed by content (a borrowed ByteBuffer view).
    Map<ByteBuffer, String> poolHexes = new HashMap<>(Math.max(16, pools.size() * 2));
    // Per-pool sums accumulate into plain longs (no per-delegator boxing from Map.merge): the
    // pools are few, so the boxed map below is built once from the primitive totals. The visit
    // order and wrapping sums are exactly the entry loop's.
    Map<String, long[]> poolStakeAcc = HashMap.newHashMap(Math.max(16, pools.size() * 2));
    long activeStake =
        stakeDist.forEachDelegatedStake(
            (cred, pool, coin) ->
                poolStakeAcc
                    .computeIfAbsent(poolHex(pool, poolHexes, hex), k -> new long[1])[0] += coin);
    Map<String, Long> poolStake = HashMap.newHashMap(poolStakeAcc.size());
    poolStakeAcc.forEach((poolId, total) -> poolStake.put(poolId, total[0]));

    Map<Credential, Long> rewards = HashMap.newHashMap(stakeDist.stake().size() + pools.size());
    // Per-pool rewards (pool-id hex → leader + member lovelace credited this epoch): accumulated in
    // DEBUG-EPOCHSTATE live assembly: the NonMyopic fold's fresh likelihoods (upstream
    // makeLikelihoods, PulsingReward.hs:164-176) over the same go-frozen universe and inputs the
    // rewards use — every input is in hand here, so the fold never recomputes them. f =
    // 1/slotCoeffInverse (Rewards.efficiency docs); sigma divides by the circulation
    // (totalStake), exactly upstream's poolRelativeStake. A degenerate totalStake <= 0 (only a
    // from-genesis approximate-reserves drift; impossible on a followed chain) yields sigma 0
    // rather than upstream's NaN — the fold stays finite.
    double slotCoeff = 1.0 / (double) slotCoeffInverse;
    double decentralisation = rp.d().numerator().doubleValue() / rp.d().denominator().doubleValue();
    Map<String, List<Float>> freshLikelihoods = HashMap.newHashMap(pools.size());
    for (String poolId : pools.keySet()) {
      long blocks = blocksByPool.getOrDefault(poolId, 0L);
      double sigma =
          totalStake <= 0 ? 0.0 : (double) poolStake.getOrDefault(poolId, 0L) / (double) totalStake;
      freshLikelihoods.put(
          poolId,
          NonMyopicLikelihoods.makeLikelihood(blocks, sigma, slotCoeff, decentralisation, epochLength));
    }
    // lock-step with `rewards` below under the very same gates, so it is an exact re-partition of
    // the credited rewards by pool (task #76). The pool identity is in hand at credit time (the
    // leader loop keys by pool; the member loop resolves each delegator's pool), so no delegation
    // graph needs to be retained.
    Map<String, Long> poolRewards = new HashMap<>(pools.size() * 2);
    List<Share> shares = ATTRIBUTION ? new ArrayList<>() : null;
    // The per-pool member state, computed once per block-producing pool instead of once per
    // delegator below: memberRewardFromRate(rate, stake) == memberRewardExact(pot, ...) exactly.
    // The pot itself is kept as an exact BigInteger intermediate: on a well-formed ledger pots are
    // small in-range lovelace amounts, but a degenerate (from-genesis approximate-reserves drift)
    // totalStake ≤ 0 can make the intermediate maxPool exceed a long. Keeping the pot wide lets it
    // be combined into the final per-credential reward before narrowing (task #54).
    // Only the pools that made blocks have an entry: upstream's blockProducingPoolInfo. One map
    // (owners + rate) replaces the three separate lookups (pools/pots/rates/owners) with a single
    // lookup per delegator; presence in the map IS the block-producer gate.
    Map<String, MemberPool> memberPools = HashMap.newHashMap(pools.size());
    // No blocks, no block rewards: both loops below are gated on a pool having made blocks
    // (the leader gate, the pot lookup), so with an empty block map they credit nothing — skip
    // them outright. (An empty ACTIVE stake is deliberately not a skip: a block-making pool with
    // no stake still credits its (possibly zero) leader share into the map, which is observable.)
    if (!blocksByPool.isEmpty()) {
      // Leader rewards: one per pool, credited to the operator's reward account.
      for (Map.Entry<String, PoolParameters> e : pools.entrySet()) {
        String poolId = e.getKey();
        PoolParameters pp = e.getValue();
        long stake = poolStake.getOrDefault(poolId, 0L);
        // PERF-BYTES-1: decode the pool id once per pool; ownerStake compares bytes directly
        // instead of re-encoding every owner's delegation. Identical result: hex encoding is
        // injective, so equal strings <=> equal bytes.
        // PERF-DS-R4-02: each pool's owner set is built once here and reused by the member loop
        // below, instead of rebuilding (leader loop) and linearly scanning (member loop) it per
        // delegator. Identical result: the set holds exactly the registration's owners.
        Set<Credential> owners = pp.owners().isEmpty() ? Set.of() : new HashSet<>(pp.owners());
        long ownerStake = ownerStake(owners, hex.parseHex(poolId), stakeDist);
        // beta = blocksN / max(1, blocksTotal) (mkApparentPerformance): the max(1, …) both matches
        // the
        // ledger and keeps a zero-block epoch from dividing by zero. The same guard strategy is
        // used
        // consistently across the calculator. Read once per pool: the epoch's block counts are
        // fixed for this compute.
        long blocksMade = blocksByPool.getOrDefault(poolId, 0L);
        Ratio blocksRatio = Ratio.of(blocksMade, Math.max(1, blocksCount));
        // Thread d so the ledger's d ≥ 0.8 ⇒ apparent-performance = 1 cap applies (early-Shelley
        // from-genesis; inert on the d = 0 Praos nets bean runs today). mkApparentPerformance.
        Ratio apparent = Rewards.apparentPerformance(blocksRatio, activeStake, stake, rp.d());
        BigInteger optimal =
            Rewards.optimalRewardExact(
                availableRewards,
                rp.a0(),
                rp.nOpt(),
                pp.pledge(),
                stake,
                totalStake,
                rp.maxPledgeLeverage());
        BigInteger pot = Rewards.poolPotExact(pp.pledge(), ownerStake, apparent, optimal);
        // EP10: from protocol major 12 the operator and the members are paid on max(cost,
        // ppMinPoolCost) and max(margin, ppMinPoolMargin) of the rewarded epoch (cardano-ledger
        // c632bd2ac Shelley/Rewards.hs:351-363 and :296-301; RewardParams#effectiveMargin). The
        // pledge test and the pot above read the registration as before.
        long cost = rp.effectiveCost(pp.cost());
        Ratio margin = rp.effectiveMargin(pp.margin());
        long leader = Rewards.leaderRewardExact(pot, cost, margin, stake, ownerStake, totalStake);
        // The ledger processes every pool that produced blocks (mkPoolRewardInfo) and
        // credits its operator's reward account, even when the leader share floors to
        // zero (e.g. an unmet pledge gives pot = 0) — so the gate is "made blocks".
        //
        // The pot is kept under the same gate. A pool with no BlocksMade entry gets no
        // PoolRewardInfo at all (mkPoolRewardInfo's `Nothing -> Left`, Shelley/Rewards.hs:351-355,
        // taken before mkApparentPerformance), so its delegators are paid nothing either. Below
        // d = 4/5 such a pool's pot is 0 anyway; at d >= 4/5 the apparent performance above is 1
        // for
        // every pool with stake, and a pot kept here would be paid out to its members (P11).
        if (blocksMade > 0) {
          memberPools.put(
              poolId,
              new MemberPool(
                  owners,
                  Rewards.memberRewardRateExact(pot, cost, margin, stake, totalStake)));
          if (prefilter && !registeredAtPulserStart.contains(pp.rewardAccount())) {
            continue; // T3: no leader reward; the pool's delegators are still paid from its pot
          }
          if (kept != null) {
            keep(kept, pp.rewardAccount(), new Kept(true, poolId, hex.parseHex(poolId), leader));
            continue; // T4: paid below if it sorts first among the credential's rewards
          }
          rewards.merge(pp.rewardAccount(), leader, Long::sum);
          poolRewards.merge(poolId, leader, Long::sum); // task #76: attribute the leader share
          if (shares != null) {
            shares.add(new Share(poolId, pp.rewardAccount(), true, leader));
          }
        }
      }

      // Member rewards: each (non-owner) delegator of a pool that made blocks. One
      // memberPools lookup per delegator carries its owners and member rate (see MemberPool).
      // Shares the snapshot's unboxed traversal with the poolStake pass above (same visit order,
      // no per-credential entry or Long allocation); the pool lookup is unchanged.
      stakeDist.forEachDelegatedStake(
          (cred, pool, coin) -> {
            // PERF-BYTES-1: reuse the cached encoding (warmed by the poolStake loop above) instead
            // of formatting the same pool id twice per delegator.
            String poolId = poolHex(pool, poolHexes, hex);
            // Upstream's member pulser looks the pool up among the block-producing pools only
            // (`poolRI <- VMap.lookup poolId fvPoolRewardInfo`, Shelley/RewardUpdate.hs:265, fed
            // from blockProducingPoolInfo, LedgerState/PulsingReward.hs:160): no entry, no member
            // reward.
            MemberPool mp = memberPools.get(poolId);
            if (mp == null) {
              return;
            }
            if (!cred.isScript() && mp.owners().contains(cred)) {
              return; // owners earn leader rewards instead
            }
            long member = Rewards.memberRewardFromRate(mp.memberRate(), coin);
            if (member <= 0) {
              return;
            }
            if (prefilter && !registeredAtPulserStart.contains(cred)) {
              return; // T3: no member reward
            }
            if (kept != null) {
              keep(kept, cred, new Kept(false, poolId, hex.parseHex(poolId), member));
              return; // T4: paid below if it sorts first among the credential's rewards
            }
            rewards.merge(cred, member, Long::sum);
            poolRewards.merge(poolId, member, Long::sum); // task #76: attribute the member share
            if (shares != null) {
              shares.add(new Share(poolId, cred, false, member));
            }
          });
    } // !blocksByPool.isEmpty(): no block rewards to credit
    if (kept != null) {
      // T4: what filterRewards delivers below Allegra, attributed to the pool it was earned from.
      for (Map.Entry<Credential, Kept> e : kept.entrySet()) {
        rewards.put(e.getKey(), e.getValue().amount());
        poolRewards.merge(e.getValue().poolId(), e.getValue().amount(), Long::sum);
        if (shares != null) {
          shares.add(
              new Share(
                  e.getValue().poolId(), e.getKey(), e.getValue().leader(), e.getValue().amount()));
        }
      }
    }

    // deltaReserves — the net lovelace LEAVING the reserves this epoch, in the sign convention the
    // ledger stores in nesRu: a POSITIVE OUTFLOW (the symmetric counterpart of deltaTreasury, a
    // positive INFLOW). Two flows touch the reserves: the monetary expansion `incentives` is drawn
    // OUT of them (the dominant term), and the rewards that were available but went UNDISTRIBUTED
    // (`availableRewards - totalRewardsPaid`) flow BACK in. So the net outflow is:
    //
    //     deltaReserves = incentives - (availableRewards - totalRewardsPaid)
    //                   = incentives + totalRewardsPaid - availableRewards
    //
    // This is bit-exact against the snapshot's stored nesRu.deltaReserves (asserted live in
    // SnapshotLoaderIT + LedgerStateCrossCheckIT against a real Conway snapshot) and conserves the
    // pots — Σ out == Σ in:  deltaReserves + deltaFees(= fees) == deltaTreasury + totalRewardsPaid.
    // It is APPLIED as `reserves -= deltaReserves; treasury += deltaTreasury; fees = 0`
    // (LedgerState.applyRewardUpdate), matching how the ledger applies nesRu.
    //
    // DO NOT "simplify" this to `availableRewards - totalRewardsPaid`: that silently drops the
    // `incentives` draw — the monetary expansion, the largest term — so the result no longer
    // matches
    // nesRu (it diverges by exactly `incentives`). That regression was made once (commit 8886dbd9,
    // "deltaReserves formula fixed") and caught by the snapshot cross-check; hence this note. The
    // `incentives` term is NOT optional.
    long totalRewardsPaid = sum(rewards.values());
    long deltaReserves = incentives + totalRewardsPaid - availableRewards;
    return new Result(
        rewards,
        treasuryTax,
        deltaReserves,
        feePot,
        poolRewards,
        shares == null ? List.of() : List.copyOf(shares),
        availableRewards,
        Map.copyOf(freshLikelihoods));
  }

  /**
   * One block-producing pool's member state: the registration's owner set (owner delegators earn
   * the leader reward instead) and the precomputed member rate, so the per-delegator loop needs a
   * single map lookup instead of four.
   */
  private record MemberPool(Set<Credential> owners, Ratio memberRate) {}

  /** One reward of a credential below Allegra: upstream's {@code Reward}. */
  private record Kept(boolean leader, String poolId, byte[] poolIdBytes, long amount) {

    /**
     * Whether this reward sorts before {@code other} in upstream's {@code Ord Reward}: a leader
     * reward before a member reward, then the smaller pool id, compared as unsigned bytes ({@code
     * KeyHash} orders by its hash bytes); the amount takes no part.
     *
     * <p>PERF-BYTES-1: compares the ids decoded once at construction instead of {@code parseHex} on
     * every comparison (plus a fresh {@code HexFormat} per call). Identical order: hex encoding is
     * order-preserving, so comparing the decoded bytes unsigned orders exactly like comparing the
     * hex strings lexicographically.
     */
    boolean before(Kept other) {
      if (leader != other.leader) {
        return leader;
      }
      return Arrays.compareUnsigned(poolIdBytes, other.poolIdBytes) < 0;
    }
  }

  /** Keep {@code reward} for {@code credential} when it is the minimum of its rewards so far. */
  private static void keep(Map<Credential, Kept> kept, Credential credential, Kept reward) {
    Kept held = kept.get(credential);
    if (held == null || reward.before(held)) {
      kept.put(credential, reward);
    }
  }

  /**
   * Owner stake: the stake of the pool's owners that delegate to this very pool, each owner once.
   *
   * <p>The owners are a set upstream ({@code sppOwners :: Set (KeyHash Staking)}, {@code
   * libs/cardano-ledger-core/src/Cardano/Ledger/State/StakePool.hs:461} at {@code a8202cd7f3}), and
   * the sum has one term per element ({@code spssSelfDelegatedOwnersStake} over {@code Set.elems
   * selfDelegatedOwners}, {@code State/SnapShots.hs:209-214}; {@code
   * cardano-ledger-conway-1.22.1.0}: {@code StakePool.hs:428}, {@code SnapShots.hs:200-205}). bean
   * keeps the owners as the list a registration named, and below decoder version 9 a registration
   * may name one twice ({@code decodeSet} is {@code Set.fromList} there, {@code
   * Decoding/Decoder.hs:942-952}), so the list is summed as the set it stands for. Adding an owner
   * once per entry put the operator's relative stake above the pool's and paid more than the pot.
   */
  private static long ownerStake(Set<Credential> owners, byte[] poolId, StakeSnapshot stakeDist) {
    long total = 0;
    for (Credential owner : owners) {
      byte[] pool = stakeDist.delegations().get(owner);
      if (pool != null && Arrays.equals(pool, poolId)) {
        total += stakeDist.stake().getOrDefault(owner, 0L);
      }
    }
    return total;
  }

  /**
   * Hex-encode {@code pool} via the per-compute {@code cache}, encoding each distinct pool id only
   * once. Returns the same string {@code hex.formatHex(pool)} would.
   */
  private static String poolHex(byte[] pool, Map<ByteBuffer, String> cache, HexFormat hex) {
    // A borrowed view: no 28-byte clone per delegator — ByteBuffer equals/hashCode are
    // content-based, so distinct array instances with the same pool id share one entry.
    ByteBuffer key = ByteBuffer.wrap(pool);
    String id = cache.get(key);
    if (id == null) {
      id = hex.formatHex(pool);
      cache.put(key, id);
    }
    return id;
  }

  private static long sum(Iterable<Long> values) {
    long total = 0;
    for (long v : values) {
      total += v;
    }
    return total;
  }
}
