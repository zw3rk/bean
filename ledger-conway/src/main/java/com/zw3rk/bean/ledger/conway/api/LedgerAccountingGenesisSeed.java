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
package com.zw3rk.bean.ledger.conway.api;

import com.zw3rk.bean.cbor.CborReader;
import com.zw3rk.bean.cbor.CborSegments;
import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.crypto.Blake2b;
import com.zw3rk.bean.crypto.Sha3;
import com.zw3rk.bean.ledger.conway.Addresses;
import com.zw3rk.bean.ledger.conway.Credential;
import com.zw3rk.bean.ledger.conway.CostModels;
import com.zw3rk.bean.ledger.conway.GenesisDelegations;
import com.zw3rk.bean.ledger.conway.HardForkPParams;
import com.zw3rk.bean.ledger.conway.LedgerState;
import com.zw3rk.bean.ledger.conway.LedgerStateCheckpointCodec;
import com.zw3rk.bean.plutus.uplc.CostModelParamOrder;
import com.zw3rk.bean.plutus.uplc.CostModelParamOrder.PlutusLanguage;
import com.zw3rk.bean.ledger.conway.Pots;
import com.zw3rk.bean.ledger.conway.ProtocolParams;
import com.zw3rk.bean.ledger.conway.Ratio;
import com.zw3rk.bean.ledger.conway.RewardParams;
import com.zw3rk.bean.ledger.conway.StakeSnapshot;
import com.zw3rk.bean.ledger.conway.api.LedgerDryRun.InputRef;
import java.io.IOException;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;
import java.math.BigDecimal;
import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Base64;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.OptionalLong;
import java.util.zip.CRC32;

/**
 * Ledger-owned parsing and assembly of the genesis values needed to seed the accounting provider.
 *
 * <p>This helper deliberately stays package-private: the public owner-neutral boundary is {@link
 * LedgerAccountingProvider}, while genesis JSON is internal construction input. The implementation
 * keeps genesis accounting inside the ledger owner without introducing an upward dependency from
 * {@code ledger-conway}.
 */
final class LedgerAccountingGenesisSeed {

  private static final System.Logger LOG =
      System.getLogger(LedgerAccountingGenesisSeed.class.getName());

  private static final String CHECKPOINT_MAGIC = "bean-accounting-genesis-seed";
  /**
   * 3: the ledger part carries the instant stake of the initial funds and the genesis staking
   * blocks (X17 c), and a zero-lovelace output may be present (X17 d). A version 2 checkpoint of a
   * genesis with funds or staking would resume without that stake, so it is refused and re-seeded.
   */
  private static final int CHECKPOINT_VERSION = 3;
  private static final int CHECKPOINT_ARITY = 9;

  private static final String[] POOL_VOTING_ORDER = {
    "motionNoConfidence",
    "committeeNormal",
    "committeeNoConfidence",
    "hardForkInitiation",
    "ppSecurityGroup"
  };

  private static final String[] DREP_VOTING_ORDER = {
    "motionNoConfidence",
    "committeeNormal",
    "committeeNoConfidence",
    "updateToConstitution",
    "hardForkInitiation",
    "ppNetworkGroup",
    "ppEconomicGroup",
    "ppTechnicalGroup",
    "ppGovGroup",
    "treasuryWithdrawal"
  };
  private static final HexFormat HEX = HexFormat.of();

  private LedgerAccountingGenesisSeed() {}

  /** Scalars required to initialize the accounting fold before the Shelley boundary. */
  record ShelleyParams(
      long maxLovelaceSupply, long epochLength, long slotCoeffInverse, RewardParams rewardParams) {}

  /**
   * Shelley UPEC configuration required by the pre-Conway parameter-update fold: the quorum, the
   * stability window's terms and the genesis delegations an update is judged against.
   */
  record PreConwayConfig(
      long securityParam,
      Ratio activeSlotCoeff,
      long updateQuorum,
      GenesisDelegations genesisDelegations) {}

  /** Exact constitutional-committee seed carried by the Conway genesis document. */
  record ConwayGovernance(Map<Credential, Long> committeeMembers, Ratio committeeThreshold) {
    ConwayGovernance {
      committeeMembers = Map.copyOf(committeeMembers);
      Objects.requireNonNull(committeeThreshold, "committeeThreshold");
    }
  }

  /** Exact result of seeding the accounting ledger from both Shelley and Byron genesis. */
  record SeedResult(long reserves, boolean reservesApproximate) {}

  /**
   * Complete, restartable pre-Conway accounting seed produced from the network genesis inputs.
   *
   * <p>The ledger and pre-Conway fold are deliberately mutable continuation engines owned by this
   * immutable carrier. The raw protocol bytes are copied both at construction and access. {@code
   * liveUtxo} is the whole genesis UTxO: the Byron genesis outputs and, on a network without a
   * Byron prefix, the Shelley initial funds ({@link #parseShelleyInitialFunds}). {@code
   * fundAddresses} holds the address of each initial-fund output: the incremental stake is not in
   * the ledger checkpoint and is derived again from them on decode (X17 c). Conway
   * constitutional-committee continuation is checkpointed separately by {@link
   * LedgerAccountingGovernanceState}; this carrier does not model the constitution.
   */
  record Seeded(
      LedgerState ledger,
      LedgerAccountingProvider.Configuration configuration,
      String initialEra,
      byte[] rawProtocol,
      Map<InputRef, Long> liveUtxo,
      LedgerAccountingPreConwayState preConway,
      Map<InputRef, byte[]> fundAddresses) {

    Seeded {
      Objects.requireNonNull(ledger, "ledger");
      Objects.requireNonNull(configuration, "configuration");
      initialEra = requireInitialEra(initialEra);
      rawProtocol = Objects.requireNonNull(rawProtocol, "rawProtocol").clone();
      requireShelleyProtocol(rawProtocol);
      liveUtxo = immutableLiveUtxo(liveUtxo);
      Objects.requireNonNull(preConway, "preConway");
      fundAddresses = copyFundAddresses(fundAddresses, liveUtxo);
    }

    /** A seed whose genesis UTxO carries no stake: no Shelley initial funds. */
    Seeded(
        LedgerState ledger,
        LedgerAccountingProvider.Configuration configuration,
        String initialEra,
        byte[] rawProtocol,
        Map<InputRef, Long> liveUtxo,
        LedgerAccountingPreConwayState preConway) {
      this(ledger, configuration, initialEra, rawProtocol, liveUtxo, preConway, Map.of());
    }

    @Override
    public byte[] rawProtocol() {
      return rawProtocol.clone();
    }
  }

  static ShelleyParams parseShelley(String json) {
    Map<String, Object> genesis = asObject(JsonParser.parse(json), "shelley-genesis");
    Map<String, Object> protocol = obj(genesis, "protocolParams");
    // A genesis whose protocol version is Babbage's (7) or later starts in an era without d: from
    // Babbage the parameter is gone and reads as minBound, 0 (cardano-ledger a8202cd7f3
    // eras/babbage/impl/src/Cardano/Ledger/Babbage/PParams.hs:199, Conway/PParams.hs:857), whatever
    // the Shelley document says. The reward update of its first epochs must not see the genesis d.
    Ratio d =
        longField(obj(protocol, "protocolVersion"), "major") >= 7
            ? Ratio.ZERO
            : decentralisation(protocol);
    RewardParams rewardParams =
        new RewardParams(
            expansionShare(protocol, "rho"),
            expansionShare(protocol, "tau"),
            pledgeInfluence(protocol),
            longField(protocol, "nOpt"),
            d);
    return new ShelleyParams(
        longField(genesis, "maxLovelaceSupply"),
        longField(genesis, "epochLength"),
        slotCoeffInverse(ratioField(genesis, "activeSlotsCoeff")),
        rewardParams);
  }

  static ProtocolParams parseShelleyProtocolParams(String json) {
    Map<String, Object> genesis = asObject(JsonParser.parse(json), "shelley-genesis");
    Map<String, Object> protocol = obj(genesis, "protocolParams");
    // NDC-4 POOL: carries minPoolCost, which the 5-arg compat constructor leaves unset, so a state
    // built from this parse arms StakePoolCostTooLowPOOL. Today only tests call this directly; the
    // production route (assembleShelleyPParamsArray -> era translation -> protocolParamsFromArray)
    // already carries it. A production caller of this parse inherits the stricter genesis
    // requirement (minPoolCost must be present).
    return new ProtocolParams(
            longField(protocol, "minFeeA"),
            longField(protocol, "minFeeB"),
            longField(protocol, "keyDeposit"),
            longField(protocol, "poolDeposit"),
            longField(protocol, "maxTxSize"))
        .withMinPoolCost(longField(protocol, "minPoolCost"));
  }

  static byte[] assembleShelleyPParamsArray(String shelleyJson) {
    Map<String, Object> genesis = asObject(JsonParser.parse(shelleyJson), "shelley-genesis");
    Map<String, Object> protocol = obj(genesis, "protocolParams");
    Map<String, Object> version = obj(protocol, "protocolVersion");
    CborWriter writer = new CborWriter(128).writeArrayHeader(18);
    writer.writeUInt(longField(protocol, "minFeeA"));
    writer.writeUInt(longField(protocol, "minFeeB"));
    writer.writeUInt(longField(protocol, "maxBlockBodySize"));
    writer.writeUInt(longField(protocol, "maxTxSize"));
    writer.writeUInt(longField(protocol, "maxBlockHeaderSize"));
    writer.writeUInt(longField(protocol, "keyDeposit"));
    writer.writeUInt(longField(protocol, "poolDeposit"));
    writer.writeUInt(longField(protocol, "eMax"));
    writer.writeUInt(longField(protocol, "nOpt"));
    writeRational(writer, pledgeInfluence(protocol));
    writeRational(writer, expansionShare(protocol, "rho"));
    writeRational(writer, expansionShare(protocol, "tau"));
    writeRational(writer, decentralisation(protocol));
    writer.writeArrayHeader(1).writeUInt(0);
    writer.writeUInt(longField(version, "major"));
    writer.writeUInt(longField(version, "minor"));
    writer.writeUInt(longField(protocol, "minUTxOValue"));
    writer.writeUInt(longField(protocol, "minPoolCost"));
    return writer.toByteArray();
  }

  /**
   * The Shelley UPEC configuration. A non-positive {@code updateQuorum} fails closed here, as it
   * does in the checkpoint decoder: the tally it guards would be met by any single proposal.
   *
   * <p>The genesis delegations are the {@code genDelegs} block: {@code sgGenDelegs :: Map (KeyHash
   * GenesisRole) GenDelegPair} ({@code eras/shelley/impl/src/Cardano/Ledger/Shelley/Genesis.hs:320,
   * :510} at {@code a8202cd7f3}; {@code :224, :407} at {@code cardano-ledger-conway-1.22.1.0}),
   * each pair an object of {@code "delegate"} and {@code "vrf"} ({@code
   * libs/cardano-ledger-core/src/Cardano/Ledger/Hashes.hs:261-266}; {@code :294-299}), which the
   * first Shelley state takes as {@code dsGenDelegs} ({@code
   * Shelley/API/ByronTranslation.hs:134-135, :179}, both). A key or a hash that is not hexadecimal
   * of its size is refused. Upstream the block is required; a genesis without it is read here as
   * one with no genesis key, under which no update is ever collected.
   */
  static PreConwayConfig parsePreConwayConfig(String shelleyJson) {
    Map<String, Object> genesis = asObject(JsonParser.parse(shelleyJson), "shelley-genesis");
    long securityParam = longField(genesis, "securityParam");
    Ratio activeSlotCoeff = ratioField(genesis, "activeSlotsCoeff");
    long updateQuorum = longField(genesis, "updateQuorum");
    if (updateQuorum <= 0L) {
      throw new IllegalArgumentException(
          "shelley-genesis: updateQuorum must be positive: " + updateQuorum);
    }
    return new PreConwayConfig(
        securityParam, activeSlotCoeff, updateQuorum, genesisDelegations(genesis));
  }

