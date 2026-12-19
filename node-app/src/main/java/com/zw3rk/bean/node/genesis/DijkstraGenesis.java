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

import com.zw3rk.bean.consensus.leios.LeiosParams;
import com.zw3rk.bean.diagnostics.json.DiagnosticsJson;
import com.zw3rk.bean.ledger.conway.CostModels;
import com.zw3rk.bean.ledger.conway.DijkstraW41Parameters;
import com.zw3rk.bean.ledger.conway.LeiosPrototype;
import com.zw3rk.bean.ledger.conway.ProtocolParams;
import com.zw3rk.bean.ledger.conway.Ratio;
import com.zw3rk.bean.node.NodeConfigFile;
import java.io.IOException;
import java.math.BigDecimal;
import java.math.BigInteger;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * {@code dijkstra-genesis.json} — the Dijkstra-era genesis, and the network's own declaration of
 * which <b>Leios prototype generation</b> it runs.
 *
 * <p>The file is part of the pinned config set the supervisor fetches from the authoring
 * repository, so it <em>is</em> the network's configuration and cannot drift from it. That is the
 * whole reason the generation is read from here rather than from a hand-set flag. It resolves as a
 * SIBLING of {@code --shelley-genesis}, the convention the musashi supervisor and the upstream
 * testnet config already use for {@code conway-genesis.json}.
 *
 * <pre>
 *   w35  { maxRefScriptSizePerBlock, maxRefScriptSizePerTx, refScriptCostMultiplier,
 *          refScriptCostStride }                                            (143 bytes, verbatim)
 *
 *   w36  … the same four, plus minPoolMargin, plutusV4CostModel, and the NINE required Leios
 *          parameters (leiosAnnouncementPeriodLength, leiosVotePeriodLength,
 *          leiosDiffusionPeriodLength, leiosCommitteeSize, leiosQuorumStakeThreshold,
 *          maxEndorserBlockReferencesSize, maxEndorserBlockTxsSize,
 *          maxEndorserBlockExecutionUnits, maxRefScriptSizePerEndorserBlock)
 *
 *   w41  … the w36 document, plus EIGHT more required parameters (perasMinCandidateBlockAge,
 *          perasHealingFactor, perasCertBoost, perasTargetCommitteeSize, perasBootstrapRound,
 *          perasQuorumThresholdSafetyMargin, refInputsCostPerMultiAssetPolicy (W42) /
 *          refInputsCostPerMultiAssetByte (W49, cardano-ledger #6263),
 *          refInputsCostPerDatumByte)
 *
 *   w49  … the w42 document with ONE key renamed: {@code refInputsCostPerMultiAssetPolicy} is
 *          {@code refInputsCostPerMultiAssetByte} (cardano-ledger #6290, cardano-cli #1490;
 *          dijkstra.cddl {@code ? 55 : coin}). The served parameter (index 55) is unchanged, so
 *          the value is read the same way; only the genesis key — and hence the generation the
 *          document declares — differs. A document carrying both keys, or neither, is refused.
 * </pre>
 *
 * <p>The document is upstream's {@code UpgradeDijkstraPParams} (cardano-ledger {@code
 * 1587f21a7d1306dc590c2749a5c66232ef66aad0}, {@code
 * eras/dijkstra/impl/src/Cardano/Ledger/Dijkstra/Genesis.hs} wrapping {@code PParams.hs:337-379});
 * all nine Leios keys are parsed there with {@code .:}, i.e. REQUIRED. A file carrying some but not
 * all of them is a corrupt config. This reader says so instead of guessing.
 *
 * <p>The generation is the top-level key count plus which multi-asset key the document carries, not
 * a sentinel: 24 keys is W42 with {@code refInputsCostPerMultiAssetPolicy} and W49 with {@code
 * refInputsCostPerMultiAssetByte} ({@link #multiAssetByteKey}). Any other count parses when the
 * groups it does carry are well formed, and {@link #prototype()} then refuses it. The four
 * ref-script caps are such a document: they are not a Leios generation. W35, W36 and W41 are not
 * generations this node arms.
 *
 * <p>rc-2026w41 adds a second group the same way: cardano-ledger {@code
 * 505fa72260632fca6df33e18e18719730bf9a460} {@code PParams.hs:442-468} parses the eight keys with
 * {@code .:} ({@code perasBootstrapRound} is a {@code StrictMaybe Word32}: the key is required, its
 * value may be {@code null}), and the live w40a line ({@code d93c6546} {@code :361-379}) has none
 * of them. All eight together with the nine Leios keys is the 24-key W42 document. rc-2026w49 keeps
 * the eight in the same positions and renames the seventh to {@code refInputsCostPerMultiAssetByte}
 * (cardano-ledger <a href="https://github.com/IntersectMBO/cardano-ledger/pull/6263">#6263</a>).
 * Some of the eight, a mix of both spellings, or the eight without the nine, is refused by name.
 * The class that holds those eight values is still named {@code W41GenesisParams}.
 *
 * <p>bean models only what it consumes. The ref-script cost parameters and {@code minPoolMargin}
 * are read by nothing here, so they are not modelled and their absence or renaming cannot stop bean
 * from booting; the nine Leios values are, and they are strict. The PlutusV4 cost model is modelled
 * under rc-2026w41 only ({@link W41GenesisParams#plutusV4CostModel}): read strictly and converted
 * to the cost models the Conway to Dijkstra translation leaves ({@link
 * W41GenesisParams#costModelsAtTranslation}), which a Conway-born from-genesis boot applies when a
 * hard fork takes it into Dijkstra ({@code GenesisParamState}); a w36 document reads as before.
 *
 * <p>DIJKSTRA-PP31-FROMGENESIS: the two reference-script CAPS are modelled. {@code
 * maxRefScriptSizePerBlock} (update key 34, served index 31) bounds a block body and {@code
 * maxRefScriptSizePerTx} (key 35, index 32) a transaction; upstream's {@code
 * upgradeDijkstraPParams} seeds both from this file. A from-genesis node has no other source for
 * them, so without them its forge budget and admission fell back to Conway's constants. Each is
 * {@link ProtocolParams#MAX_REF_SCRIPT_SIZE_PER_BLOCK_UNSET} ({@code -1}) when the file omits it,
 * which keeps that fallback; a value that is present must be a non-negative number.
 */
public record DijkstraGenesis(
    Optional<LeiosGenesisParams> leios,
    long maxRefScriptSizePerBlock,
    long maxRefScriptSizePerTx,
    Optional<W41GenesisParams> w41,
    int topLevelKeys,
    boolean multiAssetByteKey) {

  /** The file name, resolved as a sibling of the shelley genesis. */
  public static final String FILE_NAME = "dijkstra-genesis.json";

  /**
   * The nine Leios protocol parameters, in their genesis units. <b>The three periods are
   * MILLISECONDS</b> ({@code Milliseconds32} upstream). {@link LeiosParams} keeps them exactly and
   * adds the slot counts and the certification gap derived from them — {@link #leiosParams} is the
   * one place that conversion happens.
   */
  public record LeiosGenesisParams(
      long announcementPeriodMs,
      long votePeriodMs,
      long diffusionPeriodMs,
      long committeeSize,
      Ratio quorumThreshold,
      long maxEndorserBlockReferencesSize,
      long maxEndorserBlockTxsSize,
      long maxEndorserBlockExecutionUnitsMemory,
      long maxEndorserBlockExecutionUnitsSteps,
      long maxRefScriptSizePerEndorserBlock) {}

  /**
   * The eight rc-2026w41 parameters, in their genesis units (update keys 49-56, appended to the
   * served {@code PParams} array as entries 46-53). Upstream types, {@code PParams.hs:427-434} at
   * {@code 505fa722}: {@code SlotInterval}, {@code PositiveInterval}, {@code Word16}, {@code
   * Word16}, {@code StrictMaybe Word32}, {@code UnitInterval}, {@code Coin}, {@code CoinPerByte}.
   * Read and range-checked here; no ledger rule consumes them. {@link #pparamsValues} gives the
   * initial protocol parameters they seed.
   *
   * <p>Beside the eight, the PlutusV4 cost model: a key of the w36 document too, which bean reads
   * only under rc-2026w41 (Plutus V4 is that generation's ledger language). {@link
   * #costModelsAtTranslation} gives the Dijkstra cost models it seeds upstream; a Conway-born
   * from-genesis boot applies them at its Dijkstra hard fork ({@code GenesisParamState}).
   *
   * @param perasBootstrapRound empty for the genesis's {@code null}
   * @param refInputsCostPerMultiAssetPolicy the multi-asset reference-input cost ({@code Coin},
   *     served index 55), read from {@code refInputsCostPerMultiAssetPolicy} before the rc-2026w49
   *     rename and from {@code refInputsCostPerMultiAssetByte} after; the component keeps the
   *     pre-rename name so its readers do not churn with the genesis key
   * @param plutusV4CostModel the {@code plutusV4CostModel} vector: exactly {@link
   *     #plutusV4CostModelParams} {@code Int64} values for the document's generation (251 under
   *     rc-2026w42, 369 under rc-2026w49), in PlutusV4's parameter-name order, which is PlutusV3's
   */
  public record W41GenesisParams(
      long perasMinCandidateBlockAge,
      Ratio perasHealingFactor,
      int perasCertBoost,
      int perasTargetCommitteeSize,
      java.util.OptionalLong perasBootstrapRound,
      Ratio perasQuorumThresholdSafetyMargin,
      long refInputsCostPerMultiAssetByte,
      long refInputsCostPerDatumByte,
      List<Long> plutusV4CostModel) {

    /**
     * {@code costModelInitParamCount PlutusV4} of the rc-2026w42 ledger: the number of values a
     * genesis {@code plutusV4CostModel} must carry, 251 at cardano-ledger {@code 505fa722}, {@code
     * d93c6546}, the pin {@code a8202cd7f3} ({@code libs/cardano-ledger-core/src/Cardano/Ledger/
     * Plutus/CostModels.hs:233-241}) and the relays' {@code cardano-ledger-conway-1.22.1.0} ({@code
     * :231-239}). Upstream's comment says it will change until the Dijkstra hard fork.
     */
    public static final int PLUTUS_V4_COST_MODEL_PARAMS = 251;

    /**
     * {@code costModelInitParamCount PlutusV4} of the re-tagged rc-2026w49 ledger: 369, every
     * parameter of plutus 1.73's {@code PlutusLedgerApi.V4.ParamName} (cardano-ledger {@code
     * fa5547e6f}, "PlutusV4 genesis cost models take all 369 parameters of plutus 1.73", in the pin
     * {@code 7e72138b4}; {@code CostModels.hs:239-242}). The first {@value
     * #PLUTUS_V4_COST_MODEL_PARAMS} are the old vector and the rest append the PlutusV3 growth and
     * the batch-7 builtins.
     */
    public static final int PLUTUS_V4_COST_MODEL_PARAMS_W49 = 369;

    /**
     * How many values the genesis {@code plutusV4CostModel} of a generation carries: {@value
     * #PLUTUS_V4_COST_MODEL_PARAMS_W49} under rc-2026w49, {@value #PLUTUS_V4_COST_MODEL_PARAMS}
     * before it. The rc-2026w49 ledger parses the array strictly, so the previous 251-value
     * document is refused there, just as the 369-value one is below it.
     */
    public static int plutusV4CostModelParams(boolean w49) {
      return w49 ? PLUTUS_V4_COST_MODEL_PARAMS_W49 : PLUTUS_V4_COST_MODEL_PARAMS;
    }

    /**
     * Keeps the cost-model vector immutable and checks its length is a known generation's. The
     * exact length for the document's generation is enforced by the parser ({@link
     * #plutusV4CostModelParams}).
     */
    public W41GenesisParams {
      plutusV4CostModel = List.copyOf(plutusV4CostModel);
      int n = plutusV4CostModel.size();
      if (n != PLUTUS_V4_COST_MODEL_PARAMS && n != PLUTUS_V4_COST_MODEL_PARAMS_W49) {
        throw new IllegalArgumentException(
            "plutusV4CostModel must carry "
                + PLUTUS_V4_COST_MODEL_PARAMS
                + " (rc-2026w42) or "
                + PLUTUS_V4_COST_MODEL_PARAMS_W49
                + " (rc-2026w49) values, got "
                + n);
      }
    }

    /**
     * The Dijkstra {@code cost_models} the Conway to Dijkstra translation leaves: the Conway cost
     * models {@code conwayCostModels} with this genesis's PlutusV4 vector under language 3, which
     * replaces a language-3 vector the Conway map may already hold and keeps every other language
     * byte for byte. That is {@code upgradeDijkstraPParams}'s {@code dppCostModels} (cardano-ledger
     * {@code 505fa722} {@code eras/dijkstra/impl/src/Cardano/Ledger/Dijkstra/PParams.hs:616-626}:
     * {@code updateCostModels old (CostModelsUpdate . mkCostModels $ Map.singleton PlutusV4 new)};
     * {@code d93c6546} and the pin {@code a8202cd7f3} {@code :495-505}), through {@link
     * CostModels#updateEncoded}, bean's {@code updateCostModels}.
     *
     * <p><b>Where it applies.</b> A Conway-born from-genesis boot ({@code GenesisParamState}, from
     * {@code FromGenesisParamFollower.dijkstraCostModels}) applies it from the first epoch at
     * Dijkstra's major, to the parameters its mempool, block validator and N2C serving read. Before
     * that, a governance-forked chain such as magic 164 carried no PlutusV4 model, so the first
     * PlutusV4 guard (slot 1295588, 2026-12-17) failed collection and script integrity. A snapshot
     * boot takes the cost models, language 3 included, from the Dijkstra
     * parameters of the snapshot, which the Haskell node has already translated ({@code
     * SnapshotLoader.loadProtocolParams} and {@code protocolParamsFromArray}, index 15, through
     * {@link CostModels#decode}, which keeps every {@code Word8} language). A from-genesis boot
     * seeds no genesis cost model for any language: {@code ShelleyGenesis.protocolParams}, the base
     * of its mempool and Leios EB gate, carries {@link CostModels#EMPTY}, and {@code
     * ConwayGenesis.conwayPParams}, RATIFY's array, an empty map; phase 2 there costs every
     * language with the variant-E default. Seeding this map into those parameters under rc-2026w41
     * is the wire-in named for Plutus V4 step L5.
     *
     * @param conwayCostModels the Conway {@code cost_models} map as encoded in the parameters
     * @return the encoded Dijkstra {@code cost_models} map, languages in ascending order
     */
    public byte[] costModelsAtTranslation(byte[] conwayCostModels) {
      long[] v4 = plutusV4CostModel.stream().mapToLong(Long::longValue).toArray();
      byte[] update = new CostModels(Map.of(CostModels.PLUTUS_V4, v4)).encodeCbor();
      return CostModels.updateEncoded(conwayCostModels, update);
    }

    /**
     * These values as the initial rc-2026w41 protocol parameters: {@code upgradeDijkstraPParams}
     * copies each genesis value into the parameters as it is ({@code 505fa722} {@code
     * Dijkstra/PParams.hs:593-599, :657-664}; {@code Translation.hs:87-88}), entries 46-53 of the
     * served array ({@link DijkstraW41Parameters#arrayEntries}).
     *
     * @throws IllegalArgumentException when a value this reader took is outside its ledger type (a
     *     healing factor below {@code 1 % 10^19}, a ratio term past {@code Word64})
     */
    public DijkstraW41Parameters.Values pparamsValues() {
      return new DijkstraW41Parameters.Values(
          perasMinCandidateBlockAge,
          perasHealingFactor,
          perasCertBoost,
          perasTargetCommitteeSize,
          perasBootstrapRound,
          perasQuorumThresholdSafetyMargin,
          refInputsCostPerMultiAssetByte,
          refInputsCostPerDatumByte);
    }
  }

  /** The sentinel key whose presence declares {@code prototype-2026w36}. */
  private static final String SENTINEL = "leiosCommitteeSize";

  /** Every Leios key upstream marks required. All present or all absent; anything else throws. */
  private static final List<String> LEIOS_KEYS =
      List.of(
          "leiosAnnouncementPeriodLength",
          "leiosVotePeriodLength",
          "leiosDiffusionPeriodLength",
          SENTINEL,
          "leiosQuorumStakeThreshold",
          "maxEndorserBlockReferencesSize",
          "maxEndorserBlockTxsSize",
          "maxEndorserBlockExecutionUnits",
          "maxRefScriptSizePerEndorserBlock");

  /**
   * The seven fixed keys upstream added in rc-2026w41 (cardano-ledger {@code 505fa722} {@code
   * PParams.hs:460-467}). All present (with the nine Leios keys and exactly one of {@link
   * #MULTI_ASSET_KEYS}) or all absent; anything else throws.
   */
  private static final List<String> W41_KEYS =
      List.of(
          "perasMinCandidateBlockAge",
          "perasHealingFactor",
          "perasCertBoost",
          "perasTargetCommitteeSize",
          "perasBootstrapRound",
          "perasQuorumThresholdSafetyMargin",
          "refInputsCostPerDatumByte");

  /**
   * The eighth rc-2026w41 parameter under its two historical genesis key names: {@code
   * refInputsCostPerMultiAssetPolicy} (W42 and earlier) was renamed {@code
   * refInputsCostPerMultiAssetByte} for the rc-2026w49 Musashi respin (cardano-ledger #6290,
   * cardano-cli #1490). The served parameter (index 55, a Coin) is the same either way; which key
   * the document carries decides the generation (see {@link
   * com.zw3rk.bean.ledger.conway.LeiosPrototype#forDijkstraKeys}). Exactly one must be present when
   * the w41 group is.
   */
  private static final List<String> MULTI_ASSET_KEYS =
      List.of(
          com.zw3rk.bean.ledger.conway.LeiosPrototype.W42_MULTI_ASSET_POLICY_KEY,
          com.zw3rk.bean.ledger.conway.LeiosPrototype.W49_MULTI_ASSET_BYTE_KEY);

  /**
   * The generation this genesis declares, from {@link #topLevelKeys} and which multi-asset key it
   * carries: 24 keys is W49 with the {@code Byte} key, W42 with the {@code Policy} key. Any other
   * count is refused. A document that parses (the four ref-script caps, for example) is not thereby
   * a Leios generation.
   */
  public LeiosPrototype prototype() {
    return LeiosPrototype.forDijkstraKeys(topLevelKeys, multiAssetByteKey);
  }

  /**
   * The eight initial parameter entries (served indices 46–53) of a W42 genesis. A document with
   * any other key count is refused and does not carry them.
   *
   * @throws IllegalStateException when this document is not a 24-key W42 or W49 genesis
   */
  public DijkstraW41Parameters.Values parameterEntries() {
    if (topLevelKeys != LeiosPrototype.W42_GENESIS_KEYS
        || (prototype() != LeiosPrototype.W42 && prototype() != LeiosPrototype.W49)) {
      throw new IllegalStateException(
          "the rc-2026w41 parameter entries are read only from a 24-key W42 or W49 genesis, not "
              + topLevelKeys
              + " keys");
    }
    return w41.orElseThrow(
            () ->
                new IllegalStateException(
                    "a 24-key W42 or W49 genesis carries the eight rc-2026w41 parameter keys"))
        .pparamsValues();
  }

  /**
   * The eight initial parameter entries (served indices 46–53) of a 24-key W42 genesis. Kept for
   * callers that predate W49; new code prefers {@link #parameterEntries()}, which serves a W49
   * genesis too (the served entries are identical — only the genesis key was renamed).
   *
   * @throws IllegalStateException when this document is not {@link LeiosPrototype#W42}
   */
  public DijkstraW41Parameters.Values w42ParameterEntries() {
    if (prototype() != LeiosPrototype.W42) {
      throw new IllegalStateException(
          "the rc-2026w41 parameter entries are read only from a W42 genesis, not "
              + topLevelKeys
              + " keys");
    }
    return parameterEntries();
  }

  /**
   * The eight initial parameter entries (served indices 46–53) of a W49 genesis — the same eight
   * positions, with the per-multi-asset-byte cost basis at entry 52.
   *
   * @throws IllegalStateException when this document is not {@link LeiosPrototype#W49}
   */
  public DijkstraW41Parameters.Values w49ParameterEntries() {
    if (prototype() != LeiosPrototype.W49) {
      throw new IllegalStateException(
          "the rc-2026w49 parameter entries are read only from a W49 genesis, not "
              + topLevelKeys
              + " keys");
    }
    return parameterEntries();
  }

  /**
   * Read {@code dijkstra-genesis.json} from beside {@code shelleyGenesisFile}, or {@link
   * Optional#empty()} when there is no shelley genesis or no readable sibling. Absence is not a
   * generation: a {@code --leios} boot refuses it, and a boot without {@code --leios} stays {@code
   * NONE}.
   *
   * <p>An UNREADABLE or UNPARSABLE file is NOT treated as absent: it throws. Absence is a real
   * configuration ("no Dijkstra genesis"); a corrupt file is a mistake, and guessing a generation
   * for it would put bean on the wrong wire with no signal.
   */
  public static Optional<DijkstraGenesis> readSibling(Path shelleyGenesisFile) throws IOException {
    return readSibling(shelleyGenesisFile, null);
  }

  /**
   * As {@link #readSibling(Path)}, resolving through the located node config first (Item 4: a
   * {@code config.json} {@code DijkstraGenesisFile} wins over the fixed sibling name) and failing
   * closed on a declared {@code DijkstraGenesisHash} mismatch (Item 5). A null config keeps the
   * legacy sibling-only read. An explicitly named but unreadable file throws — the operator asked
   * for that file — while an absent default sibling still yields {@link Optional#empty()}.
   */
  public static Optional<DijkstraGenesis> readSibling(Path shelleyGenesisFile, NodeConfigFile config)
      throws IOException {
    boolean configured =
        config != null && config.textValue(NodeConfigFile.DIJKSTRA_GENESIS_FILE).isPresent();
    Path file =
        config == null
            ? (shelleyGenesisFile == null
                ? null
                : shelleyGenesisFile.resolveSibling(FILE_NAME))
            : config.resolveGenesisFile(
                NodeConfigFile.DIJKSTRA_GENESIS_FILE, FILE_NAME, shelleyGenesisFile);
    if (file == null || !Files.isReadable(file)) {
      if (configured) {
        throw new IOException(
            NodeConfigFile.DIJKSTRA_GENESIS_FILE + " names " + file + " which is not readable");
      }
      return Optional.empty();
    }
    try {
      byte[] bytes = Files.readAllBytes(file);
      NodeConfigFile.verifyGenesisHash(
          config, NodeConfigFile.DIJKSTRA_GENESIS_HASH, bytes, file.toString());
      String json = new String(bytes, java.nio.charset.StandardCharsets.UTF_8);
      DijkstraGenesis genesis = parse(json);
      warnAboutUnknownKeys(file, json);
      return Optional.of(genesis);
    } catch (RuntimeException e) {
      throw new IllegalArgumentException("unusable " + file + ": " + e.getMessage(), e);
    }
  }

  /**
   * The generation a {@code dijkstra-genesis.json} document positively declares, or empty when the
   * top-level key count is not 24. A caller that must not guess — the tag-19 registration tool —
   * refuses the empty result. A corrupt document still throws, as {@link #parse} does.
   */
  public static Optional<LeiosPrototype> recognisedPrototype(String json) {
    DijkstraGenesis genesis = parse(json);
    try {
      return Optional.of(genesis.prototype());
    } catch (IllegalArgumentException notASupportedCount) {
      return Optional.empty();
    }
  }

  /** The shelley-genesis file name the W51 date rule reads beside a dijkstra-genesis file. */
  public static final String SHELLEY_SIBLING = "shelley-genesis.json";

  /**
   * The generation a dijkstra-genesis file declares on its network, for the offline tools (the
   * wallet, the tag-19 key tool) that have files rather than a booted node: the key set ({@link
   * #prototype()}), lifted to W51 by {@link LeiosPrototype#forGenesis} when the network's
   * shelley-genesis — {@code shelleyGenesisFile}, or else {@value #SHELLEY_SIBLING} beside {@code
   * dijkstraGenesisFile} — is magic 164 with systemStart at or after 2026-12-18T00:00:00Z. No
   * readable shelley-genesis keeps the key-set reading (a --leios node boot refuses that case).
   *
   * @throws IOException when a named or present file cannot be read
   * @throws IllegalArgumentException when a document does not parse or declares no generation
   */
  public static LeiosPrototype generationOnNetwork(
      Path dijkstraGenesisFile, Path shelleyGenesisFile) throws IOException {
    LeiosPrototype keyLine =
        parse(Files.readString(dijkstraGenesisFile, java.nio.charset.StandardCharsets.UTF_8))
            .prototype();
    Path shelley =
        shelleyGenesisFile != null
            ? shelleyGenesisFile
            : dijkstraGenesisFile.toAbsolutePath().resolveSibling(SHELLEY_SIBLING);
    if (shelleyGenesisFile == null && !Files.isReadable(shelley)) {
      return keyLine;
    }
    ShelleyGenesis network =
        ShelleyGenesis.parse(Files.readString(shelley, java.nio.charset.StandardCharsets.UTF_8));
    return LeiosPrototype.forGenesis(keyLine, network.networkMagic(), network.systemStartInstant());
  }

  private static final System.Logger LOG = System.getLogger(DijkstraGenesis.class.getName());

  /**
   * Keys upstream reads that bean models no value for (the pin and w41 {@code PParams.hs} {@code
   * FromJSON}: {@code maxPledgeLeverage} optional, {@code minPoolMargin}, and {@code
   * plutusV4CostModel} before rc-2026w41, which models it); they are known, so not warned about.
   */
  private static final List<String> OTHER_KNOWN_KEYS =
      List.of("maxPledgeLeverage", "minPoolMargin", "plutusV4CostModel");

  /**
   * Owner ruling 2026-10-14, "Warn, keep running": a key bean does not know is ignored, as every
   * Haskell revision's {@code FromJSON} ignores an extra key, and ONE warning names it. Called once
   * per boot read, after a successful parse.
   */
  private static void warnAboutUnknownKeys(Path file, String json) {
    Map<?, ?> m = (Map<?, ?>) DiagnosticsJson.parse(json);
    List<String> unknown =
        m.keySet().stream()
            .map(String::valueOf)
            .filter(
                k ->
                    !LEIOS_KEYS.contains(k)
                        && !W41_KEYS.contains(k)
                        && !MULTI_ASSET_KEYS.contains(k)
                        && !W35_KEYS.contains(k)
                        && !OTHER_KNOWN_KEYS.contains(k))
            .sorted()
            .toList();
    if (!unknown.isEmpty()) {
      LOG.log(
          System.Logger.Level.WARNING,
          file
              + " carries keys this build does not know, ignored as the Haskell node ignores them: "
              + unknown);
    }
  }

  /** The w35 document's keys: upstream's ref-script parameters (see the class doc). */
  private static final List<String> W35_KEYS =
      List.of(
          "maxRefScriptSizePerBlock",
          "maxRefScriptSizePerTx",
          "refScriptCostMultiplier",
          "refScriptCostStride");

  /** Parse a {@code dijkstra-genesis.json} document. */
  public static DijkstraGenesis parse(String json) {
    Object root;
    try {
      root = DiagnosticsJson.parse(json);
    } catch (RuntimeException notJson) {
      throw new IllegalArgumentException("dijkstra-genesis is not JSON: " + notJson, notJson);
    }
    if (!(root instanceof Map<?, ?> m)) {
      throw new IllegalArgumentException("dijkstra-genesis must be a JSON object");
    }
    long perBlock = optionalCap(m, "maxRefScriptSizePerBlock");
    long perTx = optionalCap(m, "maxRefScriptSizePerTx");
    long present = LEIOS_KEYS.stream().filter(m::containsKey).count();
    long presentFixedW41 = W41_KEYS.stream().filter(m::containsKey).count();
    long presentMultiAsset = MULTI_ASSET_KEYS.stream().filter(m::containsKey).count();
    if (presentMultiAsset > 1) {
      throw new IllegalArgumentException(
          "dijkstra-genesis carries both multi-asset parameter keys "
              + MULTI_ASSET_KEYS
              + ", but upstream renamed one into the other: exactly one names the parameter");
    }
    long presentW41 = presentFixedW41 + presentMultiAsset;
    if (presentW41 != 0 && (presentFixedW41 != W41_KEYS.size() || presentMultiAsset != 1)) {
      java.util.List<String> missing = new java.util.ArrayList<>();
      W41_KEYS.stream().filter(k -> !m.containsKey(k)).forEach(missing::add);
      if (presentMultiAsset == 0) {
        missing.add("one of " + MULTI_ASSET_KEYS);
      }
      throw new IllegalArgumentException(
          "dijkstra-genesis carries "
              + presentW41
              + " of the "
              + (W41_KEYS.size() + 1)
              + " rc-2026w41 parameters, which are all required together (upstream parses each"
              + " with '.:'): missing "
              + missing);
    }
    if (presentW41 != 0 && present == 0) {
      throw new IllegalArgumentException(
          "dijkstra-genesis carries the rc-2026w41/rc-2026w49 parameters but none of the "
              + LEIOS_KEYS.size()
              + " Leios parameters, which they require too: missing "
              + LEIOS_KEYS);
    }
    if (present == 0) {
      return new DijkstraGenesis(
          Optional.empty(), perBlock, perTx, Optional.empty(), m.size(), false);
    }
    if (present != LEIOS_KEYS.size()) {
      throw new IllegalArgumentException(
          "dijkstra-genesis carries "
              + present
              + " of the "
              + LEIOS_KEYS.size()
              + " Leios parameters, which are all required together (upstream parses each with"
              + " '.:'): missing "
              + LEIOS_KEYS.stream().filter(k -> !m.containsKey(k)).toList());
    }
    Map<?, ?> exUnits = object(m, "maxEndorserBlockExecutionUnits");
    return new DijkstraGenesis(
        Optional.of(
            new LeiosGenesisParams(
                wholeWord(m, "leiosAnnouncementPeriodLength", 0xFFFF_FFFFL),
                wholeWord(m, "leiosVotePeriodLength", 0xFFFF_FFFFL),
                wholeWord(m, "leiosDiffusionPeriodLength", 0xFFFF_FFFFL),
                wholeWord(m, SENTINEL, 0xFFFFL),
                exactRatio(m, "leiosQuorumStakeThreshold"),
                wholeWord(m, "maxEndorserBlockReferencesSize", 0xFFFF_FFFFL),
                wholeWord(m, "maxEndorserBlockTxsSize", 0xFFFF_FFFFL),
                nonNegative(exUnits, "memory"),
                nonNegative(exUnits, "steps"),
                wholeWord(m, "maxRefScriptSizePerEndorserBlock", 0xFFFF_FFFFL))),
        perBlock,
        perTx,
        presentW41 == 0 ? Optional.empty() : Optional.of(w41Params(m)),
        m.size(),
        m.containsKey(com.zw3rk.bean.ledger.conway.LeiosPrototype.W49_MULTI_ASSET_BYTE_KEY));
  }

  /**
   * The eight w41/w49 values, each checked against its upstream type ({@link W41GenesisParams}).
   * Numbers only: like the Leios quorum, a rational is read from its JSON decimal, not from
   * upstream's alternative {@code {numerator, denominator}} object.
   *
   * <p>The multi-asset parameter is read from whichever of its two genesis keys the document
   * carries ({@code refInputsCostPerMultiAssetPolicy} before the rc-2026w49 rename, {@code
   * refInputsCostPerMultiAssetByte} after); the served value (index 55, a Coin) is the same.
   * Exactly one of the two is present when this runs, as {@link #parse} enforces.
   */
  private static W41GenesisParams w41Params(Map<?, ?> m) {
    Object round = m.get("perasBootstrapRound");
    String multiAssetKey =
        m.containsKey(com.zw3rk.bean.ledger.conway.LeiosPrototype.W49_MULTI_ASSET_BYTE_KEY)
            ? com.zw3rk.bean.ledger.conway.LeiosPrototype.W49_MULTI_ASSET_BYTE_KEY
            : com.zw3rk.bean.ledger.conway.LeiosPrototype.W42_MULTI_ASSET_POLICY_KEY;
    return new W41GenesisParams(
        word(m, "perasMinCandidateBlockAge", 0xFFFF_FFFFL),
        positiveRatio(m, "perasHealingFactor"),
        (int) word(m, "perasCertBoost", 0xFFFFL),
        (int) word(m, "perasTargetCommitteeSize", 0xFFFFL),
        round == null
            ? java.util.OptionalLong.empty()
            : java.util.OptionalLong.of(word(m, "perasBootstrapRound", 0xFFFF_FFFFL)),
        unitRatio(m, "perasQuorumThresholdSafetyMargin"),
        word(m, multiAssetKey, Long.MAX_VALUE),
        word(m, "refInputsCostPerDatumByte", Long.MAX_VALUE),
        plutusV4CostModel(
            m,
            multiAssetKey.equals(
                com.zw3rk.bean.ledger.conway.LeiosPrototype.W49_MULTI_ASSET_BYTE_KEY)));
  }

  /**
   * {@code plutusV4CostModel} as rc-2026w41 reads it: {@code parseCostModelAsArray False PlutusV4
   * =<< o .: "plutusV4CostModel"} (cardano-ledger {@code 505fa722} {@code
   * eras/dijkstra/impl/src/Cardano/Ledger/Dijkstra/PParams.hs:450}). The key is required; the value
   * is a JSON array (the {@code Array} the parser takes, never the object form) of {@code Int64}
   * values, an integral JSON number within that range ({@code parseJSON :: [Int64]}); and since the
   * parse is not lenient, exactly {@link W41GenesisParams#plutusV4CostModelParams} of them ({@code
   * guardNumberOfParameters}, {@code libs/cardano-ledger-core/src/Cardano/Ledger/Plutus/
   * CostModels.hs:188-203}).
   */
  private static List<Long> plutusV4CostModel(Map<?, ?> m, boolean w49) {
    int expected = W41GenesisParams.plutusV4CostModelParams(w49);
    String key = "plutusV4CostModel";
    if (!m.containsKey(key)) {
      throw new IllegalArgumentException(
          "dijkstra-genesis: '" + key + "' is required (upstream parses it with '.:')");
    }
    if (!(m.get(key) instanceof List<?> values)) {
      throw new IllegalArgumentException(
          "dijkstra-genesis: expected a JSON array for '" + key + "', got " + m.get(key));
    }
    if (values.size() != expected) {
      throw new IllegalArgumentException(
          "dijkstra-genesis: '"
              + key
              + "' must carry exactly "
              + expected
              + " parameters (costModelInitParamCount PlutusV4"
              + (w49 ? ", rc-2026w49" : ", rc-2026w42")
              + "), got "
              + values.size());
    }
    List<Long> out = new java.util.ArrayList<>(values.size());
    for (Object v : values) {
      if (!(v instanceof Number n)) {
        throw new IllegalArgumentException(
            "dijkstra-genesis: '" + key + "' values must be Int64 whole numbers, got " + v);
      }
      try {
        // aeson Int64: whole-valued 5.0 / 1e3 pass, fractions are refused (ZD219 helper).
        out.add(com.zw3rk.bean.diagnostics.phase2.CostModelNumbers.exactLong(n, key));
      } catch (IllegalArgumentException e) {
        throw new IllegalArgumentException(
            "dijkstra-genesis: '" + key + "' values must be Int64 whole numbers, got " + v, e);
      }
    }
    return out;
  }

  /** A reference-script cap: its value, or {@code -1} (unset) when the document omits it. */
  private static long optionalCap(Map<?, ?> m, String key) {
    return m.containsKey(key)
        ? nonNegative(m, key)
        : ProtocolParams.MAX_REF_SCRIPT_SIZE_PER_TX_UNSET;
  }

  /**
   * The {@link LeiosParams} this genesis implies, converting the millisecond periods to slot counts
   * against the network's {@code slotLength} — see {@link LeiosParams#fromDijkstraGenesis}, which
   * documents the unit trap and the certification-gap derivation.
   *
   * @param slotLengthMs the Shelley genesis {@code slotLength}, in milliseconds
   * @param sizeRb the Shelley genesis {@code maxBlockBodySize} — S_RB has no Leios-genesis key
   * @throws IllegalStateException if this is a {@code prototype-2026w35} genesis, which declares no
   *     Leios parameters at all
   */
  public LeiosParams leiosParams(long slotLengthMs, long sizeRb) {
    LeiosGenesisParams p =
        leios.orElseThrow(
            () ->
                new IllegalStateException(
                    "this dijkstra-genesis declares no Leios parameters (prototype-2026w35); its"
                        + " parameters are the compiled w35 values, not genesis-derived"));
    return LeiosParams.fromDijkstraGenesis(
        p.announcementPeriodMs(),
        p.votePeriodMs(),
        p.diffusionPeriodMs(),
        p.committeeSize(),
        p.quorumThreshold().numerator().longValueExact(),
        p.quorumThreshold().denominator().longValueExact(),
        p.maxEndorserBlockReferencesSize(),
        p.maxEndorserBlockTxsSize(),
        sizeRb,
        slotLengthMs);
  }

  /**
   * A one-line operator banner: which generation, and the values it implies. It states the periods
   * as the node applies them — exact milliseconds and the vote-window instants they put after the
   * announcing slot's onset — and the one slot-rounded value, the certification gap {@code
   * ⌈(3·L_hdr + L_vote + L_diff) / slotLength⌉}, as upstream's {@code minCertificationSlot}. The
   * per-period slot counts are bean-internal (the EB reservation TTL) and are not shown: printed
   * first they read as if 999 ms had been applied as one whole slot (LEIOS-W51 S4).
   */
  public String describe(long slotLengthMs, long sizeRb) {
    if (leios.isEmpty()) {
      return "prototype-2026w35 (dijkstra-genesis declares no Leios parameters)";
    }
    LeiosParams params = leiosParams(slotLengthMs, sizeRb);
    return String.format(
        (w41.isPresent()
                ? (multiAssetByteKey
                    ? "rc-2026w49 line (w49)"
                    : "rc-2026w42 line (w42, w43, w44, w45)")
                : "prototype-2026w36")
            + " · L_hdr=%d L_vote=%d L_diff=%d ms (exact: votes open +%d ms, cast until +%d ms,"
            + " counted until +%d ms after the announcing slot's onset), N_c=%d, τ=%s/%s,"
            + " S_EB=%d B, S_EB-tx=%d B, cert gap=⌈%d/%d⌉=%d slots @ %d ms/slot",
        params.announcementPeriodMs(),
        params.votePeriodMs(),
        params.diffusionPeriodMs(),
        params.voteTiming().voteOpensMs(),
        params.voteTiming().deadlineOffsetMs(),
        params.voteUntilOffsetMs(),
        params.committeeSize(),
        params.tauNum(),
        params.tauDen(),
        params.sizeEb(),
        params.sizeEbTx(),
        params.voteUntilOffsetMs(),
        slotLengthMs,
        params.minCertificationGap(),
        slotLengthMs);
  }

  private static long nonNegative(Map<?, ?> m, String key) {
    Object v = m.get(key);
    if (!(v instanceof Number n)) {
      throw new IllegalArgumentException(
          "dijkstra-genesis: expected a number for '" + key + "', got " + v);
    }
    long value = n.longValue();
    if (value < 0) {
      throw new IllegalArgumentException(
          "dijkstra-genesis: '" + key + "' must not be negative, got " + value);
    }
    return value;
  }

  /**
   * CN131: a Leios integer bounded as upstream types it ({@code Word16} committee size, {@code
   * Word32}/{@code Milliseconds32} periods and caps, {@code PParams.hs:345-352}). Aeson's bounded
   * integral parsers accept a whole-valued {@code 1000.0} and refuse a fraction or an out-of-range
   * value, so this does the same.
   */
  private static long wholeWord(Map<?, ?> m, String key, long max) {
    Object v = m.get(key);
    if (!(v instanceof Number n)) {
      throw new IllegalArgumentException(
          "dijkstra-genesis: expected a number for '" + key + "', got " + v);
    }
    long value;
    try {
      value = new BigDecimal(n.toString()).toBigIntegerExact().longValueExact();
    } catch (ArithmeticException | NumberFormatException notWhole) {
      throw new IllegalArgumentException(
          "dijkstra-genesis: '" + key + "' must be a whole number in [0, " + max + "], got " + v);
    }
    if (value < 0 || value > max) {
      throw new IllegalArgumentException(
          "dijkstra-genesis: '" + key + "' must be in [0, " + max + "], got " + value);
    }
    return value;
  }

  /**
   * An integral JSON number in {@code [0, max]}: a {@code Word16}, {@code Word32}, slot count or
   * coin upstream. A fractional number is refused rather than truncated, as Aeson's integral
   * parsers refuse it.
   */
  private static long word(Map<?, ?> m, String key, long max) {
    Object v = m.get(key);
    if (!(v instanceof Long n)) {
      throw new IllegalArgumentException(
          "dijkstra-genesis: expected a whole number for '" + key + "', got " + v);
    }
    if (n < 0 || n > max) {
      throw new IllegalArgumentException(
          "dijkstra-genesis: '" + key + "' must be in [0, " + max + "], got " + n);
    }
    return n;
  }

  /** A {@code UnitInterval}: an exact rational in {@code [0, 1]}, zero allowed. */
  private static Ratio unitRatio(Map<?, ?> m, String key) {
    BigDecimal d = decimal(m, key);
    if (d.signum() < 0 || d.compareTo(BigDecimal.ONE) > 0) {
      throw new IllegalArgumentException(
          "dijkstra-genesis: '" + key + "' is a unit_interval in [0,1], got " + d);
    }
    return ratioOf(d);
  }

  /** A {@code PositiveInterval}: an exact rational above zero. */
  private static Ratio positiveRatio(Map<?, ?> m, String key) {
    BigDecimal d = decimal(m, key);
    if (d.signum() <= 0) {
      throw new IllegalArgumentException(
          "dijkstra-genesis: '" + key + "' is a positive_interval, above 0, got " + d);
    }
    return ratioOf(d);
  }

  private static BigDecimal decimal(Map<?, ?> m, String key) {
    Object v = m.get(key);
    if (!(v instanceof Number n)) {
      throw new IllegalArgumentException(
          "dijkstra-genesis: expected a number for '" + key + "', got " + v);
    }
    return new BigDecimal(n.toString());
  }

  private static Ratio ratioOf(BigDecimal d) {
    BigDecimal scaled = d.stripTrailingZeros();
    int scale = Math.max(scaled.scale(), 0);
    return new Ratio(scaled.movePointRight(scale).toBigIntegerExact(), BigInteger.TEN.pow(scale));
  }

  /** A JSON decimal read as the EXACT rational the ledger compares with — never as a double. */
  private static Ratio exactRatio(Map<?, ?> m, String key) {
    Object v = m.get(key);
    if (!(v instanceof Number n)) {
      throw new IllegalArgumentException(
          "dijkstra-genesis: expected a number for '" + key + "', got " + v);
    }
    BigDecimal d = new BigDecimal(n.toString());
    if (d.signum() < 0 || d.compareTo(BigDecimal.ONE) > 0) {
      throw new IllegalArgumentException(
          "dijkstra-genesis: '" + key + "' is a unit_interval in [0,1], got " + d);
    }
    if (d.signum() == 0) {
      // A zero quorum is a legal unit_interval upstream but not a legal LeiosParams fraction (τ is
      // required to be in (0,1]); surface it here rather than as an opaque LeiosParams rejection.
      throw new IllegalArgumentException(
          "dijkstra-genesis: '" + key + "' is zero — no quorum threshold can be met");
    }
    BigDecimal scaled = d.stripTrailingZeros();
    if (scaled.scale() > MAX_DECIMALS_WORD64) {
      // Upstream reads a UnitInterval decimal exactly or not at all: past 19 decimals the
      // denominator would not fit its Word64 term, and the genesis is refused ("Value is too
      // precise"; cardano-ledger df9c58053 BaseTypes.hs:445-456, maxDecimalsWord64 = 19 at :209).
      // Accepting it would leave bean to round a threshold no conforming node runs with.
      throw new IllegalArgumentException(
          "dijkstra-genesis: '"
              + key
              + "' has more than "
              + MAX_DECIMALS_WORD64
              + " decimals, which a UnitInterval cannot hold exactly (upstream refuses it as too"
              + " precise), got "
              + d.toPlainString());
    }
    int scale = Math.max(scaled.scale(), 0);
    return new Ratio(scaled.movePointRight(scale).toBigIntegerExact(), BigInteger.TEN.pow(scale));
  }

  /** {@code maxDecimalsWord64}: the most decimals a {@code Word64}-termed ratio holds exactly. */
  private static final int MAX_DECIMALS_WORD64 = 19;

  private static Map<?, ?> object(Map<?, ?> m, String key) {
    Object v = m.get(key);
    if (!(v instanceof Map<?, ?> mm)) {
      throw new IllegalArgumentException(
          "dijkstra-genesis: expected a JSON object for '" + key + "'");
    }
    return mm;
  }
}
