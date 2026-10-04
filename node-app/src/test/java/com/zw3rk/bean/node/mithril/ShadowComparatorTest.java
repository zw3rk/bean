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
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.diagnostics.mithril.MithrilCertificate;
import com.zw3rk.bean.diagnostics.mithril.ProtocolMessage;
import java.util.EnumMap;
import java.util.Optional;
import org.junit.jupiter.api.Test;

/**
 * {@link ShadowComparator}'s contract against small, hand-built messages (synthetic — the real-data
 * gate is {@link ShadowComparatorRealCertificatesTest}): it recomputes only the entity-specific
 * parts via the {@link EntityMessageBuilder} (plan §4 I1), takes the seed parts ({@code
 * next_aggregate_verification_key}, {@code next_protocol_parameters}, {@code current_epoch}) from
 * the sealed certificate itself — exactly as every signer does (it never computes them, {@code
 * EntityMessageBuilder} javadoc) — and reports the first differing {@link ProtocolMessage.PartKey}
 * in canonical (declaration) order, not insertion order.
 */
final class ShadowComparatorTest {

  private static final ProtocolMessage.PartKey EPOCH_KEY =
      ProtocolMessage.PartKey.CARDANO_STAKE_DISTRIBUTION_EPOCH;
  private static final ProtocolMessage.PartKey ROOT_KEY =
      ProtocolMessage.PartKey.CARDANO_STAKE_DISTRIBUTION_MERKLE_ROOT;

  /**
   * A CSD builder whose entity parts are fixed at construction (no beaconFor logic needed here).
   */
  private static final class FixedCsdBuilder implements EntityMessageBuilder {
    private final String epochValue;
    private final String rootValue;

    FixedCsdBuilder(String epochValue, String rootValue) {
      this.epochValue = epochValue;
      this.rootValue = rootValue;
    }

    @Override
    public SignedEntityKind kind() {
      return SignedEntityKind.CARDANO_STAKE_DISTRIBUTION;
    }

    @Override
    public Optional<Beacon> beaconFor(TimePoint timePoint) {
      throw new UnsupportedOperationException("not used by ShadowComparator");
    }

    @Override
    public ProtocolMessage entityParts(Beacon beacon) {
      if (beacon.kind() != kind()) {
        throw new IllegalArgumentException("wrong kind: " + beacon.kind());
      }
      EnumMap<ProtocolMessage.PartKey, String> parts = new EnumMap<>(ProtocolMessage.PartKey.class);
      if (epochValue != null) {
        parts.put(EPOCH_KEY, epochValue);
      }
      if (rootValue != null) {
        parts.put(ROOT_KEY, rootValue);
      }
      return new ProtocolMessage(parts);
    }
  }

  private static ProtocolMessage sealedMessage(String epoch, String root) {
    EnumMap<ProtocolMessage.PartKey, String> parts = new EnumMap<>(ProtocolMessage.PartKey.class);
    parts.put(ProtocolMessage.PartKey.NEXT_AGGREGATE_VERIFICATION_KEY, "avk-hex");
    parts.put(ProtocolMessage.PartKey.NEXT_PROTOCOL_PARAMETERS, "params-hash");
    parts.put(ProtocolMessage.PartKey.CURRENT_EPOCH, "659");
    parts.put(EPOCH_KEY, epoch);
    parts.put(ROOT_KEY, root);
    return new ProtocolMessage(parts);
  }

  private static SignerAggregatorClient.CertificateEntry entryOf(
      ProtocolMessage sealed, Beacon beacon) {
    MithrilCertificate cert =
        new MithrilCertificate(
            "hash",
            "prev",
            658,
            sealed,
            sealed.computeHash(),
            "avk",
            "sig",
            "",
            new MithrilCertificate.Parameters(5, 100, 0.65),
            null);
    return new SignerAggregatorClient.CertificateEntry(cert, Optional.of(beacon));
  }