  /** The {@code genDelegs} of a Shelley genesis: see {@link #parsePreConwayConfig}. */
  private static GenesisDelegations genesisDelegations(Map<String, Object> genesis) {
    Object block = genesis.get("genDelegs");
    if (block == null) {
      return GenesisDelegations.NONE;
    }
    Map<String, GenesisDelegations.Delegate> delegates = new LinkedHashMap<>();
    try {
      asObject(block, "shelley-genesis field 'genDelegs'")
          .forEach(
              (genesisKey, value) -> {
                Map<String, Object> pair =
                    asObject(value, "shelley-genesis genDelegs['" + genesisKey + "']");
                delegates.put(
                    genesisKey,
                    new GenesisDelegations.Delegate(
                        hashText(pair, "delegate"), hashText(pair, "vrf")));
              });
      return GenesisDelegations.of(delegates);
    } catch (IllegalArgumentException malformed) {
      throw new IllegalArgumentException(
          "shelley-genesis: malformed genDelegs: " + malformed.getMessage(), malformed);
    }
  }

  private static String hashText(Map<String, Object> pair, String key) {
    if (require(pair, key) instanceof String text) {
      return text;
    }
    throw new IllegalArgumentException("genesis: expected a string for '" + key + "'");
  }

  static HardForkPParams.AlonzoGenesisParams alonzoGenesisParams(String alonzoJson) {
    Map<String, Object> genesis = asObject(JsonParser.parse(alonzoJson), "alonzo-genesis");
    Map<String, Object> prices = obj(genesis, "executionPrices");
    Map<String, Object> transactionUnits = obj(genesis, "maxTxExUnits");
    Map<String, Object> blockUnits = obj(genesis, "maxBlockExUnits");
    return new HardForkPParams.AlonzoGenesisParams(
        longField(genesis, "lovelacePerUTxOWord"),
        alonzoGenesisCostModels(genesis),
        ratioObject(obj(prices, "prMem")),
        ratioObject(obj(prices, "prSteps")),
        word64Field(transactionUnits, "exUnitsMem"),
        word64Field(transactionUnits, "exUnitsSteps"),
        word64Field(blockUnits, "exUnitsMem"),
        word64Field(blockUnits, "exUnitsSteps"),
        longField(genesis, "maxValueSize"),
        longField(genesis, "collateralPercentage"),
        longField(genesis, "maxCollateralInputs"));
  }

  /**
   * The Alonzo genesis cost-model seed. This network-era genesis format deploys PlutusV1; named
   * objects are flattened in the shared canonical ParamName order, while a flat vector is already
   * in wire order. The result is the same CBOR cost_models map consumed by the ledger array.
   */
  private static byte[] alonzoGenesisCostModels(Map<String, Object> genesis) {
    Object rawModels = genesis.get("costModels");
    if (rawModels == null) {
      return HardForkPParams.emptyCostModels();
    }
    Map<String, Object> models = asObject(rawModels, "alonzo-genesis field 'costModels'");
    for (String language : models.keySet()) {
      if (!language.equals("PlutusV1")) {
        throw new IllegalArgumentException(
            "alonzo-genesis: unsupported cost-model language '" + language + "'");
      }
    }
    Object rawV1 = models.get("PlutusV1");
    if (rawV1 == null) {
      return new CostModels(Map.of()).encodeCbor();
    }
    long[] vector = flattenAlonzoV1(rawV1);
    return new CostModels(Map.of(CostModels.PLUTUS_V1, vector)).encodeCbor();
  }

  /**
   * Parameters in a PlutusV1 genesis model: {@code costModelInitParamCount PlutusV1} at
   * cardano-ledger {@code a8202cd7f3} (Conway CDDL {@code 0 : [ 166* int ]}). Upstream reads the
   * genesis model strictly ({@code parseCostModels False [PlutusV1]}), so both the flat-vector
   * and the named-object form must carry exactly this many — unlike an enacted flat list, which
   * may activate only a prefix.
   */
  private static final int PLUTUS_V1_GENESIS_PARAM_COUNT = 166;

  private static long[] flattenAlonzoV1(Object raw) {
    List<String> order = CostModelParamOrder.names(PlutusLanguage.PLUTUS_V1);
    if (raw instanceof List<?> list) {
      requirePlutusV1ParamCount(list.size());
      long[] values = new long[list.size()];
      for (int i = 0; i < values.length; i++) {
        values[i] = exactGenesisInteger(list.get(i), "costModels.PlutusV1[" + i + "]");
      }
      return values;
    }
    Map<String, Object> named = asObject(raw, "alonzo-genesis costModels.PlutusV1");
    requirePlutusV1ParamCount(named.size());
    long[] values = new long[named.size()];
    int next = 0;
    for (String canonical : order) {
      String lookup = canonical;
      if (canonical.startsWith("blake2b_256-")) {
        lookup = "blake2b-" + canonical.substring("blake2b_256-".length());
      } else if (canonical.startsWith("verifyEd25519Signature-")) {
        lookup = "verifySignature-" + canonical.substring("verifyEd25519Signature-".length());
      }
      Object value = named.get(lookup);
      if (value != null) {
        if (next == values.length) {
          throw new IllegalArgumentException(
              "alonzo-genesis costModels.PlutusV1 has extra entries");
        }
        values[next++] = exactGenesisInteger(value, "costModels.PlutusV1." + lookup);
      }
    }
    if (next != values.length) {
      throw new IllegalArgumentException(
          "alonzo-genesis costModels.PlutusV1 has "
              + (values.length - next)
              + " unknown or duplicate parameter name(s)");
    }
    return values;
  }

  private static void requirePlutusV1ParamCount(int supplied) {
    if (supplied != PLUTUS_V1_GENESIS_PARAM_COUNT) {
      throw new IllegalArgumentException(
          "alonzo-genesis costModels.PlutusV1 has "
              + supplied
              + " parameters, expected "
              + PLUTUS_V1_GENESIS_PARAM_COUNT);
    }
  }

  private static long exactGenesisInteger(Object value, String what) {
    if (!(value instanceof Number number)) {
      throw new IllegalArgumentException("alonzo-genesis: expected integer for " + what);
    }
    try {
      if (number instanceof BigDecimal decimal) {
        return decimal.toBigIntegerExact().longValueExact();
      }
      if (number instanceof Long integer) {
        return integer;
      }
      throw new ArithmeticException("unexpected JSON number type " + number.getClass().getName());
    } catch (ArithmeticException outOfRange) {
      throw new IllegalArgumentException(
          "alonzo-genesis: integer out of range for " + what, outOfRange);
    }
  }

  static HardForkPParams.ConwayGenesisParams conwayGenesisParams(String conwayJson) {
    Map<String, Object> genesis = asObject(JsonParser.parse(conwayJson), "conway-genesis");
    return new HardForkPParams.ConwayGenesisParams(
        thresholdList(genesis, "poolVotingThresholds", POOL_VOTING_ORDER),
        thresholdList(genesis, "dRepVotingThresholds", DREP_VOTING_ORDER),
        longField(genesis, "committeeMinSize"),
        longField(genesis, "committeeMaxTermLength"),
        longField(genesis, "govActionLifetime"),
        longField(genesis, "govActionDeposit"),
        longField(genesis, "dRepDeposit"),
        longField(genesis, "dRepActivity"));
  }

  /**
   * Parse the constitutional committee that becomes live at the Conway hard-fork boundary.
   *
   * <p>The credential text format is the canonical cardano-ledger JSON form ({@code keyHash-} or
   * {@code scriptHash-} followed by a 28-byte hexadecimal hash). Missing, malformed, duplicated, or
   * out-of-range values fail closed. The threshold accepts both cardano-ledger's rational object
   * and node tooling's bare JSON number, which is converted from its decimal spelling without a
   * floating-point approximation. An explicitly empty member map remains a valid committee.
   */
  static ConwayGovernance conwayGovernance(String conwayJson) {
    Map<String, Object> genesis = asObject(JsonParser.parse(conwayJson), "conway-genesis");
    Map<String, Object> committee = obj(genesis, "committee");
    Map<String, Object> encodedMembers = obj(committee, "members");
    Map<Credential, Long> members = new LinkedHashMap<>();
    encodedMembers.forEach(
        (encoded, value) -> {
          Credential credential = parseCommitteeCredential(encoded);
          long termEpoch = exactNonNegativeInteger(value, "committee member term for " + encoded);
          if (members.putIfAbsent(credential, termEpoch) != null) {
            throw new IllegalArgumentException(
                "conway-genesis: duplicate committee credential " + encoded);
          }
        });

    Ratio threshold = committeeThreshold(require(committee, "threshold"));
    if (threshold.numerator().signum() < 0 || threshold.compareTo(Ratio.ONE) > 0) {
      throw new IllegalArgumentException(
          "conway-genesis: committee threshold must be within [0,1]");
    }
    return new ConwayGovernance(members, threshold);
  }

  static long parseByronTotalLovelace(String json) {
    Map<String, Object> genesis = asObject(JsonParser.parse(json), "byron-genesis");
    return sumBalances(genesis.get("nonAvvmBalances")) + sumBalances(genesis.get("avvmDistr"));
  }

  /** The exact Byron network magic declared by {@code protocolConsts.protocolMagic}. */
  static long parseByronProtocolMagic(String json) {
    Map<String, Object> genesis = asObject(JsonParser.parse(json), "byron-genesis");
    long magic = longField(obj(genesis, "protocolConsts"), "protocolMagic");
    if (magic < 0L) {
      throw new IllegalArgumentException(
          "byron-genesis: protocolMagic must be non-negative: " + magic);
    }
    return magic;
  }

  /**
   * The {@code NetworkMagic} of the genesis redeem addresses, {@code makeNetworkMagic
   * (configProtocolMagic config)} ({@code
   * eras/byron/ledger/impl/src/Cardano/Chain/UTxO/GenesisUTxO.hs:27-28}; {@code
   * Chain/Common/NetworkMagic.hs:80-83}; {@code Chain/Genesis/Config.hs:106-110}, at {@code
   * a8202cd7f3} and at {@code cardano-ledger-conway-1.22.1.0}): {@code NetworkMainOrStage} (empty)
   * under {@code RequiresNoMagic}, {@code NetworkTestnet protocolMagic} under {@code
   * RequiresMagic}.
   */
  static OptionalLong networkMagic(
      LedgerAccountingProvider.RequiresNetworkMagic requiresNetworkMagic, long protocolMagic) {
    return switch (requiresNetworkMagic) {
      case REQUIRES_NO_MAGIC -> OptionalLong.empty();
      case REQUIRES_MAGIC -> OptionalLong.of(protocolMagic);
    };
  }

  /**
   * Derive the exact live Byron genesis UTxO from both funding maps, omitting zero-valued
   * placeholders, on a network whose node configuration does not require the network magic.
   */
  static Map<InputRef, Long> parseByronGenesisUtxo(String json) {
    return parseByronGenesisUtxo(json, OptionalLong.empty());
  }

  /**
   * Derive the exact live Byron genesis UTxO from both funding maps, omitting zero-valued
   * placeholders. {@code networkMagic} is the {@code NetworkMagic} of the AVVM redeem addresses:
   * empty for {@code NetworkMainOrStage}, the protocol magic for {@code NetworkTestnet} ({@link
   * #networkMagic}).
   */
  static Map<InputRef, Long> parseByronGenesisUtxo(String json, OptionalLong networkMagic) {
    return parseByronGenesisUtxo(json, networkMagic, false);
  }

