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

import com.zw3rk.bean.cbor.CborReader;
import com.zw3rk.bean.cbor.PParamUpdateGrammar;
import java.lang.foreign.MemorySegment;
import java.math.BigInteger;
import java.util.Optional;
import java.util.OptionalLong;

/**
 * WS58: the fields of one enacted {@code protocol_param_update} map that σ ({@link LedgerState})
 * keeps itself, each absent unless the update sets it.
 *
 * <p>Keys follow the Conway CDDL (cardano-ledger {@code a8202cd7f3}, {@code
 * eras/conway/impl/cddl/data/conway.cddl:661-696}): {@code 8} {@code n_opt} ({@code uint}), {@code
 * 9} pool pledge influence ({@code nonnegative_interval}), {@code 10} expansion rate and {@code 11}
 * treasury growth rate ({@code unit_interval}), all tag-30 rationals; {@code 29} is {@code
 * govActionLifetime}, an {@code epoch_interval}; {@code 5} is {@code keyDeposit}, a {@code coin}
 * ({@code conway.cddl:667}; X38). Every other key is typed and ignored. An enacted update has
 * already passed the proposal decoder and RATIFY, so a map this cannot read is reported to the
 * caller, which keeps the values it has.
 *
 * @param nOpt update key 8
 * @param a0 update key 9
 * @param rho update key 10
 * @param tau update key 11
 * @param govActionLifetime update key 29
 * @param keyDeposit update key 5, the raw 64 bits of the coin
 * @param poolDeposit update key 6, the raw 64 bits of the coin
 * @param maxPledgeLeverage update key 38, the Dijkstra CIP-50 cap, when the update sets a ratio
 * @param maxPledgeLeverageCleared whether the update sets key 38 to {@code null}: {@code SJust
 *     (MaxPledgeLeverage SNothing)} upstream ({@code Core/PParams.hs:295-298, :376-377} at {@code
 *     a8202cd7f3}, the same at {@code 505fa722} and {@code 9df9f98c}), which {@code
 *     dijkstraApplyPPUpdates} enacts ({@code Dijkstra/PParams.hs:298}) and so removes the cap. An
 *     absent key keeps it (HC3)
 * @param minPoolCost update key 16, the raw 64 bits of the coin; a reward floor from protocol
 *     major 12 (EP10, {@link RewardParams#effectiveCost})
 * @param minPoolMargin Dijkstra update key 39; the margin floor from protocol major 12 (EP10)
 */
