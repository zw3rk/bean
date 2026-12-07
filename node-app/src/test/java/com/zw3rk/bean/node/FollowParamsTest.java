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
package com.zw3rk.bean.node;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.consensus.LeiosHeaderFormatDetector;
import com.zw3rk.bean.consensus.runtime.BlockSink;
import com.zw3rk.bean.ledger.conway.LedgerPoint;
import com.zw3rk.bean.network.protocols.Point;
import com.zw3rk.bean.network.protocols.leios.demo.LeiosRelayStore;
import com.zw3rk.bean.storage.ChainDb;
import com.zw3rk.bean.storage.ImmutableDb;
import java.nio.file.Path;
import java.util.function.BooleanSupplier;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * REUSE-1 step (3) behaviour-preservation gate: {@link FollowParams} must reproduce, exactly, what
 * the former telescoping {@code NodeFollower.follow(...)} overloads produced — every optional seam
 * absent-by-default (the old {@code null} default, which the follow loop unwraps with {@code
 * orElse(null)}), and every {@code withX} carrying its value like the old positional argument.
 */
final class FollowParamsTest {

  private static final BooleanSupplier RUNNING = () -> true;

  /** A no-op {@link BlockSink} — a cheap, valid reference to prove a seam round-trips. */
  private static final BlockSink NOOP_SINK =
      new BlockSink() {
        @Override
        public void applyBlock(LedgerPoint point, byte[] rawBlock) {}

        @Override
        public void rollbackTo(LedgerPoint point) {}
      };

  private static ChainDb chainDb(Path dir) {
    return new ChainDb(new ImmutableDb(dir.resolve("immutable")), 2160);
  }

  private static FollowParams.Builder minimal(ChainDb chainDb) {
    return FollowParams.builder("relay.example", 3001, 2L, chainDb, RUNNING, 5_000L);
  }

  @Test
  void minimalBuilderRoundTripsRequiredAndDefaultsEverySeamAbsent(@TempDir Path dir) {
    try (ChainDb chainDb = chainDb(dir)) {
      FollowParams p = minimal(chainDb).build();

      // The six required connection parameters round-trip exactly.
      assertEquals("relay.example", p.host());
      assertEquals(3001, p.port());
      assertEquals(2L, p.networkMagic());
      assertSame(chainDb, p.chainDb());
      assertSame(RUNNING, p.running());
      assertEquals(5_000L, p.reconnectBackoffMillis());

      // Every optional seam is absent — i.e. the old minimal nine-argument overload, whose trailing
      // arguments (mempool, fallbackStart, ledger, …) were all null. `orElse(null)` in the follow
      // loop turns each of these back into that exact null default.
      assertTrue(p.mempool().isEmpty(), "mempool default absent");
      assertTrue(p.fallbackStart().isEmpty(), "fallbackStart default absent");
      assertTrue(p.ledger().isEmpty(), "ledger default absent");
      assertTrue(p.blockValidator().isEmpty(), "blockValidator default absent");
      assertTrue(p.headerMonitor().isEmpty(), "headerMonitor default absent");
      assertTrue(p.leiosSink().isEmpty(), "leiosSink default absent");
      assertTrue(p.leiosStore().isEmpty(), "leiosStore default absent");
      assertTrue(p.demoLeiosStore().isEmpty(), "demoLeiosStore default absent");
      assertTrue(p.forgeAdoption().isEmpty(), "forgeAdoption default absent");
      assertTrue(p.sharedForkReorg().isEmpty(), "sharedForkReorg default absent");
      assertTrue(p.forkValidationWindow().isEmpty(), "forkValidationWindow default absent");
      assertTrue(p.leiosHeaderDetector().isEmpty(), "leiosHeaderDetector default absent");
    }
  }

  @Test
  void populatedBuilderCarriesEachSeamLikeTheOldMaxOverload(@TempDir Path dir) {
    try (ChainDb chainDb = chainDb(dir)) {
      Point fallbackStart = Point.ORIGIN;
      LeiosRelayStore demoStore = new LeiosRelayStore();
      LeiosHeaderFormatDetector detector = new LeiosHeaderFormatDetector();
      SinglePeerForkReorg reorg = new SinglePeerForkReorg(chainDb, NOOP_SINK);
      SinglePeerValidationWindow validationWindow =
          new SinglePeerValidationWindow(null, null, null, null, null);

      FollowParams p =
          minimal(chainDb)
              .withFallbackStart(fallbackStart)
              .withLedger(NOOP_SINK)
              .withDemoLeiosStore(demoStore)
              .withSharedForkReorg(reorg)
              .withForkValidationWindow(validationWindow)
              .withLeiosHeaderDetector(detector)
              .build();

      // Each populated seam carries the exact reference the old positional argument would have.
      assertSame(fallbackStart, p.fallbackStart().orElseThrow());
      assertSame(NOOP_SINK, p.ledger().orElseThrow());
      assertSame(demoStore, p.demoLeiosStore().orElseThrow());
      assertSame(reorg, p.sharedForkReorg().orElseThrow());
      assertSame(validationWindow, p.forkValidationWindow().orElseThrow());
      assertSame(detector, p.leiosHeaderDetector().orElseThrow());

      // Seams left unset stay absent — the max-overload arguments not supplied here remain null.
      assertTrue(p.mempool().isEmpty());
      assertTrue(p.blockValidator().isEmpty());
    }
  }