  /**
   * As {@link #parseByronGenesisUtxo(String, OptionalLong)}; with {@code keepZeroOutputs} a balance
   * of zero lovelace is an output too, as it is in the Byron-era genesis UTxO upstream
   * ({@code fromBalances} inserts every balance; X17 (d)). Past the Byron→Shelley boundary the
   * reference drops them ({@code translateUTxOByronToShelley}), so {@link #seed} removes
   * them (E4 pins no Byron zeros ever).
   */
  static Map<InputRef, Long> parseByronGenesisUtxo(
      String json, OptionalLong networkMagic, boolean keepZeroOutputs) {
    Objects.requireNonNull(networkMagic, "networkMagic");
    Map<String, Object> genesis = asObject(JsonParser.parse(json), "byron-genesis");
    Map<InputRef, Long> liveUtxo = new LinkedHashMap<>();
    for (Map.Entry<String, Object> balance :
        optionalObject(genesis, "nonAvvmBalances").entrySet()) {
      long coin = fundedCoin(balance.getValue(), "nonAvvmBalances", balance.getKey());
      if (coin == 0L && !keepZeroOutputs) {
        continue;
      }
      addGenesisEntry(liveUtxo, decodeByronAddress(balance.getKey()), coin);
    }
    for (Map.Entry<String, Object> balance : optionalObject(genesis, "avvmDistr").entrySet()) {
      long coin = fundedCoin(balance.getValue(), "avvmDistr", balance.getKey());
      if (coin == 0L && !keepZeroOutputs) {
        continue;
      }
      byte[] redeemPublicKey;
      try {
        redeemPublicKey = Base64.getUrlDecoder().decode(balance.getKey());
      } catch (IllegalArgumentException malformed) {
        throw new IllegalArgumentException(
            "byron-genesis: invalid avvmDistr redeem public key: " + balance.getKey(), malformed);
      }
      addGenesisEntry(liveUtxo, deriveByronAvvmAddress(redeemPublicKey, networkMagic), coin);
    }
    return immutableLiveUtxo(liveUtxo);
  }

  /**
   * The inputs of the Byron genesis outputs whose address is a redeem (AVVM) address, {@code
   * isBootstrapRedeemer} (cardano-ledger {@code a8202cd7f3} {@code
   * libs/cardano-ledger-core/src/Cardano/Ledger/Address.hs}): the start of the redeem stash the
   * Byron-to-Shelley translation takes ({@link LedgerAccountingPreConwayState}). Zero-valued
   * entries are included as {@link #parseByronGenesisUtxo(String, OptionalLong, boolean)} includes
   * them with {@code keepZeroOutputs}; the caller intersects with the UTxO it keeps.
   */
  static java.util.Set<com.zw3rk.bean.ledger.conway.Transaction.Input> byronGenesisRedeemInputs(
      String json, OptionalLong networkMagic) {
    Map<String, Object> genesis = asObject(JsonParser.parse(json), "byron-genesis");
    java.util.Set<com.zw3rk.bean.ledger.conway.Transaction.Input> redeem =
        new java.util.HashSet<>();
    List<byte[]> addresses = new ArrayList<>();
    for (String key : optionalObject(genesis, "nonAvvmBalances").keySet()) {
      addresses.add(decodeByronAddress(key));
    }
    for (String key : optionalObject(genesis, "avvmDistr").keySet()) {
      addresses.add(deriveByronAvvmAddress(Base64.getUrlDecoder().decode(key), networkMagic));
    }
    for (byte[] address : addresses) {
      if (isRedeemAddress(address)) {
        redeem.add(
            new com.zw3rk.bean.ledger.conway.Transaction.Input(Blake2b.hash256(address), 0L));
      }
    }
    return java.util.Set.copyOf(redeem);
  }

  /** The genesis redeem outputs the fold keeps in its UTxO: the start of the redeem stash. */
  private static java.util.Set<com.zw3rk.bean.ledger.conway.Transaction.Input> redeemStashOf(
      String byronJson,
      LedgerAccountingProvider.RequiresNetworkMagic requiresNetworkMagic,
      long protocolMagic,
      Map<InputRef, Long> liveUtxo) {
    java.util.Set<com.zw3rk.bean.ledger.conway.Transaction.Input> kept = new java.util.HashSet<>();
    for (com.zw3rk.bean.ledger.conway.Transaction.Input input :
        byronGenesisRedeemInputs(byronJson, networkMagic(requiresNetworkMagic, protocolMagic))) {
      if (liveUtxo.containsKey(new InputRef(input.txId(), input.index()))) {
        kept.add(input);
      }
    }
    return java.util.Set.copyOf(kept);
  }

  /** Whether {@code address} is a CRC-valid Byron address of type {@code ATRedeem} (2). */
  static boolean isRedeemAddress(byte[] address) {
    return Addresses.decodePaymentAddress(address)
            instanceof Addresses.PaymentAddress.Bootstrap bootstrap
        && bootstrap.addressType() == 2;
  }

  /**
   * The initial funds of a Shelley genesis, as the outputs they are: each one keyed by the pseudo
   * input that spends it, {@code initialFundsPseudoTxIn addr = TxIn (hash of serialiseAddr addr)
   * minBound} ({@code eras/shelley/impl/src/Cardano/Ledger/Shelley/Genesis.hs:660-671} at {@code
   * a8202cd7f3}; {@code :550-561} at {@code cardano-ledger-conway-1.22.1.0}). {@code
   * registerInitialFunds} adds these outputs to the UTxO and takes their sum out of the reserves
   * ({@code Shelley/Transition.hs:645-696}, the reserves at {@code :685}; {@code :482-523}, {@code
   * :512} at the release), so {@link #seed(String, String, String, String, String,
   * LedgerAccountingProvider.Configuration, LedgerAccountingPreConwayState.EpochSchedule)} does the
   * same with what this returns.
   *
   * <p><b>Which block.</b> The funds are the top-level {@code initialFunds} block, or {@code
   * extraConfig.initialFunds} when that names data and the top-level block is empty. This is {@code
   * resolveInjectionSource} ({@code Transition.hs:496-516} at {@code a8202cd7f3}, called at {@code
   * :655}) over the JSON reader of {@code InjectionData} ({@code Genesis.hs:833-846}): no {@code
   * extraConfig}, or one whose {@code initialFunds} has neither {@code "data"} nor {@code "file"},
   * leaves the top-level block the source; {@code "data"} over an empty top-level block is the
   * source; both populated is an error there, and here the top-level block, which the release reads
   * (see {@link #initialFundsSource}). {@code cardano-ledger-conway-1.22.1.0} has no {@code
   * extraConfig} and reads the top-level block only ({@code Genesis.hs:391-409}, {@code
   * Transition.hs:275-279, :502}); the owner ruled on 2026-10-13 that the seed reads what either
   * revision reads. node-app reads the same two layouts by the same resolution ({@code
   * ShelleyGenesisInjection}); the two readers must stay in step.
   *
   * <p><b>Refused.</b> An injection from a {@code "file"} over an empty top-level block when no
   * genesis directory is given (X17 b: with one, the file is read and checked against its hash;
   * skipping it would leave the funds in the reserves). A key that is not the hexadecimal of an
   * address the strict decoder reads ({@code parseAddr}, {@code
   * libs/cardano-ledger-core/src/Cardano/Ledger/Address.hs:256-261, :589-602}; {@link
   * Addresses#outputAddressViolation} at the Conway rules is that decoder). A coin that is not a
   * whole, non-negative number. Any fund at all when the network id is {@code Mainnet} ({@code
   * Transition.hs:647-648}; {@code :279, :316-318} at the release).
   *
   * <p><b>Not modelled.</b> The pseudo input hashes the address as the genesis spells it. That is
   * {@code serialiseAddr} of the decoded address for every address written the way the ledger
   * writes it; a pointer address or a Byron address in another spelling of the same value would
   * hash differently upstream. A fund of zero lovelace is an output upstream and is kept here
   * unless the zero-output switch is turned off (WB-27; X17 d): it holds nothing
   * and takes nothing from the reserves. One address spelled twice is one output (the later pair)
   * and both coins leave the reserves (X17 e). The stake of these outputs and the genesis staking
   * blocks are seeded by {@link LedgerAccountingGenesisStaking} (X17 c).
   */
  static Map<InputRef, Long> parseShelleyInitialFunds(String shelleyJson) {
    return parseShelleyInitialFunds(shelleyJson, null, false).outputs();
  }

  /**
   * The Shelley initial funds as {@link #parseShelleyInitialFunds(String)} reads them, with what
   * {@code registerInitialFunds} takes out of the reserves, and the two inputs that choice depends
   * on.
   *
   * <p>X17 (e): one address spelled in two hex cases is two keys of the JSON object and one {@code
   * Addr}. Upstream folds the pairs in key order, {@code Map.insert}s each output by its pseudo
   * input, so the later pair replaces the earlier, and adds every coin to the total taken from the
   * reserves ({@code Transition.hs:645-696}, {@code addInitialFund}). Keys are ordered as aeson's
   * {@code KeyMap} orders them, by text; for hexadecimal that puts an upper-case spelling before
   * the lower-case one. A pair read from a file is folded in file order.
   *
   * <p>X17 (b): {@code genesisDirectory} is the directory a {@code "file"} injection is read from
   * ({@code InjectionFromFile}, {@code Genesis.hs:796-801, :833-846, :874-892}); with none, a file
   * source is refused as before.
   *
   * <p>X17 (d): upstream keeps a fund of zero lovelace as an output. {@code keepZeroOutputs} keeps
   * it; otherwise the output is dropped and counted in {@link InitialFunds#zeroOutputsDropped()}.
   */
  static InitialFunds parseShelleyInitialFunds(
      String shelleyJson, Path genesisDirectory, boolean keepZeroOutputs) {
    Map<String, Object> genesis = asObject(JsonParser.parse(shelleyJson), "shelley-genesis");
    Map<String, Object> funds = initialFundsSource(genesis, genesisDirectory);
    if (!funds.isEmpty() && "Mainnet".equals(genesis.get("networkId"))) {
      throw new IllegalArgumentException(
          "shelley-genesis: initial funds cannot be registered on Mainnet");
    }
    Map<InputRef, Long> outputs = new LinkedHashMap<>();
    Map<InputRef, byte[]> addresses = new LinkedHashMap<>();
    long total = 0L;
    for (Map.Entry<String, Object> fund : funds.entrySet()) {
      byte[] address = initialFundAddress(fund.getKey());
      long coin = initialFundCoin(fund.getValue(), fund.getKey());
      total = Math.addExact(total, coin);
      InputRef input = new InputRef(Blake2b.hash256(address), 0L);
      outputs.put(input, coin);
      addresses.put(input, address);
    }
    int dropped = 0;
    if (!keepZeroOutputs) {
      for (var it = outputs.entrySet().iterator(); it.hasNext(); ) {
        Map.Entry<InputRef, Long> output = it.next();
        if (output.getValue() == 0L) {
          addresses.remove(output.getKey());
          it.remove();
          dropped++;
        }
      }
    }
    return new InitialFunds(outputs, addresses, total, dropped);
  }

  /**
   * What reading the initial funds gives: the outputs by pseudo input, the address of each, the sum
   * of every coin read (what leaves the reserves, a repeated address counted each time), and the
   * zero-coin outputs left out.
   */
  record InitialFunds(
      Map<InputRef, Long> outputs,
      Map<InputRef, byte[]> addresses,
      long totalCoins,
      int zeroOutputsDropped) {}

