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
import com.zw3rk.bean.cbor.CborWriter;
import java.lang.foreign.MemorySegment;
import java.math.BigInteger;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * B1: the initial rc-2026w41 (W42) protocol parameters of a chain born in the Dijkstra era, built
 * as upstream's era translations build them, from the genesis files only. Pure: plain records in,
 * the 54 positional entries out.
 *
 * <p>The rules, with their lines in cardano-ledger {@code 505fa72260632fca6df33e18e18719730bf9a460}
 * ({@code UP:}); the design note {@code DESIGN-genesis-params.md} section 2 has the full list.
 *
 * <ol>
 *   <li>Shelley: {@code sgProtocolParams} ({@code Shelley/Transition.hs:342}).
 *   <li>Allegra, Mary: identity ({@code Allegra/Translation.hs:81}, {@code
 *       Mary/Translation.hs:70}).
 *   <li>Alonzo: {@code upgradeAlonzoPParams} ({@code Alonzo/PParams.hs:589-622}); the cost models
 *       are PlutusV1 only (:615).
 *   <li>Babbage: {@code upgradeBabbagePParams True} ({@code Babbage/PParams.hs:317-354}): drops
 *       {@code d} and {@code extraEntropy}; {@code coinsPerUTxOByte = coinsPerUTxOWord div 8},
 *       rounded down (:390-392). No cost model is added, so PlutusV2 does not exist yet.
 *   <li>Conway: {@code upgradeConwayPParams} ({@code Conway/PParams.hs:1098-1148}): the PlutusV3
 *       model is merged in (:1121-1131) and {@code minFeeRefScriptCostPerByte} is a Conway genesis
 *       field (:1147).
 *   <li>Dijkstra: {@code upgradeDijkstraPParams} ({@code Dijkstra/PParams.hs:593-665}): the
 *       PlutusV4 model is merged in (:616-626) and 23 fields come from dijkstra-genesis.
 *   <li>Cost models last: the alonzo-genesis {@code extraConfig.costModels} replace, per language,
 *       the models held on the Dijkstra state ({@code Dijkstra/Transition.hs:53-54}, {@code
 *       Conway/Transition.hs:161-169}, {@code Alonzo/Transition.hs:63-82}, {@code
 *       Plutus/CostModels.hs:400-415}).
 * </ol>
 *
 * <p>The array order is {@code eraPParams} ({@code Conway/PParams.hs:863-895}, {@code
 * Dijkstra/PParams.hs:741-796}): Conway entries 0-30, then update keys 34-48 at indices 31-45 and
 * keys 49-56 at indices 46-53 (index = key - 3).
 *
 * <p>The Shelley to Babbage walk reuses {@link HardForkPParams}, which mirrors those translations
 * on positional arrays. Whether the extra-config models are accepted as valid depends on the Plutus
 * library of the build; this class overlays every language they carry.
 */
public final class GenesisPParams {

  private GenesisPParams() {}

  /** Entries of the W42 Dijkstra parameter array. */
  public static final int WIDTH = 54;

  /** Entries of a Conway-born chain's parameter array (Conway indices 0-30, no Dijkstra keys). */
  public static final int CONWAY_WIDTH = 31;

  /** Index of {@code protocolVersion} (no update key). */
  public static final int PROTOCOL_VERSION_INDEX = 12;

  /** Index of {@code costModels} (update key 18). */
  public static final int COST_MODELS_INDEX = 15;

  /** The Shelley fields B1 needs (shelley-genesis {@code protocolParams}). */
  public record Shelley(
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
      Ratio d,
      long protocolMajor,
      long protocolMinor,
      long minUTxOValue,
      long minPoolCost) {}

  /**
   * The Conway genesis fields B1 needs beyond {@link HardForkPParams.ConwayGenesisParams}.
   *
   * @param plutusV3CostModel the {@code plutusV3CostModel} vector
   */
  public record ConwayExtras(Ratio minFeeRefScriptCostPerByte, long[] plutusV3CostModel) {}

