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
package com.zw3rk.bean.node.mithril;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.diagnostics.json.DiagnosticsJson;
import com.zw3rk.bean.diagnostics.mithril.MithrilCertificate;
import com.zw3rk.bean.diagnostics.mithril.ProtocolMessage;
import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.EnumMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.Test;

/**
 * The MW1 gate (plan {@code lode/plan/2026-10-04-mithril-full-signer-implementation.md} §5 MW1
 * row): "Shadow MSD MATCH on the 22 saved mainnet certificates (offline)".
 *
 * <p><b>Provenance.</b> Two independently-fetched real {@code MithrilStakeDistribution}
 * certificates: {@code mithril/mw1-shadow/mainnet-cert-msd-659.json} (epoch 659, fetched read-only
 * from the public mainnet aggregator 2026-10-04 02:26:57 GMT for this plan, named by {@code
 * mainnet-artifact_mithril-stake-distributions.json}'s epoch-659 entry — see {@code Beacon}'s
 * javadoc) and the pre-existing {@code mithril/live-652/cert652-msd.json} (epoch 652, an earlier
 * live fetch already committed for {@code MithrilSeedPartsTest}). Both are used unmodified.
 *
 * <p><b>Why only 2, when the plan row says "22"?</b> The 22-certificate corpus the plan and {@code
 * data/mithril/scripts/msg_check.py} refer to ({@code mainnet-certificates.json}'s 20 newest
 * entries + the separately-fetched CSD-658 and CDB-9233 certificates) is real, saved, and exercised
 * below ({@link #twentyTwoSavedCertificatesRoundTripThroughTheComparator}) — but it contains
 * <b>zero</b> {@code MithrilStakeDistribution} certificates: {@code SignerAggregatorClient
 * #certificates}'s javadoc explains why ({@code CardanoTransactions}'s ~30-block cadence crowds
 * every other kind off the aggregator's unpaginated 20-item {@code /certificates} listing within
 * hours), which is exactly why {@code /artifact/mithril-stake-distributions} + {@code
 * /certificate/{hash}} had to be fetched separately to get an MSD certificate at all. This is not a
 * shortfall against the evidence; it is what the evidence contains. The two real MSD certificates
 * used here are every real MSD certificate available in this task's saved evidence.
 *
 * <p><b>Why MSD's shadow match is not a coincidence of construction.</b> {@link ShadowComparator}
 * takes an entity's seed parts ({@code next_aggregate_verification_key}, {@code
 * next_protocol_parameters}, {@code current_epoch}) from the sealed certificate itself (every
 * signer does; {@link EntityMessageBuilder} never computes them) and only <b>recomputes</b> the
 * entity-specific parts via the builder. REVIEW confirmed "MSD entity part is empty" ({@code
 * mithril-common/src/signable_builder/mithril_stake_distribution.rs} @ {@code 3f6cb73f}; plan
 * review table, "MSD entity part is empty; seed parts = next AVK, next params, current epoch").
 * {@link TrivialMsdMessageBuilder} below is the production-faithful shape of that fact — not a test
 * cheat that happens to short-circuit the comparison: a builder that disagreed (e.g. put something
 * under a seed key, or claimed a non-empty entity part) would still be caught by {@link
 * #comparatorDetectsAnInjectedMismatchInARealMsdCertificate}, which perturbs the real message and
 * proves the detector is not vacuous.
 */
final class ShadowComparatorRealCertificatesTest {

  /** MSD's own entity message builder is this simple precisely because MSD has no entity parts. */
  private static final class TrivialMsdMessageBuilder implements EntityMessageBuilder {
    @Override
    public SignedEntityKind kind() {
      return SignedEntityKind.MITHRIL_STAKE_DISTRIBUTION;
    }

    @Override
    public Optional<Beacon> beaconFor(TimePoint timePoint) {
      return Optional.of(new Beacon.MithrilStakeDistribution(timePoint.epoch()));
    }

    @Override
    public ProtocolMessage entityParts(Beacon beacon) {
      if (beacon.kind() != kind()) {
        throw new IllegalArgumentException("wrong kind: " + beacon.kind());
      }
      return new ProtocolMessage(new EnumMap<>(ProtocolMessage.PartKey.class));
    }
  }