  /**
   * The block the initial funds are read from: see {@link #parseShelleyInitialFunds}.
   *
   * <p>X17: a populated top-level block is the source whatever {@code extraConfig.initialFunds}
   * holds. {@code a8202cd7f3} refuses such a genesis when the injection names data or a file
   * ({@code InjectionConflictingSources}, {@code Transition.hs:496-516}), and {@code
   * cardano-ledger-conway-1.22.1.0} never reads {@code extraConfig} and registers the top-level
   * block ({@code Genesis.hs:391-409}; {@code Transition.hs:275-279, :482-523}); the owner ruled
   * that bean accepts what either revision accepts, so it takes what the release registers.
   */
  private static Map<String, Object> initialFundsSource(
      Map<String, Object> genesis, Path genesisDirectory) {
    Object topLevel = genesis.get("initialFunds");
    Map<String, Object> legacy =
        topLevel == null ? Map.of() : asObject(topLevel, "shelley-genesis field 'initialFunds'");
    Object extraConfig = genesis.get("extraConfig");
    if (extraConfig == null || !legacy.isEmpty()) {
      return byKey(legacy);
    }
    Object injection =
        asObject(extraConfig, "shelley-genesis field 'extraConfig'").get("initialFunds");
    if (injection == null) {
      return byKey(legacy);
    }
    Map<String, Object> source =
        asObject(injection, "shelley-genesis field 'extraConfig.initialFunds'");
    Object file = source.get("file");
    Object data = source.get("data");
    if (file == null && data == null) {
      return byKey(legacy);
    }
    if (file != null && data != null) {
      throw new IllegalArgumentException(
          "shelley-genesis: extraConfig.initialFunds cannot specify both \"file\" and \"data\"");
    }
    if (file != null) {
      return injectedFundsFile(source, file, genesisDirectory);
    }
    return byKey(asObject(data, "shelley-genesis field 'extraConfig.initialFunds.data'"));
  }

  /** The pairs of a JSON object in the order aeson's {@code KeyMap} folds them: by key text. */
  private static Map<String, Object> byKey(Map<String, Object> block) {
    return new java.util.TreeMap<>(block);
  }

  /**
   * X17 (b): the funds of an {@code InjectionFromFile} ({@code {"file": [segment, ...], "hash":
   * "..."}}, {@code Genesis.hs:833-846}). The file is a JSON object of {@code address: coin}, read
   * beside the genesis and checked against its Blake2b-256 hash ({@code foldInjectionData}, {@code
   * Genesis.hs:885-892}; a mismatch is {@code InjectionHashMismatch}). A path that leaves the
   * genesis directory is refused, which upstream's mount point does not do; no real genesis names
   * one.
   */
  private static Map<String, Object> injectedFundsFile(
      Map<String, Object> source, Object file, Path genesisDirectory) {
    if (genesisDirectory == null) {
      throw new IllegalArgumentException(
          "shelley-genesis: extraConfig.initialFunds names a file, which needs the genesis"
              + " directory (GenesisInputs.genesisDirectory); or put the funds under \"data\"");
    }
    if (!(file instanceof List<?> segments) || segments.isEmpty()) {
      throw new IllegalArgumentException(
          "shelley-genesis: extraConfig.initialFunds.file must be a list of path segments");
    }
    Path path = genesisDirectory;
    for (Object segment : segments) {
      if (!(segment instanceof String name)
          || name.isEmpty()
          || name.equals("..")
          || name.equals(".")
          || name.indexOf('/') >= 0
          || name.indexOf('\\') >= 0) {
        throw new IllegalArgumentException(
            "shelley-genesis: extraConfig.initialFunds.file has an unusable path segment: "
                + segment);
      }
      path = path.resolve(name);
    }
    if (!(source.get("hash") instanceof String hashText)) {
      throw new IllegalArgumentException(
          "shelley-genesis: extraConfig.initialFunds.file needs a \"hash\"");
    }
    byte[] expected;
    try {
      expected = HEX.parseHex(hashText);
    } catch (IllegalArgumentException notHex) {
      throw new IllegalArgumentException(
          "shelley-genesis: extraConfig.initialFunds.hash is not hexadecimal: " + hashText, notHex);
    }
    if (expected.length != 32) {
      throw new IllegalArgumentException(
          "shelley-genesis: extraConfig.initialFunds.hash is not 32 bytes: " + hashText);
    }
    byte[] content;
    try {
      content = Files.readAllBytes(path);
    } catch (IOException unreadable) {
      throw new IllegalArgumentException(
          "shelley-genesis: cannot read the initial funds file " + path, unreadable);
    }
    if (!Arrays.equals(expected, Blake2b.hash256(content))) {
      throw new IllegalArgumentException(
          "shelley-genesis: hash mismatch for the initial funds file " + path);
    }
    return asObject(
        JsonParser.parse(new String(content, StandardCharsets.UTF_8)),
        "initial funds file " + path);
  }

  /**
   * The decoder version whose address rules are the strict {@code decodeAddr}: the whole address
   * consumed and a bounded pointer (Conway, {@link Addresses#outputAddressViolation}).
   */
  private static final int STRICT_ADDRESS_MAJOR = 9;

  private static byte[] initialFundAddress(String hex) {
    byte[] address;
    try {
      address = HEX.parseHex(hex);
    } catch (IllegalArgumentException notHex) {
      throw new IllegalArgumentException(
          "shelley-genesis: initialFunds key is not a hexadecimal address: " + hex, notHex);
    }
    String violation = Addresses.outputAddressViolation(address, STRICT_ADDRESS_MAJOR);
    if (violation != null) {
      throw new IllegalArgumentException(
          "shelley-genesis: initialFunds key " + hex + " is not an address: " + violation);
    }
    return address;
  }

  private static long initialFundCoin(Object value, String address) {
    long coin;
    if (value instanceof Long whole) {
      coin = whole;
    } else if (value instanceof BigDecimal decimal) {
      try {
        coin = decimal.longValueExact();
      } catch (ArithmeticException inexact) {
        throw new IllegalArgumentException(
            "shelley-genesis: initialFunds['" + address + "'] is not a whole coin", inexact);
      }
    } else {
      throw new IllegalArgumentException(
          "shelley-genesis: initialFunds['" + address + "'] is not a coin");
    }
    if (coin < 0L) {
      throw new IllegalArgumentException(
          "shelley-genesis: initialFunds['" + address + "'] is a negative coin");
    }
    return coin;
  }

  /** The Byron genesis outputs and the Shelley initial funds as one genesis UTxO. */
  private static Map<InputRef, Long> withShelleyInitialFunds(
      Map<InputRef, Long> byronUtxo, Map<InputRef, Long> initialFunds) {
    Map<InputRef, Long> genesisUtxo = new LinkedHashMap<>(byronUtxo);
    initialFunds.forEach(
        (input, coin) -> {
          // mergeUtxoNoOverlap: "initial fund part of UTxO" (Transition.hs:680, :700-711).
          if (genesisUtxo.putIfAbsent(input, coin) != null) {
            throw new IllegalArgumentException(
                "shelley-genesis: an initial fund is already an output of the genesis UTxO");
          }
        });
    return immutableLiveUtxo(genesisUtxo);
  }

  /**
   * Seed the pots: nothing in the treasury or the fee pot, and in the reserves what the maximum
   * supply leaves once every output of the genesis UTxO is counted.
   */
  static SeedResult seed(LedgerState ledger, ShelleyParams shelley, long genesisUtxoLovelace) {
    long reserves = shelley.maxLovelaceSupply() - genesisUtxoLovelace;
    ledger.seedPots(new Pots(0L, reserves, 0L));
    StakeSnapshot empty = new StakeSnapshot(Map.of(), Map.of());
    ledger.seedSnapshots(empty, empty, empty, 0L);
    ledger.seedRewardParams(shelley.rewardParams());
    return new SeedResult(reserves, false);
  }

  /**
   * Parse all genesis inputs and create a complete accounting seed without callbacks or defaults.
   *
   * <p>The caller-supplied provider configuration must match the reward-driving Shelley genesis
   * scalars exactly. Every genesis document is parsed before mutable state escapes, so malformed or
   * inconsistent input fails closed.
   *
   * <p>The genesis UTxO is the Byron genesis outputs and, on a network without a Byron prefix
   * ({@code transitionEpoch} 0), the Shelley initial funds ({@link #parseShelleyInitialFunds}); the
   * reserves are the maximum supply less all of it. The Shelley funds are registered only in a
   * first ledger state that is already Shelley-based: ouroboros-consensus applies {@code
   * injectIntoTestState} to the Shelley-based eras of the initial state and leaves a Byron one as
   * it is ({@code
   * ouroboros-consensus-cardano/src/ouroboros-consensus-cardano/Ouroboros/Consensus/Cardano/Node.hs:961-1017}
   * at {@code 0ce94ef21}), and the later translation from Byron counts the Byron outputs only
   * ({@code eras/shelley/impl/src/Cardano/Ledger/Shelley/API/ByronTranslation.hs:137-139, :156-164}
   * at {@code a8202cd7f3} and at {@code cardano-ledger-conway-1.22.1.0}). So a network with a Byron
   * prefix keeps its Shelley funds in the reserves, and its genesis is not read for them.
   */
  static Seeded seed(
      String initialEra,
      String byronJson,
      String shelleyJson,
      String alonzoJson,
      String conwayJson,
      LedgerAccountingProvider.Configuration configuration,
      LedgerAccountingPreConwayState.EpochSchedule epochSchedule) {
    return seed(
        initialEra,
        byronJson,
        shelleyJson,
        alonzoJson,
        conwayJson,
        LedgerAccountingProvider.RequiresNetworkMagic.REQUIRES_NO_MAGIC,
        configuration,
        epochSchedule);
  }

  /**
   * {@link #seed(String, String, String, String, String, LedgerAccountingProvider.Configuration,
   * LedgerAccountingPreConwayState.EpochSchedule)} under the node configuration's {@code
   * RequiresNetworkMagic}, which decides the AVVM redeem addresses of the Byron genesis UTxO (T19,
   * {@link #parseByronGenesisUtxo(String, OptionalLong)}).
   */
  static Seeded seed(
      String initialEra,
      String byronJson,
      String shelleyJson,
      String alonzoJson,
      String conwayJson,
      LedgerAccountingProvider.RequiresNetworkMagic requiresNetworkMagic,
      LedgerAccountingProvider.Configuration configuration,
      LedgerAccountingPreConwayState.EpochSchedule epochSchedule) {
    return seed(
        initialEra,
        byronJson,
        shelleyJson,
        alonzoJson,
        conwayJson,
        requiresNetworkMagic,
        configuration,
        epochSchedule,
        null,
        keepZeroOutputsByDefault());
  }

  /** System property: seed a zero-lovelace genesis output as an output, as upstream does. */
  static final String KEEP_ZERO_OUTPUTS_PROPERTY = "cardano.bean.genesis.seed.zeroOutputs";

  /**
   * X17 (d), count-first: whether a zero-lovelace genesis output is kept. On by default, so the
   * seeded UTxO is the one the reference produces: {@code registerInitialFunds} inserts every
   * initial-funds pair, including zero-coin stuffed outputs (WB-27). The switch stays as an escape
   * hatch restoring the pre-WB-27 <em>accounting</em> seed; the live base seed keeps zero funds
   * unconditionally. Byron zero balances are still never kept past the Byron→Shelley boundary
   * (see {@link #seed}), whatever this default is.
   */
  static boolean keepZeroOutputsByDefault() {
    String property = System.getProperty(KEEP_ZERO_OUTPUTS_PROPERTY);
    if (property == null) {
      return true;
    }
    return Boolean.parseBoolean(property);
  }