  @Test
  void identicalPartsMatch() {
    ProtocolMessage sealed = sealedMessage("658", "root-abc");
    Beacon beacon = new Beacon.CardanoStakeDistribution(658);
    ShadowComparator.Result result =
        ShadowComparator.compare(entryOf(sealed, beacon), new FixedCsdBuilder("658", "root-abc"));
    assertEquals(ShadowComparator.Verdict.MATCH, result.verdict());
    assertTrue(result.firstDifferingPart().isEmpty());
  }

  @Test
  void aDifferingEntityPartIsReportedAsAMismatch() {
    ProtocolMessage sealed = sealedMessage("658", "root-abc");
    Beacon beacon = new Beacon.CardanoStakeDistribution(658);
    ShadowComparator.Result result =
        ShadowComparator.compare(entryOf(sealed, beacon), new FixedCsdBuilder("658", "root-WRONG"));
    assertEquals(ShadowComparator.Verdict.MISMATCH, result.verdict());
    assertEquals(Optional.of(ROOT_KEY), result.firstDifferingPart());
  }

  @Test
  void theFirstDifferingPartInDeclarationOrderWinsEvenIfALaterPartAlsoDiffers() {
    // PartKey declaration order (ProtocolMessage): ... CARDANO_STAKE_DISTRIBUTION_EPOCH THEN
    // CARDANO_STAKE_DISTRIBUTION_MERKLE_ROOT. Both differ here; EPOCH_KEY must win.
    ProtocolMessage sealed = sealedMessage("658", "root-abc");
    Beacon beacon = new Beacon.CardanoStakeDistribution(658);
    ShadowComparator.Result result =
        ShadowComparator.compare(
            entryOf(sealed, beacon), new FixedCsdBuilder("WRONG-EPOCH", "root-WRONG"));
    assertEquals(Optional.of(EPOCH_KEY), result.firstDifferingPart());
  }

  @Test
  void aMissingEntityPartIsAMismatchNotASilentSkip() {
    ProtocolMessage sealed = sealedMessage("658", "root-abc");
    Beacon beacon = new Beacon.CardanoStakeDistribution(658);
    ShadowComparator.Result result =
        ShadowComparator.compare(entryOf(sealed, beacon), new FixedCsdBuilder("658", null));
    assertEquals(ShadowComparator.Verdict.MISMATCH, result.verdict());
    assertEquals(Optional.of(ROOT_KEY), result.firstDifferingPart());
  }

  @Test
  void aBuilderOfTheWrongKindIsRejected() {
    ProtocolMessage sealed = sealedMessage("658", "root-abc");
    Beacon beacon = new Beacon.CardanoStakeDistribution(658);
    SignerAggregatorClient.CertificateEntry entry = entryOf(sealed, beacon);
    EntityMessageBuilder wrongKindBuilder =
        new EntityMessageBuilder() {
          @Override
          public SignedEntityKind kind() {
            return SignedEntityKind.MITHRIL_STAKE_DISTRIBUTION;
          }

          @Override
          public Optional<Beacon> beaconFor(TimePoint timePoint) {
            return Optional.empty();
          }

          @Override
          public ProtocolMessage entityParts(Beacon b) {
            return new ProtocolMessage(new EnumMap<>(ProtocolMessage.PartKey.class));
          }
        };
    assertThrows(
        IllegalArgumentException.class, () -> ShadowComparator.compare(entry, wrongKindBuilder));
  }

  @Test
  void aCertificateWithNoRecognisableBeaconIsRejected() {
    ProtocolMessage sealed = sealedMessage("658", "root-abc");
    MithrilCertificate cert =
        new MithrilCertificate(
            "hash",
            "prev",
            658,
            sealed,
            sealed.computeHash(),
            "avk",
            "sig",
            "",
            new MithrilCertificate.Parameters(5, 100, 0.65),
            null);
    SignerAggregatorClient.CertificateEntry noBeacon =
        new SignerAggregatorClient.CertificateEntry(cert, Optional.empty());
    assertThrows(
        IllegalArgumentException.class,
        () -> ShadowComparator.compare(noBeacon, new FixedCsdBuilder("658", "root-abc")));
  }
}