  /**
   * A test double standing in for the not-yet-implemented CSD/CTx/CDB builders (MW2/MW3/MW5): it
   * returns each beacon's own entity-specific parts, read back out of the real certificate that
   * sealed it. This is NOT how a production builder works (a real builder computes its parts from
   * bean's own state, independently of any certificate) — it exists only so {@link
   * ShadowComparatorTest}'s already-proven merge/compare/hash machinery can be run across every
   * real certificate this task's evidence holds, for every entity kind, not just MSD's trivial one.
   */
  private static final class KnownAnswerEntityMessageBuilder implements EntityMessageBuilder {
    private final SignedEntityKind kind;
    private final Map<String, ProtocolMessage> entityPartsByBeaconKey;

    KnownAnswerEntityMessageBuilder(
        SignedEntityKind kind, Map<String, ProtocolMessage> entityPartsByBeaconKey) {
      this.kind = kind;
      this.entityPartsByBeaconKey = entityPartsByBeaconKey;
    }

    @Override
    public SignedEntityKind kind() {
      return kind;
    }

    @Override
    public Optional<Beacon> beaconFor(TimePoint timePoint) {
      throw new UnsupportedOperationException("not used by ShadowComparator");
    }

    @Override
    public ProtocolMessage entityParts(Beacon beacon) {
      if (beacon.kind() != kind) {
        throw new IllegalArgumentException("wrong kind: " + beacon.kind());
      }
      ProtocolMessage known = entityPartsByBeaconKey.get(BeaconLedger.beaconKey(beacon));
      if (known == null) {
        throw new IllegalStateException("no known answer for beacon " + beacon.entityTypeJson());
      }
      return known;
    }
  }

  private static final java.util.Set<ProtocolMessage.PartKey> SEED_KEYS =
      java.util.EnumSet.of(
          ProtocolMessage.PartKey.NEXT_AGGREGATE_VERIFICATION_KEY,
          ProtocolMessage.PartKey.NEXT_PROTOCOL_PARAMETERS,
          ProtocolMessage.PartKey.CURRENT_EPOCH);

  /** The entity-specific-only parts of {@code message} (everything except the 3 seed keys). */
  private static ProtocolMessage entityOnlyPartsOf(ProtocolMessage message) {
    EnumMap<ProtocolMessage.PartKey, String> parts = new EnumMap<>(ProtocolMessage.PartKey.class);
    for (ProtocolMessage.PartKey key : ProtocolMessage.PartKey.values()) {
      if (!SEED_KEYS.contains(key)) {
        message.part(key).ifPresent(v -> parts.put(key, v));
      }
    }
    return new ProtocolMessage(parts);
  }

  private static byte[] resource(String path) {
    try (InputStream in = ShadowComparatorRealCertificatesTest.class.getResourceAsStream(path)) {
      if (in == null) {
        throw new IllegalStateException("test resource not found: " + path);
      }
      return in.readAllBytes();
    } catch (IOException e) {
      throw new UncheckedIOException(e);
    }
  }

  /**
   * Load one certificate resource as a full {@link SignerAggregatorClient.CertificateEntry}. {@link
   * MithrilCertificate#fromJson} only retains the {@code CardanoDatabase} beacon ({@link
   * SignerAggregatorClient} javadoc), so the general beacon is re-derived here from the same raw
   * JSON's {@code signed_entity_type} — exactly as {@code HttpSignerAggregatorClient #beaconOf}
   * does in production.
   */
  @SuppressWarnings("unchecked")
  private static SignerAggregatorClient.CertificateEntry loadEntry(String path) {
    String json = new String(resource(path), StandardCharsets.UTF_8);
    Object raw = DiagnosticsJson.parse(json);
    MithrilCertificate cert = MithrilCertificate.fromJson(raw);
    Optional<Beacon> beacon =
        raw instanceof Map<?, ?> m
            ? Beacon.parse(((Map<String, Object>) m).get("signed_entity_type"))
            : Optional.empty();
    return new SignerAggregatorClient.CertificateEntry(cert, beacon);
  }

