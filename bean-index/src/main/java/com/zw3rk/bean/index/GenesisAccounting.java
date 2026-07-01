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

import com.zw3rk.bean.index.http.JsonParser;
import com.zw3rk.bean.ledger.conway.LedgerState;
import com.zw3rk.bean.ledger.conway.Pots;
import com.zw3rk.bean.ledger.conway.Ratio;
import com.zw3rk.bean.ledger.conway.RewardParams;
import com.zw3rk.bean.ledger.conway.StakeSnapshot;
import java.math.BigDecimal;
import java.math.BigInteger;
import java.util.Map;

/**
 * The bean-index-reachable Byron→Shelley genesis seed for the ledger-accounting projection (W1a of
 * lode/plan/from-genesis-accounting-and-checkpoint.md). On the default <b>from-genesis</b> sync
 * path there is no Conway snapshot to seed {@link LedgerState} from, so the accounting σ / pots /
 * reward state stays unseeded ({@code currentEpoch() == -1}) and every accounting-derived
 * cardanoscan field is stubbed. This reproduces the node's boundary seed (node-app {@code
 * GenesisStakingReplayMain}) from the network genesis JSON, but without a node-app dependency (the
 * accounting sinks — {@link LedgerState#seedPots}/{@link LedgerState#seedSnapshots}/{@link
 * LedgerState#seedRewardParams} — are all in {@code ledger-conway}, already reachable).
 *
 * <p>Only the handful of genesis <em>scalars</em> the seed needs are parsed here (via bean-index's
 * own {@link JsonParser}); this is deliberately <b>not</b> a re-implementation of node-app's full
 * {@code ShelleyGenesis}/{@code ByronGenesis} records. The seed is:
 *
 * <ul>
 *   <li>{@code reserves = maxLovelaceSupply − byronTotalGenesisLovelace}; treasury and fees start
 *       at zero ({@code new Pots(0, reserves, 0)}). The Byron total is conserved across the
 *       boundary.
 *   <li>Empty mark/set/go σ snapshots at epoch 0 — the Byron bootstrap UTxO carries no stake.
 *   <li>The Shelley reward parameters (rho/tau/a0/nOpt/d), unchanged Shelley→Conway.
 * </ul>
 */
public final class GenesisAccounting {

  private GenesisAccounting() {}

  /**
   * The scalar Shelley-genesis inputs the accounting seed + driver need: the circulation
   * denominator, the epoch length + active-slot-coefficient inverse (the reward-η divisor), and the
   * epoch reward parameters.
   */
  public record ShelleyParams(
      long maxLovelaceSupply, long epochLength, long slotCoeffInverse, RewardParams rewardParams) {}

  /**
   * Parse the scalars this seed needs from a {@code shelley-genesis.json} document. Mirrors the
   * JSON shape node-app's {@code ShelleyGenesis} reads (see {@code
   * node-app/.../genesis/ShelleyGenesis.java}), restricted to the reward/clock scalars.
   *
   * @throws IllegalArgumentException on malformed JSON or a missing/ill-typed required field
   */
  public static ShelleyParams parseShelley(String json) {
    Map<String, Object> m = asObject(JsonParser.parse(json), "shelley-genesis");
    Map<String, Object> pp = obj(m, "protocolParams");
    RewardParams rewardParams =
        new RewardParams(
            exactRatio(doubleField(pp, "rho")),
            exactRatio(doubleField(pp, "tau")),
            exactRatio(doubleField(pp, "a0")),
            longField(pp, "nOpt"),
            exactRatio(doubleField(pp, "decentralisationParam")));
    return new ShelleyParams(
        longField(m, "maxLovelaceSupply"),
        longField(m, "epochLength"),
        slotCoeffInverse(doubleField(m, "activeSlotsCoeff")),
        rewardParams);
  }

  /**
   * Total lovelace funded at genesis — the sum of both Byron funding maps, {@code nonAvvmBalances}
   * (base58 Byron addresses; testnet funding) and {@code avvmDistr} (base64 AVVM redeem vouchers;
   * mainnet funding). Reserves at the Byron→Shelley boundary are {@code maxLovelaceSupply} less
   * this total. Either map may be absent (a network typically funds via one of the two). Balances
   * are JSON strings (values can exceed a 32-bit int) or numbers.
   *
   * <p>Node-app's {@code ByronGenesis.totalGenesisLovelace} sums only {@code nonAvvmBalances} (a
   * testnet-focused tool); including {@code avvmDistr} makes the reserve correct on mainnet too,
   * while remaining identical on testnets (their {@code avvmDistr} is empty). The residual Byron
   * fee/redeem drift to the actual boundary reserve is out of first-cut scope.
   *
   * @throws IllegalArgumentException on malformed JSON
   */
  public static long parseByronTotalLovelace(String json) {
    Map<String, Object> m = asObject(JsonParser.parse(json), "byron-genesis");
    return sumBalances(m.get("nonAvvmBalances")) + sumBalances(m.get("avvmDistr"));
  }

