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
package com.zw3rk.bean.consensus.leios;

import com.zw3rk.bean.ledger.conway.LedgerState;
import com.zw3rk.bean.ledger.conway.PoolDistribution;
import com.zw3rk.bean.ledger.conway.PoolParameters;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.function.Function;

/**
 * Joins bean's per-pool stake distribution with the {@code leios_key} each pool registered
 * on-chain, producing the {@link LeiosBlsStake} list {@link LeiosSeatCommittee#select} consumes.
 *
 * <h2>Why bean needs a join at all</h2>
 *
 * {@code prototype-2026w32}'s breaking ledger change was to carry the BLS keys <em>inside</em> the
 * stake distribution — {@code IndividualPoolStake} gained {@code individualPoolStakeBls}, so
 * upstream's {@code getLeiosCommittee} builds the committee from a single traversal of {@code
 * nesPd} ({@code ouroboros-consensus@6dc84b8fe}, {@code Shelley/Ledger/Ledger.hs:1010-1035}).
 *
 * <p>bean has both halves but in different structures: {@code PoolDistribution} carries σ and the
 * VRF key hash, while the {@code leios_key} is captured verbatim into {@code PoolParameters} by the
 * registration decoder. This class is where they meet.
 *
 * <h2>The invariant that matters</h2>
 *
 * <b>Every pool in the distribution produces exactly one entry.</b> A pool with no registered key —
 * or one absent from the parameters map entirely — becomes a <em>keyless</em> entry, never a
 * dropped one. Dropping it would shift every seat index above it, and a seat index is what a vote
 * carries, so a single dropped pool makes every vote resolve to the wrong key in both directions.
 * That failure is silent: bean's committee stays internally consistent and simply agrees with
 * nobody. {@link LeiosSeatCommittee} already pins the no-shift property for a bad proof of
 * possession; this class extends it through the join to a missing registration.
 *
 * <h2>Which parameters map to pass</h2>
 *
 * The caller supplies the lookup, deliberately. Upstream freezes the BLS key into the snapshot
 * alongside σ; bean does not snapshot pool parameters at all, so a snapshot-consistent key is not
 * available and the caller must choose. Passing {@code LedgerState::currentPoolParametersOf} is the
 * consistent choice today, because {@code poolDistributionForEpoch} already takes each pool's VRF
 * key hash from the <em>live</em> {@code registeredPools} map rather than from the frozen snapshot
 * — so the join stays internally consistent with the distribution bean already serves.
 *
 * <p><b>Known divergence, for the LEGACY slot only.</b> A pool that re-registers with a new {@code
 * pool_params.leios_key} mid-epoch is picked up here immediately, while a node reading a frozen
 * {@code PoolDistr} keeps the old key until the snapshot rotates. Inside that window bean would
 * seat a key the network does not, and that pool's votes would not verify for bean (and bean's
 * would not verify for it, if it were one of bean's own). Nothing at this layer can fix it: the
 * legacy slot carries no epoch, so there is nothing to judge visibility against.
 *
 * <p>The <b>dedicated</b> tag-19 registration (cardano-ledger#6048) does carry one, and that
 * divergence is closed for it — see {@link LeiosVotingKeys}, which applies upstream's two-boundary
 * activation and its expiry bound before a key may seat anything. The dedicated source is
 * preferred; the legacy slot remains the fallback until the merged era confirms it is gone.
 */
public final class LeiosBlsStakeLoader {

  private static final HexFormat HEX = HexFormat.of();

  private LeiosBlsStakeLoader() {}

  /**
   * Join one epoch's distribution with the registered Leios keys.
   *
   * <p><b>The ledger's {@code totalActiveStake} is carried through verbatim.</b> It is the quorum
   * denominator and it is <em>strictly larger</em> than Σ(entry stake) whenever the ledger filtered
   * a pool out of the distribution ({@code StakeSnapshots.distributionOf} sums the total at {@code
   * :135} and drops keyless-VRF pools at {@code :141}), so it cannot be recomputed here — and it
   * cannot be read back out of {@code sigmaDenominator} either, because those rationals are
   * GCD-reduced on the wire. See {@link LeiosBlsStakeDistribution}.
   *
   * @param distribution the epoch's per-pool stake ({@code poolDistributionForEpoch})
   * @param poolParametersByPoolIdHex the registration lookup, keyed by lowercase pool-id hex —
   *     normally {@code ledgerState::currentPoolParametersOf}. Returning empty for a pool is
   *     allowed and means "no registered key": that pool is still seated, keyless.
   * @return one entry per distribution pool, in the distribution's own order (irrelevant to the
   *     result — {@link LeiosSeatCommittee#select} imposes its own deterministic order), paired with
   *     the distribution's own total active stake
   * @throws com.zw3rk.bean.cbor.CborException if a captured {@code leios_key} is malformed
   * @throws IllegalArgumentException if the listed pools' stake exceeds the distribution's total,
   *     which means the two halves came from different ledger states
   */
  public static LeiosBlsStakeDistribution join(
      PoolDistribution distribution,
      Function<String, Optional<PoolParameters>> poolParametersByPoolIdHex) {
    return join(distribution, poolParametersByPoolIdHex, LeiosVotingKeys.NONE, -1);
  }