  /**
   * The seed under every input it depends on. {@code genesisDirectory} is where an {@code
   * extraConfig.initialFunds} file is read from (X17 (b); {@code null} refuses a file source);
   * {@code keepZeroOutputs} is X17 (d), see {@link #keepZeroOutputsByDefault}.
   */
  static Seeded seed(
      String initialEra,
      String byronJson,
      String shelleyJson,
      String alonzoJson,
      String conwayJson,
      LedgerAccountingProvider.RequiresNetworkMagic requiresNetworkMagic,
      LedgerAccountingProvider.Configuration configuration,
      LedgerAccountingPreConwayState.EpochSchedule epochSchedule,
      Path genesisDirectory,
      boolean keepZeroOutputs) {
    String era = requireInitialEra(initialEra);
    Objects.requireNonNull(requiresNetworkMagic, "requiresNetworkMagic");
    Objects.requireNonNull(configuration, "configuration");
    Objects.requireNonNull(epochSchedule, "epochSchedule");

    ShelleyParams shelley = parseShelley(shelleyJson);
    requireMatchingConfiguration(configuration, shelley);
    long protocolMagic = parseByronProtocolMagic(byronJson);
    Map<InputRef, Long> liveUtxo =
        parseByronGenesisUtxo(byronJson, networkMagic(requiresNetworkMagic, protocolMagic), true);
    long zeroOutputs = liveUtxo.values().stream().filter(coin -> coin == 0L).count();
    // WB-27: the reference drops zero Byron balances at the Byron→Shelley boundary
    // (translateUTxOByronToShelley keeps only positive balances), and this seed never models a
    // live Byron era — E4 pins no Byron zeros ever — so remove them here, whatever
    // keepZeroOutputs says. The Shelley zero funds below stay governed by the switch.
    liveUtxo = withoutZeroOutputs(liveUtxo);
    // What leaves the reserves: every output, and every coin of a fund an address repeats (X17 e).
    long genesisUtxoLovelace = sumLiveUtxo(liveUtxo);
    InitialFunds funds = null;
    if (epochSchedule.transitionEpoch() == 0L) {
      // WB-27: the merge below models the Byron→Shelley boundary, where the reference adds
      // every Shelley fund (registerInitialFunds keeps zero-coin funds). The Shelley zero
      // funds stay governed by the switch (on by default).
      funds = parseShelleyInitialFunds(shelleyJson, genesisDirectory, keepZeroOutputs);
      zeroOutputs += funds.zeroOutputsDropped();
      liveUtxo = withShelleyInitialFunds(liveUtxo, funds.outputs());
      genesisUtxoLovelace = Math.addExact(genesisUtxoLovelace, funds.totalCoins());
    }
    if (!keepZeroOutputs && zeroOutputs > 0L) {
      // The switch is off: the parse above already dropped the Shelley zero funds, restoring
      // the pre-WB-27 seed; only the count is reported here.
      LOG.log(
          System.Logger.Level.INFO,
          "genesis seed: left out "
              + zeroOutputs
              + " zero-lovelace genesis output(s) (Shelley zero funds, which upstream keeps,"
              + " and Byron zero balances, which upstream drops at the boundary); -D"
              + KEEP_ZERO_OUTPUTS_PROPERTY
              + "=true keeps the Shelley ones");
    }
    byte[] rawProtocol = assembleShelleyPParamsArray(shelleyJson);
    PreConwayConfig preConwayConfig = parsePreConwayConfig(shelleyJson);
    HardForkPParams.AlonzoGenesisParams alonzo = alonzoGenesisParams(alonzoJson);
    HardForkPParams.ConwayGenesisParams conway = conwayGenesisParams(conwayJson);
    LedgerAccountingPreConwayState preConway =
        LedgerAccountingPreConwayState.seed(
            rawProtocol,
            preConwayConfig.securityParam(),
            preConwayConfig.activeSlotCoeff(),
            preConwayConfig.updateQuorum(),
            preConwayConfig.genesisDelegations(),
            alonzo,
            conway,
            epochSchedule,
            redeemStashOf(byronJson, requiresNetworkMagic, protocolMagic, liveUtxo));

    LedgerState ledger = new LedgerState();
    seed(ledger, shelley, genesisUtxoLovelace);
    if (funds != null) {
      seedInitialStake(ledger, shelleyJson, funds);
    }
    // LED13-2: a pre-Conway genesis resolves pointer-address stake (Stake.hs:134,158).
    if (!preConway.arrayIsConway()) {
      ledger.setPointerStakeActive(true);
    }
    return new Seeded(
        ledger,
        configuration,
        era,
        rawProtocol,
        liveUtxo,
        preConway,
        funds == null ? Map.of() : funds.addresses());
  }

  /** Encode the complete genesis continuation state as canonical self-describing CBOR. */
  static byte[] encode(Seeded seeded) {
    Objects.requireNonNull(seeded, "seeded");
    CborWriter writer =
        new CborWriter()
            .writeArrayHeader(CHECKPOINT_ARITY)
            .writeText(CHECKPOINT_MAGIC)
            .writeUInt(CHECKPOINT_VERSION)
            .writeBytes(LedgerStateCheckpointCodec.encode(seeded.ledger().snapshot()));
    writeConfiguration(writer, seeded.configuration());
    writer.writeText(seeded.initialEra()).writeBytes(seeded.rawProtocol());
    writeLiveUtxo(writer, seeded.liveUtxo());
    writer.writeBytes(seeded.preConway().encode());
    writeFundAddresses(writer, seeded.fundAddresses());
    return writer.toByteArray();
  }

  /**
   * Decode a complete genesis continuation state, rejecting malformed, trailing, or non-canonical
   * bytes and every unsupported magic/version/arity.
   */
  static Seeded decode(byte[] bytes) {
    Objects.requireNonNull(bytes, "bytes");
    CborReader reader = new CborReader(MemorySegment.ofArray(bytes));
    requireArray(reader, CHECKPOINT_ARITY, "accounting genesis seed");
    String magic = reader.readTextString();
    if (!CHECKPOINT_MAGIC.equals(magic)) {
      throw new IllegalStateException("unsupported accounting genesis seed magic: " + magic);
    }
    long version = reader.readUInt();
    if (version != CHECKPOINT_VERSION) {
      throw new IllegalStateException("unsupported accounting genesis seed version: " + version);
    }

    byte[] ledgerCheckpoint = readBytes(reader);
    LedgerAccountingProvider.Configuration configuration = readConfiguration(reader);
    String initialEra = reader.readTextString();
    byte[] rawProtocol = readBytes(reader);
    Map<InputRef, Long> liveUtxo = readLiveUtxo(reader);
    byte[] preConwayCheckpoint = readBytes(reader);
    Map<InputRef, byte[]> fundAddresses = readFundAddresses(reader);
    requireConsumed(reader, "accounting genesis seed");

    LedgerState ledger = new LedgerState();
    ledger.restore(LedgerStateCheckpointCodec.decode(ledgerCheckpoint));
    // The incremental stake is not in the ledger checkpoint: derive it again from the outputs.
    fundAddresses.forEach(
        (input, address) -> {
          Long coin = liveUtxo.get(input);
          if (coin == null) {
            throw new IllegalStateException("initial-fund address names an output not in the UTxO");
          }
          ledger.seedUtxo(
              new com.zw3rk.bean.ledger.conway.Transaction.Input(
                  input.transactionId(), input.index()),
              address,
              coin);
        });
    LedgerAccountingPreConwayState preConway =
        LedgerAccountingPreConwayState.decode(preConwayCheckpoint);
    Seeded decoded =
        new Seeded(
            ledger, configuration, initialEra, rawProtocol, liveUtxo, preConway, fundAddresses);
    if (!Arrays.equals(bytes, encode(decoded))) {
      throw new IllegalStateException("non-canonical accounting genesis seed CBOR");
    }
    return decoded;
  }

  private static void requireMatchingConfiguration(
      LedgerAccountingProvider.Configuration configuration, ShelleyParams shelley) {
    if (configuration.maxLovelaceSupply() != shelley.maxLovelaceSupply()) {
      throw new IllegalArgumentException(
          "configuration maxLovelaceSupply does not match Shelley genesis");
    }
    if (configuration.slotCoefficientInverse() != shelley.slotCoeffInverse()) {
      throw new IllegalArgumentException(
          "configuration slotCoefficientInverse does not match Shelley genesis");
    }
    if (configuration.epochLength() != shelley.epochLength()) {
      throw new IllegalArgumentException(
          "configuration epochLength does not match Shelley genesis");
    }
  }

  private static String requireInitialEra(String era) {
    Objects.requireNonNull(era, "initialEra");
    if (!"BYRON".equals(era)) {
      throw new IllegalArgumentException("accounting genesis seed must start in era BYRON: " + era);
    }
    return era;
  }

  private static void requireShelleyProtocol(byte[] rawProtocol) {
    CborReader reader = new CborReader(MemorySegment.ofArray(rawProtocol));
    requireArray(reader, 18L, "Shelley protocol parameters");
    for (int index = 0; index < 18; index++) {
      reader.skipValue();
    }
    requireConsumed(reader, "Shelley protocol parameters");
  }

  private static void writeConfiguration(
      CborWriter writer, LedgerAccountingProvider.Configuration configuration) {
    writer
        .writeArrayHeader(4)
        .writeUInt(configuration.maxLovelaceSupply())
        .writeUInt(configuration.slotCoefficientInverse())
        .writeUInt(configuration.epochLength())
        .writeUInt(configuration.maxRollbackDepth());
  }

  private static LedgerAccountingProvider.Configuration readConfiguration(CborReader reader) {
    requireArray(reader, 4L, "accounting configuration");
    return new LedgerAccountingProvider.Configuration(
        reader.readUInt(),
        reader.readUInt(),
        reader.readUInt(),
        Math.toIntExact(reader.readUInt()));
  }

  private static void writeLiveUtxo(CborWriter writer, Map<InputRef, Long> liveUtxo) {
    List<Map.Entry<InputRef, Long>> entries = new ArrayList<>(liveUtxo.entrySet());
    entries.sort(
        (left, right) -> {
          int transaction =
              Arrays.compareUnsigned(left.getKey().transactionId(), right.getKey().transactionId());
          return transaction != 0
              ? transaction
              : Long.compare(left.getKey().index(), right.getKey().index());
        });
    writer.writeArrayHeader(entries.size());
    for (Map.Entry<InputRef, Long> entry : entries) {
      writer
          .writeArrayHeader(3)
          .writeBytes(entry.getKey().transactionId())
          .writeUInt(entry.getKey().index())
          .writeUInt(entry.getValue());
    }
  }

  private static Map<InputRef, byte[]> copyFundAddresses(
      Map<InputRef, byte[]> fundAddresses, Map<InputRef, Long> liveUtxo) {
    Objects.requireNonNull(fundAddresses, "fundAddresses");
    Map<InputRef, byte[]> copied = new LinkedHashMap<>(fundAddresses.size());
    fundAddresses.forEach(
        (input, address) -> {
          if (!liveUtxo.containsKey(input)) {
            throw new IllegalArgumentException(
                "initial-fund address names an output not in the genesis UTxO");
          }
          copied.put(
              new InputRef(input.transactionId(), input.index()),
              Objects.requireNonNull(address, "fund address").clone());
        });
    return java.util.Collections.unmodifiableMap(copied);
  }

  private static void writeFundAddresses(CborWriter writer, Map<InputRef, byte[]> addresses) {
    List<Map.Entry<InputRef, byte[]>> entries = new ArrayList<>(addresses.entrySet());
    entries.sort(
        (left, right) ->
            Arrays.compareUnsigned(left.getKey().transactionId(), right.getKey().transactionId()));
    writer.writeArrayHeader(entries.size());
    for (Map.Entry<InputRef, byte[]> entry : entries) {
      writer
          .writeArrayHeader(3)
          .writeBytes(entry.getKey().transactionId())
          .writeUInt(entry.getKey().index())
          .writeBytes(entry.getValue());
    }
  }

