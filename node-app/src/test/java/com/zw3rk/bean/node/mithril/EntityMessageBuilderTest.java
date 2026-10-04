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

import com.zw3rk.bean.diagnostics.mithril.ProtocolMessage;
import java.util.Optional;
import org.junit.jupiter.api.Test;

/**
 * {@link EntityMessageBuilder}'s contract, exercised against a minimal reference implementation
 * (interface freeze S0, plan §4 I1): a builder answers {@link Optional#empty()} when there is
 * nothing to sign, never throws for that, and rejects a {@link Beacon} of the wrong {@link
 * SignedEntityKind} passed to {@link EntityMessageBuilder#entityParts}. MW2 (CSD, plan §5 S1) is
 * the real implementation; this is not it.
 */
final class EntityMessageBuilderTest {

  /** A CSD-shaped builder that only ever has something to sign for one hard-coded epoch. */
  private static final class FixedEpochCsdBuilder implements EntityMessageBuilder {
    private final long onlyEpoch;
    private final String root;

    FixedEpochCsdBuilder(long onlyEpoch, String root) {
      this.onlyEpoch = onlyEpoch;
      this.root = root;
    }

    @Override
    public SignedEntityKind kind() {
      return SignedEntityKind.CARDANO_STAKE_DISTRIBUTION;
    }

    @Override
    public Optional<Beacon> beaconFor(TimePoint timePoint) {
      long signedEpoch = timePoint.epoch() - 1;
      return signedEpoch == onlyEpoch
          ? Optional.of(new Beacon.CardanoStakeDistribution(signedEpoch))
          : Optional.empty();
    }

    @Override
    public ProtocolMessage entityParts(Beacon beacon) {
      if (beacon.kind() != kind()) {
        throw new IllegalArgumentException("wrong kind: " + beacon.kind());
      }
      Beacon.CardanoStakeDistribution csd = (Beacon.CardanoStakeDistribution) beacon;
      var parts =
          new java.util.EnumMap<ProtocolMessage.PartKey, String>(ProtocolMessage.PartKey.class);
      parts.put(
          ProtocolMessage.PartKey.CARDANO_STAKE_DISTRIBUTION_EPOCH, String.valueOf(csd.epoch()));
      parts.put(ProtocolMessage.PartKey.CARDANO_STAKE_DISTRIBUTION_MERKLE_ROOT, root);
      return new ProtocolMessage(parts);
    }
  }

  @Test
  void beaconForIsEmptyWhenThereIsNothingToSign() {
    EntityMessageBuilder builder = new FixedEpochCsdBuilder(658, "64cf7a69...");
    assertEquals(
        Optional.empty(),
        builder.beaconFor(TimePoint.withoutTip(100, 0)) /* signedEpoch 99, not 658 */);
  }

  @Test
  void beaconForReturnsTheBeaconWhenThereIsSomethingToSign() {
    EntityMessageBuilder builder = new FixedEpochCsdBuilder(658, "64cf7a69...");
    Optional<Beacon> beacon = builder.beaconFor(TimePoint.withoutTip(659, 0));
    assertEquals(Optional.of(new Beacon.CardanoStakeDistribution(658)), beacon);
  }

  @Test
  void entityPartsCarriesTheEntitySpecificMessagePartsOnly() {
    EntityMessageBuilder builder = new FixedEpochCsdBuilder(658, "64cf7a69368fd8f2");
    ProtocolMessage msg = builder.entityParts(new Beacon.CardanoStakeDistribution(658));
    assertEquals(
        Optional.of("658"), msg.part(ProtocolMessage.PartKey.CARDANO_STAKE_DISTRIBUTION_EPOCH));
    assertEquals(
        Optional.of("64cf7a69368fd8f2"),
        msg.part(ProtocolMessage.PartKey.CARDANO_STAKE_DISTRIBUTION_MERKLE_ROOT));
    // No seed parts — the loop merges those in separately (javadoc contract).
    assertTrue(msg.part(ProtocolMessage.PartKey.NEXT_AGGREGATE_VERIFICATION_KEY).isEmpty());
  }

  @Test
  void entityPartsRejectsABeaconOfTheWrongKind() {
    EntityMessageBuilder builder = new FixedEpochCsdBuilder(658, "root");
    assertThrows(
        IllegalArgumentException.class,
        () -> builder.entityParts(new Beacon.MithrilStakeDistribution(658)));
  }
}
