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
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.diagnostics.mithril.ProtocolMessage;
import java.util.ArrayList;
import java.util.Collections;
import java.util.EnumMap;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.Test;

/**
 * {@link CsdMessageBuilder} against the committed REAL mainnet CardanoStakeDistribution(658) vector
 * (2,673 pools, certificate root {@code 64cf7a69...}) and the real CSD-658 signed message from the
 * 22-certificate vector (plan §3 MW2; §8 item 9).
 */
final class CsdMessageBuilderTest {

  private static final String ROOT_658 =
      "64cf7a69368fd8f2a0b1327d7bfe1f7db29ebffdebc2e2387671ba0e6062835b";

  /** The published bech32 distribution re-keyed to the hex pool ids bean's ledger uses. */
  private static Map<String, Long> beanKeyed() {
    Map<String, Long> hex = new HashMap<>();
    MithrilTestVectors.csd658()
        .stakeByPoolId()
        .forEach((bech32, stake) -> hex.put(PoolIdBech32.toPoolIdHex(bech32).orElseThrow(), stake));
    return hex;
  }

  private static CsdStakeSource sourceReadyFor(long epoch, Map<String, Long> mark) {
    return new CsdStakeSource() {
      @Override
      public boolean markReady(long e) {
        return e == epoch && !mark.isEmpty();
      }

      @Override
      public Optional<Map<String, Long>> markSnapshot(long e) {
        return e == epoch ? Optional.of(mark) : Optional.empty();
      }
    };
  }

  @Test
  void kindIsCardanoStakeDistribution() {
    assertEquals(
        SignedEntityKind.CARDANO_STAKE_DISTRIBUTION,
        new CsdMessageBuilder(sourceReadyFor(659, beanKeyed())).kind());
  }

  @Test
  void beaconIsThePreviousEpochOnceTheMarkOfTheCurrentEpochIsFrozen() {
    CsdMessageBuilder b = new CsdMessageBuilder(sourceReadyFor(659, beanKeyed()));
    assertEquals(
        Optional.of(new Beacon.CardanoStakeDistribution(658)),
        b.beaconFor(TimePoint.withoutTip(659, 9233)));
  }

  @Test
  void noBeaconWhenTheLedgerIsNotAtTheSignersEpoch() {
    CsdMessageBuilder b = new CsdMessageBuilder(sourceReadyFor(659, beanKeyed()));
    assertEquals(Optional.empty(), b.beaconFor(TimePoint.withoutTip(660, 9300)));
    assertEquals(Optional.empty(), b.beaconFor(TimePoint.withoutTip(658, 9200)));
  }

  @Test
  void noBeaconForEpochZeroOrAnEmptyDistribution() {
    assertEquals(
        Optional.empty(),
        new CsdMessageBuilder(sourceReadyFor(0, beanKeyed()))
            .beaconFor(TimePoint.withoutTip(0, 0)));
    assertEquals(
        Optional.empty(),
        new CsdMessageBuilder(sourceReadyFor(659, Map.of()))
            .beaconFor(TimePoint.withoutTip(659, 9233)));
  }

  @Test
  void entityPartsReproduceTheCertifiedRootAndEpoch() {
    AtomicLong asked = new AtomicLong(-1);
    Map<String, Long> mark = beanKeyed();
    CsdStakeSource src =
        new CsdStakeSource() {
          @Override
          public boolean markReady(long e) {
            return true;
          }

          @Override
          public Optional<Map<String, Long>> markSnapshot(long e) {
            asked.set(e);
            return Optional.of(mark);
          }
        };
    ProtocolMessage parts =
        new CsdMessageBuilder(src).entityParts(new Beacon.CardanoStakeDistribution(658));
    assertEquals(659, asked.get(), "CSD(e) is bean's mark entering epoch e+1");
    assertEquals(
        Optional.of("658"), parts.part(ProtocolMessage.PartKey.CARDANO_STAKE_DISTRIBUTION_EPOCH));
    assertEquals(
        Optional.of(ROOT_658),
        parts.part(ProtocolMessage.PartKey.CARDANO_STAKE_DISTRIBUTION_MERKLE_ROOT));
    assertEquals(2, parts.parts().size(), "entity parts only; seed parts are merged by the loop");
  }