  private static Map<InputRef, byte[]> readFundAddresses(CborReader reader) {
    long count = reader.readArrayHeader();
    if (count < 0L) {
      throw new IllegalStateException("initial-fund addresses must be definite-length");
    }
    // ZD136: never size a table from the wire count.
    Map<InputRef, byte[]> addresses = new LinkedHashMap<>((int) Math.min(count, 65_536L));
    for (long index = 0L; index < count; index++) {
      requireArray(reader, 3L, "initial-fund address entry");
      InputRef input = new InputRef(readBytes(reader), reader.readUInt());
      if (addresses.putIfAbsent(input, readBytes(reader)) != null) {
        throw new IllegalStateException("duplicate initial-fund address");
      }
    }
    return addresses;
  }

  private static Map<InputRef, Long> readLiveUtxo(CborReader reader) {
    long count = reader.readArrayHeader();
    if (count < 0L) {
      throw new IllegalStateException("Byron genesis live UTxO must be definite-length");
    }
    // ZD136: never size a table from the wire count.
    Map<InputRef, Long> liveUtxo = new LinkedHashMap<>((int) Math.min(count, 65_536L));
    for (long index = 0L; index < count; index++) {
      requireArray(reader, 3L, "Byron genesis live UTxO entry");
      InputRef input = new InputRef(readBytes(reader), reader.readUInt());
      long coin = reader.readUInt();
      if (liveUtxo.putIfAbsent(input, coin) != null) {
        throw new IllegalStateException("duplicate Byron genesis live UTxO input");
      }
    }
    return immutableLiveUtxo(liveUtxo);
  }

  private static byte[] readBytes(CborReader reader) {
    return CborSegments.bytes(reader.readByteString());
  }

  private static void requireArray(CborReader reader, long expected, String what) {
    long actual = reader.readArrayHeader();
    if (actual != expected) {
      throw new IllegalStateException(
          what + " expected " + expected + " entries but found " + actual);
    }
  }

  private static void requireConsumed(CborReader reader, String what) {
    if (reader.hasRemaining()) {
      throw new IllegalStateException("trailing data after " + what);
    }
  }

  /**
   * One voting-threshold group of the Conway genesis, in ledger order. cardano-ledger types every
   * pool and DRep voting threshold as a {@code UnitInterval} ({@code
   * eras/conway/impl/src/Cardano/Ledger/Conway/PParams.hs:306-310, :396-405} at {@code
   * a8202cd7f3}), so a threshold outside {@code [0, 1]} fails closed here: a vote ratio is at most
   * one, and a stored negative ratio cannot be read back.
   */
  private static List<Ratio> thresholdList(
      Map<String, Object> genesis, String groupName, String[] order) {
    Map<String, Object> group = obj(genesis, groupName);
    List<Ratio> thresholds = new ArrayList<>(order.length);
    for (String name : order) {
      thresholds.add(
          requireUnitInterval(
              ratioField(group, name), "conway-genesis: " + groupName + "." + name));
    }
    return thresholds;
  }

  /**
   * A ratio cardano-ledger types as a {@code UnitInterval}: bounded by {@code 0 % 1} and {@code 1 %
   * 1} ({@code libs/cardano-ledger-core/src/Cardano/Ledger/BaseTypes.hs:544-561} at {@code
   * a8202cd7f3}), whose JSON reader fails on a negative number and on a value above the upper bound
   * ({@code BaseTypes.hs:450, :461-463, :366-375}).
   */
  static Ratio requireUnitInterval(Ratio ratio, String what) {
    if (ratio.numerator().signum() < 0 || ratio.compareTo(Ratio.ONE) > 0) {
      throw new IllegalArgumentException(what + " must be within [0,1]: " + ratio);
    }
    return ratio;
  }

  private static void writeRational(CborWriter writer, Ratio ratio) {
    writer
        .writeTag(30)
        .writeArrayHeader(2)
        .writeInteger(ratio.numerator())
        .writeInteger(ratio.denominator());
  }

  private static Ratio ratioObject(Map<String, Object> object) {
    return Ratio.of(longField(object, "numerator"), longField(object, "denominator"));
  }

  private static long sumBalances(Object mapValue) {
    if (!(mapValue instanceof Map<?, ?> balances)) {
      return 0L;
    }
    long total = 0L;
    for (Object value : balances.values()) {
      total += lovelaceOf(value);
    }
    return total;
  }

  private static Map<String, Object> optionalObject(Map<String, Object> object, String key) {
    Object value = object.get(key);
    return value == null ? Map.of() : asObject(value, "byron-genesis field '" + key + "'");
  }

  private static long fundedCoin(Object value, String group, String key) {
    long coin = lovelaceOf(value);
    if (coin < 0L) {
      throw new IllegalArgumentException(
          "byron-genesis: negative " + group + " balance for " + key);
    }
    return coin;
  }

  private static void addGenesisEntry(Map<InputRef, Long> liveUtxo, byte[] address, long coin) {
    InputRef input = new InputRef(Blake2b.hash256(address), 0L);
    if (liveUtxo.putIfAbsent(input, coin) != null) {
      throw new IllegalArgumentException("byron-genesis: duplicate derived genesis input");
    }
  }

  /**
   * Decode and structurally validate one Base58 Byron address while preserving its original CBOR
   * bytes for the genesis transaction-id hash.
   *
   * <p>J12: the address must be one the Byron decoder reads, a public-key ({@code 0}) or redeem
   * ({@code 2}) address whose attributes are a map of byte strings with a 32-bit network magic
   * under key 2 ({@code decodeAddressBase58}, {@code
   * eras/byron/ledger/impl/src/Cardano/Chain/Common/Address.hs:233-243}; {@code
   * Common/AddrAttributes.hs:121-143}; {@code Common/AddrSpendingData.hs:108-113} at {@code
   * a8202cd7f3}, the same at {@code cardano-ledger-conway-1.22.1.0}). {@link
   * Addresses#decodePaymentAddress} is the ledger's reader of that rule, and a balance at an
   * address it does not read as a bootstrap address is refused rather than funded.
   */
  static byte[] decodeByronAddress(String base58) {
    byte[] address = decodeBase58(base58);
    try {
      CborReader outer = new CborReader(MemorySegment.ofArray(address));
      if (outer.readArrayHeader() != 2L) {
        throw new IllegalArgumentException("Byron address must be a 2-element array");
      }
      byte[] payload = outer.readCborInCbor().toArray(ValueLayout.JAVA_BYTE);
      long encodedCrc = outer.readUInt();
      if (outer.hasRemaining()) {
        throw new IllegalArgumentException("trailing bytes after Byron address");
      }

      CRC32 crc = new CRC32();
      crc.update(payload);
      if (crc.getValue() != encodedCrc) {
        throw new IllegalArgumentException(
            "Byron address CRC32 mismatch: encoded "
                + encodedCrc
                + " but payload hashes to "
                + crc.getValue());
      }

      CborReader decodedPayload = new CborReader(MemorySegment.ofArray(payload));
      if (decodedPayload.readArrayHeader() != 3L) {
        throw new IllegalArgumentException("Byron address payload must be a 3-element array");
      }
      byte[] root = CborSegments.bytes(decodedPayload.readByteString());
      if (root.length != 28) {
        throw new IllegalArgumentException(
            "Byron address root must be 28 bytes, got " + root.length);
      }
      decodedPayload.readRawItem();
      Math.toIntExact(decodedPayload.readUInt());
      if (decodedPayload.hasRemaining()) {
        throw new IllegalArgumentException("trailing bytes in Byron address payload");
      }
      Addresses.PaymentAddress decoded = Addresses.decodePaymentAddress(address);
      if (!(decoded instanceof Addresses.PaymentAddress.Bootstrap)) {
        throw new IllegalArgumentException(
            "Byron address is not a public-key or redeem address with map attributes: "
                + (decoded instanceof Addresses.PaymentAddress.Malformed malformed
                    ? malformed.reason()
                    : decoded));
      }
      return address;
    } catch (IllegalArgumentException malformed) {
      throw malformed;
    } catch (RuntimeException malformed) {
      throw new IllegalArgumentException("malformed Byron address CBOR", malformed);
    }
  }

  /**
   * Derive the canonical CRC-protected Byron redeem address for one AVVM public key, on {@code
   * NetworkMainOrStage}.
   */
  static byte[] deriveByronAvvmAddress(byte[] redeemPublicKey) {
    return deriveByronAvvmAddress(redeemPublicKey, OptionalLong.empty());
  }

  /**
   * Derive the canonical CRC-protected Byron redeem address for one AVVM public key, {@code
   * makeRedeemAddress networkMagic key} ({@code
   * eras/byron/ledger/impl/src/Cardano/Chain/Common/Address.hs:255-264, :291-299} at {@code
   * a8202cd7f3} and at {@code cardano-ledger-conway-1.22.1.0}).
   *
   * <p>T19: the attributes are empty on {@code NetworkMainOrStage} ({@code networkMagic} empty) and
   * the map {@code {2: serialize magic}} on {@code NetworkTestnet magic} ({@code
   * Chain/Common/AddrAttributes.hs:89-119}, the magic a {@code Word32}). They are hashed into the
   * root and written beside it, so the genesis input of the address differs between the two.
   */
  static byte[] deriveByronAvvmAddress(byte[] redeemPublicKey, OptionalLong networkMagic) {
    Objects.requireNonNull(redeemPublicKey, "redeemPublicKey");
    Objects.requireNonNull(networkMagic, "networkMagic");
    if (redeemPublicKey.length != 32) {
      throw new IllegalArgumentException(
          "redeem public key must be 32 bytes: " + redeemPublicKey.length);
    }
    CborWriter attributesWriter = new CborWriter();
    if (networkMagic.isEmpty()) {
      attributesWriter.writeMapHeader(0);
    } else {
      long magic = networkMagic.getAsLong();
      if (magic < 0L || magic > 0xFFFF_FFFFL) {
        throw new IllegalArgumentException(
            "byron-genesis: protocolMagic " + magic + " is not a 32-bit network magic");
      }
      attributesWriter
          .writeMapHeader(1)
          .writeUInt(2L)
          .writeBytes(new CborWriter().writeUInt(magic).toByteArray());
    }
    byte[] attributes = attributesWriter.toByteArray();
    byte[] addressPrime =
        new CborWriter()
            .writeArrayHeader(3)
            .writeUInt(2L)
            .writeArrayHeader(2)
            .writeUInt(2L)
            .writeBytes(redeemPublicKey)
            .writeEncoded(attributes)
            .toByteArray();
    byte[] root = Blake2b.hash224(Sha3.hash256(addressPrime));
    byte[] payload =
        new CborWriter()
            .writeArrayHeader(3)
            .writeBytes(root)
            .writeEncoded(attributes)
            .writeUInt(2L)
            .toByteArray();
    CRC32 crc = new CRC32();
    crc.update(payload);
    return new CborWriter()
        .writeArrayHeader(2)
        .writeCborInCbor(payload)
        .writeUInt(crc.getValue())
        .toByteArray();
  }

  private static byte[] decodeBase58(String input) {
    Objects.requireNonNull(input, "input");
    String alphabet = "123456789ABCDEFGHJKLMNPQRSTUVWXYZabcdefghijkmnopqrstuvwxyz";
    BigInteger value = BigInteger.ZERO;
    BigInteger base = BigInteger.valueOf(58L);
    for (int index = 0; index < input.length(); index++) {
      int digit = alphabet.indexOf(input.charAt(index));
      if (digit < 0) {
        throw new IllegalArgumentException(
            "invalid Base58 character '" + input.charAt(index) + "' at index " + index);
      }
      value = value.multiply(base).add(BigInteger.valueOf(digit));
    }
    byte[] magnitude = value.toByteArray();
    int offset = 0;
    while (offset < magnitude.length && magnitude[offset] == 0) {
      offset++;
    }
    int zeroPrefix = 0;
    while (zeroPrefix < input.length() && input.charAt(zeroPrefix) == '1') {
      zeroPrefix++;
    }
    byte[] decoded = new byte[zeroPrefix + magnitude.length - offset];
    System.arraycopy(magnitude, offset, decoded, zeroPrefix, magnitude.length - offset);
    return decoded;
  }

