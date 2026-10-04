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

import com.zw3rk.bean.storage.ChainDb;
import com.zw3rk.bean.storage.ImmutableDb;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.lang.reflect.Proxy;
import java.nio.file.Path;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * {@code rootFor} retries only a genuine settledEnd() race. A deterministic failure must surface at
 * once with its real cause, not after three tail walks and a false "kept advancing" claim.
 */
final class CtxMessageBuilderRootForFailureTest {

  /** Delegating store that counts how often the root is derived. */
  private static final class CountingStore implements TxRangeRootStore {
    private final TxRangeRootStore delegate;
    int rebuildPeaksAtCalls;

    CountingStore(TxRangeRootStore delegate) {
      this.delegate = delegate;
    }

    @Override
    public void append(long start, byte[] root) throws IOException {
      delegate.append(start, root);
    }

    @Override
    public void appendEmpty(long windowStart) throws IOException {
      delegate.appendEmpty(windowStart);
    }

    @Override
    public List<Peak> peaks() {
      return delegate.peaks();
    }

    @Override
    public long settledEnd() {
      return delegate.settledEnd();
    }

    @Override
    public byte[] rootWithTail(List<RangeRoot> tail) {
      return delegate.rootWithTail(tail);
    }

    @Override
    public List<Peak> rebuildPeaksAt(long prefixEnd) {
      rebuildPeaksAtCalls++;
      return delegate.rebuildPeaksAt(prefixEnd);
    }
  }

  @Test
  void aStoreOfOnlyEmptyWindowsFailsOnceWithItsRealCauseNotAClaimedRace(@TempDir Path dir)
      throws IOException {
    SignerAggregatorClient aggregator =
        (SignerAggregatorClient)
            Proxy.newProxyInstance(
                getClass().getClassLoader(),
                new Class<?>[] {SignerAggregatorClient.class},
                (p, m, a) -> {
                  throw new AssertionError("aggregator must not be used: " + m);
                });
    ChainDb chainDb = new ChainDb(new ImmutableDb(dir.resolve("immutable")), 2000);
    try (TxRangeRootStoreFile file = TxRangeRootStoreFile.open(dir.resolve("mithril"), 764824073)) {
      file.appendEmpty(0);
      file.appendEmpty(15);
      assertEquals(30L, file.settledEnd());
      CountingStore store = new CountingStore(file);
      CtxMessageBuilder builder = new CtxMessageBuilder(chainDb, store, aggregator);

      // bn=14 < settledEnd-1: the below-frontier branch bags zero peaks (every window is empty).
      UncheckedIOException e =
          assertThrows(
              UncheckedIOException.class,
              () -> builder.entityParts(new Beacon.CardanoTransactions(1, 14)));

      assertEquals(1, store.rebuildPeaksAtCalls, "a non-race failure must not be retried");
      String text = String.valueOf(e.getCause().getMessage());
      assertFalse(text.contains("kept advancing"), text);
      assertFalse(text.contains("concurrent"), text);
      assertFalse(e.getCause().getCause() == null, "the real cause must be chained");
    } finally {
      chainDb.close();
    }
  }

  @Test
  void aStoreOfOnlyEmptyWindowsFailsAtTheFrontierWithAnIoFailureNotARawIllegalState(
      @TempDir Path dir) throws IOException {
    SignerAggregatorClient aggregator =
        (SignerAggregatorClient)
            Proxy.newProxyInstance(
                getClass().getClassLoader(),
                new Class<?>[] {SignerAggregatorClient.class},
                (p, m, a) -> {
                  throw new AssertionError("aggregator must not be used: " + m);
                });
    ChainDb chainDb = new ChainDb(new ImmutableDb(dir.resolve("immutable")), 2000);
    try (TxRangeRootStoreFile file = TxRangeRootStoreFile.open(dir.resolve("mithril"), 764824073)) {
      file.appendEmpty(0);
      file.appendEmpty(15);
      CtxMessageBuilder builder = new CtxMessageBuilder(chainDb, file, aggregator);

      // bn=29 == settledEnd-1: the tail path runs with an empty tail and no peaks, so rootWithTail
      // throws IllegalStateException -- deterministic, so it must surface as the documented
      // UncheckedIOException with the real cause chained, not as a raw IllegalStateException.
      UncheckedIOException e =
          assertThrows(
              UncheckedIOException.class,
              () -> builder.entityParts(new Beacon.CardanoTransactions(1, 29)));
      assertFalse(e.getCause().getCause() == null, "the real cause must be chained");
      assertFalse(String.valueOf(e.getCause().getMessage()).contains("kept advancing"));
    } finally {
      chainDb.close();
    }
  }
}
