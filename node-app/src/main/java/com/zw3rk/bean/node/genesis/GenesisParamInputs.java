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
import com.zw3rk.bean.ledger.conway.CostModels;
import com.zw3rk.bean.ledger.conway.GenesisPParams;
import com.zw3rk.bean.node.NodeConfigFile;
import com.zw3rk.bean.ledger.conway.HardForkPParams;
import com.zw3rk.bean.ledger.conway.LeiosPrototype;
import com.zw3rk.bean.ledger.conway.Ratio;
import com.zw3rk.bean.plutus.uplc.CostModelParamOrder;
import com.zw3rk.bean.plutus.uplc.CostModelParamOrder.PlutusLanguage;
import java.io.IOException;
import java.math.BigDecimal;
import java.math.BigInteger;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.TreeMap;

/**
 * B1: reads the four genesis files of a chain born in the Dijkstra era into {@link
 * GenesisPParams.Inputs}. Lenient and separate from the strict boot parses ({@link ShelleyGenesis},
 * {@link ConwayGenesis}, {@link DijkstraGenesis}), which it reuses where they already model a
 * field: a file this reader cannot read builds no B1 and stops nothing else.
 *
 * <p>The alonzo-genesis reader accepts both spellings the ledger accepts ({@code priceMemory} or
 * {@code prMem}, {@code memory} or {@code exUnitsMem}; cardano-ledger {@code 505fa722} {@code
 * Plutus/ExUnits.hs:122-124, :192-193}) and a rational as a decimal or {@code {numerator,
 * denominator}}.
 */
public final class GenesisParamInputs {

  private GenesisParamInputs() {}

  /** The alonzo genesis file, a sibling of the shelley genesis. */
  public static final String ALONZO_FILE = "alonzo-genesis.json";

  /**
   * Read the siblings of {@code shelleyGenesisFile} and combine them with the loaded shelley
   * genesis.
   *
   * @throws IOException when a file is missing or unreadable
   * @throws IllegalArgumentException when a file does not hold what a W42 chain needs
   */
  public static GenesisPParams.Inputs readSiblings(Path shelleyGenesisFile, ShelleyGenesis shelley)
      throws IOException {
    return readSiblings(shelleyGenesisFile, shelley, null);
  }

  /**
   * As {@link #readSiblings(Path, ShelleyGenesis)}, resolving each sibling through the located
   * node config first (Item 4: a {@code config.json} {@code *GenesisFile} wins over the fixed
   * sibling name) and failing closed on a declared {@code *GenesisHash} mismatch (Item 5). A null
   * config keeps the legacy sibling-only read byte for byte.
   *
   * @throws IOException when a file is missing or unreadable
   * @throws IllegalArgumentException when a file does not hold what a W42 chain needs
   */
  public static GenesisPParams.Inputs readSiblings(
      Path shelleyGenesisFile, ShelleyGenesis shelley, NodeConfigFile nodeConfig)
      throws IOException {
    return parse(
        shelley,
        read(
            shelleyGenesisFile,
            NodeConfigFile.ALONZO_GENESIS_FILE,
            ALONZO_FILE,
            NodeConfigFile.ALONZO_GENESIS_HASH,
            nodeConfig),
        read(
            shelleyGenesisFile,
            NodeConfigFile.CONWAY_GENESIS_FILE,
            ConwayGenesis.FILE_NAME,
            NodeConfigFile.CONWAY_GENESIS_HASH,
            nodeConfig),
        read(
            shelleyGenesisFile,
            NodeConfigFile.DIJKSTRA_GENESIS_FILE,
            DijkstraGenesis.FILE_NAME,
            NodeConfigFile.DIJKSTRA_GENESIS_HASH,
            nodeConfig));
  }