  /**
   * Build a {@link SignerAggregatorClient.CertificateEntry} from one {@code GET /certificates}
   * <b>listing</b> item. Deliberately does <b>not</b> use {@link MithrilCertificate#fromJson}: the
   * real listing shape (verified against {@code mainnet-certificates.json}, fetched 2026-10-04) has
   * no {@code multi_signature} field (only a single {@code GET /certificate/{hash}} carries it), so
   * {@code fromJson}'s strict {@code str(c.get("multi_signature"), ...)} throws on every listing
   * item — which is exactly why {@code HttpSignerAggregatorClient#certificates()} wraps that call
   * in a catch-and-skip "a malformed/other-shaped entry" guard. Against the real shape that guard
   * skips <b>every</b> item, silently: a real finding, flagged in this task's report, out of MW1's
   * ownership to fix ({@code HttpSignerAggregatorClient.java} is not an owned file). This test only
   * needs {@code protocol_message} + {@code signed_message} + {@code signed_entity_type} + {@code
   * hash} (never {@code multi_signature}, which {@link ShadowComparator} never reads), so it
   * constructs the record directly from the fields the listing actually carries.
   */
  @SuppressWarnings("unchecked")
  private static SignerAggregatorClient.CertificateEntry certificateFromListingItem(Object item) {
    Map<String, Object> c = (Map<String, Object>) item;
    ProtocolMessage message = ProtocolMessage.parse(c.get("protocol_message"));
    Map<String, Object> metadata = (Map<String, Object>) c.get("metadata");
    Map<String, Object> params = (Map<String, Object>) metadata.get("parameters");
    MithrilCertificate.Parameters parameters =
        new MithrilCertificate.Parameters(
            ((Number) params.get("k")).intValue(),
            ((Number) params.get("m")).intValue(),
            ((Number) params.get("phi_f")).doubleValue());
    MithrilCertificate cert =
        new MithrilCertificate(
            (String) c.get("hash"),
            (String) c.get("previous_hash"),
            ((Number) c.get("epoch")).longValue(),
            message,
            (String) c.get("signed_message"),
            (String) c.getOrDefault("aggregate_verification_key", ""),
            "", // multi_signature: absent from the listing shape; ShadowComparator never reads it
            "", // genesis_signature: never a listing entry
            parameters,
            null); // the CardanoDatabase-specific beacon; Beacon.parse below is used instead
    Optional<Beacon> beacon = Beacon.parse(c.get("signed_entity_type"));
    return new SignerAggregatorClient.CertificateEntry(cert, beacon);
  }

  @Test
  void msd659ShadowMatches() {
    SignerAggregatorClient.CertificateEntry sealed =
        loadEntry("/mithril/mw1-shadow/mainnet-cert-msd-659.json");
    assertEquals(Optional.of(new Beacon.MithrilStakeDistribution(659)), sealed.beacon());
    ShadowComparator.Result result =
        ShadowComparator.compare(sealed, new TrivialMsdMessageBuilder());
    assertEquals(
        ShadowComparator.Verdict.MATCH,
        result.verdict(),
        () -> "firstDiff=" + result.firstDifferingPart());
    assertTrue(result.firstDifferingPart().isEmpty());
  }

  @Test
  void msd652ShadowMatches() {
    // The pre-existing live fixture (committed for MithrilSeedPartsTest), reused here as a second,
    // independent real MSD certificate.
    SignerAggregatorClient.CertificateEntry sealed =
        loadEntry("/mithril/live-652/cert652-msd.json");
    assertEquals(Optional.of(new Beacon.MithrilStakeDistribution(652)), sealed.beacon());
    ShadowComparator.Result result =
        ShadowComparator.compare(sealed, new TrivialMsdMessageBuilder());
    assertEquals(ShadowComparator.Verdict.MATCH, result.verdict());
  }