  @Test
  void withNullPreservesTheAbsentDefaultOnEverySeam(@TempDir Path dir) {
    // FullNodeMain passes null through withLeiosSink/withLeiosStore when Leios is off (a ternary
    // that evaluates to null). withX(null) MUST reproduce the old overload's null default, not an
    // Optional.of(null). Exercise the whole optional surface at once.
    try (ChainDb chainDb = chainDb(dir)) {
      FollowParams p =
          minimal(chainDb)
              .withMempool(null)
              .withFallbackStart(null)
              .withLedger(null)
              .withBlockValidator(null)
              .withHeaderMonitor(null)
              .withLeiosSink(null)
              .withLeiosStore(null)
              .withDemoLeiosStore(null)
              .withForgeAdoption(null)
              .withSharedForkReorg(null)
              .withForkValidationWindow(null)
              .withLeiosHeaderDetector(null)
              .build();

      assertTrue(p.mempool().isEmpty());
      assertTrue(p.fallbackStart().isEmpty());
      assertTrue(p.ledger().isEmpty());
      assertTrue(p.blockValidator().isEmpty());
      assertTrue(p.headerMonitor().isEmpty());
      assertTrue(p.leiosSink().isEmpty());
      assertTrue(p.leiosStore().isEmpty());
      assertTrue(p.demoLeiosStore().isEmpty());
      assertTrue(p.forgeAdoption().isEmpty());
      assertTrue(p.sharedForkReorg().isEmpty());
      assertTrue(p.forkValidationWindow().isEmpty());
      assertTrue(p.leiosHeaderDetector().isEmpty());
    }
  }

  /** AD9: withDumpDir(null) means the documented default, like every other withX(null). */
  @Test
  void ad9WithDumpDirNullBuildsWithTheDefault(@TempDir Path dir) {
    try (ChainDb chainDb = chainDb(dir)) {
      assertEquals(Path.of("db"), minimal(chainDb).withDumpDir(null).build().dumpDir());
      Path custom = dir.resolve("dumps");
      assertEquals(custom, minimal(chainDb).withDumpDir(custom).build().dumpDir());
    }
  }

  @Test
  void reproducesTheOldElevenArgShapeUsedByTheHash124Regression(@TempDir Path dir) {
    // The #124 single-peer stall regression called the 11-arg overload: a short reconnect backoff,
    // fallbackStart = ORIGIN, and mempool/ledger/blockValidator/headerMonitor all null.
    try (ChainDb chainDb = chainDb(dir)) {
      FollowParams p =
          FollowParams.builder("localhost", 40001, 2L, chainDb, RUNNING, 200L)
              .withFallbackStart(Point.ORIGIN)
              .build();

      assertEquals(200L, p.reconnectBackoffMillis());
      assertSame(Point.ORIGIN, p.fallbackStart().orElseThrow());
      assertTrue(p.mempool().isEmpty());
      assertTrue(p.ledger().isEmpty());
      assertTrue(p.blockValidator().isEmpty());
      assertTrue(p.headerMonitor().isEmpty());
    }
  }

  @Test
  void compactConstructorRejectsNullRequiredReferences(@TempDir Path dir) {
    try (ChainDb chainDb = chainDb(dir)) {
      // A null required reference is a programming error, not an absent optional.
      assertThrows(
          NullPointerException.class,
          () -> FollowParams.builder(null, 3001, 2L, chainDb, RUNNING, 5_000L).build());
      assertThrows(
          NullPointerException.class,
          () -> FollowParams.builder("h", 3001, 2L, null, RUNNING, 5_000L).build());
      assertThrows(
          NullPointerException.class,
          () -> FollowParams.builder("h", 3001, 2L, chainDb, null, 5_000L).build());
      // A sanity guard that the happy path does NOT throw.
      assertFalse(minimal(chainDb).build().host().isEmpty());
    }
  }
}