  /**
   * The Dijkstra tail entries (31-53, update keys 34-56) of the staged dijkstra genesis beside
   * {@code shelleyGenesisFile} ({@link GenesisPParams#dijkstraTail} of {@link #dijkstra(String)}),
   * for a Conway-born chain that widens to the 54-field Dijkstra shape at its governance hard
   * fork. Empty when no dijkstra genesis is staged/readable beside the shelley genesis, or when
   * the staged document is not a 24-key W42/W49 genesis {@link #dijkstra(String)} accepts (the
   * caller then widens with the empty tail). A declared genesis-hash mismatch still throws.
   *
   * @throws IOException when a staged file cannot be read
   */
  public static java.util.Optional<List<byte[]>> dijkstraTailEntries(
      Path shelleyGenesisFile, NodeConfigFile nodeConfig) throws IOException {
    Path file =
        nodeConfig == null
            ? (shelleyGenesisFile == null
                ? null
                : shelleyGenesisFile.resolveSibling(DijkstraGenesis.FILE_NAME))
            : nodeConfig.resolveDijkstraGenesisFile(DijkstraGenesis.FILE_NAME, shelleyGenesisFile);
    if (file == null || !Files.isReadable(file)) {
      return java.util.Optional.empty();
    }
    String json =
        nodeConfig == null
            ? Files.readString(file)
            : new String(
                nodeConfig.readDijkstraGenesisBytes(DijkstraGenesis.FILE_NAME, shelleyGenesisFile),
                java.nio.charset.StandardCharsets.UTF_8);
    try {
      return java.util.Optional.of(GenesisPParams.dijkstraTail(dijkstra(json)));
    } catch (NodeConfigFile.GenesisHashMismatchException mismatch) {
      throw mismatch;
    } catch (RuntimeException notAW42Document) {
      return java.util.Optional.empty();
    }
  }

  private static String read(Path shelleyGenesisFile, String name) throws IOException {
    Path file = shelleyGenesisFile.resolveSibling(name);
    if (!Files.isReadable(file)) {
      throw new IOException(name + " is missing beside the shelley genesis");
    }
    return Files.readString(file);
  }

  private static String read(
      Path shelleyGenesisFile,
      String fileKey,
      String defaultName,
      String hashKey,
      NodeConfigFile nodeConfig)
      throws IOException {
    if (nodeConfig == null) {
      return read(shelleyGenesisFile, defaultName);
    }
    if (NodeConfigFile.DIJKSTRA_GENESIS_HASH.equals(hashKey)) {
      // cardano-config 5: Protocol.DijkstraGenesisFile (format 4 Testing location accepted).
      return new String(
          nodeConfig.readDijkstraGenesisBytes(defaultName, shelleyGenesisFile),
          java.nio.charset.StandardCharsets.UTF_8);
    }
    return new String(
        nodeConfig.readGenesisBytes(fileKey, defaultName, shelleyGenesisFile, hashKey),
        java.nio.charset.StandardCharsets.UTF_8);
  }

  /**
   * WB-11: read the alonzo + conway siblings of {@code shelleyGenesisFile} for a Conway-born chain
   * (no dijkstra genesis staged).
   *
   * @throws IOException when a file is missing or unreadable
   * @throws IllegalArgumentException when a file does not hold what a Conway chain needs
   */
  public static GenesisPParams.Inputs readConwaySiblings(
      Path shelleyGenesisFile, ShelleyGenesis shelley) throws IOException {
    return readConwaySiblings(shelleyGenesisFile, shelley, null);
  }

