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

import static com.zw3rk.bean.node.mithril.MithrilSignerLoop.TickOutcome.LOTTERY_LOST;
import static com.zw3rk.bean.node.mithril.MithrilSignerLoop.TickOutcome.REGISTERED;
import static com.zw3rk.bean.node.mithril.MithrilSignerLoop.TickOutcome.SIGNED;
import static org.junit.jupiter.api.Assertions.assertEquals;

import java.nio.file.Path;
import java.time.Duration;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Plan section 3 M2 / section 9 ruling: the loop's lottery parameters are {@code
 * protocol-configuration(E-1)}, never {@code /epoch-settings.signer_registration_protocol} (which
 * names a later epoch), and fall back to the latter only when the aggregator has no configuration.
 * The two sources deliberately disagree here: the epoch-settings parameters can never win a lottery
 * index, the protocol-configuration ones always do.
 */
final class MithrilSignerLoopLotteryParamsTest {

  private static final SignerAggregatorClient.ProtocolParams NEVER_WINS =
      new SignerAggregatorClient.ProtocolParams(5, 1, 0.0001);

  @TempDir Path dir;

  private MithrilSignerLoop loop(EntityRuntimeHarness h) {
    return new MithrilSignerLoop(
        new EntityRuntimeHarness.FixedObserver(),
        h.aggregator,
        h.custody,
        h.context(),
        new MithrilSignerLoop.Config(Duration.ofSeconds(30), true));
  }

  @Test
  void theLotteryUsesProtocolConfigurationOfEMinusOneNotEpochSettings() {
    EntityRuntimeHarness h = new EntityRuntimeHarness(dir);
    h.aggregator.settingsParams = NEVER_WINS;
    MithrilSignerLoop loop = loop(h);

    assertEquals(REGISTERED, loop.tick());
    assertEquals(SIGNED, loop.tick(), "the E-1 configuration (m=256, phi_f=0.9) wins");
  }

  @Test
  void withNoProtocolConfigurationTheLegacyEpochSettingsParametersApply() {
    EntityRuntimeHarness h = new EntityRuntimeHarness(dir);
    h.aggregator.settingsParams = NEVER_WINS;
    h.aggregator.configurationKnown = false;
    MithrilSignerLoop loop = loop(h);

    assertEquals(REGISTERED, loop.tick());
    assertEquals(LOTTERY_LOST, loop.tick(), "fallback is the pre-S2b source, unchanged");
  }
}
