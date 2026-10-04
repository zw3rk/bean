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

import static com.zw3rk.bean.node.mithril.MithrilSignerLoop.TickOutcome.ENTITY_NOT_ADVERTISED;
import static com.zw3rk.bean.node.mithril.MithrilSignerLoop.TickOutcome.SIGNED;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.node.mithril.MithrilEntityFlags.Mode;
import java.io.IOException;
import java.nio.file.Path;
import java.util.List;
import java.util.Set;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * The allowed entity types of epoch E come from {@code protocol-configuration(E-1)} (mithril-signer
 * src/services/epoch_service.rs:217-223 @3f6cb73f, configuration_for_aggregation), not from E and
 * not from the {@code /aggregator} features list. The fake answers per epoch and the features list
 * differs from every configuration.
 */
final class MithrilEntityRuntimeAllowedEpochTest {

  private static final long E = EntityRuntimeHarness.EPOCH;
  private static final MithrilEntityFlags CTX_SIGN =
      new MithrilEntityFlags(Mode.SIGN, Mode.OFF, Mode.OFF, Mode.SIGN);

  @TempDir Path dir;

  @Test
  void theConfigurationOfThePreviousEpochDecidesNotThatOfTheCurrentOneNorTheFeatures()
      throws IOException {
    EntityRuntimeHarness h = new EntityRuntimeHarness(dir);
    h.ctx(14_022_599);
    h.aggregator.allowed = List.of("CardanoTransactions"); // features: allowed
    h.aggregator.allowedByEpoch.put(E - 1, List.of("MithrilStakeDistribution")); // E-1: not allowed
    h.aggregator.allowedByEpoch.put(E, List.of("CardanoTransactions")); // E: allowed
    var p = h.runtime(CTX_SIGN);

    assertEquals(ENTITY_NOT_ADVERTISED, p.runtime().run(true));
    assertTrue(h.aggregator.posts.isEmpty());
    assertEquals(Set.of(E - 1), Set.copyOf(h.aggregator.configurationEpochsAsked));
  }

  @Test
  void signsWhenThePreviousEpochConfigurationAllowsTheTypeAndFeaturesAgree() throws IOException {
    EntityRuntimeHarness h = new EntityRuntimeHarness(dir);
    h.ctx(14_022_599);
    h.aggregator.allowed = List.of("CardanoTransactions");
    h.aggregator.allowedByEpoch.put(E, List.of("MithrilStakeDistribution"));
    h.aggregator.allowedByEpoch.put(E - 1, List.of("CardanoTransactions"));
    var p = h.runtime(CTX_SIGN);

    assertEquals(SIGNED, p.runtime().run(true));
    assertEquals(Set.of(E - 1), Set.copyOf(h.aggregator.configurationEpochsAsked));
  }
}