  /**
   * As {@link #readConwaySiblings(Path, ShelleyGenesis)}, resolving through the located node
   * config first and failing closed on a declared hash mismatch (see {@link
   * #readSiblings(Path, ShelleyGenesis, NodeConfigFile)}).
   *
   * @throws IOException when a file is missing or unreadable
   * @throws IllegalArgumentException when a file does not hold what a Conway chain needs
   */
  public static GenesisPParams.Inputs readConwaySiblings(
      Path shelleyGenesisFile, ShelleyGenesis shelley, NodeConfigFile nodeConfig)
      throws IOException {
    return parseConway(
        shelley,
        read(
            shelleyGenesisFile,
            NodeConfigFile.ALONZO_GENESIS_FILE,
            ALONZO_FILE,
            NodeConfigFile.ALONZO_GENESIS_HASH,
            nodeConfig),
        read(
            shelleyGenesisFile,
            NodeConfigFile.CONWAY_GENESIS_FILE,
            ConwayGenesis.FILE_NAME,
            NodeConfigFile.CONWAY_GENESIS_HASH,
            nodeConfig));
  }

  /** As {@link #readSiblings}, from the text of the files. */
  public static GenesisPParams.Inputs parse(
      ShelleyGenesis shelley, String alonzoJson, String conwayJson, String dijkstraJson) {
    return new GenesisPParams.Inputs(
        shelleyFields(shelley),
        alonzoParams(alonzoJson),
        extraCostModels(
            alonzoJson, DijkstraGenesis.parse(dijkstraJson).prototype() == LeiosPrototype.W49),
        conwayParams(conwayJson),
        conwayExtras(conwayJson),
        dijkstra(dijkstraJson));
  }

  /**
   * WB-11: the inputs of a Conway-born chain (no dijkstra genesis staged): shelley plus the alonzo
   * cost models plus the conway governance keys. The alonzo file is required here — the Alonzo
   * translation seeds the PlutusV1 models from it — unlike {@link #readSiblings}, this never
   * touches a dijkstra genesis.
   */
  public static GenesisPParams.Inputs parseConway(
      ShelleyGenesis shelley, String alonzoJson, String conwayJson) {
    return new GenesisPParams.Inputs(
        shelleyFields(shelley),
        alonzoParams(alonzoJson),
        extraCostModels(alonzoJson, false),
        conwayParams(conwayJson),
        conwayExtras(conwayJson),
        null);
  }

  // ---------------------------------------------------------------------------------- shelley

  static GenesisPParams.Shelley shelleyFields(ShelleyGenesis g) {
    Map<String, Long> s = g.pparamScalars();
    return new GenesisPParams.Shelley(
        scalar(s, "txFeePerByte"),
        scalar(s, "txFeeFixed"),
        scalar(s, "maxBlockBodySize"),
        scalar(s, "maxTxSize"),
        scalar(s, "maxBlockHeaderSize"),
        scalar(s, "stakeAddressDeposit"),
        scalar(s, "stakePoolDeposit"),
        scalar(s, "eMax"),
        g.nOpt(),
        g.a0(),
        g.rho(),
        g.tau(),
        g.decentralisationRatio(),
        g.protocolMajor(),
        g.protocolMinor(),
        s.getOrDefault("minUTxOValue", 0L),
        scalar(s, "minPoolCost"));
  }

  private static long scalar(Map<String, Long> s, String key) {
    Long v = s.get(key);
    if (v == null) {
      throw new IllegalArgumentException("shelley-genesis: missing protocolParams " + key);
    }
    return v;
  }

  // ----------------------------------------------------------------------------------- alonzo

