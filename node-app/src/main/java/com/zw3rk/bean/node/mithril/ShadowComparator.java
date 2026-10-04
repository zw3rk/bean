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
import java.util.EnumMap;
import java.util.EnumSet;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;

/**
 * Compares a sealed certificate's message against bean's own recomputation of it — "shadow mode"
 * (plan {@code lode/plan/2026-10-04-mithril-full-signer-implementation.md} §5 MW1 row; research
 * draft §6 item 4: "For every sealed certificate of each type, bean computes the message for that
 * certificate's beacon and compares part by part ... logs MATCH/MISMATCH"). This is read-only and
 * never submits anything — it is the mandatory pre-condition for ever trusting a new entity's
 * signature (draft §0: "a signature over a wrong message is accepted for authentication, then
 * rejected with HTTP 500 ... or buffered with 202 and silently dropped. So a miscomputed message
 * gives no clean negative signal.").
 *
 * <h2>What is recomputed, and what is not</h2>
 *
 * Only the entity-specific parts are recomputed, via the matching {@link EntityMessageBuilder}
 * (I1). The three <b>seed parts</b> ({@code next_aggregate_verification_key}, {@code
 * next_protocol_parameters}, {@code current_epoch}) are taken from the sealed certificate itself,
 * exactly as every signer does in production — {@link EntityMessageBuilder}'s own javadoc: "a
 * builder answers ... nothing about seed parts ... the loop merges those in separately" — a signer
 * never computes its own seed parts, it reads them off the aggregator's data (plan §2 decision 3).
 * A divergence in an entity part is therefore attributable to bean's own computation; a divergence
 * in a seed part would mean a builder wrongly produced one (a builder-contract violation, not
 * something this comparator is designed to attribute, since it would be masked by the merge below —
 * see the class's test suite for why that is an acceptable trade rather than a silent gap).
 *
 * <h2>Fetching is not this class's job (REVIEW round-2, item c)</h2>
 *
 * The plan row's own wording ("fetch sealed certificates, recompute ... MATCH/MISMATCH") reads as
 * if this class fetches; it does not. {@link #compare} takes an already-fetched {@link
 * SignerAggregatorClient.CertificateEntry} and has no network or client dependency anywhere in this
 * file — fetching is the caller's job. That caller is S2 (this class's own javadoc already says "S2
 * wires it in" is how {@link EntityPolicy} gets used; the same applies here), which this freeze
 * does not own. This matters because the obvious fetch path, {@link
 * SignerAggregatorClient#certificates()} against the real {@code GET /certificates} listing, is
 * currently broken (every listing item is missing {@code multi_signature}, which {@code
 * HttpSignerAggregatorClient}'s parse requires, so the whole listing is silently discarded today —
 * see {@code ShadowComparatorRealCertificatesTest}'s {@code certificateFromListingItem} workaround
 * and this workstream's task report for the owner decision this leaves open).
 */
public final class ShadowComparator {

  private ShadowComparator() {}

  /**
   * The three parts every entity's message carries, sourced from the certificate, not recomputed.
   */
  private static final Set<ProtocolMessage.PartKey> SEED_KEYS =
      EnumSet.of(
          ProtocolMessage.PartKey.NEXT_AGGREGATE_VERIFICATION_KEY,
          ProtocolMessage.PartKey.NEXT_PROTOCOL_PARAMETERS,
          ProtocolMessage.PartKey.CURRENT_EPOCH);

  /** The outcome of one {@link #compare}. */
  public enum Verdict {
    /**
     * Every message part — recomputed entity parts plus the certificate's own seed parts — agrees.
     */
    MATCH,
    /** At least one part differs; {@link Result#firstDifferingPart()} names the first one. */
    MISMATCH
  }

  /**
   * One shadow comparison's full result: the verdict, the first differing part in canonical ({@link
   * ProtocolMessage.PartKey} declaration) order when {@link Verdict#MISMATCH}, and both messages
   * (for logging / diagnostics — plan §7.6 "the first differing part logged").
   */
  public record Result(
      Verdict verdict,
      Optional<ProtocolMessage.PartKey> firstDifferingPart,
      ProtocolMessage expected,
      ProtocolMessage recomputed) {

    public boolean isMatch() {
      return verdict == Verdict.MATCH;
    }
  }

  /**
   * Compare {@code sealed}'s own message against entity parts recomputed via {@code builder}.
   *
   * @throws IllegalArgumentException if {@code sealed} carries no recognisable {@link Beacon}
   *     ({@link Beacon#parse} returned empty for its {@code signed_entity_type}), or if {@code
   *     builder}'s {@link EntityMessageBuilder#kind()} does not match that beacon's kind
   */
  public static Result compare(
      SignerAggregatorClient.CertificateEntry sealed, EntityMessageBuilder builder) {
    Objects.requireNonNull(sealed, "sealed");
    Objects.requireNonNull(builder, "builder");
    Beacon beacon =
        sealed
            .beacon()
            .orElseThrow(
                () ->
                    new IllegalArgumentException(
                        "sealed certificate "
                            + sealed.certificate().hash()
                            + " carries no recognisable beacon"));
    if (beacon.kind() != builder.kind()) {
      throw new IllegalArgumentException(
          "builder kind "
              + builder.kind()
              + " does not match the sealed certificate's beacon kind "
              + beacon.kind());
    }

    ProtocolMessage expected = sealed.certificate().protocolMessage();
    ProtocolMessage recomputedEntityParts = builder.entityParts(beacon);

    EnumMap<ProtocolMessage.PartKey, String> merged = new EnumMap<>(recomputedEntityParts.parts());
    for (ProtocolMessage.PartKey seedKey : SEED_KEYS) {
      expected.part(seedKey).ifPresent(v -> merged.put(seedKey, v));
    }
    ProtocolMessage recomputed = new ProtocolMessage(merged);

    Optional<ProtocolMessage.PartKey> firstDiff = firstDifferingPart(expected, recomputed);
    Verdict verdict = firstDiff.isEmpty() ? Verdict.MATCH : Verdict.MISMATCH;

    if (verdict == Verdict.MATCH
        && !recomputed.computeHash().equals(sealed.certificate().signedMessage())) {
      // Every part matched but the hash still diverged: ProtocolMessage.computeHash() (or the
      // certificate's own signed_message) is suspect, not this shadow run — loud, not swallowed.
      throw new IllegalStateException(
          "protocol-message parts matched but computeHash() diverged from signed_message for "
              + sealed.certificate().hash());
    }
    return new Result(verdict, firstDiff, expected, recomputed);
  }

  /** The first {@link ProtocolMessage.PartKey}, in canonical order, whose value differs. */
  private static Optional<ProtocolMessage.PartKey> firstDifferingPart(
      ProtocolMessage expected, ProtocolMessage recomputed) {
    for (ProtocolMessage.PartKey key : ProtocolMessage.PartKey.values()) {
      if (!expected.part(key).equals(recomputed.part(key))) {
        return Optional.of(key);
      }
    }
    return Optional.empty();
  }
}