public record EnactedParamUpdate(
    OptionalLong nOpt,
    Optional<Ratio> a0,
    Optional<Ratio> rho,
    Optional<Ratio> tau,
    OptionalLong govActionLifetime,
    OptionalLong keyDeposit,
    OptionalLong poolDeposit,
    Optional<Ratio> maxPledgeLeverage,
    boolean maxPledgeLeverageCleared,
    OptionalLong minPoolCost,
    Optional<Ratio> minPoolMargin) {

  /** Key 38 is either a ratio or a null; one key, one value. */
  public EnactedParamUpdate {
    if (maxPledgeLeverageCleared && maxPledgeLeverage.isPresent()) {
      throw new IllegalArgumentException("key 38 both cleared and set");
    }
  }

  /** Without keys 16 and 39 — the shape before EP10. */
  public EnactedParamUpdate(
      OptionalLong nOpt,
      Optional<Ratio> a0,
      Optional<Ratio> rho,
      Optional<Ratio> tau,
      OptionalLong govActionLifetime,
      OptionalLong keyDeposit,
      OptionalLong poolDeposit,
      Optional<Ratio> maxPledgeLeverage,
      boolean maxPledgeLeverageCleared) {
    this(
        nOpt,
        a0,
        rho,
        tau,
        govActionLifetime,
        keyDeposit,
        poolDeposit,
        maxPledgeLeverage,
        maxPledgeLeverageCleared,
        OptionalLong.empty(),
        Optional.empty());
  }

  /** Without the explicit clear of key 38: an update that sets it to a ratio or not at all. */
  public EnactedParamUpdate(
      OptionalLong nOpt,
      Optional<Ratio> a0,
      Optional<Ratio> rho,
      Optional<Ratio> tau,
      OptionalLong govActionLifetime,
      OptionalLong keyDeposit,
      OptionalLong poolDeposit,
      Optional<Ratio> maxPledgeLeverage) {
    this(
        nOpt, a0, rho, tau, govActionLifetime, keyDeposit, poolDeposit, maxPledgeLeverage, false);
  }

  /** CDDL key 5: {@code coin ; key deposit}. */
  static final int KEY_DEPOSIT_KEY = 5;

  /** CDDL key 6: {@code coin ; pool deposit}. */
  static final int POOL_DEPOSIT_KEY = 6;

  static final int N_OPT_KEY = 8;
  static final int A0_KEY = 9;
  static final int RHO_KEY = 10;
  static final int TAU_KEY = 11;

  /** CDDL key 29: {@code epoch_interval ; governance action validity period}. */
  static final int GOV_ACTION_LIFETIME_KEY = 29;

  /** Dijkstra key 38: {@code StrictMaybe NonNegativeInterval ; max pledge leverage (CIP-50)}. */
  static final int MAX_PLEDGE_LEVERAGE_KEY = 38;

  /** CDDL key 16: {@code coin ; min pool cost}. */
  static final int MIN_POOL_COST_KEY = 16;

  /** Dijkstra key 39: {@code unit_interval ; min pool margin}. */
  static final int MIN_POOL_MARGIN_KEY = 39;

  /** Every update key this record reads (the ones {@link #decode} keeps). */
  private static final int[] FOLLOWED_KEYS = {
    KEY_DEPOSIT_KEY,
    POOL_DEPOSIT_KEY,
    N_OPT_KEY,
    A0_KEY,
    RHO_KEY,
    TAU_KEY,
    GOV_ACTION_LIFETIME_KEY,
    MAX_PLEDGE_LEVERAGE_KEY
  };

  /**
   * Tell {@link Enact} that {@code component} reads these keys from the enacted updates, so a
   * skipped key in an array copy is reported as followed. Call where the reader is installed.
   */
  public static void registerFollower(String component) {
    for (int key : FOLLOWED_KEYS) {
      Enact.registerFollower(key, component);
    }
  }

  /** The reward-formula keys: 8-11 and 38. */
  private static final int[] REWARD_KEYS = {
    N_OPT_KEY, A0_KEY, RHO_KEY, TAU_KEY, MAX_PLEDGE_LEVERAGE_KEY
  };

  /**
   * As {@link #registerFollower(String)} for the keys that need no reward parameters (5, 6, 29): a
   * reader that only keeps the deposits and the governance-action lifetime follows exactly these.
   */
  public static void registerNonRewardFollower(String component) {
    for (int key : FOLLOWED_KEYS) {
      if (!isRewardKey(key)) {
        Enact.registerFollower(key, component);
      }
    }
  }

  /** The reward-formula keys (8-11, 38), followed only once reward parameters are held. */
  public static void registerRewardFollower(String component) {
    for (int key : REWARD_KEYS) {
      Enact.registerFollower(key, component);
    }
  }

  private static boolean isRewardKey(int key) {
    for (int k : REWARD_KEYS) {
      if (k == key) {
        return true;
      }
    }
    return false;
  }

  /** Without the key deposit — the shape before X38: an update that does not set key 5. */
  public EnactedParamUpdate(
      OptionalLong nOpt,
      Optional<Ratio> a0,
      Optional<Ratio> rho,
      Optional<Ratio> tau,
      OptionalLong govActionLifetime) {
    this(nOpt, a0, rho, tau, govActionLifetime, OptionalLong.empty());
  }

  /** Without the pool deposit and the pledge-leverage cap — the shape before PLT4-1/PLT4-2. */
  public EnactedParamUpdate(
      OptionalLong nOpt,
      Optional<Ratio> a0,
      Optional<Ratio> rho,
      Optional<Ratio> tau,
      OptionalLong govActionLifetime,
      OptionalLong keyDeposit) {
    this(nOpt, a0, rho, tau, govActionLifetime, keyDeposit, OptionalLong.empty(), Optional.empty());
  }

  /** Whether this update sets any of the reward-formula parameters. */
  public boolean touchesRewardParams() {
    return nOpt.isPresent()
        || a0.isPresent()
        || rho.isPresent()
        || tau.isPresent()
        || maxPledgeLeverage.isPresent()
        || maxPledgeLeverageCleared
        || minPoolCost.isPresent()
        || minPoolMargin.isPresent();
  }

  /**
   * {@code base} with every reward-formula parameter this update sets replaced; a cleared key 38
   * leaves no cap ({@code null}). EP10: the reward floors of {@code base} carry over, and keys 16
   * and 39 replace them when {@code base} has them (its rewarded epoch runs at protocol major 12 or
   * later); below major 12 a key-16 update moves no reward ({@code clamp = const}).
   */
  public RewardParams overlay(RewardParams base) {
    RewardParams out =
        new RewardParams(
            rho.orElse(base.rho()),
            tau.orElse(base.tau()),
            a0.orElse(base.a0()),
            nOpt.orElse(base.nOpt()),
            base.d(),
            maxPledgeLeverageCleared ? null : maxPledgeLeverage.orElse(base.maxPledgeLeverage()));
    if (!base.hasRewardFloors()) {
      return out;
    }
    return out.withRewardFloors(
        minPoolCost.orElse(base.minPoolCost()), minPoolMargin.orElse(base.minPoolMargin()));
  }

  /**
   * Read the σ fields of {@code protocolParamUpdate}.
   *
   * <p>The update is read by the one typed reader the transaction gate uses ({@link
   * PParamUpdateGrammar}, {@code DecCBOR (PParamsUpdate era)}, {@code Core/PParams.hs:262-298} at
   * {@code a8202cd7f3}), so a tag-30 rational in either list form decodes (the indefinite form is
   * valid; the earlier reader refused it) and a malformed field is reported rather than half
   * applied. The era of the proposal is not kept with the bytes, so it reads at {@link
   * PParamUpdateGrammar#storedRules()}: {@link PParamUpdateGrammar.Rules#STORED} until a successful
   * W42 arm, and {@link PParamUpdateGrammar.Rules#STORED_W41} after it. A refused arm leaves the
   * key set at {@link PParamUpdateGrammar.Rules#STORED}. A ratio is read reduced and kept with the
   * terms the reader reports: a bounded ratio is a {@code Ratio Word64} whose reduced terms are
   * each at most {@code 2^64 - 1} ({@code fromRationalBoundedRatio}, {@code
   * libs/cardano-ledger-core/src/Cardano/Ledger/ BaseTypes.hs:349-361}), so a term past {@code
   * Long} is a value the ledger applies and σ's {@link Ratio} holds it exactly.
   *
   * @throws RuntimeException when the map does not decode
   */
  public static EnactedParamUpdate decode(byte[] protocolParamUpdate) {
    CborReader r = new CborReader(MemorySegment.ofArray(protocolParamUpdate));
    Collector fields = new Collector();
    PParamUpdateGrammar.read(r, PParamUpdateGrammar.storedRules(), fields);
    return new EnactedParamUpdate(
        fields.nOpt,
        fields.a0,
        fields.rho,
        fields.tau,
        fields.lifetime,
        fields.keyDeposit,
        fields.poolDeposit,
        fields.maxPledgeLeverage,
        fields.maxPledgeLeverageCleared,
        fields.minPoolCost,
        fields.minPoolMargin);
  }

  /** Keeps the σ keys the typed reader reports. */
  private static final class Collector implements PParamUpdateGrammar.Sink {
    OptionalLong nOpt = OptionalLong.empty();
    Optional<Ratio> a0 = Optional.empty();
    Optional<Ratio> rho = Optional.empty();
    Optional<Ratio> tau = Optional.empty();
    OptionalLong lifetime = OptionalLong.empty();
    OptionalLong keyDeposit = OptionalLong.empty();
    OptionalLong poolDeposit = OptionalLong.empty();
    Optional<Ratio> maxPledgeLeverage = Optional.empty();
    boolean maxPledgeLeverageCleared;
    OptionalLong minPoolCost = OptionalLong.empty();
    Optional<Ratio> minPoolMargin = Optional.empty();

    @Override
    public void word(long key, long value) {
      if (key == N_OPT_KEY) {
        nOpt = OptionalLong.of(value);
      } else if (key == GOV_ACTION_LIFETIME_KEY) {
        lifetime = OptionalLong.of(value);
      } else if (key == KEY_DEPOSIT_KEY) {
        keyDeposit = OptionalLong.of(value);
      } else if (key == POOL_DEPOSIT_KEY) {
        poolDeposit = OptionalLong.of(value);
      } else if (key == MIN_POOL_COST_KEY) {
        minPoolCost = OptionalLong.of(value);
      }
    }

    @Override
    public void ratio(long key, BigInteger numerator, BigInteger denominator) {
      if (key == A0_KEY || key == RHO_KEY || key == TAU_KEY) {
        // The reduced terms as read, each up to 2^64 - 1 (a Ratio Word64): never narrowed to long.
        Ratio value = new Ratio(numerator, denominator);
        if (key == A0_KEY) {
          a0 = Optional.of(value);
        } else if (key == RHO_KEY) {
          rho = Optional.of(value);
        } else {
          tau = Optional.of(value);
        }
      } else if (key == MAX_PLEDGE_LEVERAGE_KEY) {
        maxPledgeLeverage = Optional.of(new Ratio(numerator, denominator));
      } else if (key == MIN_POOL_MARGIN_KEY) {
        minPoolMargin = Optional.of(new Ratio(numerator, denominator));
      }
    }

    /** HC3: a null key 38 is present and clears the cap; it is not an absent key. */
    @Override
    public void unset(long key) {
      if (key == MAX_PLEDGE_LEVERAGE_KEY) {
        maxPledgeLeverageCleared = true;
      }
    }
  }
}