  /** The nine Leios keys of dijkstra-genesis, in genesis units (the periods are milliseconds). */
  public record Leios(
      long announcementPeriodMs,
      long votePeriodMs,
      long diffusionPeriodMs,
      long committeeSize,
      Ratio quorumThreshold,
      long maxEndorserBlockReferencesSize,
      long maxEndorserBlockTxsSize,
      long maxEndorserBlockExUnitsMem,
      long maxEndorserBlockExUnitsSteps,
      long maxRefScriptSizePerEndorserBlock) {}

  /**
   * The Dijkstra fields (update keys 34-56).
   *
   * @param maxPledgeLeverage empty for {@code null} / an absent key (CIP-50 unset)
   * @param plutusV4CostModel the {@code plutusV4CostModel} vector
   * @param w41 keys 49-56
   */
  public record Dijkstra(
      long maxRefScriptSizePerBlock,
      long maxRefScriptSizePerTx,
      long refScriptCostStride,
      Ratio refScriptCostMultiplier,
      Optional<Ratio> maxPledgeLeverage,
      Ratio minPoolMargin,
      Leios leios,
      long[] plutusV4CostModel,
      DijkstraW41Parameters.Values w41) {}

  /**
   * Everything the build reads.
   *
   * @param alonzo the alonzo-genesis fields; {@code costModelsCbor} is the PlutusV1 map the Alonzo
   *     translation seeds
   * @param extraCostModels alonzo-genesis {@code extraConfig.costModels}: language to vector, empty
   *     when the file has none
   */
  public record Inputs(
      Shelley shelley,
      HardForkPParams.AlonzoGenesisParams alonzo,
      Map<Integer, long[]> extraCostModels,
      HardForkPParams.ConwayGenesisParams conway,
      ConwayExtras conwayExtras,
      Dijkstra dijkstra) {}

  /** The 54 entries, each the exact CBOR item as it sits in the served array. */
  public static List<byte[]> build(Inputs in) {
    List<byte[]> out = conwayEntries(in.shelley(), in.alonzo(), in.conway(), in.conwayExtras());
    Dijkstra d = in.dijkstra();
    out.set(
        COST_MODELS_INDEX,
        CostModels.updateEncoded(
            out.get(COST_MODELS_INDEX),
            new CostModels(Map.of(CostModels.PLUTUS_V4, d.plutusV4CostModel())).encodeCbor()));
    out.addAll(dijkstraTail(d)); // entries 31-53, keys 34-56
    finishCostModels(out, in.extraCostModels());
    if (out.size() != WIDTH) {
      throw new IllegalStateException("expected " + WIDTH + " entries, built " + out.size());
    }
    return List.copyOf(out);
  }

  /**
   * The Dijkstra tail of {@link #build}: entries 31-53 (update keys 34-56), each as it sits in the
   * served array. A Conway-born chain entering Dijkstra by governance appends exactly these
   * entries at the translation ({@code upgradeDijkstraPParams} takes each from dijkstra-genesis),
   * so a caller holding the staged {@link Dijkstra} inputs can widen its 31-entry array to the
   * 54-entry Dijkstra shape without rebuilding entries 0-30.
   */
  public static List<byte[]> dijkstraTail(Dijkstra d) {
    List<byte[]> out = new ArrayList<>(WIDTH - CONWAY_WIDTH);
    out.add(uint(d.maxRefScriptSizePerBlock())); // 31 key 34
    out.add(uint(d.maxRefScriptSizePerTx())); // 32 key 35
    out.add(uint(d.refScriptCostStride())); // 33 key 36
    out.add(ratio(d.refScriptCostMultiplier())); // 34 key 37
    out.add(
        d.maxPledgeLeverage()
            .map(GenesisPParams::ratio)
            .orElseGet(() -> new CborWriter().writeNull().toByteArray())); // 35 key 38
    out.add(ratio(d.minPoolMargin())); // 36 key 39
    Leios l = d.leios();
    out.add(uint(l.announcementPeriodMs())); // 37 key 40
    out.add(uint(l.votePeriodMs())); // 38 key 41
    out.add(uint(l.diffusionPeriodMs())); // 39 key 42
    out.add(uint(l.committeeSize())); // 40 key 43
    out.add(ratio(l.quorumThreshold())); // 41 key 44
    out.add(uint(l.maxEndorserBlockReferencesSize())); // 42 key 45
    out.add(uint(l.maxEndorserBlockTxsSize())); // 43 key 46
    out.add(
        new CborWriter()
            .writeArrayHeader(2)
            .writeUInt(l.maxEndorserBlockExUnitsMem())
            .writeUInt(l.maxEndorserBlockExUnitsSteps())
            .toByteArray()); // 44 key 47
    out.add(uint(l.maxRefScriptSizePerEndorserBlock())); // 45 key 48
    out.addAll(DijkstraW41Parameters.arrayEntries(d.w41())); // 46-53 keys 49-56
    return List.copyOf(out);
  }