  private static Map<InputRef, Long> immutableLiveUtxo(Map<InputRef, Long> liveUtxo) {
    Objects.requireNonNull(liveUtxo, "liveUtxo");
    Map<InputRef, Long> copied = new LinkedHashMap<>(liveUtxo.size());
    liveUtxo.forEach(
        (input, coin) -> {
          Objects.requireNonNull(input, "liveUtxo input");
          Objects.requireNonNull(coin, "liveUtxo coin");
          if (coin < 0L) {
            throw new IllegalArgumentException(
                "genesis live UTxO coin must not be negative: " + coin);
          }
          InputRef owned = new InputRef(input.transactionId(), input.index());
          if (copied.putIfAbsent(owned, coin) != null) {
            throw new IllegalArgumentException("duplicate Byron genesis live UTxO input");
          }
        });
    return Map.copyOf(copied);
  }

  /**
   * X17 (c): the instant stake of the initial funds and the genesis {@code staking} blocks (see
   * {@link LedgerAccountingGenesisStaking}). The ledger checkpoint carries the result, which is why
   * the genesis-seed checkpoint version moved to 3.
   */
  private static void seedInitialStake(LedgerState ledger, String shelleyJson, InitialFunds funds) {
    Map<String, Object> genesis = asObject(JsonParser.parse(shelleyJson), "shelley-genesis");
    boolean staking = LedgerAccountingGenesisStaking.present(genesis);
    if (staking && "Mainnet".equals(genesis.get("networkId"))) {
      throw new IllegalArgumentException(
          "shelley-genesis: initial stake pools cannot be registered on Mainnet");
    }
    if (staking) {
      LedgerAccountingGenesisStaking.seedInto(
          ledger, genesis, funds.addresses(), funds.outputs());
    } else {
      funds
          .addresses()
          .forEach(
              (input, address) ->
                  ledger.seedUtxo(
                      new com.zw3rk.bean.ledger.conway.Transaction.Input(
                          input.transactionId(), input.index()),
                      address,
                      funds.outputs().get(input)));
    }
  }

  private static Map<InputRef, Long> withoutZeroOutputs(Map<InputRef, Long> liveUtxo) {
    Map<InputRef, Long> kept = new LinkedHashMap<>();
    liveUtxo.forEach(
        (input, coin) -> {
          if (coin != 0L) {
            kept.put(input, coin);
          }
        });
    return kept;
  }

  private static long sumLiveUtxo(Map<InputRef, Long> liveUtxo) {
    long total = 0L;
    for (long coin : liveUtxo.values()) {
      total = Math.addExact(total, coin);
    }
    return total;
  }

  /**
   * One Byron genesis balance. Upstream it is a {@code Lovelace} read from canonical JSON as a
   * {@code Word64} string ({@code eras/byron/ledger/impl/src/Cardano/Chain/Common/
   * Lovelace.hs:117-118} at {@code a8202cd7f3}), and canonical JSON has no fraction or exponent.
   * V2: a balance spelled as a JSON number is read as the whole number it names or refused; it used
   * to keep {@code longValue()}, which dropped a fraction and wrapped {@code 1e20} to a positive
   * residue that was funded.
   */
  private static long lovelaceOf(Object value) {
    if (value instanceof Long whole) {
      return whole;
    }
    if (value instanceof BigDecimal decimal) {
      try {
        return exactLong(decimal);
      } catch (ArithmeticException inexact) {
        throw new IllegalArgumentException(
            "byron-genesis: balance is not a whole number within a signed 64-bit integer: "
                + decimal,
            inexact);
      }
    }
    if (value instanceof String text) {
      try {
        return Long.parseLong(text.trim());
      } catch (NumberFormatException e) {
        throw new IllegalArgumentException("byron-genesis: not a numeric balance: " + text, e);
      }
    }
    throw new IllegalArgumentException(
        "byron-genesis: expected a number or numeric string balance");
  }

  /**
   * The whole number {@code 1 / f} of an active-slot coefficient {@code f} that is the reciprocal
   * of one.
   *
   * <p>V7: the reward update reads the coefficient as the exact rational of the genesis ({@code
   * expectedBlocks = floor ((1 - d) * unboundRational (activeSlotVal asc) * slotsPerEpoch)},
   * cardano-ledger {@code a8202cd7f3}, {@code
   * eras/shelley/impl/src/Cardano/Ledger/Shelley/LedgerState/PulsingReward.hs:127-129}; the same
   * lines at {@code cardano-ledger-conway-1.22.1.0}). The provider's configuration carries it as
   * this whole number, which is exact only for a reciprocal. Any other coefficient is refused: the
   * truncated quotient this used to return (6 for {@code 0.15}, which is 3/20) made the fold expect
   * a different number of blocks than the chain, and so draw a different monetary expansion. {@code
   * PraosParams.rewardSlotCoeffInverse} refuses the same coefficients for the node.
   */
  private static long slotCoeffInverse(Ratio coefficient) {
    if (!coefficient.numerator().equals(BigInteger.ONE)) {
      throw new IllegalArgumentException(
          "shelley-genesis: activeSlotsCoeff "
              + coefficient
              + " is not the reciprocal of a whole number; the accounting fold cannot carry it"
              + " exactly and refuses it");
    }
    if (coefficient.denominator().bitLength() > 63) {
      throw new IllegalArgumentException(
          "shelley-genesis: activeSlotsCoeff "
              + coefficient
              + " has a reciprocal beyond the signed 64-bit integer the accounting fold carries");
    }
    return coefficient.denominator().longValueExact();
  }

  /** The largest term of a ratio cardano-ledger holds: {@code maxBound :: Word64}. */
  private static final BigInteger WORD64_MAX =
      BigInteger.ONE.shiftLeft(64).subtract(BigInteger.ONE);

  /** {@code maxDecimalsWord64}, the widest decimal exponent of such a ratio. */
  private static final int MAX_DECIMALS_WORD64 = 19;

  /**
   * The exact ratio a genesis JSON number names, read as cardano-ledger reads a {@code BoundedRatio
   * b Word64} from a number: {@code fromScientificBoundedRatioWord64} ({@code
   * libs/cardano-ledger-core/src/Cardano/Ledger/BaseTypes.hs:445-466} at {@code a8202cd7f3}; {@code
   * :410-431} at {@code cardano-ledger-conway-1.22.1.0}). The normalised decimal {@code coeff ×
   * 10^exp10} is refused when {@code exp10} is below {@code -19} or above {@code 19}; otherwise it
   * is the reduced {@code coeff % 10^-exp10} or {@code coeff × 10^exp10 % 1}, refused when a
   * reduced term exceeds {@code maxBound :: Word64} ({@code fromRationalBoundedRatio}, {@code
   * :349-361}; {@code :333-345}). The sign and the type's bounds are left to the caller, which
   * names the field. A whole number of ten million or more ({@code 1.0E7}) is that number over one.
   *
   * <p>L4: this used to rebuild the ratio from the {@code double} of the decimal, whose shortest
   * spelling of {@code 1e-18} has scale 19, and formed ten to that scale in a signed 64-bit
   * integer; it threw on a value the ledger reads as {@code 1 % 10^18}, and read a decimal with
   * more significant digits than a {@code double} holds as its rounding.
   */
  static Ratio ratioField(Map<String, Object> object, String key) {
    return ratioOfNumber(number(object, key), key);
  }

  /** The {@link #ratioField} decimal reading of an already-extracted JSON number. */
  private static Ratio ratioOfNumber(Number number, String key) {
    BigDecimal decimal =
        number instanceof BigDecimal exact ? exact : BigDecimal.valueOf(number.longValue());
    BigDecimal normal = decimal.stripTrailingZeros();
    int exp10 = -normal.scale();
    if (exp10 < -MAX_DECIMALS_WORD64 || exp10 > MAX_DECIMALS_WORD64) {
      throw new IllegalArgumentException(
          "genesis: '"
              + key
              + "' is "
              + (exp10 < 0 ? "too precise" : "too big")
              + " for a ratio of 64-bit words: "
              + number);
    }
    Ratio ratio =
        exp10 <= 0
            ? new Ratio(normal.unscaledValue(), BigInteger.TEN.pow(-exp10))
            : new Ratio(normal.unscaledValue().multiply(BigInteger.TEN.pow(exp10)), BigInteger.ONE);
    if (ratio.numerator().abs().compareTo(WORD64_MAX) > 0
        || ratio.denominator().compareTo(WORD64_MAX) > 0) {
      throw new IllegalArgumentException(
          "genesis: '" + key + "' does not fit a ratio of 64-bit words: " + number);
    }
    return ratio;
  }

  /**
   * The pledge influence {@code a0} of the Shelley genesis protocol parameters. cardano-ledger
   * types it as a {@code NonNegativeInterval}, whose JSON reader fails on a negative number ({@code
   * Shelley/PParams.hs:117}; {@code BaseTypes.hs:438-453, 469-486} at {@code a8202cd7f3}), so a
   * negative value fails closed here too: the reward calculation divides the pot by {@code 1 + a0}.
   */
  private static Ratio pledgeInfluence(Map<String, Object> protocol) {
    Ratio a0 = ratioField(protocol, "a0");
    if (a0.numerator().signum() < 0) {
      throw new IllegalArgumentException("shelley-genesis: a0 must be non-negative: " + a0);
    }
    return a0;
  }

  /**
   * The monetary expansion {@code rho} or the treasury cut {@code tau} of the Shelley genesis
   * protocol parameters, by its JSON name. cardano-ledger types both as a {@code UnitInterval}
   * ({@code Shelley/Genesis.hs:418-419}; {@code Shelley/PParams.hs:119, :121} at {@code
   * a8202cd7f3}), so a value outside {@code [0, 1]} fails closed here: {@code rho} is the share of
   * the reserves an epoch moves into the reward pot, and {@code tau} the share of that pot the
   * treasury takes.
   */
  private static Ratio expansionShare(Map<String, Object> protocol, String name) {
    return requireUnitInterval(ratioField(protocol, name), "shelley-genesis: " + name);
  }

  /**
   * The decentralisation parameter {@code d} of the Shelley genesis protocol parameters.
   * cardano-ledger types it as a {@code UnitInterval} ({@code Shelley/Genesis.hs:420}; {@code
   * Shelley/PParams.hs:123} at {@code a8202cd7f3}), so a value outside {@code [0, 1]} fails closed
   * here: the reward calculation expects {@code floor((1 - d) * f * epochLength)} blocks from the
   * pools.
   */
  private static Ratio decentralisation(Map<String, Object> protocol) {
    return requireUnitInterval(
        ratioField(protocol, "decentralisationParam"), "shelley-genesis: decentralisationParam");
  }

