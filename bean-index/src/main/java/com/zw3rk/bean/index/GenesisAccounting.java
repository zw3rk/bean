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
import com.zw3rk.bean.ledger.conway.ProtocolParams;
import com.zw3rk.bean.ledger.conway.Ratio;
import com.zw3rk.bean.ledger.conway.RewardParams;
import com.zw3rk.bean.ledger.conway.SlotTime;
import com.zw3rk.bean.ledger.conway.StakeSnapshot;
import java.math.BigDecimal;
import java.math.BigInteger;
import java.time.Instant;
import java.time.format.DateTimeParseException;
import java.util.Map;
import java.util.OptionalLong;
import java.util.function.LongUnaryOperator;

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
   * Parse the <b>initial (Shelley-era) protocol parameters</b> the cardanoscan {@code
   * /api/v1/network/protocolParams} surface serves on the <b>from-genesis</b> accounting path
   * (task&nbsp;#59), from the {@code protocolParams} block of a {@code shelley-genesis.json}. The
   * Shelley genesis carries only the parameters that <em>existed</em> at Shelley launch — the
   * linear min-fee coefficients ({@code minFeeA}/{@code minFeeB}), the stake-key / pool deposits,
   * and the max transaction size; every later-era parameter (coins-per-UTxO-byte is Babbage; the
   * collateral-percentage / max-value-size / max-collateral-inputs / execution prices are Alonzo;
   * the governance-action deposit is Conway) is <b>absent</b> here and defaults to {@code 0} /
   * {@link Ratio#ZERO}. The reshaper ({@code ScanNetworkApi}) serves the genesis-present fields and
   * marks the absent later-era fields as documented null stubs, since this seed is <em>not</em> a
   * full pparams set.
   *
   * <p><b>As-of genesis — may lag governance changes.</b> This is the value <em>at genesis</em>;
   * the from-genesis accounting fold does not (yet) re-apply the pre-Conway {@code update}
   * proposals or the Conway {@code ParameterChange} enactments it folds, so a parameter changed
   * on-chain since launch is not reflected. In practice the served fields (minFee coefficients,
   * deposits, maxTxSize) are unchanged since Shelley on every Cardano network, so they are current
   * there — but callers must not assume the served value tracks later governance enactments.
   *
   * @throws IllegalArgumentException on malformed JSON or a missing/ill-typed required field
   */
  public static ProtocolParams parseShelleyProtocolParams(String json) {
    Map<String, Object> m = asObject(JsonParser.parse(json), "shelley-genesis");
    Map<String, Object> pp = obj(m, "protocolParams");
    return new ProtocolParams(
        longField(pp, "minFeeA"),
        longField(pp, "minFeeB"),
        longField(pp, "keyDeposit"),
        longField(pp, "poolDeposit"),
        longField(pp, "maxTxSize"));
  }

  /**
   * Parse the network's <b>epoch wall-clock</b> from a {@code shelley-genesis.json}: the {@code
   * systemStart} (ISO-8601 UTC, the chain's slot-0 time) and {@code slotLength} (seconds) scalars,
   * combined with {@code epochToFirstSlot} into an {@link EpochTime} (task&nbsp;#21). Backs the
   * cardanoscan epoch {@code startTime}/{@code endTime}.
   *
   * <p>Exact only for uniform-slot (Shelley-genesis) networks — see {@link EpochTime} for the
   * mainnet Byron-prefix caveat; the wiring installs this only where the assumption holds.
   *
   * @param json a {@code shelley-genesis.json} document
   * @param epochToFirstSlot epoch → its first absolute slot ({@link EpochSlots#forNetwork})
   * @throws IllegalArgumentException on malformed JSON or a missing/ill-typed required field
   */
  public static EpochTime parseEpochTime(String json, LongUnaryOperator epochToFirstSlot) {
    Map<String, Object> m = asObject(JsonParser.parse(json), "shelley-genesis");
    Instant systemStart = parseInstant(stringField(m, "systemStart"));
    long slotLengthMillis = slotLengthMillis(m);
    return new EpochTime(systemStart, slotLengthMillis, epochToFirstSlot);
  }

  /**
   * Parse a <b>network-aware</b> epoch wall-clock (task&nbsp;#64). Uniform-slot networks (Preview /
   * the Shelley-genesis testnets) collapse to the single-{@code slotLength} path exactly as {@link
   * #parseEpochTime(String, LongUnaryOperator)}; <b>mainnet</b> gets an era-aware {@link SlotTime}
   * whose Byron prefix runs 20s slots until the Shelley hard-fork slot (4 492 800) and 1s slots
   * thereafter — reusing the ledger-conway {@link SlotTime} network schedule but grounding the
   * system-start on the parsed genesis value. Backs the cardanoscan block/transaction {@code
   * timestamp} and epoch {@code startTime}/{@code endTime} on <em>every</em> network.
   *
   * @param json a {@code shelley-genesis.json} document (its {@code systemStart} is the chain's
   *     slot-0 wall-clock — the same on mainnet as the Byron genesis start)
   * @param network the network name ({@code mainnet} ⇒ Byron-prefix schedule; else uniform)
   * @param epochToFirstSlot epoch → its first absolute slot ({@link EpochSlots#forNetwork})
   * @throws IllegalArgumentException on malformed JSON or a missing/ill-typed required field
   */
  public static EpochTime parseEpochTime(
      String json, String network, LongUnaryOperator epochToFirstSlot) {
    Map<String, Object> m = asObject(JsonParser.parse(json), "shelley-genesis");
    Instant systemStart = parseInstant(stringField(m, "systemStart"));
    long slotLengthMillis = slotLengthMillis(m);
    return new EpochTime(
        slotTimeForNetwork(network, systemStart, slotLengthMillis), epochToFirstSlot);
  }

  /**
   * The era-aware {@link SlotTime} for {@code network}: mainnet reuses the ledger Byron→Shelley
   * boundary ({@code shelleyFirstSlot} + Byron/Shelley slot lengths) but grounds the system-start
   * on the genesis-parsed value; every other network is uniform (no Byron prefix) at the genesis
   * {@code slotLength}. Uniform is the safe default — the epoch schedule ({@link EpochSlots})
   * models the non-mainnet testnets as uniform from slot 0, so the wall-clock matches.
   */
  private static SlotTime slotTimeForNetwork(
      String network, Instant systemStart, long slotLengthMillis) {
    if ("mainnet".equalsIgnoreCase(network)) {
      SlotTime m = SlotTime.forNetwork("mainnet");
      return new SlotTime(
          systemStart.toEpochMilli(), m.shelleyFirstSlot(), m.byronSlotMs(), slotLengthMillis);
    }
    return new SlotTime(systemStart.toEpochMilli(), 0L, slotLengthMillis, slotLengthMillis);
  }

  /**
   * The genesis {@code slotLength} (seconds; Shelley: 1) as whole milliseconds — parsed exactly via
   * {@link BigDecimal} so a fractional slot length (were one ever configured) does not lose
   * precision to a double.
   */
  private static long slotLengthMillis(Map<String, Object> m) {
    return BigDecimal.valueOf(doubleField(m, "slotLength"))
        .movePointRight(3)
        .setScale(0, java.math.RoundingMode.HALF_UP)
        .longValueExact();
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
   * The outcome of a genesis seed: the reserves seeded and whether they are <b>APPROXIMATE</b>
   * (task&nbsp;#40). Reserves are approximate when no Byron genesis funding was supplied, so {@code
   * reserves = maxLovelaceSupply} overstates the true post-boundary reserves by the genesis-funded
   * circulation (30%+ on mainnet: ~31.1e15 of the 45e15 supply). Downstream can flag every
   * reserves-derived accounting field (ada-pots, monetary expansion) as approximate rather than
   * present an overstated pot as exact.
   */
  public record SeedResult(long reserves, boolean reservesApproximate) {}

  /**
   * Seed {@code ls} at the Byron→Shelley boundary (epoch 0) with a <b>known</b> Byron genesis
   * total, so reserves are exact. Backward-compatible shim over {@link #seed(LedgerState,
   * ShelleyParams, OptionalLong)}.
   */
  public static SeedResult seed(LedgerState ls, ShelleyParams shelley, long byronTotalLovelace) {
    return seed(ls, shelley, OptionalLong.of(byronTotalLovelace));
  }

  /**
   * Seed {@code ls} for the accounting projection at the Byron→Shelley boundary (epoch 0): the
   * money pots (reserves from the genesis funding), empty σ snapshots, and the reward parameters.
   * After this {@code ls.currentEpoch() == 0}, so the projection's epoch-boundary tick loop runs
   * and σ / pots become real as the from-genesis fold folds blocks.
   *
   * <p><b>Task&nbsp;#40 — the reserves approximation is un-missable.</b> When {@code
   * byronTotalLovelace} is <em>empty</em> (no {@code --byron-genesis} was supplied) the Byron
   * funding is unknown, so {@code reserves} falls back to {@code maxLovelaceSupply} — a 30%+
   * overstatement of the true post-boundary reserves. Rather than silently seed an overstated pot,
   * this emits a prominent multi-line WARN and returns {@link SeedResult#reservesApproximate()
   * reservesApproximate = true} so the caller / downstream can flag it. The seed still proceeds (a
   * consistent-but-approximate reserves is more useful than refusing accounting entirely, and the
   * relative reward evolution is unaffected); pass {@code --byron-genesis} to make it exact.
   */
  public static SeedResult seed(
      LedgerState ls, ShelleyParams shelley, OptionalLong byronTotalLovelace) {
    boolean approximate = byronTotalLovelace.isEmpty();
    long byronTotal = byronTotalLovelace.orElse(0L);
    long reserves = shelley.maxLovelaceSupply() - byronTotal;
    ls.seedPots(new Pots(0L, reserves, 0L)); // treasury 0, reserves, fees 0
    StakeSnapshot empty = new StakeSnapshot(Map.of(), Map.of());
    ls.seedSnapshots(empty, empty, empty, 0L); // epoch 0; empty σ (Byron bootstrap has no stake)
    ls.seedRewardParams(shelley.rewardParams());
    if (approximate) {
      System.err.println(
          "[bean-index] ============================== WARNING ==============================\n"
              + "[bean-index] accounting seeded WITHOUT --byron-genesis: reserves ="
              + " maxLovelaceSupply ("
              + reserves
              + ")\n"
              + "[bean-index] This OVERSTATES reserves by the genesis-funded circulation (30%+ on"
              + " mainnet); every reserves-derived field (ada-pots, monetary expansion) is"
              + " APPROXIMATE.\n"
              + "[bean-index] Pass --byron-genesis=<byron-genesis.json> to seed exact reserves.\n"
              + "[bean-index]"
              + " =====================================================================");
    }
    return new SeedResult(reserves, approximate);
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

  /**
   * An ISO-8601 UTC instant (e.g. {@code 2022-10-25T00:00:00Z}); the genesis systemStart format.
   */
  private static Instant parseInstant(String iso) {
    try {
      return Instant.parse(iso);
    } catch (DateTimeParseException e) {
      throw new IllegalArgumentException("genesis: systemStart is not an ISO-8601 instant: " + iso);
    }
  }

  private static String stringField(Map<String, Object> m, String key) {
    Object v = require(m, key);
    if (v instanceof String s) {
      return s;
    }
    throw new IllegalArgumentException("genesis: expected a string for '" + key + "'");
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
