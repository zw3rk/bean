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

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.diagnostics.json.DiagnosticsJson;
import com.zw3rk.bean.ledger.conway.Cert;
import com.zw3rk.bean.ledger.conway.ConwayProtocolParams;
import com.zw3rk.bean.ledger.conway.Credential;
import com.zw3rk.bean.ledger.conway.Enact;
import com.zw3rk.bean.ledger.conway.Governance;
import com.zw3rk.bean.ledger.conway.Ratio;
import com.zw3rk.bean.ledger.conway.SnapshotGovStateLoader;
import com.zw3rk.bean.node.NodeConfigFile;
import java.io.IOException;
import java.math.BigDecimal;
import java.math.BigInteger;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * The {@code conway-genesis.json} document — the <b>from-genesis counterpart of a snapshot's
 * governance seed</b> (K-ENACTSEED).
 *
 * <p>A node booted from a snapshot decodes its committee, voting thresholds and governance scalars
 * out of the snapshot's {@code ConwayGovState}/{@code VState}. A node booted from genesis has no
 * snapshot, and every one of those values is instead fixed by this file — it <em>is</em> the
 * ledger's {@code ConwayGenesis} ({@code cgUpgradePParams} plus the initial constitutional
 * committee). Without it a from-genesis node cannot run RATIFY at all, which is why the deposits of
 * enacted governance actions were never returned on the from-genesis producer.
 *
 * <p>The document shape (cardano-node's Conway genesis; only the fields RATIFY reads are modelled,
 * everything else — the Plutus v3 cost model, {@code minFeeRefScriptCostPerByte} — is ignored
 * here because no rule in {@code RatifyLoop} consults it). The constitution IS modelled
 * ({@code constitution.anchor} verbatim plus the optional guardrails hash): the monitor threads
 * the
 * enacted constitution forward, and DebugEpochState serves it, so a from-genesis boot must know
 * the genesis value rather than start unknown:
 *
 * <pre>
 *   "poolVotingThresholds":  { "motionNoConfidence": …, "committeeNormal": …, … }
 *   "dRepVotingThresholds":  { "motionNoConfidence": …, "committeeNormal": …, … }
 *   "committeeMinSize":      &lt;uint&gt;          (also accepted: "minCommitteeSize")
 *   "committeeMaxTermLength":&lt;uint&gt;
 *   "govActionLifetime":     &lt;uint&gt;
 *   "govActionDeposit":      &lt;uint&gt;
 *   "dRepDeposit":           &lt;uint&gt;
 *   "dRepActivity":          &lt;uint&gt;
 *   "committee": { "members": { "keyHash-&lt;hex&gt;" | "scriptHash-&lt;hex&gt;" : &lt;expiryEpoch&gt; },
 *                  "threshold": {"numerator": n, "denominator": d} | &lt;decimal&gt; }
 * </pre>
 *
 * <p><b>Thresholds are parsed exactly.</b> A JSON decimal becomes the rational the ledger means
 * ({@code 0.51 → 51/100}) via {@link BigDecimal}, not a lossy approximation over a fixed
 * denominator: these values decide whether an action ratifies, so an off-by-one-ulp threshold
 * changes the enacted set.
 *
 * <p><b>Hot keys are not here.</b> Committee members authorize a hot credential later, with an
 * {@code auth_committee_hot} certificate, and a committee vote is cast only under that hot
 * credential. The membership below is therefore half of the {@code CommitteeState} RATIFY needs;
 * the other half is folded off the chain by {@code GovernanceTracker}.
 */