  /**
   * The empty Dijkstra tail: entries 31-53 at {@code emptyDijkstraPParams}'s values (zero uints,
   * {@code null} pledge leverage, zero ratios, and {@link DijkstraW41Parameters#EMPTY}). The
   * fallback widening when a Conway-born chain translates into Dijkstra without staged dijkstra
   * genesis inputs for the tail: widening with empties keeps the served array at the era's 54-field
   * shape (a 31-field array under era 7 has no stock form) while costing nothing the genesis would
   * have supplied.
   */
  public static List<byte[]> emptyDijkstraTail() {
    List<byte[]> out = new ArrayList<>(WIDTH - CONWAY_WIDTH);
    out.add(uint(0)); // 31 key 34
    out.add(uint(0)); // 32 key 35
    out.add(uint(0)); // 33 key 36
    out.add(ratio(Ratio.ZERO)); // 34 key 37
    out.add(new CborWriter().writeNull().toByteArray()); // 35 key 38
    out.add(ratio(Ratio.ZERO)); // 36 key 39
    out.add(uint(0)); // 37 key 40
    out.add(uint(0)); // 38 key 41
    out.add(uint(0)); // 39 key 42
    out.add(uint(0)); // 40 key 43
    out.add(ratio(Ratio.ZERO)); // 41 key 44
    out.add(uint(0)); // 42 key 45
    out.add(uint(0)); // 43 key 46
    out.add(new CborWriter().writeArrayHeader(2).writeUInt(0).writeUInt(0).toByteArray()); // 44 key 47
    out.add(uint(0)); // 45 key 48
    out.addAll(DijkstraW41Parameters.arrayEntries(DijkstraW41Parameters.EMPTY)); // 46-53
    return List.copyOf(out);
  }

  /**
   * The Conway positional parameters of a chain that completes the prior era translations at
   * genesis.
   */
  public static List<byte[]> buildConway(
      Shelley shelley,
      HardForkPParams.AlonzoGenesisParams alonzo,
      Map<Integer, long[]> extraCostModels,
      HardForkPParams.ConwayGenesisParams conway,
      ConwayExtras extras) {
    List<byte[]> entries = conwayEntries(shelley, alonzo, conway, extras);
    finishCostModels(entries, extraCostModels);
    return List.copyOf(entries);
  }

  /**
   * The parameter array of a Conway-born chain (WB-11): indices 0-30 exactly as {@link #build}
   * produces them before the Dijkstra section — a Conway era has no update keys 34-56, so a
   * Dijkstra tail would be undecodable up there. The {@code dijkstra} input is ignored (a
   * Conway-born chain stages no dijkstra genesis) and must be null.
   *
   * @param in the genesis inputs; {@code dijkstra} must be null
   */
  public static List<byte[]> buildConway(Inputs in) {
    if (in.dijkstra() != null) {
      throw new IllegalArgumentException("buildConway takes no Dijkstra inputs");
    }
    List<byte[]> out =
        conwayEntries(in.shelley(), in.alonzo(), in.conway(), in.conwayExtras());
    finishCostModels(out, in.extraCostModels());
    if (out.size() != CONWAY_WIDTH) {
      throw new IllegalStateException(
          "expected " + CONWAY_WIDTH + " entries, built " + out.size());
    }
    return List.copyOf(out);
  }

