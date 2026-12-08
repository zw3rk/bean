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

import static com.zw3rk.bean.node.mithril.MithrilSignerLoop.TickOutcome.CARDANO_STAKE_DISTRIBUTION_UNAVAILABLE;
import static com.zw3rk.bean.node.mithril.MithrilSignerLoop.TickOutcome.SIGNED;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.node.mithril.MithrilEntityFlags.Mode;
import java.io.IOException;
import java.nio.file.Path;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * {@code CardanoStakeDistribution} from the live epoch σ: the real {@link CsdMessageBuilder} on
 * a stubbed {@link CsdStakeSource} submits through the real {@link MithrilEntityRuntime} (the
 * signer-loop submission path), and a zero-stake mark fails closed — no beacon, no message, no
 * POST — instead of signing an empty distribution.
 */
final class CardanoStakeDistributionLiveSigmaTest {

  @TempDir Path dir;

  /** A 28-byte pool id as hex (the shape {@link CsdStakeSource} carries). */
  static final String POOL_HEX = "aa".repeat(28);

  static CsdStakeSource stakeSource(boolean ready, Map<String, Long> mark) {
    return new CsdStakeSource() {
      @Override
      public boolean markReady(long enteringEpoch) {
        return ready;
      }

      @Override
      public Optional<Map<String, Long>> markSnapshot(long enteringEpoch) {
        return ready ? Optional.of(mark) : Optional.empty();
      }
    };
  }

  static MithrilEntityFlags csdSign() {
    return new MithrilEntityFlags(Mode.SIGN, Mode.SIGN, Mode.OFF, Mode.OFF);
  }

  @Test
  void submitsFromLiveSigma() throws IOException {
    EntityRuntimeHarness h = new EntityRuntimeHarness(dir);
    Map<String, Long> mark = Map.of(POOL_HEX, 1_000_000L);
    h.builders.put(
        SignedEntityKind.CARDANO_STAKE_DISTRIBUTION, new CsdMessageBuilder(stakeSource(true,
            mark)));
    var p = h.runtime(csdSign());

    assertEquals(SIGNED, p.runtime().run(true));
    assertEquals(1, h.aggregator.posts.size(), "one signature posted");
    String body = h.aggregator.posts.get(0);
    assertTrue(body.contains("CardanoStakeDistribution"), "the CSD entity type is on the wire");
    assertTrue(
        body.contains(Long.toString(EntityRuntimeHarness.EPOCH - 1)),
        "the beacon is the previous epoch");
    // The wire body carries the signed-message hash, not the raw parts; the MMR root itself is
    // pinned byte-exact (certificate root 64cf7a69…) by CsdMessageBuilderTest, and the submission
    // of exactly this builder's message is what SIGNED above proves.
  }

  @Test
  void stakeZeroSkipsFailClosedAndPostsNothing() throws IOException {
    EntityRuntimeHarness h = new EntityRuntimeHarness(dir);
    h.builders.put(
        SignedEntityKind.CARDANO_STAKE_DISTRIBUTION,
        new CsdMessageBuilder(stakeSource(false, Map.of())));
    var p = h.runtime(csdSign());

    assertEquals(
        CARDANO_STAKE_DISTRIBUTION_UNAVAILABLE,
        p.runtime().run(true),
        "no mark, no beacon — never an error, never a POST");
    assertTrue(h.aggregator.posts.isEmpty());
    assertEquals(
        0,
        p.ledger().attempts(SignedEntityKind.CARDANO_STAKE_DISTRIBUTION, "x"),
        "no attempt burned");
  }

  @Test
  void emptyMarkThrowsInsteadOfBuildingAnEmptyMessage() {
    CsdMessageBuilder builder = new CsdMessageBuilder(stakeSource(true, Map.of()));
    assertThrows(
        IllegalStateException.class,
        () -> builder.entityParts(new Beacon.CardanoStakeDistribution(699)),
        "a mark with no positive stake is fail-closed, never signed");
  }

  @Test
  void beaconAbsentUntilTheMarkIsReady() {
    TimePoint at = new TimePoint(EntityRuntimeHarness.EPOCH, 0, Optional.of(1L));
    CsdMessageBuilder builder = new CsdMessageBuilder(stakeSource(false, Map.of()));
    assertTrue(builder.beaconFor(at).isEmpty(), "no beacon while the mark is not ready");
    CsdMessageBuilder live = new CsdMessageBuilder(stakeSource(true, Map.of(POOL_HEX, 5L)));
    assertEquals(
        Optional.of(new Beacon.CardanoStakeDistribution(EntityRuntimeHarness.EPOCH - 1)),
        live.beaconFor(at));
  }
}