  static HardForkPParams.AlonzoGenesisParams alonzoParams(String json) {
    Map<?, ?> g = object(DiagnosticsJson.parse(json), "alonzo-genesis");
    Map<?, ?> prices = object(require(g, "executionPrices"), "executionPrices");
    Map<?, ?> tx = object(require(g, "maxTxExUnits"), "maxTxExUnits");
    Map<?, ?> block = object(require(g, "maxBlockExUnits"), "maxBlockExUnits");
    Map<?, ?> models = object(require(g, "costModels"), "costModels");
    long[] v1 =
        costModel(
            require(models, "PlutusV1"),
            CostModels.PLUTUS_V1,
            "costModels.PlutusV1",
            false,
            false);
    byte[] v1Map = new CostModels(Map.of(CostModels.PLUTUS_V1, v1)).encodeCbor();
    return new HardForkPParams.AlonzoGenesisParams(
        uint(require(g, "lovelacePerUTxOWord"), "lovelacePerUTxOWord"),
        v1Map,
        ratio(either(prices, "priceMemory", "prMem")),
        ratio(either(prices, "priceSteps", "prSteps")),
        exUnit(either(tx, "memory", "exUnitsMem"), "maxTxExUnits.memory"),
        exUnit(either(tx, "steps", "exUnitsSteps"), "maxTxExUnits.steps"),
        exUnit(either(block, "memory", "exUnitsMem"), "maxBlockExUnits.memory"),
        exUnit(either(block, "steps", "exUnitsSteps"), "maxBlockExUnits.steps"),
        uint(require(g, "maxValueSize"), "maxValueSize"),
        uint(require(g, "collateralPercentage"), "collateralPercentage"),
        uint(require(g, "maxCollateralInputs"), "maxCollateralInputs"));
  }

  /** {@code extraConfig.costModels}: language to vector; empty when the file has none. */
  static Map<Integer, long[]> extraCostModels(String json, boolean w49) {
    Map<?, ?> g = object(DiagnosticsJson.parse(json), "alonzo-genesis");
    Map<Integer, long[]> out = new TreeMap<>();
    if (g.get("extraConfig") instanceof Map<?, ?> extra
        && extra.get("costModels") instanceof Map<?, ?> models) {
      for (Map.Entry<?, ?> e : models.entrySet()) {
        int language =
            switch (String.valueOf(e.getKey())) {
              case "PlutusV1" -> CostModels.PLUTUS_V1;
              case "PlutusV2" -> CostModels.PLUTUS_V2;
              case "PlutusV3" -> CostModels.PLUTUS_V3;
              case "PlutusV4" -> CostModels.PLUTUS_V4;
              // CN61: AlonzoExtraConfig is read leniently (parseCostModels True): only the known
              // language keys are looked up, so an unknown one (the "Unknown" bucket, PlutusV5, any
              // other key) is not an error. bean keeps no cost model for a language it cannot run.
              default -> -1;
            };
        if (language < 0) {
          continue;
        }
        out.put(
            language,
            costModel(e.getValue(), language, "extraConfig.costModels." + e.getKey(), w49, true));
      }
    }
    return out;
  }

  // ----------------------------------------------------------------------------------- conway

  static HardForkPParams.ConwayGenesisParams conwayParams(String json) {
    ConwayGenesis c = ConwayGenesis.parse(json);
    if (!c.ratifyCapable() || c.govActionLifetime() < 0) {
      throw new IllegalArgumentException("conway-genesis lacks the voting thresholds or lifetime");
    }
    return new HardForkPParams.ConwayGenesisParams(
        c.poolVotingThresholds(),
        c.dRepVotingThresholds(),
        c.committeeMinSize(),
        c.committeeMaxTermLength(),
        c.govActionLifetime(),
        c.govActionDeposit(),
        c.dRepDeposit(),
        c.dRepActivity());
  }

  /** {@code costModelInitParamCount PlutusV3}: the length of conway-genesis' V3 array. */
  private static final int CONWAY_V3_ARRAY_COUNT = 251;

  static GenesisPParams.ConwayExtras conwayExtras(String json) {
    Map<?, ?> g = object(DiagnosticsJson.parse(json), "conway-genesis");
    long[] v3 = vector(require(g, "plutusV3CostModel"), "plutusV3CostModel");
    // CN27: parseCostModelAsArray False PlutusV3 -> guardNumberOfParameters: exactly
    // costModelInitParamCount PlutusV3 = 251 values (Plutus/CostModels.hs:185-203).
    if (v3.length != CONWAY_V3_ARRAY_COUNT) {
      throw new IllegalArgumentException(
          "conway-genesis plutusV3CostModel: Number of parameters supplied "
              + v3.length
              + " does not match the expected number of "
              + CONWAY_V3_ARRAY_COUNT);
    }
    return new GenesisPParams.ConwayExtras(ratio(require(g, "minFeeRefScriptCostPerByte")), v3);
  }