  /**
   * Join one epoch's distribution with the registered Leios keys, preferring the <b>dedicated</b>
   * tag-19 registrations over the legacy {@code pool_params.leios_key} slot.
   *
   * <p>cardano-ledger#6048 moves the key out of {@code pool_params} into its own certificate, and
   * gives it an activation delay and an expiry ({@link LeiosVotingKeys}). Both sources are read
   * here, in that order, for the whole of the transition: the dedicated map is authoritative when
   * it has an <em>active</em> key for the pool, and the legacy slot is the fallback so bean keeps
   * keying seats correctly on today's chain, where the certificate does not exist yet. Passing
   * {@link LeiosVotingKeys#NONE} is exactly the pre-#6048 behaviour.
   *
   * <p>Retiring the legacy slot is a release-pin decision, not this change's: it waits until the
   * merged era confirms {@code pool_params} no longer carries the field.
   *
   * @param votingKeys the dedicated tag-19 registrations, with their activation/expiry policy
   * @param distributionEpoch the epoch {@code distribution} operates in — what activation and
   *     expiry are judged against. A negative value means "unknown", which disables the dedicated
   *     source entirely rather than guessing an epoch and seating a key early.
   */
  public static LeiosBlsStakeDistribution join(
      PoolDistribution distribution,
      Function<String, Optional<PoolParameters>> poolParametersByPoolIdHex,
      LeiosVotingKeys votingKeys,
      long distributionEpoch) {
    Objects.requireNonNull(distribution, "distribution");
    Objects.requireNonNull(poolParametersByPoolIdHex, "poolParametersByPoolIdHex");
    Objects.requireNonNull(votingKeys, "votingKeys");
    List<LeiosBlsStake> out = new ArrayList<>(distribution.pools().size());
    for (PoolDistribution.PoolStake pool : distribution.pools()) {
      out.add(entryFor(pool, poolParametersByPoolIdHex, votingKeys, distributionEpoch));
    }
    return new LeiosBlsStakeDistribution(List.copyOf(out), distribution.totalActiveStake());
  }

  private static LeiosBlsStake entryFor(
      PoolDistribution.PoolStake pool,
      Function<String, Optional<PoolParameters>> poolParametersByPoolIdHex,
      LeiosVotingKeys votingKeys,
      long distributionEpoch) {
    byte[] poolId = pool.poolId();
    // A zero denominator would be a malformed distribution entry; PoolDistribution tolerates it,
    // and LeiosBlsStake requires a positive one. Normalise to σ = 0/1 rather than throwing: the
    // pool must keep its seat (see the class doc), and a pool with no representable stake is
    // exactly a zero-weight seat.
    long den = pool.stakeDenominator();
    long num = pool.stakeNumerator();
    if (den <= 0) {
      num = 0;
      den = 1;
    }
    String poolIdHex = HEX.formatHex(poolId);
    // Absolute stake for the quorum weights, taken from the SAME field the retired legacy path read
    // (FullNodeMain.toPoolStakes built its PoolStake.stake from pool.totalStake()), so committee
    // member weights are copied across unchanged rather than recomputed — the proven tally and
    // quorum arithmetic see byte-identical numbers.
    long stake = pool.totalStake();
    if (distributionEpoch >= 0) {
      Optional<LedgerState.LeiosKeyState> dedicated =
          votingKeys.activeFor(poolIdHex, distributionEpoch);
      if (dedicated.isPresent()) {
        LedgerState.LeiosKeyState key = dedicated.get();
        return new LeiosBlsStake(poolId, stake, num, den, key.blsPubKey(), key.blsPop());
      }
    }
    Optional<PoolParameters> params =
        Objects.requireNonNull(
            poolParametersByPoolIdHex.apply(poolIdHex),
            "pool parameters lookup must not return null");
    Optional<byte[]> rawLeiosKey = params.flatMap(PoolParameters::rawLeiosKey);
    return LeiosBlsStake.fromRegistration(poolId, stake, num, den, rawLeiosKey);
  }

  /**
   * Join and select in one step, at the pinned {@code committeeStakeCoverage} of 99/100 — the whole
   * w32 committee construction from the two things bean already has.
   *
   * <p><b>{@code prototype-2026w35} only.</b> The coverage cutoff is that generation's rule;
   * {@code prototype-2026w36} seats {@code min(leiosCommitteeSize, n)} by count instead, and a
   * different membership means different seat indices. Production goes through {@link
   * LeiosSeatCommittee#select(java.util.List,
   * com.zw3rk.bean.consensus.leios.LeiosParams,
   * com.zw3rk.bean.ledger.conway.LeiosPrototype)}, which picks the rule from the generation;
   * this helper is for callers that mean the w35 rule specifically.
   */
  public static LeiosSeatCommittee committeeFor(
      PoolDistribution distribution,
      Function<String, Optional<PoolParameters>> poolParametersByPoolIdHex) {
    // Seat SELECTION is a function of σ alone, so it needs the entries and not the total; the total
    // is the quorum denominator and is applied one layer up, at LeiosCommittee.ofSeats.
    return LeiosSeatCommittee.select(join(distribution, poolParametersByPoolIdHex).entries());
  }
}