  /**
   * A whole-number genesis field as the number it names. J11: cardano-ledger reads these fields as
   * {@code Word64}, {@code Word32}, {@code Word16}, {@code CompactForm Coin} ({@code Word64}) or
   * {@code Coin} ({@code Integer}) ({@code eras/shelley/impl/src/Cardano/Ledger/Shelley/
   * Genesis.hs:313, :317-318, :403-425, :494-512}; {@code Shelley/PParams.hs:98-131}; {@code
   * libs/cardano-ledger-core/src/Cardano/Ledger/Coin.hs:93-106, :148-150} at {@code a8202cd7f3}),
   * and aeson refuses a fraction for every one of them while reading {@code 2e6} as {@code
   * 2000000}. A spelling with a fraction is refused here too, and so is a whole number beyond the
   * signed 64-bit integer the seed holds, in any spelling, by the name of its field (A21: the plain
   * spelling used to stop the JSON reader instead): neither is truncated. The execution-unit limits
   * are words of 64 bits read by {@link #word64Field}.
   */
  static long longField(Map<String, Object> object, String key) {
    Number number = number(object, key);
    if (number instanceof Long whole) {
      return whole;
    }
    try {
      return exactLong((BigDecimal) number);
    } catch (ArithmeticException inexact) {
      throw new IllegalArgumentException(
          "genesis: '" + key + "' must be a whole number within a signed 64-bit integer: " + number,
          inexact);
    }
  }

  /**
   * An execution-unit limit of the Alonzo genesis, as the bit pattern of the 64-bit unsigned word
   * it names: a limit at or above {@code 2^63} is a negative {@code long}, and every reader of it
   * reads it unsigned (owner ruling 2026-10-14, "carry unsigned 64-bit").
   *
   * <p>A21: cardano-ledger reads {@code exUnitsMem} and {@code exUnitsSteps} as a {@code Natural}
   * within {@code [minBound @Word64, maxBound @Word64]} ({@code
   * libs/cardano-ledger-core/src/Cardano/Ledger/Plutus/ExUnits.hs:120-130} at {@code a8202cd7f3};
   * {@code :115-125} at {@code cardano-ledger-conway-1.22.1.0}), and aeson's {@code Natural} reader
   * refuses a fraction and a negative number ({@code parseIntegral}, {@code parseNatural}). A whole
   * number in any spelling within that word is taken; anything else is refused with the name of the
   * field. {@link #longField} capped these at a signed word and took a negative one.
   */
  private static long word64Field(Map<String, Object> object, String key) {
    Number number = number(object, key);
    BigInteger whole;
    if (number instanceof Long signed) {
      whole = BigInteger.valueOf(signed);
    } else {
      BigDecimal stripped = ((BigDecimal) number).stripTrailingZeros();
      if (stripped.scale() > 0 || stripped.precision() - stripped.scale() > 20) {
        throw new IllegalArgumentException(
            "genesis: '" + key + "' must be a whole number within a 64-bit word: " + number);
      }
      whole = stripped.toBigIntegerExact();
    }
    if (whole.signum() < 0 || whole.compareTo(WORD64_MAX) > 0) {
      throw new IllegalArgumentException(
          "genesis: '" + key + "' must be a whole number within a 64-bit word: " + number);
    }
    return whole.longValue();
  }

  /**
   * The whole number {@code decimal} names, or an {@link ArithmeticException} when it has a
   * fraction or does not fit a signed 64-bit integer. The bound is checked on the digit count
   * before any power of ten is formed, so an exponent of any size costs nothing.
   */
  private static long exactLong(BigDecimal decimal) {
    BigDecimal stripped = decimal.stripTrailingZeros();
    if (stripped.signum() == 0) {
      return 0L;
    }
    if (stripped.scale() > 0) {
      throw new ArithmeticException("not a whole number");
    }
    if (stripped.precision() - stripped.scale() > 19) {
      throw new ArithmeticException("outside a signed 64-bit integer");
    }
    return stripped.toBigIntegerExact().longValueExact();
  }

  private static long exactNonNegativeInteger(Object value, String description) {
    long result = exactInteger(value, description);
    if (result < 0L) {
      throw new IllegalArgumentException(
          "conway-genesis: " + description + " must be non-negative");
    }
    return result;
  }

  private static long exactPositiveInteger(Object value, String description) {
    long result = exactInteger(value, description);
    if (result <= 0L) {
      throw new IllegalArgumentException("conway-genesis: " + description + " must be positive");
    }
    return result;
  }

  private static long exactInteger(Object value, String description) {
    if (value instanceof Long integer) {
      return integer;
    }
    throw new IllegalArgumentException(
        "conway-genesis: " + description + " must be an exact integer");
  }

  private static Ratio committeeThreshold(Object encoded) {
    if (encoded instanceof Map<?, ?>) {
      Map<String, Object> object = asObject(encoded, "committee threshold");
      long numerator =
          exactNonNegativeInteger(require(object, "numerator"), "committee threshold numerator");
      long denominator =
          exactPositiveInteger(require(object, "denominator"), "committee threshold denominator");
      return Ratio.of(numerator, denominator);
    }
    if (encoded instanceof Long integer) {
      return Ratio.of(integer, 1L);
    }
    if (encoded instanceof BigDecimal decimal) {
      // CN101: the reference reads this UnitInterval with fromScientificBoundedRatioWord64, which
      // refuses a decimal more precise than 19 places ("Value is too precise"); share ratioField's
      // exponent and Word64 checks rather than seeding an unbounded power of ten.
      return ratioOfNumber(decimal, "committee threshold");
    }
    throw new IllegalArgumentException(
        "conway-genesis: committee threshold must be a rational object or exact JSON number");
  }

  private static Credential parseCommitteeCredential(String encoded) {
    boolean script;
    String hash;
    if (encoded.startsWith("keyHash-")) {
      script = false;
      hash = encoded.substring("keyHash-".length());
    } else if (encoded.startsWith("scriptHash-")) {
      script = true;
      hash = encoded.substring("scriptHash-".length());
    } else {
      throw new IllegalArgumentException(
          "conway-genesis: unsupported committee credential " + encoded);
    }
    // A23: either case. parseCredential reads the hash with Base16.decode, which takes A-F and
    // a-f alike (libs/cardano-ledger-core/src/Cardano/Ledger/Credential.hs:173-188 at a8202cd7f3).
    if (hash.length() != 56
        || hash.chars().anyMatch(character -> Character.digit(character, 16) < 0)) {
      throw new IllegalArgumentException(
          "conway-genesis: committee credential must use 56 hexadecimal digits: " + encoded);
    }
    byte[] decoded;
    try {
      decoded = HEX.parseHex(hash);
    } catch (IllegalArgumentException malformed) {
      throw new IllegalArgumentException(
          "conway-genesis: malformed committee credential " + encoded, malformed);
    }
    if (decoded.length != 28) {
      throw new IllegalArgumentException(
          "conway-genesis: committee credential must contain a 28-byte hash: " + encoded);
    }
    return new Credential(script, decoded);
  }

  private static Number number(Map<String, Object> object, String key) {
    Object value = require(object, key);
    if (value instanceof Number number) {
      return number;
    }
    throw new IllegalArgumentException("genesis: expected a number for '" + key + "'");
  }

  private static Map<String, Object> obj(Map<String, Object> object, String key) {
    return asObject(require(object, key), "genesis field '" + key + "'");
  }

  private static Object require(Map<String, Object> object, String key) {
    Object value = object.get(key);
    if (value == null) {
      throw new IllegalArgumentException("genesis: missing required field '" + key + "'");
    }
    return value;
  }

  @SuppressWarnings("unchecked")
  static Map<String, Object> asObject(Object value, String description) {
    if (value instanceof Map<?, ?> map) {
      return (Map<String, Object>) map;
    }
    throw new IllegalArgumentException(description + " must be a JSON object");
  }

  /** Minimal dependency-free parser for the trusted network genesis JSON documents. */
  private static final class JsonParser {
    private final String source;
    private int position;

    private JsonParser(String source) {
      this.source = source;
    }

    static Object parse(String json) {
      JsonParser parser = new JsonParser(json);
      parser.skipWhitespace();
      Object value = parser.value();
      parser.skipWhitespace();
      if (parser.position != parser.source.length()) {
        throw parser.error("trailing characters");
      }
      return value;
    }

    private Object value() {
      skipWhitespace();
      return switch (peek()) {
        case '{' -> object();
        case '[' -> array();
        case '"' -> string();
        case 't', 'f' -> bool();
        case 'n' -> nil();
        default -> number();
      };
    }

    private Map<String, Object> object() {
      expect('{');
      Map<String, Object> values = new LinkedHashMap<>();
      skipWhitespace();
      if (peek() == '}') {
        position++;
        return values;
      }
      while (true) {
        skipWhitespace();
        String key = string();
        skipWhitespace();
        expect(':');
        Object value = value();
        if (values.containsKey(key)) {
          throw error("duplicate object key '" + key + "'");
        }
        values.put(key, value);
        skipWhitespace();
        char separator = next();
        if (separator == '}') {
          return values;
        }
        if (separator != ',') {
          throw error("expected ',' or '}'");
        }
      }
    }

    private List<Object> array() {
      expect('[');
      List<Object> values = new ArrayList<>();
      skipWhitespace();
      if (peek() == ']') {
        position++;
        return values;
      }
      while (true) {
        values.add(value());
        skipWhitespace();
        char separator = next();
        if (separator == ']') {
          return values;
        }
        if (separator != ',') {
          throw error("expected ',' or ']'");
        }
      }
    }

    private String string() {
      expect('"');
      StringBuilder result = new StringBuilder();
      while (true) {
        char character = next();
        if (character == '"') {
          return result.toString();
        }
        if (character == '\\') {
          char escape = next();
          switch (escape) {
            case '"' -> result.append('"');
            case '\\' -> result.append('\\');
            case '/' -> result.append('/');
            case 'n' -> result.append('\n');
            case 'r' -> result.append('\r');
            case 't' -> result.append('\t');
            case 'b' -> result.append('\b');
            case 'f' -> result.append('\f');
            case 'u' -> {
              if (position + 4 > source.length()) {
                throw error("incomplete unicode escape");
              }
              try {
                result.append(
                    (char) Integer.parseInt(source.substring(position, position + 4), 16));
              } catch (NumberFormatException e) {
                throw error("bad unicode escape");
              }
              position += 4;
            }
            default -> throw error("bad escape \\" + escape);
          }
        } else {
          result.append(character);
        }
      }
    }

    private Object number() {
      int start = position;
      while (position < source.length()
          && "+-0123456789.eE".indexOf(source.charAt(position)) >= 0) {
        position++;
      }
      String text = source.substring(start, position);
      if (text.isEmpty()) {
        throw error("expected value");
      }
      try {
        if (text.indexOf('.') < 0 && text.indexOf('e') < 0 && text.indexOf('E') < 0) {
          try {
            return Long.parseLong(text);
          } catch (NumberFormatException beyondSignedWord) {
            // A21: a whole number past a signed word is read exactly; the field's reader decides.
            return new BigDecimal(text);
          }
        }
        return new BigDecimal(text);
      } catch (NumberFormatException e) {
        throw error("bad number");
      }
    }

    private Boolean bool() {
      if (source.startsWith("true", position)) {
        position += 4;
        return Boolean.TRUE;
      }
      if (source.startsWith("false", position)) {
        position += 5;
        return Boolean.FALSE;
      }
      throw error("expected boolean");
    }

    private Object nil() {
      if (source.startsWith("null", position)) {
        position += 4;
        return null;
      }
      throw error("expected null");
    }

    private void skipWhitespace() {
      while (position < source.length() && Character.isWhitespace(source.charAt(position))) {
        position++;
      }
    }

    private char peek() {
      if (position >= source.length()) {
        throw error("unexpected end of input");
      }
      return source.charAt(position);
    }

    private char next() {
      if (position >= source.length()) {
        throw error("unexpected end of input");
      }
      return source.charAt(position++);
    }

    private void expect(char expected) {
      if (next() != expected) {
        throw error("expected '" + expected + "'");
      }
    }

    private IllegalArgumentException error(String message) {
      return new IllegalArgumentException("JSON parse error at " + position + ": " + message);
    }
  }
}