  /**
   * Seed {@code ls} for the accounting projection at the Byron→Shelley boundary (epoch 0): the
   * money pots (reserves from the genesis funding), empty σ snapshots, and the reward parameters.
   * After this {@code ls.currentEpoch() == 0}, so the projection's epoch-boundary tick loop runs
   * and σ / pots become real as the from-genesis fold folds blocks.
   */
  public static void seed(LedgerState ls, ShelleyParams shelley, long byronTotalLovelace) {
    long reserves = shelley.maxLovelaceSupply() - byronTotalLovelace;
    ls.seedPots(new Pots(0L, reserves, 0L)); // treasury 0, reserves, fees 0
    StakeSnapshot empty = new StakeSnapshot(Map.of(), Map.of());
    ls.seedSnapshots(empty, empty, empty, 0L); // epoch 0; empty σ (Byron bootstrap has no stake)
    ls.seedRewardParams(shelley.rewardParams());
  }

  // ---- JSON scalar helpers ---------------------------------------------------------------------

  /** Sum a funding map's balances ({@link Long}/numeric {@link String} values); absent ⇒ 0. */
  private static long sumBalances(Object mapValue) {
    if (!(mapValue instanceof Map<?, ?> balances)) {
      return 0L; // the map is absent (a network may fund via only one of the two)
    }
    long total = 0L;
    for (Object v : balances.values()) {
      total += lovelaceOf(v);
    }
    return total;
  }

  /** A lovelace value — JSON encodes genesis balances as strings, sometimes as numbers. */
  private static long lovelaceOf(Object v) {
    if (v instanceof Number n) {
      return n.longValue();
    }
    if (v instanceof String s) {
      try {
        return Long.parseLong(s.trim());
      } catch (NumberFormatException e) {
        throw new IllegalArgumentException("byron-genesis: not a numeric balance: " + s);
      }
    }
    throw new IllegalArgumentException(
        "byron-genesis: expected a number or numeric string balance");
  }

  /**
   * {@code 1/f} for the active-slot coefficient {@code f} (e.g. {@code 0.05 → 20}) — the reward-η
   * expected-blocks divisor. Exact via {@link BigDecimal} (not the lossy double); mirrors
   * node-app's {@code ShelleyGenesis.slotCoeffInverse}.
   */
  private static long slotCoeffInverse(double activeSlotsCoeff) {
    BigDecimal f = BigDecimal.valueOf(activeSlotsCoeff);
    return BigInteger.TEN.pow(f.scale()).longValueExact() / f.unscaledValue().longValueExact();
  }

  /** A JSON decimal → the exact {@link Ratio} cardano uses (e.g. {@code 0.003 → 3/1000}). */
  private static Ratio exactRatio(double value) {
    BigDecimal d = BigDecimal.valueOf(value);
    return Ratio.of(
        d.unscaledValue().longValueExact(), BigInteger.TEN.pow(d.scale()).longValueExact());
  }

  private static double doubleField(Map<String, Object> m, String key) {
    return number(m, key).doubleValue();
  }

  private static long longField(Map<String, Object> m, String key) {
    return number(m, key).longValue();
  }

  private static Number number(Map<String, Object> m, String key) {
    Object v = require(m, key);
    if (v instanceof Number n) {
      return n;
    }
    throw new IllegalArgumentException("genesis: expected a number for '" + key + "'");
  }

  private static Map<String, Object> obj(Map<String, Object> m, String key) {
    return asObject(require(m, key), "genesis field '" + key + "'");
  }

  private static Object require(Map<String, Object> m, String key) {
    Object v = m.get(key);
    if (v == null) {
      throw new IllegalArgumentException("genesis: missing required field '" + key + "'");
    }
    return v;
  }

  @SuppressWarnings("unchecked")
  private static Map<String, Object> asObject(Object v, String what) {
    if (v instanceof Map<?, ?> m) {
      return (Map<String, Object>) m;
    }
    throw new IllegalArgumentException(what + " must be a JSON object");
  }
}
