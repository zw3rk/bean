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

import com.zw3rk.bean.diagnostics.mithril.ProtocolMessage;
import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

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

  /** {@code GET /epoch-settings}. */
  EpochSettings epochSettings() throws IOException;

  /** {@code GET /} — aggregator capabilities. */
  AggregatorFeatures features() throws IOException;

  /**
   * {@code POST /register-signer} with a {@link MithrilSignerWire#registerSignerBody} JSON body.
   */
  void registerSigner(String jsonBody) throws IOException;

  /**
   * {@code POST /register-signatures} with a {@link
   * MithrilSignerWire#registerCardanoDatabaseSignatureBody} JSON body.
   */
  SignatureOutcome registerSignatures(String jsonBody) throws IOException;

  /**
   * The {@link ProtocolMessage} of the newest certificate the aggregator holds for {@code epoch}, if
   * any. This is the byte-exact source of the epoch's <b>seed parts</b> ({@code
   * next_aggregate_verification_key} + {@code next_protocol_parameters}): every certificate for an
   * epoch carries the same seed parts (the seed builder injects them into every message), so a signer
   * reuses them verbatim rather than recomputing — a recomputation mismatch would sign the wrong
   * {@code ProtocolMessage} and be rejected (plan §6.4 "ProtocolMessage seed parts" pre-check). The
   * default is empty (the offline mock has no certificate history); {@link HttpSignerAggregatorClient}
   * reads {@code GET /certificates}.
   */
  default java.util.Optional<ProtocolMessage> latestCertificateMessage(long epoch)
      throws IOException {
    return java.util.Optional.empty();
  }

  /**
   * {@code GET /signers/registered/{epoch}} — the stakes an already-closed registration round
   * recorded, keyed by party id (no verification key here; that lives in {@code /epoch-settings}).
   * This is the authoritative stake source for a certificate's AVK: the aggregator computes the
   * AVK from whatever this round recorded, never from a signer's own locally-observed σ (bean's
   * own σ can differ at the ppm level — B2, {@code lode/plan/bean-native-mithril.md} §6.6).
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
      if (obj.get("registrations") instanceof List<?> list) {
        for (Object o : list) {
          if (o instanceof Map<?, ?> r
              && r.get("party_id") instanceof String partyId
              && r.get("stake") != null) {
            // Stakes exceed exact-double range in aggregate — never parse as double.
            registrations.add(new Registration(partyId, asLong(r.get("stake"), "stake")));
          }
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
  record ProtocolParams(long k, long m, double phiF) {}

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
      if (arr instanceof List<?> list) {
        for (Object o : list) {
          if (o instanceof Map<?, ?> s) {
            Object party = s.get("party_id");
            Object vk = s.get("verification_key");
            if (party instanceof String pid && vk instanceof String vkhex) {
              out.add(new SignerEntry(pid, vkhex));
            }
          }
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
      if (obj.get("capabilities") instanceof Map<?, ?> caps) {
        if (caps.get("signed_entity_types") instanceof List<?> list) {
          for (Object o : list) {
            if (o instanceof String t) {
              types.add(t);
            }
          }
        }
        if (caps.get("aggregate_signature_type") instanceof String t) {
          aggType = t;
        }
      }
      return new AggregatorFeatures(apiVersion, List.copyOf(types), aggType);
    }

    /** Whether {@code entityType} (e.g. {@code "CardanoDatabase"}) is currently signed. */
    boolean signs(String entityType) {
      return signedEntityTypes.contains(entityType);
    }
  }

  private static long asLong(Object o, String field) {
    if (o instanceof Long l) {
      return l;
    }
    if (o instanceof Double d && d == Math.floor(d)) {
      return (long) (double) d;
    }
    throw new IllegalArgumentException(
        "epoch-settings field '" + field + "' is not an integer: " + o);
  }

  private static double asDouble(Object o, String field) {
    if (o instanceof Double d) {
      return d;
    }
    if (o instanceof Long l) {
      return (double) l;
    }
    throw new IllegalArgumentException(
        "epoch-settings field '" + field + "' is not a number: " + o);
  }
}
