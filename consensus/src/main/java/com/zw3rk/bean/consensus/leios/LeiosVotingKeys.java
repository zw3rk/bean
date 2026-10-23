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
import java.util.Map;
import java.util.Objects;
import java.util.Optional;

/**
 * The Leios voting keys a committee may be keyed from <b>in one epoch</b> — the snapshot discipline
 * that cardano-ledger <a href="https://github.com/IntersectMBO/cardano-ledger/pull/6048">#6048</a>
 * and <a href="https://github.com/IntersectMBO/cardano-ledger/pull/6047">#6047</a> impose on the
 * dedicated tag-19 registration.
 *
 * <h2>Why this is not just "the live map"</h2>
 *
 * Upstream keys the committee from {@code individualPoolStakeBls} inside the <em>snapshotted</em>
 * pool distribution, so a registration becomes committee-visible only after two epoch boundaries:
 * per #6047, "a registered key enters the mark snapshot at the next epoch boundary and the active
 * committee at the one after". bean joins its epoch distribution with the <b>live</b> registration
 * map. Before #6048 that skew was latent — nothing stamped a registration with an epoch. With an
 * epoch-stamped registration it becomes a real divergence window: bean would key a seat up to two
 * epochs before the network does, disagree about which seats are keyed, and therefore disagree
 * about which certificates are valid. On musashi (6-hour epochs) the window is up to ~12 hours
 * after any registration or rotation — i.e. the entire first day of the respin.
 *
 * <p>This value is the filter that closes it: given the epoch a distribution operates in, it
 * answers which registered keys that distribution may use.
 *
 * <h2>Expiry</h2>
 *
 * NEWEPOCH also expires keys older than {@code maxKeyAgeEpochs}. That bound is <b>derived, not
 * governed</b> — see {@link #maxKeyAgeEpochs}. On musashi it is 374 epochs (~93 days), so it is not
 * a Water 2 operational concern; it is modelled here because a state that only half-tracks a
 * lifecycle is worse than one that tracks it, and it costs one comparison. W42's {@code
 * registerBlsKey} keeps {@code registeredEpoch} when a pool re-registers the same key, so {@link
 * #activeFor} expires that key on the original schedule. A rotated key arrives as a new state whose
 * epoch is the POOLREAP adoption epoch.
 *
 * <p><b>[inferred]</b> The exact inclusivity of both bounds ({@code >= registered + 2}, {@code age
 * < maxKeyAgeEpochs}) is read from the #6047/#6048 prose rather than from merged rule code, and
 * both pull requests are still open. Re-verify against the merged {@code NewEpoch.hs} at the
 * release pin; an off-by-one here shows up as bean keying a seat exactly one epoch early or late.
 */
public record LeiosVotingKeys(
    Map<String, LedgerState.LeiosKeyState> byPoolIdHex, long maxKeyAgeEpochs) {

  /** No dedicated registrations — the pre-#6048 world, and the safe default. */
  public static final LeiosVotingKeys NONE = new LeiosVotingKeys(Map.of(), Long.MAX_VALUE);

  /** Epoch boundaries between a registration and the committee that may use it (#6047). */
  public static final long ACTIVATION_BOUNDARIES = 2;

  public LeiosVotingKeys {
    byPoolIdHex = Map.copyOf(Objects.requireNonNull(byPoolIdHex, "byPoolIdHex"));
    if (maxKeyAgeEpochs <= 0) {
      throw new IllegalArgumentException(
          "maxKeyAgeEpochs must be positive, got " + maxKeyAgeEpochs);
    }
  }

  /**
   * The key {@code poolIdHex} may be seated with by a distribution operating in {@code epoch}, or
   * empty when the pool has no registration, its registration has not yet activated, or its key has
   * expired. An empty answer means a <b>keyless seat</b>, never a dropped one — see {@link
   * LeiosBlsStakeLoader}.
   */
  public Optional<LedgerState.LeiosKeyState> activeFor(String poolIdHex, long epoch) {
    LedgerState.LeiosKeyState key = byPoolIdHex.get(poolIdHex);
    if (key == null) {
      return Optional.empty();
    }
    long registered = key.registeredEpoch();
    if (registered < 0) {
      // The epoch was unknown when the certificate was folded (a state seeded before the epoch
      // was). Treat it as not-yet-activatable rather than guessing: a wrongly-early seat disagrees
      // with the network, a wrongly-keyless one only costs us that pool's vote.
      return Optional.empty();
    }
    long age = epoch - registered;
    if (age < ACTIVATION_BOUNDARIES || age >= maxKeyAgeEpochs) {
      return Optional.empty();
    }
    return Optional.of(key);
  }

  /**
   * {@code maxKeyAgeEpochs = ceil(maxKESEvolutions * slotsPerKESPeriod / epochLength) + 2} — the
   * derivation in cardano-ledger#6047's body. It is <b>not</b> a governed protocol parameter: it
   * follows the KES rotation period, on the reasoning that a voting key need not outlive the
   * operational key it is registered alongside.
   *
   * <p>On musashi ({@code slotsPerKESPeriod=129600}, {@code maxKESEvolutions=62}, {@code
   * epochLength=21600}) this is {@code ceil(372) + 2 = 374} epochs, about 93 days.
   */
  public static long maxKeyAgeEpochs(
      long maxKesEvolutions, long slotsPerKesPeriod, long epochLength) {
    if (maxKesEvolutions <= 0 || slotsPerKesPeriod <= 0 || epochLength <= 0) {
      throw new IllegalArgumentException(
          "maxKeyAgeEpochs needs positive KES/epoch genesis values, got maxKESEvolutions="
              + maxKesEvolutions
              + " slotsPerKESPeriod="
              + slotsPerKesPeriod
              + " epochLength="
              + epochLength);
    }
    long kesSlots = Math.multiplyExact(maxKesEvolutions, slotsPerKesPeriod);
    long ceilEpochs = -Math.floorDiv(-kesSlots, epochLength); // ceil for positive divisors
    return ceilEpochs + ACTIVATION_BOUNDARIES;
  }
}