  private static List<byte[]> conwayEntries(
      Shelley shelleyParams,
      HardForkPParams.AlonzoGenesisParams alonzoParams,
      HardForkPParams.ConwayGenesisParams conwayParams,
      ConwayExtras extras) {
    // Shelley / Allegra / Mary: the 18-slot shape (HardForkPParams class note).
    byte[] shelley = shelleyArray(shelleyParams);
    byte[] mary = HardForkPParams.allegraToMary(HardForkPParams.shelleyToAllegra(shelley));
    byte[] babbage =
        HardForkPParams.alonzoToBabbage(HardForkPParams.maryToAlonzo(mary, alonzoParams));
    // Conway: HardForkPParams gives slots 0-29; the pin adds slot 30 and the V3 model here.
    List<byte[]> conway =
        new ArrayList<>(slots(HardForkPParams.babbageToConway(babbage, conwayParams)));
    conway.set(
        COST_MODELS_INDEX,
        CostModels.updateEncoded(
            conway.get(COST_MODELS_INDEX),
            new CostModels(Map.of(CostModels.PLUTUS_V3, extras.plutusV3CostModel()))
                .encodeCbor()));
    conway.add(ratio(extras.minFeeRefScriptCostPerByte())); // 30
    return conway;
  }

  private static void finishCostModels(List<byte[]> entries, Map<Integer, long[]> extraCostModels) {
    // Cost models last (R7): the alonzo extraConfig applies after the era translations and
    // replaces per language.
    if (!extraCostModels.isEmpty()) {
      entries.set(
          COST_MODELS_INDEX,
          CostModels.updateEncoded(
              entries.get(COST_MODELS_INDEX), new CostModels(extraCostModels).encodeCbor()));
    }
    // Served arrays match the Haskell node's encoding (see upstreamCostModels); the shared
    // CostModels encoder is left alone.
    entries.set(COST_MODELS_INDEX, upstreamCostModels(entries.get(COST_MODELS_INDEX)));
  }

  /** Upstream's {@code lengthThreshold}: containers above it are indefinite-length. */
  private static final int UPSTREAM_LENGTH_THRESHOLD = 23;

  /**
   * Re-encode an encoded {@code cost_models} map the way the Haskell node writes it, for B1's
   * served array only. cardano-ledger {@code 9df9f98cce86c5f2195142b2c02dd9b39dd9dc7c} (the w42
   * pin): {@code Plutus/CostModels.hs:470-471} ({@code encCBOR = encCBOR . flattenCostModels}, with
   * {@code flattenCostModels :: CostModels -> Map Word8 [Int64]} at {@code :446}, unknown languages
   * included) through {@code EncCBOR (Map k v)} = {@code encodeMap} ({@code
   * Encoding/Encoder.hs:397-407}) and {@code EncCBOR [a]} = {@code encodeList} ({@code
   * Encoder.hs:499-508}), threshold {@code lengthThreshold = 23} ({@code Encoder.hs:443}). So the
   * map has keys ascending and is definite with at most 23 entries, indefinite above; each vector
   * is definite with at most 23 elements ({@code 80} when empty), indefinite {@code 9f ... ff}
   * above. Assumes encoding version at least 2 (true for Dijkstra); the pre-version-2 branch
   * (always indefinite) is not modelled.
   *
   * <p>Not {@code CostModels.encodeCbor} / {@code updateEncoded} (shared) and not the
   * script-integrity language view ({@code CostModels.hs:489}, always definite), which are
   * unchanged. Oracle: the Haskell node's reply, {@code haskell-pparams-epoch33.cbor}.
   */
  public static byte[] upstreamCostModels(byte[] encoded) {
    CostModels m = CostModels.decode(new CborReader(MemorySegment.ofArray(encoded)));
    return upstreamCostModels(m.byLanguage());
  }

