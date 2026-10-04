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
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.storage.ChainDb;
import com.zw3rk.bean.storage.ImmutableDb;
import java.io.IOException;
import java.nio.file.Path;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * S2c: a failed or empty signing-config fetch is not repeated on every arm wake. The same epoch is
 * re-asked only after {@link CtxMessageBuilder#CONFIG_RETRY_BACKOFF_NANOS}.
 */
final class CtxMessageBuilderConfigBackoffTest {

  /** Fails (or answers empty) until {@code healthy}; counts every ask. */
  private static final class FlakyAggregator implements SignerAggregatorClient {
    final AtomicInteger asks = new AtomicInteger();
    volatile boolean throwing;
    volatile boolean healthy;

    @Override
    public Optional<ProtocolConfiguration> protocolConfiguration(long epoch) throws IOException {
      asks.incrementAndGet();
      if (healthy) {
        return Optional.of(
            new ProtocolConfiguration(
                new ProtocolParams(0, 0, 0),
                Optional.of(new ProtocolConfiguration.SigningConfig(100, 30)),
                Optional.empty(),
                List.of("CardanoTransactions")));
      }
      if (throwing) {
        throw new IOException("aggregator down");
      }
      return Optional.empty();
    }

    @Override
    public EpochSettings epochSettings() {
      throw new UnsupportedOperationException();
    }

    @Override
    public AggregatorFeatures features() {
      throw new UnsupportedOperationException();
    }

    @Override
    public void registerSigner(String jsonBody) {
      throw new UnsupportedOperationException();
    }

    @Override
    public SignatureOutcome registerSignatures(String jsonBody) {
      throw new UnsupportedOperationException();
    }

    @Override
    public RegistrationRound registeredSigners(long epoch) {
      throw new UnsupportedOperationException();
    }
  }

  private static void backoffThenRetry(boolean throwing, Path dir) throws IOException {
    ChainDb chainDb = new ChainDb(new ImmutableDb(dir.resolve("immutable")), 2000);
    try {
      FlakyAggregator aggregator = new FlakyAggregator();
      aggregator.throwing = throwing;
      AtomicLong now = new AtomicLong(1_000_000_000_000L);
      CtxMessageBuilder builder =
          new CtxMessageBuilder(chainDb, TxRangeRootStore.unavailable(), aggregator, now::get);
      TimePoint tp = new TimePoint(659, 9233, Optional.of(1030L));

      assertTrue(builder.beaconFor(tp).isEmpty());
      assertTrue(builder.beaconFor(tp).isEmpty());
      now.addAndGet(30_000_000_000L);
      assertTrue(builder.beaconFor(tp).isEmpty());
      assertEquals(1, aggregator.asks.get(), "no re-ask inside the backoff");

      now.addAndGet(31_000_000_000L);
      assertTrue(builder.beaconFor(tp).isEmpty());
      assertEquals(2, aggregator.asks.get(), "re-asked once the backoff elapsed");

      // A different epoch is never held back by another epoch's failure.
      builder.beaconFor(new TimePoint(660, 9234, Optional.of(1030L)));
      assertEquals(3, aggregator.asks.get());

      // Recovery: after the backoff a healthy answer is fetched, then cached.
      aggregator.healthy = true;
      now.addAndGet(61_000_000_000L);
      assertTrue(builder.beaconFor(tp).isPresent());
      assertTrue(builder.beaconFor(tp).isPresent());
      assertEquals(4, aggregator.asks.get());
    } finally {
      chainDb.close();
    }
  }

  @Test
  void anEmptyConfigIsNotReAskedInsideTheBackoff(@TempDir Path dir) throws IOException {
    backoffThenRetry(false, dir);
  }

  @Test
  void aFailedFetchIsNotReAskedInsideTheBackoff(@TempDir Path dir) throws IOException {
    backoffThenRetry(true, dir);
  }
}