  // ---------------------------------------------------------------------------------- dijkstra

  static GenesisPParams.Dijkstra dijkstra(String json) {
    DijkstraGenesis d = DijkstraGenesis.parse(json);
    if ((d.prototype() != LeiosPrototype.W42 && d.prototype() != LeiosPrototype.W49)
        || d.leios().isEmpty()
        || d.w41().isEmpty()) {
      throw new IllegalArgumentException(
          "dijkstra-genesis is not a 24-key W42/W49 document (" + d.topLevelKeys() + " keys)");
    }
    Map<?, ?> m = object(DiagnosticsJson.parse(json), "dijkstra-genesis");
    DijkstraGenesis.LeiosGenesisParams l = d.leios().get();
    DijkstraGenesis.W41GenesisParams w = d.w41().get();
    Object leverage = m.get("maxPledgeLeverage");
    return new GenesisPParams.Dijkstra(
        d.maxRefScriptSizePerBlock(),
        d.maxRefScriptSizePerTx(),
        uint(require(m, "refScriptCostStride"), "refScriptCostStride"),
        ratio(require(m, "refScriptCostMultiplier")),
        leverage == null ? Optional.empty() : Optional.of(ratio(leverage)),
        ratio(require(m, "minPoolMargin")),
        new GenesisPParams.Leios(
            l.announcementPeriodMs(),
            l.votePeriodMs(),
            l.diffusionPeriodMs(),
            l.committeeSize(),
            l.quorumThreshold(),
            l.maxEndorserBlockReferencesSize(),
            l.maxEndorserBlockTxsSize(),
            l.maxEndorserBlockExecutionUnitsMemory(),
            l.maxEndorserBlockExecutionUnitsSteps(),
            l.maxRefScriptSizePerEndorserBlock()),
        w.plutusV4CostModel().stream().mapToLong(Long::longValue).toArray(),
        w.pparamsValues());
  }

  // ------------------------------------------------------------------------------------ helpers

  private static Object either(Map<?, ?> m, String a, String b) {
    Object v = m.get(a);
    return v != null ? v : require(m, b);
  }

  private static Object require(Map<?, ?> m, String key) {
    Object v = m.get(key);
    if (v == null) {
      throw new IllegalArgumentException("genesis: missing required field '" + key + "'");
    }
    return v;
  }

  private static Map<?, ?> object(Object o, String what) {
    if (o instanceof Map<?, ?> m) {
      return m;
    }
    throw new IllegalArgumentException(what + " must be a JSON object");
  }

  private static long uint(Object o, String what) {
    if (o instanceof Long l && l >= 0) {
      return l;
    }
    throw new IllegalArgumentException(what + " must be a non-negative integer, got " + o);
  }

  /**
   * CN63: a genesis ExUnits field, a {@code Word64} upstream ({@code checkWord64Bounds}, {@code
   * Plutus/ExUnits.hs:126-130}: 0 to 2^64-1). bean holds execution units in a signed {@code long}
   * and compares them signed, so a limit above {@code 2^63-1} is held at {@link Long#MAX_VALUE}: no
   * transaction can use more, and wrapping it to a negative would refuse every transaction. The
   * JSON reader keeps an integer above {@code Long.MAX_VALUE} as a {@link Double}, so only the
   * range is judged there (a value that is not whole or above 2^64 is refused); the exact digits
   * cannot matter once the limit is held at the maximum.
   */
  private static long exUnit(Object o, String what) {
    if (o instanceof Double d) {
      if (d >= 9.223372036854775807E18 && d == Math.rint(d) && d <= 1.8446744073709552E19) {
        return Long.MAX_VALUE;
      }
    } else if (o instanceof java.math.BigInteger b
        && b.signum() >= 0
        && b.bitLength() <= 64) {
      return b.bitLength() <= 63 ? b.longValue() : Long.MAX_VALUE;
    }
    return uint(o, what);
  }

