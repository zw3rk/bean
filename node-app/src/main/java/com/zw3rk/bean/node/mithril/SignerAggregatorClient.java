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

import com.zw3rk.bean.diagnostics.mithril.MithrilCertificate;
import com.zw3rk.bean.diagnostics.mithril.ProtocolMessage;
import java.io.IOException;
import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * The signer-facing slice of the Mithril aggregator HTTP API (design phase S4, {@code
 * lode/plan/bean-native-mithril.md} §4; endpoints pinned to {@code openapi.yaml} @ {@code
 * e5f3c86b}). Kept as an interface so the {@linkplain HttpSignerAggregatorClient live HTTP client}
 * and a recorded/mock aggregator (the offline closed-loop gate) are interchangeable — the whole
 * register→sign pipeline is driven against a mock offline, then flipped to the live URL for the
 * operator's residual run.
 *
 * <ul>
 *   <li>{@code GET /epoch-settings} — {@link #epochSettings()}: the epoch, the STM protocol
 *       parameters ({@code k,m,phi_f}), and the current/next registered signer sets.
 *   <li>{@code GET /} — {@link #features()}: which {@code signed_entity_types} are active + the
 *       {@code aggregate_signature_type}.
 *   <li>{@code POST /register-signer} — {@link #registerSigner(String)}: the per-epoch key
 *       registration (201 on success).
 *   <li>{@code POST /register-signatures} — {@link #registerSignatures(String)}: a single signature
 *       (201 accepted / 202 queued).
 * </ul>
 */
interface SignerAggregatorClient {

  /**
   * The upstream page cap every certificate/artifact listing endpoint applies, newest first (REVIEW
   * round-4): upstream hard-codes this constant independently in five route handlers, all {@code
   * pub const LIST_MAX_ITEMS: usize = 20} (@ {@code 3f6cb73f}): {@code
   * http_server/routes/certificate_routes.rs:61} (for {@link #certificates()}), {@code
   * http_server/routes/artifact_routes/mithril_stake_distribution.rs:47}, {@code
   * .../cardano_stake_distribution.rs:65}, {@code .../cardano_transaction.rs:46}, and {@code
   * .../cardano_database.rs:90} (the four routes behind {@link #artifacts(SignedEntityKind)}). A
   * caller after history beyond these {@value #LIST_MAX_ITEMS} rows must paginate by epoch/hash
   * (not available on this freeze) rather than assume one call sees everything.
   */
  int LIST_MAX_ITEMS = 20;

  /** {@code GET /epoch-settings}. */
  EpochSettings epochSettings() throws IOException;

  /** {@code GET /} — aggregator capabilities. */
  AggregatorFeatures features() throws IOException;

  /**
   * {@code POST /register-signer} with a {@link MithrilSignerWire#registerSignerBody} JSON body.
   */
  void registerSigner(String jsonBody) throws IOException;

  /**
   * {@code POST /register-signatures} with a {@link MithrilSignerWire#registerSignatureBody} JSON
   * body.
   */
  SignatureOutcome registerSignatures(String jsonBody) throws IOException;

  /**
   * The {@link ProtocolMessage} of the newest certificate the aggregator holds for {@code epoch},
   * if any. This is the byte-exact source of the epoch's <b>seed parts</b> ({@code
   * next_aggregate_verification_key} + {@code next_protocol_parameters}): every certificate for an
   * epoch carries the same seed parts (the seed builder injects them into every message), so a
   * signer reuses them verbatim rather than recomputing — a recomputation mismatch would sign the
   * wrong {@code ProtocolMessage} and be rejected (plan §6.4 "ProtocolMessage seed parts"
   * pre-check). The default is empty (the offline mock has no certificate history); {@link
   * HttpSignerAggregatorClient} reads {@code GET /certificates}.
   *
   * <p><b>REVIEW round-2 (Low, non-blocking) — deliberate carry, not a gap.</b> {@link
   * HttpSignerAggregatorClient} scans {@link #certificates()}, so this method inherits that
   * endpoint's own {@value #LIST_MAX_ITEMS}-newest cap rather than routing through {@link
   * #artifacts(SignedEntityKind)} + {@link #certificate(String)} the way {@link #certificates()}'s
   * own Javadoc sends an MSD/CSD lookup. This is sound for {@code epoch}'s own seed parts: any
   * certificate the aggregator has sealed for the <i>current</i> signing epoch is, by construction,
   * among the newest {@value #LIST_MAX_ITEMS} (CTx's ≈30-block cadence means a same-epoch
   * certificate is never more than a handful of entries old). A caller needing an <i>older</i>
   * epoch's seed parts — outside this freeze's scope; see {@code LiveSignerContext}, S2 — must
   * resolve one itself via {@link #artifacts(SignedEntityKind)} + {@link #certificate(String)}
   * instead of this method.
   */
  default java.util.Optional<ProtocolMessage> latestCertificateMessage(long epoch)
      throws IOException {
    return java.util.Optional.empty();
  }

  /**
   * {@code GET /protocol-configuration/{epoch}} — the aggregation-epoch protocol configuration
   * (interface freeze S0, plan §4 I4; REVIEW M2/M9): the STM parameters and {@code
   * cardano_transactions}/{@code cardano_blocks_transactions} signing configs <b>for signing at
   * {@code epoch + 1}</b>, and the entity kinds allowed that epoch. M2: this is the fix for bean's
   * current fallback (hashing {@code /epoch-settings.signer_registration_protocol}, which is the
   * <em>registration</em> config for {@code epoch + 2}, one epoch too far ahead). Default empty —
   * the offline mock has no protocol-configuration history; {@link HttpSignerAggregatorClient}
   * implements the real call. Not wired into the loop by this interface freeze (S2 does that).
   *
   * <p><b>A 404 is empty, not an error</b> (REVIEW, consistent with {@link #certificate(String)}):
   * upstream {@code openapi.yaml} declares 404 "protocol configuration not found" for this
   * endpoint, and the live aggregator answers it for an epoch outside its history — a caller must
   * get the same clean {@link Optional#empty()} branch it gets from {@link #certificate(String)},
   * never an {@link IOException} that would surface as a tick {@code ERROR} (log-and-retry) for
   * what is simply "not available yet".
   */
  default Optional<ProtocolConfiguration> protocolConfiguration(long epoch) throws IOException {
    return Optional.empty();
  }

  /**
   * One certificate the aggregator holds, paired with the {@link Beacon} {@link Beacon#parse}
   * recovers from its {@code signed_entity_type} JSON (interface freeze S0, REVIEW gap fix): {@link
   * MithrilCertificate} itself retains only the {@code CardanoDatabase} beacon (it predates this
   * freeze and drops every other kind's beacon in {@code fromJson}), so {@link #certificates()} and
   * {@link #certificate(String)} hand the shadow comparator (MW1) the beacon alongside the
   * certificate rather than forcing it to re-derive one from JSON it never sees. {@link #beacon()}
   * is {@link Optional#empty()} only when the certificate's {@code signed_entity_type} is a kind
   * {@link Beacon#parse} does not recognise.
   *
   * <p><b>REVIEW round-2 Low — {@code certificate().multiSignatureHex()} on a {@link
   * #certificates()} row is the {@code ""} sentinel, never the real signature</b> (the real {@code
   * GET /certificates} listing carries no {@code multi_signature} field at all — round-2 item 6,
   * {@link HttpSignerAggregatorClient}). A caller that needs the actual STM multi-signature, e.g.
   * to verify it, must resolve the certificate's {@code hash} through {@link #certificate(String)}
   * first.
   */
  record CertificateEntry(
      MithrilCertificate certificate, Optional<Beacon> beacon, long wireBytes) {

    /** An entry with no known wire size (an in-memory source); counts as 0 against a budget. */
    public CertificateEntry(MithrilCertificate certificate, Optional<Beacon> beacon) {
      this(certificate, beacon, 0L);
    }
  }

  /**
   * {@code GET /certificates} — the {@value #LIST_MAX_ITEMS} <b>newest</b> certificates the
   * aggregator holds, newest first (interface freeze S0, plan §4 I4; <b>REVIEW round-4:
   * corrected</b> — this Javadoc previously said "every certificate the aggregator currently
   * holds", which upstream's hard-coded {@link #LIST_MAX_ITEMS} cap makes false). The live mainnet
   * listing is exactly {@value #LIST_MAX_ITEMS} entries (verified 2026-10-04, {@code
   * data/mithril/mainnet-certificates.json}: 19 {@code CardanoTransactions} + 1 {@code
   * CardanoDatabase}, <b>zero</b> {@code MithrilStakeDistribution} or {@code
   * CardanoStakeDistribution} — CTx's ≈30-block cadence crowds every other kind off this list
   * within hours). <b>This method is therefore not a way to locate an MSD or CSD certificate</b>: a
   * caller that needs one must go through {@link #artifacts(SignedEntityKind)} for that kind's
   * {@code certificate_hash}, then {@link #certificate(String)}. Every row's {@code
   * certificate().multiSignatureHex()} is the {@code ""} sentinel, never the real signature ({@link
   * CertificateEntry}'s own Javadoc) — resolve through {@link #certificate(String)} when the real
   * signature is needed. Used by the shadow comparator (MW1) and by {@link
   * #latestCertificateMessage}. Default empty; {@link HttpSignerAggregatorClient} implements the
   * real call.
   */
  default List<CertificateEntry> certificates() throws IOException {
    return List.of();
  }

  /**
   * {@code GET /certificate/{hash}} — one certificate by hash, or {@link Optional#empty()} if the
   * aggregator does not have it (a 404, not an error — plan §4 I4). Default empty; {@link
   * HttpSignerAggregatorClient} implements the real call.
   */
  default Optional<CertificateEntry> certificate(String hash) throws IOException {
    return Optional.empty();
  }

  /**
   * One row of an {@link #artifacts(SignedEntityKind)} listing: the {@link Beacon} the row's own
   * fields identify, and the {@code certificate_hash} of the certificate that sealed it (REVIEW
   * round-4 gap fix — plan §4 I4). See {@link #artifacts(SignedEntityKind)} for the wire shapes
   * this is parsed from.
   */
  record ArtifactEntry(Beacon beacon, String certificateHash) {}

  /**
   * {@code GET /artifact/<entity>} — the {@value #LIST_MAX_ITEMS} newest sealed artifacts of {@code
   * kind}, newest first (REVIEW round-4 gap fix — plan §4 I4). This is the path {@link
   * #certificates()}'s cap closes off for {@code MithrilStakeDistribution} and {@code
   * CardanoStakeDistribution}: on mainnet {@link #certificates()} alone can never surface one of
   * their certificate hashes (its Javadoc above), so the shadow comparator (MW1) and S2/S3 must
   * start here to find a kind's recent {@code certificate_hash}, then resolve it with {@link
   * #certificate(String)}. Routes and row shapes (verified against the real listings, {@code
   * data/mithril/mainnet-artifact_*.json}, fetched 2026-10-04, read-only; routes pinned to {@code
   * openapi.yaml:208-450} @ {@code 3f6cb73f}):
   *
   * <ul>
   *   <li>{@link SignedEntityKind#MITHRIL_STAKE_DISTRIBUTION} — {@code
   *       /artifact/mithril-stake-distributions}; each row carries a bare {@code epoch}.
   *   <li>{@link SignedEntityKind#CARDANO_STAKE_DISTRIBUTION} — {@code
   *       /artifact/cardano-stake-distributions}; each row carries a bare {@code epoch}.
   *   <li>{@link SignedEntityKind#CARDANO_TRANSACTIONS} — {@code /artifact/cardano-transactions};
   *       each row carries {@code epoch} + {@code block_number}.
   *   <li>{@link SignedEntityKind#CARDANO_DATABASE} — {@code /artifact/cardano-database}; each row
   *       nests both under a {@code beacon} object, {@code {"epoch":…,"immutable_file_number":…}}.
   * </ul>
   *
   * Every row also carries a top-level {@code certificate_hash} (all four shapes). Default empty
   * (the offline mock has no artifact history); {@link HttpSignerAggregatorClient} implements the
   * real call, skipping any row it cannot parse rather than failing the whole listing — matching
   * {@link #certificates()}'s own leniency.
   */
  default List<ArtifactEntry> artifacts(SignedEntityKind kind) throws IOException {
    return List.of();
  }

  /**
   * {@code GET /protocol-configuration/{epoch}}'s parsed response (interface freeze S0, plan §4 I4;
   * wire shape {@code data/mithril/mainnet-protocol-configuration_659.json}, fetched 2026-10-04):
   *
   * <pre>{@code
   * {"protocol_parameters":{"k":1944,"m":16948,"phi_f":0.2},
   *  "cardano_transactions_signing_config":{"security_parameter":100,"step":30},
   *  "cardano_blocks_transactions_signing_config":{"security_parameter":100,"step":30},
   *  "available_signed_entity_types":["MithrilStakeDistribution","CardanoStakeDistribution",
   *                                    "CardanoDatabase","CardanoTransactions"]}
   * }</pre>
   *
   * @param cardanoTransactionsSigningConfig {@link Optional} because upstream declares it so
   *     (REVIEW: {@code #[serde(skip_serializing_if = "Option::is_none")] pub
   *     cardano_transactions_signing_config: Option<...>}, {@code
   *     mithril-common/src/messages/protocol_configuration.rs:17-18} @ {@code 3f6cb73f}) — present
   *     on mainnet today, but a caller must not assume it, the way the pre-REVIEW implementation
   *     wrongly did (it treated this field as required and threw when an aggregator omitted it)
   * @param cardanoBlocksTransactionsSigningConfig present on mainnet today (M9: {@code
   *     CardanoBlocksTransactions} is configured ahead of being enabled — {@code
   *     available_signed_entity_types} is the activation gate, not this field's presence), but kept
   *     {@link Optional} since this plan does not depend on it (CBT is out of scope, §1)
   */
  record ProtocolConfiguration(
      ProtocolParams protocolParameters,
      Optional<SigningConfig> cardanoTransactionsSigningConfig,
      Optional<SigningConfig> cardanoBlocksTransactionsSigningConfig,
      List<String> availableSignedEntityTypes) {

    /** A {@code {security_parameter, step}} signing-config pair (shared by CTx and CBT). */
    public record SigningConfig(long securityParameter, long step) {

      static SigningConfig parse(Object json, String field) {
        if (!(json instanceof Map<?, ?> obj)) {
          throw new IllegalArgumentException("protocol-configuration has no " + field + " object");
        }
        long securityParameter =
            asLong(obj.get("security_parameter"), field + ".security_parameter");
        long step = asLong(obj.get("step"), field + ".step");
        // AD65: both are u64 upstream (BlockNumberOffset / BlockNumber), which serde refuses
        // below zero; a negative would silently yield a beacon the aggregator never certifies.
        // Zero is valid upstream (the step is clamped to the block-range length, as
        // CtxMessageBuilder does), so only a negative value is refused.
        if (securityParameter < 0 || step < 0) {
          throw new IllegalArgumentException(
              "protocol-configuration "
                  + field
                  + " must not be negative: security_parameter="
                  + securityParameter
                  + ", step="
                  + step);
        }
        return new SigningConfig(securityParameter, step);
      }
    }

    /**
     * An absent or JSON-null optional signing config is empty; a PRESENT value that is not an
     * object is malformed and loud (ZD89), never folded into "absent" (which would silently stop
     * the CTx beacons).
     */
    private static Optional<SigningConfig> optionalSigningConfig(Map<?, ?> obj, String key) {
      Object v = obj.get(key);
      if (v == null) {
        return Optional.empty();
      }
      if (!(v instanceof Map<?, ?> m)) {
        throw new IllegalArgumentException("protocol-configuration's " + key + " is not an object");
      }
      return Optional.of(SigningConfig.parse(m, key));
    }

    static ProtocolConfiguration parse(Object json) {
      if (!(json instanceof Map<?, ?> obj)) {
        throw new IllegalArgumentException("protocol-configuration is not a JSON object");
      }
      Object pp = obj.get("protocol_parameters");
      if (!(pp instanceof Map<?, ?> ppm)) {
        throw new IllegalArgumentException("protocol-configuration has no protocol_parameters");
      }
      ProtocolParams params =
          new ProtocolParams(
              asLong(ppm.get("k"), "k"),
              asLong(ppm.get("m"), "m"),
              asDouble(ppm.get("phi_f"), "phi_f"));
      Optional<SigningConfig> ctx =
          optionalSigningConfig(obj, "cardano_transactions_signing_config");
      Optional<SigningConfig> cbt =
          optionalSigningConfig(obj, "cardano_blocks_transactions_signing_config");
      // REVIEW: upstream marks this field required (minItems 1; openapi.yaml:1137-1139 lists only
      // protocol_parameters + available_signed_entity_types as required) — a missing or malformed
      // gate must be loud, never silently "nothing allowed" (the pre-REVIEW code defaulted to an
      // empty list here, so allows() answered false for every entity without any signal why; proven
      // in logs/s0-round3-red-available-types.log).
      if (!(obj.get("available_signed_entity_types") instanceof List<?> rawTypes)) {
        throw new IllegalArgumentException(
            "protocol-configuration has no available_signed_entity_types list");
      }
      // REVIEW round-4: the round-3 fix above closed the MISSING case but left two others that fail
      // the identical way (allows() silently false for every entity, no signal why) — upstream
      // declares this array minItems:1 (openapi.yaml:1150 @ 3f6cb73f) and every element a
      // SignedEntityTypes string (openapi.yaml:1148-1149), so an empty array or a non-string
      // element is exactly as malformed as a missing array and must be exactly as loud.
      if (rawTypes.isEmpty()) {
        throw new IllegalArgumentException(
            "protocol-configuration's available_signed_entity_types is empty"
                + " (upstream openapi.yaml:1150 requires minItems: 1)");
      }
      List<String> types = new ArrayList<>();
      for (Object o : rawTypes) {
        if (!(o instanceof String t)) {
          throw new IllegalArgumentException(
              "protocol-configuration's available_signed_entity_types has a non-string element: "
                  + o);
        }
        types.add(t);
      }
      return new ProtocolConfiguration(params, ctx, cbt, List.copyOf(types));
    }

    /** Whether {@code entityType} (e.g. {@code "CardanoDatabase"}) is allowed this epoch (M9). */
    public boolean allows(String entityType) {
      return availableSignedEntityTypes.contains(entityType);
    }
  }

  /**
   * {@code GET /signers/registered/{epoch}} — the stakes an already-closed registration round
   * recorded, keyed by party id (no verification key here; that lives in {@code /epoch-settings}).
   * This is the authoritative stake source for a certificate's AVK: the aggregator computes the AVK
   * from whatever this round recorded, never from a signer's own locally-observed σ (bean's own σ
   * can differ at the ppm level — B2, {@code lode/plan/bean-native-mithril.md} §6.6).
   */
  RegistrationRound registeredSigners(long epoch) throws IOException;

  /** One party's stake as a closed registration round recorded it. */
  record Registration(String partyId, long stake) {}

  /**
   * A closed registration round: the epoch it was recorded under ({@code registeredAt}), the epoch
   * it becomes authoritative for signing ({@code signingAt} — the aggregator states this directly;
   * empirically {@code signingAt == registeredAt + 2}, mithril's two-epoch signer warm-up), and the
   * per-party stakes it recorded.
   */
  record RegistrationRound(long registeredAt, long signingAt, List<Registration> registrations) {

    static RegistrationRound parse(Object json) {
      if (!(json instanceof Map<?, ?> obj)) {
        throw new IllegalArgumentException("registered-signers round is not a JSON object");
      }
      long registeredAt = asLong(obj.get("registered_at"), "registered_at");
      long signingAt = asLong(obj.get("signing_at"), "signing_at");
      List<Registration> registrations = new ArrayList<>();
      Object rows = obj.get("registrations");
      if (rows != null && !(rows instanceof List<?>)) {
        throw new IllegalArgumentException("registered-signers registrations is not an array");
      }
      if (rows instanceof List<?> list) {
        // ZD90: a malformed row is loud, never silently dropped (a dropped row changes the
        // signer set the seed parts are derived from).
        for (Object o : list) {
          if (!(o instanceof Map<?, ?> r)
              || !(r.get("party_id") instanceof String partyId)
              || r.get("stake") == null) {
            throw new IllegalArgumentException("malformed registered-signers registration row");
          }
          // Stakes exceed exact-double range in aggregate — never parse as double.
          registrations.add(new Registration(partyId, asLong(r.get("stake"), "stake")));
        }
      }
      return new RegistrationRound(registeredAt, signingAt, List.copyOf(registrations));
    }
  }

  /** The two success dispositions of a signature registration (HTTP 201 vs 202). */
  enum SignatureOutcome {
    /** 201 — accepted into an open message immediately. */
    ACCEPTED,
    /** 202 — buffered/queued (no open message yet). */
    QUEUED
  }

  /** The STM protocol parameters an epoch registers under. */
  record ProtocolParams(long k, long m, double phiF) {
    public ProtocolParams {
      // m is aggregator-supplied and sizes the signer's lottery loop: refuse an absurd value here
      // so a hostile epoch setting fails the tick (an Exception) instead of exhausting the heap.
      if (m < 0 || m > MithrilBls.MAX_LOTTERY_INDICES) {
        throw new IllegalArgumentException(
            "protocol parameter m="
                + m
                + " is outside [0, "
                + MithrilBls.MAX_LOTTERY_INDICES
                + "]");
      }
    }
  }

  /**
   * A registered signer as {@code epoch-settings} carries it (no stake — the signer supplies σ).
   */
  record SignerEntry(String partyId, String verificationKeyHex) {}

  /** The parsed {@code /epoch-settings} response. */
  record EpochSettings(
      long epoch,
      ProtocolParams params,
      List<SignerEntry> currentSigners,
      List<SignerEntry> nextSigners) {

    static EpochSettings parse(Object json) {
      if (!(json instanceof Map<?, ?> obj)) {
        throw new IllegalArgumentException("epoch-settings is not a JSON object");
      }
      long epoch = asLong(obj.get("epoch"), "epoch");
      Object p = obj.get("signer_registration_protocol");
      if (!(p instanceof Map<?, ?> pm)) {
        throw new IllegalArgumentException("epoch-settings has no signer_registration_protocol");
      }
      ProtocolParams params =
          new ProtocolParams(
              asLong(pm.get("k"), "k"),
              asLong(pm.get("m"), "m"),
              asDouble(pm.get("phi_f"), "phi_f"));
      return new EpochSettings(
          epoch, params, signers(obj.get("current_signers")), signers(obj.get("next_signers")));
    }

    private static List<SignerEntry> signers(Object arr) {
      List<SignerEntry> out = new ArrayList<>();
      if (arr != null && !(arr instanceof List<?>)) {
        throw new IllegalArgumentException("epoch-settings signer list is not an array");
      }
      if (arr instanceof List<?> list) {
        // ZD90: a malformed row is loud — dropping a next_signers row would silently defeat
        // computeSeedParts' join-gap guard and sign a divergent next AVK.
        for (Object o : list) {
          if (!(o instanceof Map<?, ?> s)
              || !(s.get("party_id") instanceof String pid)
              || !(s.get("verification_key") instanceof String vkhex)) {
            throw new IllegalArgumentException("malformed epoch-settings signer row");
          }
          out.add(new SignerEntry(pid, vkhex));
        }
      }
      return List.copyOf(out);
    }
  }

  /** The parsed {@code GET /} aggregator capabilities. */
  record AggregatorFeatures(
      String openApiVersion, List<String> signedEntityTypes, String aggregateSignatureType) {

    static AggregatorFeatures parse(Object json) {
      if (!(json instanceof Map<?, ?> obj)) {
        throw new IllegalArgumentException("aggregator features is not a JSON object");
      }
      String apiVersion = obj.get("open_api_version") instanceof String v ? v : "";
      List<String> types = new ArrayList<>();
      String aggType = "";
      // ZD91: upstream requires capabilities.signed_entity_types; a malformed answer is loud, not
      // "nothing advertised" (which would silently halt registration and signing).
      if (!(obj.get("capabilities") instanceof Map<?, ?> caps)) {
        throw new IllegalArgumentException("aggregator features has no capabilities object");
      }
      if (!(caps.get("signed_entity_types") instanceof List<?> list)) {
        throw new IllegalArgumentException("aggregator capabilities has no signed_entity_types");
      }
      for (Object o : list) {
        if (!(o instanceof String t)) {
          throw new IllegalArgumentException("aggregator signed_entity_types has a non-string");
        }
        types.add(t);
      }
      Object sig = caps.get("aggregate_signature_type");
      if (sig instanceof String t) {
        aggType = t;
      } else if (sig != null) {
        throw new IllegalArgumentException("aggregate_signature_type is not a string");
      }
      return new AggregatorFeatures(apiVersion, List.copyOf(types), aggType);
    }

    /** Whether {@code entityType} (e.g. {@code "CardanoDatabase"}) is currently signed. */
    boolean signs(String entityType) {
      return signedEntityTypes.contains(entityType);
    }
  }

  /**
   * A Mithril aggregator u64 field (CN137). Upstream deserialises these with serde into {@code u64},
   * which accepts only an integer token and refuses every number written with a fraction or an
   * exponent ({@code 200.0}, {@code 1e3}) even when its value is whole. The JSON layer keeps an
   * integer token as {@link Long} and any other spelling as {@link BigDecimal} (or {@link Double}
   * beyond the long range), so only a {@code Long} — or a scale-0 {@code BigDecimal} that fits a
   * long — converts; a {@code Double} is by construction a non-integer token or out of range.
   */
  private static long asLong(Object o, String field) {
    if (o instanceof Long l) {
      return l;
    }
    if (o instanceof BigDecimal bd && bd.scale() == 0) {
      try {
        return bd.longValueExact();
      } catch (ArithmeticException e) {
        throw new IllegalArgumentException(
            "epoch-settings field '" + field + "' is not an exact long: " + o, e);
      }
    }
    throw new IllegalArgumentException(
        "epoch-settings field '" + field + "' is not an integer: " + o);
  }

  private static double asDouble(Object o, String field) {
    // GEN14-1: DiagnosticsJson.number() returns BigDecimal for fractional JSON numbers.
    if (o instanceof Number n) {
      return n.doubleValue();
    }
    throw new IllegalArgumentException(
        "epoch-settings field '" + field + "' is not a number: " + o);
  }
}