  /** As {@link #upstreamCostModels(byte[])}, from the decoded map. */
  public static byte[] upstreamCostModels(Map<Integer, long[]> byLanguage) {
    java.util.TreeMap<Integer, long[]> sorted = new java.util.TreeMap<>(byLanguage);
    CborWriter w = new CborWriter(4096);
    if (sorted.size() > UPSTREAM_LENGTH_THRESHOLD) {
      w.beginIndefiniteMap();
    } else {
      w.writeMapHeader(sorted.size());
    }
    sorted.forEach(
        (language, costs) -> {
          w.writeUInt(language);
          boolean indefinite = costs.length > UPSTREAM_LENGTH_THRESHOLD;
          if (indefinite) {
            w.beginIndefiniteArray();
          } else {
            w.writeArrayHeader(costs.length);
          }
          for (long c : costs) {
            w.writeInt(c);
          }
          if (indefinite) {
            w.writeBreak();
          }
        });
    if (sorted.size() > UPSTREAM_LENGTH_THRESHOLD) {
      w.writeBreak();
    }
    return w.toByteArray();
  }

  /** The entries as one CBOR array. */
  public static byte[] toArray(List<byte[]> entries) {
    CborWriter w = new CborWriter(1024).writeArrayHeader(entries.size());
    for (byte[] e : entries) {
      w.writeEncoded(e);
    }
    return w.toByteArray();
  }

  /** The entries of a positional CBOR array, each as its exact bytes. */
  public static List<byte[]> slots(byte[] array) {
    CborReader r = new CborReader(MemorySegment.ofArray(array));
    long n = r.readArrayHeader();
    if (n < 0) {
      throw new IllegalArgumentException("indefinite-length parameter array");
    }
    List<byte[]> out = new ArrayList<>((int) Math.min(n, 1024L));
    for (long i = 0; i < n; i++) {
      long start = r.position();
      r.skipValue();
      out.add(r.copyBytes(start, r.position()));
    }
    return out;
  }

  /** The update key an array index holds, or {@code -1} for the protocol version. */
  public static int updateKeyOfIndex(int index) {
    if (index == PROTOCOL_VERSION_INDEX) {
      return -1;
    }
    return index <= 11 ? index : index + 3;
  }

  /** The array index of update key {@code key}, or {@code -1} (keys 12-15, above 56). */
  public static int indexOfUpdateKey(long key) {
    if (key >= 0 && key <= 11) {
      return (int) key;
    }
    return key >= 16 && key <= DijkstraW41Parameters.LAST_UPDATE_KEY ? (int) key - 3 : -1;
  }

  private static byte[] shelleyArray(Shelley s) {
    CborWriter w = new CborWriter(256).writeArrayHeader(18);
    w.writeUInt(s.minFeeA()).writeUInt(s.minFeeB());
    w.writeUInt(s.maxBlockBodySize()).writeUInt(s.maxTxSize()).writeUInt(s.maxBlockHeaderSize());
    w.writeUInt(s.keyDeposit()).writeUInt(s.poolDeposit()).writeUInt(s.eMax()).writeUInt(s.nOpt());
    w.writeEncoded(ratio(s.a0())).writeEncoded(ratio(s.rho())).writeEncoded(ratio(s.tau()));
    w.writeEncoded(ratio(s.d()));
    w.writeArrayHeader(1).writeUInt(0); // extraEntropy: NeutralNonce (dropped at Babbage)
    w.writeUInt(s.protocolMajor()).writeUInt(s.protocolMinor());
    w.writeUInt(s.minUTxOValue()).writeUInt(s.minPoolCost());
    return w.toByteArray();
  }

  private static byte[] uint(long v) {
    return new CborWriter(16).writeUInt(v).toByteArray();
  }

  /** A rational as tag 30 {@code [numerator, denominator]}, reduced ({@link Ratio} reduces). */
  public static byte[] ratio(Ratio r) {
    BigInteger num = r.numerator();
    return new CborWriter(32)
        .writeTag(30)
        .writeArrayHeader(2)
        .writeInteger(num)
        .writeInteger(r.denominator())
        .toByteArray();
  }
}