  private static long[] costModel(
      Object o, int language, String what, boolean w49, boolean lenient) {
    if (o instanceof List<?>) {
      return vector(o, what);
    }
    if (o instanceof Map<?, ?> m) {
      return namedCostModel(m, language, what, w49, lenient);
    }
    throw new IllegalArgumentException(what + " must be an array or object of integers, got " + o);
  }

  private static long[] namedCostModel(
      Map<?, ?> m, int language, String what, boolean w49, boolean lenient) {
    int expectedCount =
        switch (language) {
          case CostModels.PLUTUS_V1 -> 166;
          case CostModels.PLUTUS_V2 -> 175;
          case CostModels.PLUTUS_V3 -> 251;
          // costModelInitParamCount PlutusV4: 251 below rc-2026w49, 369 from the re-tagged
          // ledger (cardano-ledger 7e72138b4). The dijkstra-genesis document's generation
          // decides, the same source as the array form.
          case CostModels.PLUTUS_V4 ->
              DijkstraGenesis.W41GenesisParams.plutusV4CostModelParams(w49);
          default ->
              throw new IllegalArgumentException(
                  what + ": unknown cost-model language " + language);
        };
    PlutusLanguage plutusLang =
        switch (language) {
          case CostModels.PLUTUS_V1 -> PlutusLanguage.PLUTUS_V1;
          case CostModels.PLUTUS_V2 -> PlutusLanguage.PLUTUS_V2;
          default -> PlutusLanguage.PLUTUS_V3;
        };
    // The legacy on-chain lengths (166/175/251, every file up to the preview era), the deployed
    // frozen-history lengths (332/332/350: the v8-preview files name every parameter plutus
    // 1.71 knew) and the current enum lengths (plutus 1.73: 351/351/369): a named map is exactly
    // one of those, never anything in between. A 175-entry PlutusV1 map is a corrupt file, not a
    // new shape - the count pins the flat vector order, so it stays exact. PlutusV4 has no
    // alternative: the dijkstra-genesis document's generation decides its count alone, so a
    // 369-name map must stay refused below rc-2026w49 even though the V3 enum now has 369 names.
    int orderCount = CostModelParamOrder.names(plutusLang).size();
    int deployedCount =
        switch (language) {
          // The lengths of AuthoritativeCostModels.VAN_ROSSEM_V1/V2/V3, the frozen plutus 1.71
          // vectors that the deployed history (and every v8-preview file) is spelled in.
          case CostModels.PLUTUS_V1, CostModels.PLUTUS_V2 -> 332;
          case CostModels.PLUTUS_V3 -> 350;
          default -> expectedCount;
        };
    boolean generationOnly = language == CostModels.PLUTUS_V4;
    int count;
    if (m.size() == expectedCount) {
      count = expectedCount;
    } else if (!generationOnly && m.size() == deployedCount) {
      count = deployedCount;
    } else if (!generationOnly && m.size() == orderCount) {
      count = orderCount;
    } else if (lenient && !generationOnly && m.size() > expectedCount) {
      // CN62 (PlutusV4 stays exact: its count is the dijkstra-genesis generation's, a documented
      // bean posture the surplus rule must not blur): extraConfig is read leniently (parseCostModels True skips guardNumberOfParameters):
      // costModelFromMap looks up the expected names one by one and ignores any surplus key.
      count = expectedCount;
    } else {
      throw new IllegalArgumentException(
          what
              + ": Number of parameters supplied "
              + m.size()
              + " does not match the expected number of "
              + expectedCount
              + (generationOnly ? "" : ", " + deployedCount + " or " + orderCount));
    }
    List<String> names = CostModelParamOrder.names(plutusLang).subList(0, count);
    long[] out = new long[count];
    for (int i = 0; i < count; i++) {
      String canonical = names.get(i);
      Object val = language == CostModels.PLUTUS_V1 ? v1Value(m, canonical) : m.get(canonical);
      if (val == null) {
        throw new IllegalArgumentException(
            what + ": Parameter name missing from cost model: " + canonical);
      }
      if (!(val instanceof Number n)) {
        throw new IllegalArgumentException(what + "." + canonical + " is not an integer");
      }
      // Upstream aeson reads an Int64: whole-valued 5.0 / 1e3 pass, 5.5 is refused (ZD219).
      out[i] = wholeLong(n, what + "." + canonical);
    }
    return out;
  }

