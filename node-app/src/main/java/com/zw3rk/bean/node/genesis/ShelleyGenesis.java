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
package com.zw3rk.bean.node.genesis;

import com.zw3rk.bean.diagnostics.json.DiagnosticsJson;
import com.zw3rk.bean.ledger.conway.Ratio;
import com.zw3rk.bean.ledger.conway.RewardParams;
import com.zw3rk.bean.network.protocols.era.Era;
import java.math.BigDecimal;
import java.math.BigInteger;
import java.math.RoundingMode;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.stream.Collectors;

/**
 * The Shelley-era genesis parameters — the clock + consensus constants a node needs to bootstrap
 * and to map slots↔time, parsed from {@code shelley-genesis.json} (genesis-sync plan M8.0c). This
 * is the config that anchors both the snapshot ("turbodaedalus") and genesis bootstrap paths.
 *
 * <p>The {@code protocolParams.protocolVersion.major} is the version the Shelley-based ledger
 * <em>initialises</em> at — this network's Shelley-hard-fork version, <b>not</b> the chain's
 * genesis era. Mainnet declares major 2 (Shelley) yet its chain genesis is <b>Byron</b>; Preview
 * declares major <b>6</b> (Alonzo), i.e. its Shelley ledger starts at Alonzo. {@link
 * #protocolVersionEra()} maps it via the {@link Era} registry (M8.0a). Whether a network actually
 * carries a Byron prefix is determined by its byron-genesis + hard-fork schedule, not by this
 * field.
 *
 * <p>{@code genDelegs} are the federated genesis delegates that drive TPraos's overlay/{@code d}
 * schedule: while {@code d > 0} a fraction of slots are reserved for them (at {@code d == 1}, all
 * blocks are theirs), so an overlay block's issuer must be one of {@link #delegateKeyHashes()}.
 */
