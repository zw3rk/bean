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
import com.zw3rk.bean.ledger.conway.LeiosPrototype;
import com.zw3rk.bean.ledger.conway.ProtocolParams;
import com.zw3rk.bean.ledger.conway.Ratio;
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
 * </pre>
 *
 * <p>The document is upstream's {@code UpgradeDijkstraPParams} (cardano-ledger {@code
 * 1587f21a7d1306dc590c2749a5c66232ef66aad0}, {@code
 * eras/dijkstra/impl/src/Cardano/Ledger/Dijkstra/Genesis.hs} wrapping {@code
 * PParams.hs:337-379}); all nine Leios keys are parsed there with {@code .:}, i.e. REQUIRED. So
 * their presence as a GROUP is the generation, and a file carrying some but not all of them is a
 * corrupt config rather than a w35 file — this reader says so instead of guessing.
 *
 * <p>bean models only what it consumes. The ref-script cost parameters, {@code minPoolMargin} and
 * the PlutusV4 cost model are read by nothing here, so they are not modelled and their absence or
 * renaming cannot stop bean from booting; the nine Leios values are, and they are strict.
 *
 * <p>DIJKSTRA-PP31-FROMGENESIS: the two reference-script CAPS are modelled. {@code
 * maxRefScriptSizePerBlock} (update key 34, served index 31) bounds a block body and {@code
 * maxRefScriptSizePerTx} (key 35, index 32) a transaction; upstream's {@code upgradeDijkstraPParams}
 * seeds both from this file. A from-genesis node has no other source for them, so without them its
 * forge budget and admission fell back to Conway's constants. Each is {@link
 * ProtocolParams#MAX_REF_SCRIPT_SIZE_PER_BLOCK_UNSET} ({@code -1}) when the file omits it, which
 * keeps that fallback; a value that is present must be a non-negative number.
 */
public record DijkstraGenesis(
    Optional<LeiosGenesisParams> leios, long maxRefScriptSizePerBlock, long maxRefScriptSizePerTx) {

  /** The file name, resolved as a sibling of the shelley genesis. */
  public static final String FILE_NAME = "dijkstra-genesis.json";

  /**
   * The nine Leios protocol parameters, in their genesis units. <b>The three periods are
   * MILLISECONDS</b> ({@code Milliseconds32} upstream) while every field of {@link LeiosParams} is
   * a SLOT COUNT — {@link #leiosParams} is the one place that conversion happens.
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

  /** The generation this genesis declares. See {@link LeiosPrototype}. */
  public LeiosPrototype prototype() {
    return LeiosPrototype.forDijkstraGenesis(leios.isPresent());
  }

  /**
   * Read {@code dijkstra-genesis.json} from beside {@code shelleyGenesisFile}, or {@link
   * Optional#empty()} when there is no shelley genesis or no readable sibling — a network that
   * ships no Dijkstra genesis is a {@code prototype-2026w35} network by the same rule as one whose
   * genesis omits the Leios keys.
   *
   * <p>An UNREADABLE or UNPARSABLE file is NOT treated as absent: it throws. Absence is a real
   * configuration ("no Dijkstra genesis"); a corrupt file is a mistake, and defaulting it to w35
   * would put bean on the wrong wire with no signal.
   */
  public static Optional<DijkstraGenesis> readSibling(Path shelleyGenesisFile) throws IOException {
    if (shelleyGenesisFile == null) {
      return Optional.empty();
    }
    Path file = shelleyGenesisFile.resolveSibling(FILE_NAME);
    if (!Files.isReadable(file)) {
      return Optional.empty();
    }
    try {
      return Optional.of(parse(Files.readString(file)));
    } catch (RuntimeException e) {
      throw new IllegalArgumentException("unusable " + file + ": " + e.getMessage(), e);
    }
  }

  /**
   * The generation a {@code dijkstra-genesis.json} document <em>positively</em> declares, or empty
   * when it names none this reader knows. Unlike {@link #prototype()}, which reads "no Leios keys"
   * as w35, this demands evidence either way: the nine Leios keys declare w36, and the w35 document
   * (upstream's four ref-script parameters) declares w35. A document with neither is not a w35
   * genesis, and a caller that must not guess — the tag-19 registration tool — refuses it.
   *
   * @throws IllegalArgumentException when the document is corrupt, exactly as {@link #parse}
   */
  public static Optional<LeiosPrototype> recognisedPrototype(String json) {
    DijkstraGenesis genesis = parse(json);
    if (genesis.leios().isPresent()) {
      return Optional.of(LeiosPrototype.W36);
    }
    Map<?, ?> m = (Map<?, ?>) DiagnosticsJson.parse(json);
    return W35_KEYS.stream().anyMatch(m::containsKey)
        ? Optional.of(LeiosPrototype.W35)
        : Optional.empty();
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
    if (present == 0) {
      return new DijkstraGenesis(Optional.empty(), perBlock, perTx); // prototype-2026w35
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
                nonNegative(m, "leiosAnnouncementPeriodLength"),
                nonNegative(m, "leiosVotePeriodLength"),
                nonNegative(m, "leiosDiffusionPeriodLength"),
                nonNegative(m, SENTINEL),
                exactRatio(m, "leiosQuorumStakeThreshold"),
                nonNegative(m, "maxEndorserBlockReferencesSize"),
                nonNegative(m, "maxEndorserBlockTxsSize"),
                nonNegative(exUnits, "memory"),
                nonNegative(exUnits, "steps"),
                nonNegative(m, "maxRefScriptSizePerEndorserBlock"))),
        perBlock,
        perTx);
  }

  /** A reference-script cap: its value, or {@code -1} (unset) when the document omits it. */
  private static long optionalCap(Map<?, ?> m, String key) {
    return m.containsKey(key) ? nonNegative(m, key) : ProtocolParams.MAX_REF_SCRIPT_SIZE_PER_TX_UNSET;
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

  /** A one-line operator banner: which generation, and the values it implies. */
  public String describe(long slotLengthMs, long sizeRb) {
    if (leios.isEmpty()) {
      return "prototype-2026w35 (dijkstra-genesis declares no Leios parameters)";
    }
    LeiosGenesisParams p = leios.get();
    LeiosParams params = leiosParams(slotLengthMs, sizeRb);
    return String.format(
        "prototype-2026w36 · L_hdr=%d L_vote=%d L_diff=%d slots (%d/%d/%d ms @ %d ms/slot),"
            + " N_c=%d, τ=%s/%s, S_EB=%d B, S_EB-tx=%d B, cert gap=%d slots",
        params.lHdr(),
        params.lVote(),
        params.lDiff(),
        p.announcementPeriodMs(),
        p.votePeriodMs(),
        p.diffusionPeriodMs(),
        slotLengthMs,
        params.committeeSize(),
        params.tauNum(),
        params.tauDen(),
        params.sizeEb(),
        params.sizeEbTx(),
        params.minCertificationGap());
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
    int scale = Math.max(scaled.scale(), 0);
    return new Ratio(
        scaled.movePointRight(scale).toBigIntegerExact(), BigInteger.TEN.pow(scale));
  }

  private static Map<?, ?> object(Map<?, ?> m, String key) {
    Object v = m.get(key);
    if (!(v instanceof Map<?, ?> mm)) {
      throw new IllegalArgumentException(
          "dijkstra-genesis: expected a JSON object for '" + key + "'");
    }
    return mm;
  }
}