  /**
   * The V1 value for {@code canonical}: the legacy genesis spelling first (the preview-era files
   * name six builtins the old way: {@code blake2b-*} / {@code verifySignature-*}), then the
   * canonical one (the v8-preview files use the enum spellings throughout). Both spellings of one
   * parameter can never alias another parameter's entry: the count above pins the map size, so a
   * file carrying both spellings is still missing some other parameter and fails on it.
   */
  private static Object v1Value(Map<?, ?> m, String canonical) {
    String legacy = alonzoV1ParamName(canonical);
    Object val = m.get(legacy);
    return val != null || legacy.equals(canonical) ? val : m.get(canonical);
  }

  private static String alonzoV1ParamName(String name) {
    return switch (name) {
      case "blake2b_256-cpu-arguments-intercept" -> "blake2b-cpu-arguments-intercept";
      case "blake2b_256-cpu-arguments-slope" -> "blake2b-cpu-arguments-slope";
      case "blake2b_256-memory-arguments" -> "blake2b-memory-arguments";
      case "verifyEd25519Signature-cpu-arguments-intercept" ->
          "verifySignature-cpu-arguments-intercept";
      case "verifyEd25519Signature-cpu-arguments-slope" -> "verifySignature-cpu-arguments-slope";
      case "verifyEd25519Signature-memory-arguments" -> "verifySignature-memory-arguments";
      default -> name;
    };
  }

  /** {@code n} as an Int64 the way aeson reads one: whole-valued decimals pass, fractions fail. */
  static long wholeLong(Number n, String what) {
    try {
      return com.zw3rk.bean.diagnostics.phase2.CostModelNumbers.exactLong(n, what);
    } catch (IllegalArgumentException e) {
      throw new IllegalArgumentException(what + " is not an integer (" + n + ")", e);
    }
  }

  private static long[] vector(Object o, String what) {
    if (!(o instanceof List<?> list)) {
      throw new IllegalArgumentException(what + " must be an array of integers");
    }
    long[] out = new long[list.size()];
    for (int i = 0; i < out.length; i++) {
      if (!(list.get(i) instanceof Number n)) {
        throw new IllegalArgumentException(what + "[" + i + "] is not an integer");
      }
      out[i] = wholeLong(n, what + "[" + i + "]");
    }
    return out;
  }

  /** A non-negative rational: a JSON decimal or integer, or {@code {numerator, denominator}}. */
  static Ratio ratio(Object o) {
    if (o instanceof Map<?, ?> m) {
      return new Ratio(
          BigInteger.valueOf(uint(require(m, "numerator"), "numerator")),
          BigInteger.valueOf(uint(require(m, "denominator"), "denominator")));
    }
    if (o instanceof Long l && l >= 0) {
      return Ratio.ofLong(l);
    }
    if (o instanceof BigDecimal d && d.signum() >= 0) {
      BigDecimal s = d.stripTrailingZeros();
      return s.scale() <= 0
          ? new Ratio(s.toBigIntegerExact(), BigInteger.ONE)
          : new Ratio(s.unscaledValue(), BigInteger.TEN.pow(s.scale()));
    }
    throw new IllegalArgumentException("not a non-negative rational: " + o);
  }
}