public record ShelleyGenesis(
    long networkMagic,
    String networkId,
    long epochLength,
    long slotLengthSeconds,
    double activeSlotsCoeff,
    long securityParam,
    long slotsPerKesPeriod,
    long maxKesEvolutions,
    long updateQuorum,
    long maxLovelaceSupply,
    String systemStart,
    int protocolMajor,
    int protocolMinor,
    double decentralisationParam,
    Ratio rho,
    Ratio tau,
    Ratio a0,
    long nOpt,
    Map<String, Long> pparamScalars,
    Map<String, GenDelegate> genDelegs,
    long slotLengthMillis,
    long slotLengthMicros,
    Ratio activeSlotCoeffRatio,
    Ratio decentralisationRatio) {

  /** A genesis key's delegation: the delegate's cold-key hash and its VRF key hash (hex). */
  public record GenDelegate(String delegateKeyHash, String vrfKeyHash) {}

  /**
   * Legacy constructor for callers/tests that build a genesis from decoded scalars: the slot length
   * is a whole number of seconds, so millis/micros scale exactly and the rational views are the
   * exact decimals the doubles denote.
   */
  public ShelleyGenesis(
      long networkMagic,
      String networkId,
      long epochLength,
      long slotLengthSeconds,
      double activeSlotsCoeff,
      long securityParam,
      long slotsPerKESPeriod,
      long maxKesEvolutions,
      long updateQuorum,
      long maxLovelaceSupply,
      String systemStart,
      int protocolMajor,
      int protocolMinor,
      double decentralisationParam,
      Ratio rho,
      Ratio tau,
      Ratio a0,
      long nOpt,
      Map<String, Long> pparamScalars,
      Map<String, GenDelegate> genDelegs) {
    this(
        networkMagic,
        networkId,
        epochLength,
        slotLengthSeconds,
        activeSlotsCoeff,
        securityParam,
        slotsPerKESPeriod,
        maxKesEvolutions,
        updateQuorum,
        maxLovelaceSupply,
        systemStart,
        protocolMajor,
        protocolMinor,
        decentralisationParam,
        rho,
        tau,
        a0,
        nOpt,
        pparamScalars,
        genDelegs,
        Math.multiplyExact(slotLengthSeconds, 1_000L),
        Math.multiplyExact(slotLengthSeconds, 1_000_000L),
        exactRatio(activeSlotsCoeff),
        exactRatio(decentralisationParam));
  }

  /** The genesis {@code poolDeposit} pparam (lovelace) — the POOLREAP refund amount (sigma-7f). */
  public long poolDeposit() {
    return pparamScalars.getOrDefault("stakePoolDeposit", 0L);
  }

  public ShelleyGenesis {
    genDelegs = Map.copyOf(genDelegs);
    pparamScalars = Map.copyOf(pparamScalars);
  }

  /** Parse a {@code shelley-genesis.json} document. */
  public static ShelleyGenesis parse(String json) {
    Object root = DiagnosticsJson.parse(json);
    if (!(root instanceof Map<?, ?> m)) {
      throw new IllegalArgumentException("shelley-genesis must be a JSON object");
    }
    Map<?, ?> pp = map(m, "protocolParams");
    Map<?, ?> pv = map(pp, "protocolVersion");
    Map<?, ?> gdJson = map(m, "genDelegs");
    Map<String, GenDelegate> genDelegs = new LinkedHashMap<>();
    for (Map.Entry<?, ?> e : gdJson.entrySet()) {
      Map<?, ?> v = asObject(e.getValue());
      genDelegs.put(
          String.valueOf(e.getKey()), new GenDelegate(string(v, "delegate"), string(v, "vrf")));
    }
    BigDecimal slotLengthDecimal = slotLengthDecimal(m.get("slotLength"));
    Ratio activeSlotCoeffRatio = ratioField(m, "activeSlotsCoeff", null, RatioBound.POSITIVE_UNIT);
    Ratio decentralisationRatio = ratioField(pp, "decentralisationParam", null, RatioBound.UNIT);
    Ratio rho = ratioField(pp, "rho", null, RatioBound.UNIT);
    Ratio tau = ratioField(pp, "tau", null, RatioBound.UNIT);
    Ratio a0 = ratioField(pp, "a0", null, RatioBound.NON_NEGATIVE);
    return new ShelleyGenesis(
        longField(m, "networkMagic"),
        string(m, "networkId"),
        longField(m, "epochLength"),
        slotLengthDecimal.longValue(),
        activeSlotCoeffRatio.numerator().doubleValue()
            / activeSlotCoeffRatio.denominator().doubleValue(),
        longField(m, "securityParam"),
        longField(m, "slotsPerKESPeriod"),
        longField(m, "maxKESEvolutions"),
        longField(m, "updateQuorum"),
        longField(m, "maxLovelaceSupply"),
        string(m, "systemStart"),
        Math.toIntExact(longField(pv, "major")),
        Math.toIntExact(longField(pv, "minor")),
        decentralisationRatio.numerator().doubleValue()
            / decentralisationRatio.denominator().doubleValue(),
        rho,
        tau,
        a0,
        longField(pp, "nOpt"),
        shelleyScalars(pp),
        genDelegs,
        slotLengthDecimal.multiply(BigDecimal.valueOf(1_000L)).longValue(),
        slotLengthDecimal.multiply(BigDecimal.valueOf(1_000_000L)).longValue(),
        activeSlotCoeffRatio,
        decentralisationRatio);
  }

  /**
   * The Shelley-era scalar protocol parameters, keyed by their {@code cardano-cli} name (the same
   * keys the published ledger scalar decoder and oracle JSON use) — the genesis seed for the
   * from-genesis pparam-state derivation. The Alonzo+/Conway scalars (maxValueSize, collateral*,
   * committee*, gov*) are absent here and added at their hard forks.
   */
  private static Map<String, Long> shelleyScalars(Map<?, ?> pp) {
    Map<String, Long> s = new LinkedHashMap<>();
    s.put("txFeePerByte", longField(pp, "minFeeA"));
    s.put("txFeeFixed", longField(pp, "minFeeB"));
    s.put("maxBlockBodySize", longField(pp, "maxBlockBodySize"));
    s.put("maxTxSize", longField(pp, "maxTxSize"));
    s.put("maxBlockHeaderSize", longField(pp, "maxBlockHeaderSize"));
    s.put("stakeAddressDeposit", longField(pp, "keyDeposit"));
    s.put("stakePoolDeposit", longField(pp, "poolDeposit"));
    s.put("eMax", longFieldOr(pp, "eMax", 0L));
    s.put("minUTxOValue", longFieldOr(pp, "minUTxOValue", 0L));
    s.put("minPoolCost", longField(pp, "minPoolCost"));
    return s;
  }

  /**
   * The genesis-time Shelley protocol parameters for {@code GetGenesisConfig}'s embedded {@code
   * sgProtocolParams} ({@code CompactGenesis}), in field order: the scalar fees/sizes/deposits from
   * {@code protocolParams}, the exact monetary rationals, and the protocol version.
   */
  public record InitialPParams(
      long minFeeA,
      long minFeeB,
      long maxBlockBodySize,
      long maxTxSize,
      long maxBlockHeaderSize,
      long keyDeposit,
      long poolDeposit,
      long eMax,
      long nOpt,
      Ratio a0,
      Ratio rho,
      Ratio tau,
      Ratio decentralisation,
      int protocolMajor,
      int protocolMinor,
      long minUTxOValue,
      long minPoolCost) {}

  /** The genesis-time Shelley protocol parameters (see {@link InitialPParams}). */
  public InitialPParams initialPParams() {
    return new InitialPParams(
        pparamScalars.getOrDefault("txFeePerByte", 0L),
        pparamScalars.getOrDefault("txFeeFixed", 0L),
        pparamScalars.getOrDefault("maxBlockBodySize", 0L),
        pparamScalars.getOrDefault("maxTxSize", 0L),
        pparamScalars.getOrDefault("maxBlockHeaderSize", 0L),
        pparamScalars.getOrDefault("stakeAddressDeposit", 0L),
        pparamScalars.getOrDefault("stakePoolDeposit", 0L),
        pparamScalars.getOrDefault("eMax", 0L),
        nOpt,
        a0,
        rho,
        tau,
        decentralisationRatio,
        protocolMajor,
        protocolMinor,
        pparamScalars.getOrDefault("minUTxOValue", 0L),
        pparamScalars.getOrDefault("minPoolCost", 0L));
  }

  /**
   * The genesis-seeded {@link com.zw3rk.bean.ledger.conway.ProtocolParams} — the ONLY
   * authoritative pparams a snapshot-less from-genesis node has before an on-chain update is folded
   * (bean does not yet fold pparam-update governance live; the Shelley scalars are the deployed
   * values on a fresh {@code create-testnet-data} net like magic-164). Populates what {@code
   * Mempool.setFullValidation}'s {@code LedgerValidator} + the forge's {@code BlockPacker} consume:
   * min-fee A/B, deposits, maxTxSize and maxBlockBodySize. The Babbage/Conway-era additions
   * (coinsPerUtxoByte, collateral, exUnits, govActionDeposit, cost models, prices) are ABSENT from
   * a shelley-genesis and left 0/empty — those checks pass trivially (the same posture the relaxed
   * mempool had for them), never falsely reject. NOTE (Dijkstra pv12): bean decodes no on-chain
   * Dijkstra pparams here — this is a genesis seed, flagged as such.
   */
  public com.zw3rk.bean.ledger.conway.ProtocolParams protocolParams() {
    java.util.function.ToLongFunction<String> scalar = key -> pparamScalars.getOrDefault(key, 0L);
    return new com.zw3rk.bean.ledger.conway.ProtocolParams(
        scalar.applyAsLong("txFeePerByte"),
        scalar.applyAsLong("txFeeFixed"),
        scalar.applyAsLong("stakeAddressDeposit"),
        scalar.applyAsLong("stakePoolDeposit"),
        scalar.applyAsLong("maxTxSize"),
        0, // coinsPerUtxoByte — Babbage-era, absent from shelley-genesis ⇒ min-UTxO check inert
        Ratio.ZERO, // minFeeRefScriptCostPerByte — Conway-era, absent
        0, // collateralPercentage — Alonzo-era, absent
        0, // maxValSize
        0, // maxCollateralInputs
        0, // maxTxExUnitsMem
        0, // maxTxExUnitsSteps
        0, // govActionDeposit — Conway-genesis, absent
        com.zw3rk.bean.ledger.conway.CostModels.EMPTY,
        Ratio.ZERO, // priceMem
        Ratio.ZERO, // priceSteps
        scalar.applyAsLong("maxBlockBodySize"),
        0, // maxBlockExUnitsMem
        0); // maxBlockExUnitsSteps
  }

  /**
   * The epoch reward parameters as the ledger's <em>exact</em> rationals: rho/tau/a0/nOpt and the
   * genesis decentralization {@code d}. (The reward formula is unchanged Shelley→Conway, so these
   * Shelley-genesis values seed {@link com.zw3rk.bean.node.replay.GenesisStakingReplay} from
   * genesis; {@code d} then decays epoch-to-epoch via the pre-Conway update mechanism.)
   */
  public RewardParams rewardParams() {
    return new RewardParams(rho, tau, a0, nOpt, decentralisationRatio);
  }

  /**
   * {@code 1/f} for the active-slot coefficient {@code f} (e.g. {@code 0.05 → 20}) — the reward-η
   * expected-blocks divisor. Exact (via {@link BigDecimal}), not the lossy double.
   */
  public long slotCoeffInverse() {
    BigDecimal f = BigDecimal.valueOf(activeSlotsCoeff);
    BigInteger num = f.unscaledValue();
    BigInteger den = BigInteger.TEN.pow(f.scale());
    // CN45: the reward engine takes an integer 1/f, so only f = 1/n is representable. Truncating
    // 1/f (0.03 -> 33) computed every pool's expected blocks, eta and rewards wrong without a word;
    // the snapshot path (PraosParams#rewardSlotCoeffInverse) already refuses such an f.
    BigInteger[] qr = den.divideAndRemainder(num);
    if (num.signum() <= 0 || qr[1].signum() != 0) {
      throw new IllegalStateException(
          "the reward calculation needs f = 1/n, but the genesis declares activeSlotsCoeff = "
              + f.toPlainString()
              + " (CN45)");
    }
    return qr[0].longValueExact();
  }

  /**
   * A JSON number → the exact {@link Ratio} cardano uses (e.g. {@code 0.003 → 3/1000}): the decimal
   * digits the JSON wrote (a {@code PositiveUnitInterval} parsed from a JSON {@code Scientific}),
   * and NOT the binary double nearest to it. {@link BigDecimal#toString} round-trips the shortest
   * repr for {@link Double} inputs, so whole-second slot lengths and short decimals keep their
   * historical values exactly.
   */
  private static Ratio exactRatio(Number value) {
    BigDecimal d = new BigDecimal(value.toString());
    BigInteger num = d.unscaledValue();
    int scale = d.scale();
    if (scale < 0) {
      return new Ratio(num.multiply(BigInteger.TEN.pow(-scale)), BigInteger.ONE);
    }
    return new Ratio(num, BigInteger.TEN.pow(scale));
  }

  /**
   * A genesis rational field: either a JSON number (exact via {@link #exactRatio(Number)}) or a
   * {@code {numerator, denominator}} JSON object ({@code BaseTypes.hs:438-456}). Object
   * numerators/denominators must be integral with a strictly positive denominator (reduced by
   * {@link Ratio}'s constructor).
   */
  private static Ratio ratioField(Map<?, ?> m, String key, Ratio fallback, RatioBound bound) {
    Object v = m.get(key);
    if (v == null) {
      if (fallback != null) {
        return fallback;
      }
      throw new IllegalArgumentException("shelley-genesis: missing '" + key + "'");
    }
    Ratio r = rawRatio(key, v);
    if (!bound.admits(r)) {
      throw new IllegalArgumentException(
          "shelley-genesis: '" + key + "' is outside of bounds " + bound.describe() + ": " + v);
    }
    return r;
  }

  /**
   * The range upstream's bounded-ratio JSON parse admits (AD137, {@code BaseTypes.hs} {@code
   * boundRational}): {@code UnitInterval} [0,1] (rho, tau, d), {@code PositiveUnitInterval} (0,1]
   * (activeSlotsCoeff), {@code NonNegativeInterval} [0,∞) (a0).
   */
  private enum RatioBound {
    UNIT("[0, 1]"),
    POSITIVE_UNIT("(0, 1]"),
    NON_NEGATIVE("[0, inf)");

    private final String text;

    RatioBound(String text) {
      this.text = text;
    }

    String describe() {
      return text;
    }

    boolean admits(Ratio r) {
      if (r.numerator().signum() < 0) {
        return false;
      }
      return switch (this) {
        case UNIT -> r.numerator().compareTo(r.denominator()) <= 0;
        case POSITIVE_UNIT ->
            r.numerator().signum() > 0 && r.numerator().compareTo(r.denominator()) <= 0;
        case NON_NEGATIVE -> true;
      };
    }
  }

  private static Ratio rawRatio(String key, Object v) {
    if (v instanceof Number n) {
      return exactRatio(n);
    }
    if (v instanceof Map<?, ?> r) {
      Object num = r.get("numerator");
      Object den = r.get("denominator");
      if (!(num instanceof Number) || !(den instanceof Number)) {
        throw new IllegalArgumentException(
            "shelley-genesis: '" + key + "' is not a rational: " + v);
      }
      BigInteger numBi;
      BigInteger denBi;
      try {
        numBi = new BigDecimal(num.toString()).toBigIntegerExact();
        denBi = new BigDecimal(den.toString()).toBigIntegerExact();
      } catch (ArithmeticException notIntegral) {
        throw new IllegalArgumentException(
            "shelley-genesis: '" + key + "' numerator/denominator must be integral: " + v,
            notIntegral);
      }
      if (denBi.signum() <= 0) {
        throw new IllegalArgumentException(
            "shelley-genesis: '" + key + "' denominator must be positive: " + v);
      }
      return new Ratio(numBi, denBi);
    }
    throw new IllegalArgumentException("shelley-genesis: '" + key + "' is not a rational: " + v);
  }

  /**
   * The genesis {@code slotLength} as an exact decimal number of seconds: a JSON number (integral
   * or fractional {@code NominalDiffTimeMicro} seconds) or a {@code {numerator, denominator}}
   * rational object.
   */
  private static BigDecimal slotLengthDecimal(Object v) {
    if (v instanceof Number n) {
      return new BigDecimal(n.toString());
    }
    if (v instanceof Map<?, ?> r) {
      Object num = r.get("numerator");
      Object den = r.get("denominator");
      if (!(num instanceof Number) || !(den instanceof Number)) {
        throw new IllegalArgumentException("shelley-genesis: 'slotLength' is not a rational: " + v);
      }
      BigDecimal denBd = new BigDecimal(den.toString());
      if (denBd.signum() <= 0) {
        throw new IllegalArgumentException(
            "shelley-genesis: 'slotLength' denominator must be positive: " + v);
      }
      return new BigDecimal(num.toString()).divide(denBd, 12, RoundingMode.HALF_UP);
    }
    throw new IllegalArgumentException("shelley-genesis: expected a number for 'slotLength'");
  }

  /**
   * The genesis {@code systemStart} as an {@link Instant} — slot 0's wall-clock time. With 1-second
   * slots (every Shelley-onward network) a single linear {@link
   * com.zw3rk.bean.consensus.SlotClock} from this maps wall-clock↔absolute slot exactly. This
   * is the system-start the producer needs on a snapshot-less net (T1.5 #51): the magic→start table
   * knows only Preprod/Preview, but the genesis carries it for any network (e.g. the magic-164
   * devnet). The string is the ISO-8601 {@code systemStart} field (e.g. {@code
   * 2024-01-01T00:00:00Z}).
   */
  public Instant systemStartInstant() {
    return Instant.parse(systemStart);
  }

  /** The genesis {@code systemStart} as epoch-millis — slot 0's wall-clock time. */
  public long systemStartEpochMillis() {
    return systemStartInstant().toEpochMilli();
  }

  /**
   * The era of the shelley-genesis {@code protocolVersion}, via the {@link Era} registry — this
   * network's Shelley-hard-fork version's era (mainnet major 2 → Shelley; Preview major 6 →
   * Alonzo). <b>Not</b> necessarily the chain's genesis era: a Byron-genesis network (mainnet)
   * begins at Byron despite this returning Shelley. Determining a Byron prefix needs the
   * byron-genesis + HF schedule.
   */
  public Optional<Era> protocolVersionEra() {
    return Era.forProtocolMajor(protocolMajor);
  }

  /** Number of federated genesis delegates. */
  public int genDelegsCount() {
    return genDelegs.size();
  }

  /**
   * The set of genesis-delegate cold-key hashes (hex). An overlay (BFT/{@code d}-schedule) block's
   * issuer hashes to one of these — the necessary leadership condition while {@code d > 0}.
   */
  public Set<String> delegateKeyHashes() {
    return genDelegs.values().stream()
        .map(GenDelegate::delegateKeyHash)
        .collect(Collectors.toUnmodifiableSet());
  }

  private static Number number(Map<?, ?> m, String key) {
    Object v = m.get(key);
    if (!(v instanceof Number n)) {
      throw new IllegalArgumentException("shelley-genesis: expected a number for '" + key + "'");
    }
    return n;
  }

  private static long longField(Map<?, ?> m, String key) {
    return wholeLong(key, number(m, key));
  }

  /**
   * AD138: a genesis scalar typed as a bounded integer upstream (Word64 / EpochSize ...) must be
   * integral and in range; a fractional or oversized value is refused rather than truncated.
   */
  private static long wholeLong(String key, Number n) {
    try {
      if (n instanceof Long || n instanceof Integer || n instanceof Short || n instanceof Byte) {
        return n.longValue();
      }
      return new BigDecimal(n.toString()).longValueExact();
    } catch (ArithmeticException | NumberFormatException e) {
      throw new IllegalArgumentException(
          "shelley-genesis: '" + key + "' must be a whole number in range, got " + n, e);
    }
  }

  /**
   * An optional whole genesis scalar: {@code fallback} when the key is absent (older or minimal
   * testnet geneses omit {@code eMax}/{@code minUTxOValue}, which {@link #initialPParams} then
   * reports as 0). Present-but-non-numeric values still throw.
   */
  private static long longFieldOr(Map<?, ?> m, String key, long fallback) {
    Object v = m.get(key);
    if (v == null) {
      return fallback;
    }
    if (!(v instanceof Number n)) {
      throw new IllegalArgumentException("shelley-genesis: expected a number for '" + key + "'");
    }
    return wholeLong(key, n);
  }

  private static String string(Map<?, ?> m, String key) {
    Object v = m.get(key);
    if (!(v instanceof String s)) {
      throw new IllegalArgumentException("shelley-genesis: expected a string for '" + key + "'");
    }
    return s;
  }

  private static Map<?, ?> map(Map<?, ?> m, String key) {
    return asObject(m.get(key));
  }

  private static Map<?, ?> asObject(Object v) {
    if (!(v instanceof Map<?, ?> mm)) {
      throw new IllegalArgumentException("shelley-genesis: expected a JSON object");
    }
    return mm;
  }
}