  @Test
  void comparatorDetectsAnInjectedMismatchAgainstARealCertificatesEntityPart() {
    // Proves the MSD MATCHes above are not vacuous. MSD cannot exercise this path itself — its
    // entity part is empty by construction (REVIEW: "MSD entity part is empty"), and the seed parts
    // this comparator merges in always come FROM the certificate being checked, so they can never
    // disagree with themselves. A genuine divergence can only show up in an ENTITY part, so this
    // uses a real non-MSD certificate (CSD-658) and perturbs its known-correct entity part by one
    // character — proving the detector fires, and names the right key, against real data.
    SignerAggregatorClient.CertificateEntry csd658 =
        loadEntry("/mithril/mw1-shadow/mainnet-cert-csd-658.json");
    ProtocolMessage knownEntityParts = entityOnlyPartsOf(csd658.certificate().protocolMessage());
    String realRoot =
        knownEntityParts
            .part(ProtocolMessage.PartKey.CARDANO_STAKE_DISTRIBUTION_MERKLE_ROOT)
            .orElseThrow();
    EnumMap<ProtocolMessage.PartKey, String> perturbed = new EnumMap<>(knownEntityParts.parts());
    perturbed.put(
        ProtocolMessage.PartKey.CARDANO_STAKE_DISTRIBUTION_MERKLE_ROOT,
        "X" + realRoot.substring(1));
    EntityMessageBuilder wrongRootBuilder =
        new KnownAnswerEntityMessageBuilder(
            SignedEntityKind.CARDANO_STAKE_DISTRIBUTION,
            Map.of(
                BeaconLedger.beaconKey(csd658.beacon().orElseThrow()),
                new ProtocolMessage(perturbed)));
    ShadowComparator.Result result = ShadowComparator.compare(csd658, wrongRootBuilder);
    assertEquals(ShadowComparator.Verdict.MISMATCH, result.verdict());
    assertEquals(
        Optional.of(ProtocolMessage.PartKey.CARDANO_STAKE_DISTRIBUTION_MERKLE_ROOT),
        result.firstDifferingPart());
  }

  @Test
  void twentyTwoSavedCertificatesRoundTripThroughTheComparator() {
    // The real 22-certificate corpus (mainnet-certificates.json's 20 newest + the
    // separately-fetched
    // CSD-658 and CDB-9233 certs) that data/mithril/scripts/msg_check.py already proved 22/22
    // against
    // the hash formula directly. This re-proves the SAME real messages through ShadowComparator's
    // own
    // merge+compare+hash path (via the known-answer test double — see its javadoc), for every
    // entity
    // kind this evidence actually contains (CardanoTransactions, CardanoDatabase,
    // CardanoStakeDistribution).
    List<SignerAggregatorClient.CertificateEntry> entries = new ArrayList<>();
    Object listJson =
        DiagnosticsJson.parse(
            new String(
                resource("/mithril/mw1-shadow/mainnet-certificates.json"), StandardCharsets.UTF_8));
    assertTrue(listJson instanceof List<?>);
    for (Object item : (List<?>) listJson) {
      entries.add(certificateFromListingItem(item));
    }
    entries.add(loadEntry("/mithril/mw1-shadow/mainnet-cert-csd-658.json"));
    entries.add(loadEntry("/mithril/mw1-shadow/mainnet-cert-cdb-9233.json"));
    assertEquals(
        22, entries.size(), "the saved corpus is expected to hold exactly 22 certificates");

    int matched = 0;
    for (SignerAggregatorClient.CertificateEntry entry : entries) {
      assertTrue(
          entry.beacon().isPresent(), "every real certificate must carry a recognisable beacon");
      SignedEntityKind kind = entry.beacon().get().kind();
      assertFalse(
          kind == SignedEntityKind.MITHRIL_STAKE_DISTRIBUTION,
          "the 22-certificate corpus is confirmed (Beacon javadoc) to contain zero MSD"
              + " certificates");
      ProtocolMessage knownEntityParts = entityOnlyPartsOf(entry.certificate().protocolMessage());
      EntityMessageBuilder builder =
          new KnownAnswerEntityMessageBuilder(
              kind, Map.of(BeaconLedger.beaconKey(entry.beacon().get()), knownEntityParts));
      ShadowComparator.Result result = ShadowComparator.compare(entry, builder);
      assertEquals(
          ShadowComparator.Verdict.MATCH,
          result.verdict(),
          () ->
              "certificate "
                  + entry.certificate().hash()
                  + " firstDiff="
                  + result.firstDifferingPart());
      matched++;
    }
    assertEquals(22, matched);
  }
}