public record ConwayGenesis(
    Map<Credential, Long> committeeMembers,
    Ratio committeeThreshold,
    long committeeMinSize,
    long committeeMaxTermLength,
    long govActionLifetime,
    long govActionDeposit,
    long dRepDeposit,
    long dRepActivity,
    List<Ratio> poolVotingThresholds,
    List<Ratio> dRepVotingThresholds,
    SnapshotGovStateLoader.Constitution constitution) {

  /** The sibling file name a node's shelley-genesis path resolves against. */
  public static final String FILE_NAME = "conway-genesis.json";

  /** {@code govActionLifetime}'s "the document does not carry one" marker (0 is a real value). */
  private static final long ABSENT = -1L;

  /** {@code pool_voting_thresholds} keys, in the CDDL order {@code RatifyThresholds} decodes. */
  private static final List<String> POOL_THRESHOLD_KEYS =
      List.of(
          "motionNoConfidence",
          "committeeNormal",
          "committeeNoConfidence",
          "hardForkInitiation",
          "ppSecurityGroup");

  /** {@code drep_voting_thresholds} keys, in the CDDL order {@code RatifyThresholds} decodes. */
  private static final List<String> DREP_THRESHOLD_KEYS =
      List.of(
          "motionNoConfidence",
          "committeeNormal",
          "committeeNoConfidence",
          "updateToConstitution",
          "hardForkInitiation",
          "ppNetworkGroup",
          "ppEconomicGroup",
          "ppTechnicalGroup",
          "ppGovGroup",
          "treasuryWithdrawal");

  public ConwayGenesis {
    committeeMembers = Map.copyOf(committeeMembers);
    poolVotingThresholds = List.copyOf(poolVotingThresholds);
    dRepVotingThresholds = List.copyOf(dRepVotingThresholds);
    requireGroupSize(poolVotingThresholds, POOL_THRESHOLD_KEYS.size(), "pool_voting_thresholds");
    requireGroupSize(dRepVotingThresholds, DREP_THRESHOLD_KEYS.size(), "drep_voting_thresholds");
    if (govActionLifetime < ABSENT) {
      throw new IllegalArgumentException(
          "govActionLifetime must be non-negative (or " + ABSENT + " for absent)");
    }
  }

  /** A threshold group is either absent (empty) or complete; a partial group is a corrupt file. */
  private static void requireGroupSize(List<Ratio> group, int expected, String what) {
    if (!group.isEmpty() && group.size() != expected) {
      throw new IllegalArgumentException(
          what + " needs " + expected + " entries, got " + group.size());
    }
  }

  /**
   * Whether this document carries everything RATIFY needs: both voting-threshold groups. A
   * governance seed is all-or-nothing — ratifying against a <em>default</em> threshold would enact
   * a different set than the network did, and an enacted action's deposit is stake — so a document
   * without them arms no monitor at all and the deposits fall back to the expiry return.
   *
   * <p>The narrower sibling that only carries {@code govActionLifetime} (bean's own earlier
   * fixture, and the minimal file some operators ship) is exactly this case: it still seeds
   * proposal-deposit TRACKING, it just cannot seed ratification.
   */
  public boolean ratifyCapable() {
    return poolVotingThresholds.size() == POOL_THRESHOLD_KEYS.size()
        && dRepVotingThresholds.size() == DREP_THRESHOLD_KEYS.size();
  }

  /**
   * Read {@code conway-genesis.json} from beside the given shelley genesis — the musashi / {@code
   * create-testnet-data} convention the node already uses for {@code dijkstra-genesis.json}. Absent
   * or unreadable yields {@link Optional#empty()}; a present-but-unparsable file throws, so a
   * corrupt governance seed is loud rather than silently degrading RATIFY.
   */
  public static Optional<ConwayGenesis> readSibling(Path shelleyGenesisFile) throws IOException {
    return readSibling(shelleyGenesisFile, null);
  }

  /**
   * As {@link #readSibling(Path)}, resolving through the located node config first (Item 4: a
   * {@code config.json} {@code ConwayGenesisFile} wins over the fixed sibling name) and failing
   * closed on a declared {@code ConwayGenesisHash} mismatch (Item 5). A null config keeps the
   * legacy sibling-only read. An unreadable file still yields {@link Optional#empty()} — only a
   * hash mismatch throws.
   */
  public static Optional<ConwayGenesis> readSibling(Path shelleyGenesisFile, NodeConfigFile config)
      throws IOException {
    Path file =
        config == null
            ? (shelleyGenesisFile == null
                ? null
                : shelleyGenesisFile.resolveSibling(FILE_NAME))
            : config.resolveGenesisFile(
                NodeConfigFile.CONWAY_GENESIS_FILE, FILE_NAME, shelleyGenesisFile);
    if (file == null || !Files.isReadable(file)) {
      return Optional.empty();
    }
    byte[] bytes = Files.readAllBytes(file);
    NodeConfigFile.verifyGenesisHash(
        config, NodeConfigFile.CONWAY_GENESIS_HASH, bytes, file.toString());
    return Optional.of(parse(new String(bytes, java.nio.charset.StandardCharsets.UTF_8)));
  }

  /** Parse a Conway genesis document. */
  public static ConwayGenesis parse(String json) {
    Map<?, ?> root = asObject(DiagnosticsJson.parse(json));
    Map<Credential, Long> members = new LinkedHashMap<>();
    Ratio threshold = Ratio.ZERO;
    if (root.get("committee") instanceof Map<?, ?> committee) {
      if (committee.get("members") instanceof Map<?, ?> rawMembers) {
        for (Map.Entry<?, ?> e : rawMembers.entrySet()) {
          // AD134: the expiry epoch is an exact non-negative whole number, as uint() reads one.
          members.put(
              credential((String) e.getKey()), expiryEpoch((String) e.getKey(), e.getValue()));
        }
      }
      threshold = unitInterval(committee.get("threshold"));
    }
    List<Ratio> pool = thresholds(root.get("poolVotingThresholds"), POOL_THRESHOLD_KEYS);
    List<Ratio> drep = thresholds(root.get("dRepVotingThresholds"), DREP_THRESHOLD_KEYS);
    // ZD76: a document that carries both threshold groups seeds RATIFY, and then every governance
    // scalar must be present too (upstream's FromJSON requires them all). The narrower sibling
    // with only govActionLifetime still parses: it seeds no ratification.
    boolean seeds = !pool.isEmpty() && !drep.isEmpty();
    return new ConwayGenesis(
        members,
        threshold,
        // Both spellings are in the wild for the same ledger field (ucppCommitteeMinSize);
        // accepting either is cheaper than guessing wrong and silently ratifying with minSize 0.
        uint(root, "committeeMinSize", "minCommitteeSize", seeds),
        uint(root, "committeeMaxTermLength", null, seeds),
        uint(root, "govActionLifetime", null, seeds, ABSENT),
        uint(root, "govActionDeposit", null, seeds),
        uint(root, "dRepDeposit", null, seeds),
        uint(root, "dRepActivity", null, seeds),
        pool,
        drep,
        constitution(root.get("constitution")));
  }

  /**
   * DEBUG-EPOCHSTATE gate 10 (R2): the genesis constitution, or null when the document carries
   * none (the narrower sibling). Upstream shape (cardano-ledger a8202cd7f3, {@code
   * Conway/Genesis.hs:107} + {@code BaseTypes.hs:1020-1024}): {@code constitution: {anchor: {url,
   * dataHash}, script?}} — the anchor re-encoded to its canonical {@code [url, hash]} bytes
   * ({@link Cert.Anchor#toCbor}, the same bytes a snapshot carries), the script hash as its 28 bytes. A
   * present-but-malformed constitution is refused: silently starting unknown would serve a wrong
   * EpochState later.
   */
  private static SnapshotGovStateLoader.Constitution constitution(Object raw) {
    if (raw == null) {
      return null;
    }
    Map<?, ?> constitution = asObject(raw);
    Object anchorRaw = constitution.get("anchor");
    if (!(anchorRaw instanceof Map<?, ?> anchor)) {
      throw new IllegalArgumentException("conway-genesis constitution misses anchor: " + raw);
    }
    Object url = anchor.get("url");
    Object dataHash = anchor.get("dataHash");
    if (!(url instanceof String urlText) || !(dataHash instanceof String hashHex)) {
      throw new IllegalArgumentException("conway-genesis constitution anchor misses url/dataHash");
    }
    byte[] hash = HexFormat.of().parseHex(hashHex);
    if (hash.length != 32) {
      throw new IllegalArgumentException(
          "conway-genesis constitution anchor hash must be 32 bytes, got " + hash.length);
    }
    byte[] anchorCbor = new Cert.Anchor(urlText, hash).toCbor();
    Object script = constitution.get("script");
    if (script == null) {
      return new SnapshotGovStateLoader.Constitution(anchorCbor, Optional.empty());
    }
    if (!(script instanceof String scriptHex)) {
      throw new IllegalArgumentException("conway-genesis constitution script is not a hex string");
    }
    byte[] guardrails = HexFormat.of().parseHex(scriptHex);
    if (guardrails.length != 28) {
      throw new IllegalArgumentException(
          "conway-genesis constitution script must be 28 bytes, got " + guardrails.length);
    }
    return new SnapshotGovStateLoader.Constitution(anchorCbor, Optional.of(guardrails));
  }

  /**
   * {@code govActionLifetime}, or empty when the document does not carry one. {@code -1} is the
   * absent marker rather than {@code 0}, because a genesis that really says {@code 0} means a
   * lifetime of zero epochs and must still seed {@code LedgerState}'s proposal-deposit tracking.
   */
  public java.util.OptionalLong govActionLifetimeIfPresent() {
    return govActionLifetime >= 0
        ? java.util.OptionalLong.of(govActionLifetime)
        : java.util.OptionalLong.empty();
  }

  /**
   * The Conway positional {@code PParams} array RATIFY reads, at the given protocol version.
   *
   * <p>Every field {@code RatifyLoop} consults comes from genesis: the two threshold groups
   * (indices 22/23, {@code RatifyThresholds.decode}), {@code committeeMinSize} (24), {@code
   * govActionLifetime} (26), {@code govActionDeposit} (27), {@code dRepDeposit} (28), {@code
   * dRepActivity} (29), and the protocol version (12, which decides the CIP-1694 bootstrap phase).
   * The remaining slots — cost models, execution prices, the fee scalars — are the node's built-in
   * deployed-Conway baseline, which is exactly what this boot already serves over N2C when there is
   * no snapshot ({@code LocalStateQueryDispatcher.protocolParameters}); no ratification rule reads
   * them.
   *
   * <p>Built with {@link Enact#applyParameterChange} and {@link Enact#applyHardFork} — the same two
   * operations enactment itself uses — rather than a second pparams encoder, so the array can only
   * ever have the shape the enactment path produces.
   */
  public byte[] conwayPParams(long protocolMajor, long protocolMinor) {
    if (!ratifyCapable()) {
      throw new IllegalStateException(
          "conway-genesis carries no voting thresholds — it cannot seed RATIFY");
    }
    if (govActionLifetime < 0) {
      throw new IllegalStateException(
          "conway-genesis carries voting thresholds but no govActionLifetime");
    }
    byte[] update =
        new CborWriter()
            .writeMapHeader(8)
            .writeUInt(25) // → idx 22 pool_voting_thresholds
            .writeEncoded(thresholdArray(poolVotingThresholds))
            .writeUInt(26) // → idx 23 drep_voting_thresholds
            .writeEncoded(thresholdArray(dRepVotingThresholds))
            .writeUInt(27) // → idx 24 committeeMinSize
            .writeUInt(committeeMinSize)
            .writeUInt(28) // → idx 25 committeeMaxTermLength
            .writeUInt(committeeMaxTermLength)
            .writeUInt(29) // → idx 26 govActionLifetime
            .writeUInt(govActionLifetime)
            .writeUInt(30) // → idx 27 govActionDeposit
            .writeUInt(govActionDeposit)
            .writeUInt(31) // → idx 28 dRepDeposit
            .writeUInt(dRepDeposit)
            .writeUInt(32) // → idx 29 dRepActivity
            .writeUInt(dRepActivity)
            .toByteArray();
    return Enact.applyHardFork(
        Enact.applyParameterChange(ConwayProtocolParams.pparams(), update),
        new Governance.ProtocolVersion(protocolMajor, protocolMinor));
  }

  private static byte[] thresholdArray(List<Ratio> thresholds) {
    CborWriter w = new CborWriter().writeArrayHeader(thresholds.size());
    for (Ratio t : thresholds) {
      w.writeTag(30)
          .writeArrayHeader(2)
          .writeUInt(t.numerator().longValueExact())
          .writeUInt(t.denominator().longValueExact());
    }
    return w.toByteArray();
  }

  /** A threshold group, or the empty list when the document omits it entirely. */
  private static List<Ratio> thresholds(Object group, List<String> keys) {
    if (group == null) {
      return List.of();
    }
    Map<?, ?> m = asObject(group);
    return keys.stream()
        .map(
            k -> {
              Object v = m.get(k);
              if (v == null) {
                throw new IllegalArgumentException("conway-genesis threshold group misses " + k);
              }
              return unitInterval(v);
            })
        .toList();
  }

  private static final BigInteger WORD64_MAX =
      BigInteger.ONE.shiftLeft(64).subtract(BigInteger.ONE);

  /** Decimal places a JSON threshold may carry: {@code maxDecimalsWord64}. */
  private static final int MAX_DECIMALS_WORD64 = 19;

  /**
   * A {@code {numerator, denominator}} object or a JSON decimal → the exact {@link Ratio}, read as
   * the Haskell {@code UnitInterval} (a {@code BoundedRatio Word64}) {@code FromJSON}:
   * cardano-ledger a8202cd7f3 {@code
   * libs/cardano-ledger-core/src/Cardano/Ledger/BaseTypes.hs:438-466} (:403-431 in conway-1.22.1.0,
   * same text). A decimal is negative, "too precise" (more than 19 places) or "too big" (exponent
   * above 19) and refused; the reduced numerator and denominator must fit a Word64 and the value
   * must lie in [0, 1] ({@code boundRational}, :355-380).
   *
   * <p>A fractional JSON number reaches here as a {@link Double} (the shared JSON reader), so a
   * decimal is exact up to the shortest digits that identify that double.
   */
  public static Ratio unitInterval(Object value) {
    Ratio r;
    if (value instanceof Map<?, ?> m) {
      Object n = m.get("numerator");
      Object d = m.get("denominator");
      if (!(n instanceof Number) || !(d instanceof Number)) {
        throw new IllegalArgumentException("conway-genesis: not a rational: " + value);
      }
      // ZD77: the terms are integers; a fractional term used to be truncated toward zero before
      // the [0, 1] check, so 0.5/1 read as 0/1.
      BigInteger den = wholeNumber((Number) d, value);
      if (den.signum() == 0) {
        throw new IllegalArgumentException("conway-genesis: zero denominator: " + value);
      }
      r = new Ratio(wholeNumber((Number) n, value), den);
    } else if (value instanceof Number n) {
      BigDecimal d = new BigDecimal(n.toString()).stripTrailingZeros();
      if (d.signum() < 0) {
        throw new IllegalArgumentException("conway-genesis: threshold is negative: " + value);
      }
      if (d.scale() > MAX_DECIMALS_WORD64) {
        throw new IllegalArgumentException("conway-genesis: threshold too precise: " + value);
      }
      if (-d.scale() > MAX_DECIMALS_WORD64) {
        throw new IllegalArgumentException("conway-genesis: threshold too big: " + value);
      }
      r =
          d.scale() <= 0
              ? new Ratio(d.toBigIntegerExact(), BigInteger.ONE)
              : new Ratio(d.unscaledValue(), BigInteger.TEN.pow(d.scale()));
    } else {
      throw new IllegalArgumentException("conway-genesis: not a rational: " + value);
    }
    if (r.numerator().signum() < 0
        || r.numerator().compareTo(WORD64_MAX) > 0
        || r.denominator().compareTo(WORD64_MAX) > 0
        || r.compareTo(Ratio.ONE) > 0) {
      throw new IllegalArgumentException("conway-genesis: threshold outside [0, 1]: " + value);
    }
    return r;
  }

  /** A rational term as an integer; a fractional or out-of-range term is refused (ZD77). */
  private static BigInteger wholeNumber(Number term, Object whole) {
    try {
      return new BigDecimal(term.toString()).toBigIntegerExact();
    } catch (ArithmeticException | NumberFormatException e) {
      throw new IllegalArgumentException("conway-genesis: rational term is not whole: " + whole);
    }
  }

  private static long uint(Map<?, ?> root, String key, String altKey, boolean required) {
    return uint(root, key, altKey, required, 0L);
  }

  /**
   * A non-negative integer scalar. Absent yields {@code fallback} unless {@code required} (ZD76);
   * a present value that is not a non-negative whole number is refused (ZD78): it would be written
   * as a CBOR unsigned integer, and a negative one would wrap to a huge value.
   */
  private static long uint(
      Map<?, ?> root, String key, String altKey, boolean required, long fallback) {
    Object v = root.get(key);
    if (v == null && altKey != null) {
      v = root.get(altKey);
    }
    if (v == null) {
      if (required) {
        throw new IllegalArgumentException("conway-genesis misses " + key);
      }
      return fallback;
    }
    if (!(v instanceof Number n)) {
      throw new IllegalArgumentException("conway-genesis: " + key + " is not a number: " + v);
    }
    try {
      long out = new BigDecimal(n.toString()).toBigIntegerExact().longValueExact();
      if (out < 0) {
        throw new IllegalArgumentException("conway-genesis: " + key + " is negative: " + v);
      }
      return out;
    } catch (ArithmeticException | NumberFormatException e) {
      throw new IllegalArgumentException(
          "conway-genesis: " + key + " is not a non-negative integer: " + v);
    }
  }

  /** A committee member's expiry epoch: an exact non-negative whole JSON number (AD134). */
  private static long expiryEpoch(String member, Object v) {
    if (!(v instanceof Number n)) {
      throw new IllegalArgumentException(
          "conway-genesis: committee expiry of " + member + " is not a number: " + v);
    }
    try {
      long out = new BigDecimal(n.toString()).toBigIntegerExact().longValueExact();
      if (out < 0) {
        throw new IllegalArgumentException(
            "conway-genesis: committee expiry of " + member + " is negative: " + v);
      }
      return out;
    } catch (ArithmeticException | NumberFormatException e) {
      throw new IllegalArgumentException(
          "conway-genesis: committee expiry of " + member + " is not a non-negative integer: " + v);
    }
  }

  /** {@code keyHash-<hex>} → key credential, {@code scriptHash-<hex>} → script credential. */
  private static Credential credential(String tagged) {
    int dash = tagged.indexOf('-');
    if (dash < 0) {
      throw new IllegalArgumentException("malformed committee credential: " + tagged);
    }
    byte[] hash = HexFormat.of().parseHex(tagged.substring(dash + 1));
    return switch (tagged.substring(0, dash)) {
      case "keyHash" -> Credential.keyHash(hash);
      case "scriptHash" -> Credential.scriptHash(hash);
      default -> throw new IllegalArgumentException("unknown credential kind: " + tagged);
    };
  }

  private static Map<?, ?> asObject(Object o) {
    if (o instanceof Map<?, ?> m) {
      return m;
    }
    throw new IllegalArgumentException("expected a JSON object, got " + o);
  }
}
