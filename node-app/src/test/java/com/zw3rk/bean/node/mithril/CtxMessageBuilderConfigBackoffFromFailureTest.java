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
import java.util.Optional;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * S2e: the 60 s signing-config back-off runs from the moment the fetch failed, not from the moment
 * it started. A request that fails after 59 s (the client timeout) must still hold the next ask
 * back by 60 s.
 */
final class CtxMessageBuilderConfigBackoffFromFailureTest {

  @TempDir Path tmp;

  /** Every ask takes {@code takesNanos} on the shared clock, then fails. */
  private static final class SlowFailingAggregator implements SignerAggregatorClient {
    final AtomicInteger asks = new AtomicInteger();
    final AtomicLong clock;
    final long takesNanos;

    SlowFailingAggregator(AtomicLong clock, long takesNanos) {
      this.clock = clock;
      this.takesNanos = takesNanos;
    }

    @Override
    public Optional<ProtocolConfiguration> protocolConfiguration(long epoch) throws IOException {
      asks.incrementAndGet();
      clock.addAndGet(takesNanos);
      throw new IOException("timed out");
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

  @Test
  void theBackoffStartsWhenTheRequestFailed() throws IOException {
    ChainDb chainDb = new ChainDb(new ImmutableDb(tmp.resolve("immutable")), 2000);
    try {
      AtomicLong now = new AtomicLong(1_000_000_000_000L);
      SlowFailingAggregator aggregator = new SlowFailingAggregator(now, 59_000_000_000L);
      CtxMessageBuilder builder =
          new CtxMessageBuilder(chainDb, TxRangeRootStore.unavailable(), aggregator, now::get);
      TimePoint tp = new TimePoint(659, 9233, Optional.of(1030L));

      builder.beaconFor(tp);
      assertEquals(1, aggregator.asks.get());

      now.addAndGet(2_000_000_000L); // 2 s after the failure, 61 s after the request started
      assertTrue(builder.beaconFor(tp).isEmpty());
      assertEquals(1, aggregator.asks.get(), "still inside the 60 s back-off from the failure");
    } finally {
      chainDb.close();
    }
  }
}