  @Test
  void rootDoesNotDependOnTheSourcesIterationOrder() {
    List<Map.Entry<String, Long>> entries = new ArrayList<>(beanKeyed().entrySet());
    Collections.reverse(entries);
    Map<String, Long> reversed = new java.util.LinkedHashMap<>();
    entries.forEach(e -> reversed.put(e.getKey(), e.getValue()));
    ProtocolMessage parts =
        new CsdMessageBuilder(sourceReadyFor(659, reversed))
            .entityParts(new Beacon.CardanoStakeDistribution(658));
    assertEquals(
        Optional.of(ROOT_658),
        parts.part(ProtocolMessage.PartKey.CARDANO_STAKE_DISTRIBUTION_MERKLE_ROOT));
  }

  @Test
  void entityPartsPlusTheRealSeedPartsHashToTheRealSignedMessage() {
    MithrilTestVectors.SignedMessageVector real =
        MithrilTestVectors.signedMessages22().stream()
            .filter(
                v ->
                    v.message()
                        .part(ProtocolMessage.PartKey.CARDANO_STAKE_DISTRIBUTION_EPOCH)
                        .isPresent())
            .findFirst()
            .orElseThrow();
    EnumMap<ProtocolMessage.PartKey, String> merged = new EnumMap<>(ProtocolMessage.PartKey.class);
    merged.putAll(
        new CsdMessageBuilder(sourceReadyFor(659, beanKeyed()))
            .entityParts(new Beacon.CardanoStakeDistribution(658))
            .parts());
    for (ProtocolMessage.PartKey seed :
        List.of(
            ProtocolMessage.PartKey.NEXT_AGGREGATE_VERIFICATION_KEY,
            ProtocolMessage.PartKey.NEXT_PROTOCOL_PARAMETERS,
            ProtocolMessage.PartKey.CURRENT_EPOCH)) {
      merged.put(seed, real.message().part(seed).orElseThrow());
    }
    assertEquals(real.expectedSignedMessageHex(), new ProtocolMessage(merged).computeHash());
  }

  @Test
  void aWrongKindOfBeaconIsRejected() {
    CsdMessageBuilder b = new CsdMessageBuilder(sourceReadyFor(659, beanKeyed()));
    assertThrows(
        IllegalArgumentException.class,
        () -> b.entityParts(new Beacon.MithrilStakeDistribution(658)));
  }

  @Test
  void entityPartsFailLoudlyIfTheMarkHasMovedOnSinceTheBeaconWasChosen() {
    CsdMessageBuilder b = new CsdMessageBuilder(sourceReadyFor(660, beanKeyed()));
    IllegalStateException e =
        assertThrows(
            IllegalStateException.class,
            () -> b.entityParts(new Beacon.CardanoStakeDistribution(658)));
    assertTrue(e.getMessage().contains("659"), e.getMessage());
    assertFalse(e.getMessage().isBlank());
  }

  @Test
  void beaconForNeverAggregatesTheMarkAndEntityPartsAggregatesItExactlyOnce() {
    AtomicLong aggregations = new AtomicLong();
    Map<String, Long> mark = beanKeyed();
    CsdStakeSource counting =
        new CsdStakeSource() {
          @Override
          public boolean markReady(long e) {
            return true;
          }

          @Override
          public Optional<Map<String, Long>> markSnapshot(long e) {
            aggregations.incrementAndGet();
            return Optional.of(mark);
          }
        };
    CsdMessageBuilder b = new CsdMessageBuilder(counting);
    for (int tick = 0; tick < 5; tick++) {
      assertTrue(b.beaconFor(TimePoint.withoutTip(659, 9233)).isPresent());
    }
    assertEquals(0, aggregations.get(), "beaconFor is polled every tick: no mark aggregation");
    b.entityParts(new Beacon.CardanoStakeDistribution(658));
    assertEquals(1, aggregations.get(), "entityParts aggregates the mark exactly once");
  }

  @Test
  void entityPartsFailLoudlyWhenNoPoolHasPositiveStake() {
    CsdMessageBuilder b = new CsdMessageBuilder(sourceReadyFor(659, Map.of()));
    assertThrows(
        IllegalStateException.class, () -> b.entityParts(new Beacon.CardanoStakeDistribution(658)));
  }
}
