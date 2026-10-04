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
import static org.junit.jupiter.api.Assertions.assertSame;

import java.io.IOException;
import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.Test;

/** The lottery-parameter choice: configuration first, memoised, legacy only as the fallback. */
final class LotteryParamsSourceTest {

  private static final SignerAggregatorClient.ProtocolParams LEGACY =
      new SignerAggregatorClient.ProtocolParams(1, 2, 0.3);
  private static final SignerAggregatorClient.ProtocolParams CONFIGURED =
      new SignerAggregatorClient.ProtocolParams(9, 8, 0.7);

  private static final class Counting implements SignerAggregatorClient {
    int configurationCalls;
    boolean present = true;
    boolean fails;

    @Override
    public EpochSettings epochSettings() {
      throw new UnsupportedOperationException();
    }

    @Override
    public AggregatorFeatures features() {
      throw new UnsupportedOperationException();
    }

    @Override
    public void registerSigner(String jsonBody) {}

    @Override
    public SignatureOutcome registerSignatures(String jsonBody) {
      throw new UnsupportedOperationException();
    }

    @Override
    public RegistrationRound registeredSigners(long epoch) {
      throw new UnsupportedOperationException();
    }

    @Override
    public Optional<ProtocolConfiguration> protocolConfiguration(long epoch) throws IOException {
      configurationCalls++;
      if (fails) {
        throw new IOException("down");
      }
      return present
          ? Optional.of(
              new ProtocolConfiguration(
                  CONFIGURED, Optional.empty(), Optional.empty(), List.of("x")))
          : Optional.empty();
    }
  }

  @Test
  void aPresentValueIsMemoisedPerEpoch() {
    Counting agg = new Counting();
    LotteryParamsSource src = new LotteryParamsSource(new SeedPartsProvider(agg), () -> 0L);

    assertSame(CONFIGURED, src.forEpoch(660, LEGACY));
    assertSame(CONFIGURED, src.forEpoch(660, LEGACY));
    assertEquals(1, agg.configurationCalls);
    src.forEpoch(661, LEGACY);
    assertEquals(2, agg.configurationCalls, "a new epoch asks again");
  }

  @Test
  void aMissOrFailureFallsBackToLegacyAndIsNotRetriedForAMinute() {
    Counting agg = new Counting();
    agg.present = false;
    long[] now = {0};
    LotteryParamsSource src = new LotteryParamsSource(new SeedPartsProvider(agg), () -> now[0]);

    assertSame(LEGACY, src.forEpoch(660, LEGACY));
    assertSame(LEGACY, src.forEpoch(660, LEGACY));
    assertEquals(1, agg.configurationCalls);

    agg.present = true;
    now[0] += LotteryParamsSource.RETRY_NANOS;
    assertSame(CONFIGURED, src.forEpoch(660, LEGACY), "after the back-off the configuration wins");
  }

  @Test
  void anErrorFromTheAggregatorNeverEscapes() {
    Counting agg = new Counting();
    agg.fails = true;
    LotteryParamsSource src = new LotteryParamsSource(new SeedPartsProvider(agg), () -> 0L);

    assertSame(LEGACY, src.forEpoch(660, LEGACY));
  }

  @Test
  void epochZeroHasNoPriorConfiguration() {
    Counting agg = new Counting();
    LotteryParamsSource src = new LotteryParamsSource(new SeedPartsProvider(agg), () -> 0L);

    assertSame(LEGACY, src.forEpoch(0, LEGACY));
    assertEquals(0, agg.configurationCalls);
  }
}
