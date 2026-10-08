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
package com.zw3rk.bean.node.sync;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.network.protocols.Point;
import com.zw3rk.bean.node.SettledCatchUpWiring;
import com.zw3rk.bean.node.sync.FastSyncTestSupport.RecordingSink;
import com.zw3rk.bean.storage.ChainDb;
import com.zw3rk.bean.storage.ImmutableDb;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.UnaryOperator;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Supervisor finding, round 3: the stage checks less than the single-peer follower on the {@code
 * --target} path (the follower judges with {@code BlockValidator.check}, which throws in the
 * default enforce posture; the stage's gate is in MONITOR and never refuses). In this workstream
 * the single-peer path does not run the stage. A configuration with fewer peers than {@link
 * SettledCatchUpBoot#MIN_RESPONDING_PEERS} never reaches the engine (plan D9).
 */
final class Regression_fs_w4_settled_catch_up_single_peer {

  private static final Point SNAPSHOT = Point.at(100, SyntheticConwayChain.filled(32, 0xB0));
  private static final UnaryOperator<String> NO_ENV = name -> null;

  private static SettledCatchUpBoot.Settings on() {
    return new SettledCatchUpBoot.Settings(
        name -> SettledCatchUpBoot.PROPERTY.equals(name) ? "true" : null, NO_ENV, 1_000L);
  }

  private static SettledCatchUpBoot.Deps deps(ChainDb db, List<String> peers, int minPeers) {
    return new SettledCatchUpBoot.Deps(
        peers,
        FastSyncTestSupport.MAGIC,
        21600,
        8,
        SNAPSHOT,
        db,
        false,
        () -> true,
        null,
        minPeers,
        new SettledCatchUpStore.Checks(
            null, null, null, SettledCatchUpWiring.applier(db, new RecordingSink())),
        null,
        600_000L);
  }

  @Test
  void fewerConfiguredPeersThanTheMinimumNeverReachTheEngine(@TempDir Path dir) {
    try (ChainDb db = new ChainDb(new ImmutableDb(dir.resolve("chain")), 2160)) {
      AtomicInteger engines = new AtomicInteger();
      long before = SettledCatchUpMetrics.fallbackCount(SettledCatchUpMetrics.Reason.TOO_FEW_PEERS);
      SettledCatchUpBoot.Report report =
          SettledCatchUpBoot.run(
              "multi-peer",
              () -> deps(db, List.of("127.0.0.1:1"), SettledCatchUpBoot.MIN_RESPONDING_PEERS),
              on(),
              cfg -> {
                engines.incrementAndGet();
                return null;
              });
      assertFalse(report.ran());
      assertEquals(SettledCatchUpMetrics.Reason.TOO_FEW_PEERS, report.fallbackReason());
      assertEquals(0, engines.get(), "the engine is never built");
      assertEquals(
          before + 1,
          SettledCatchUpMetrics.fallbackCount(SettledCatchUpMetrics.Reason.TOO_FEW_PEERS));
      assertTrue(db.tip().isEmpty(), "nothing was stored");
    }
  }

  @Test
  void theSinglePeerPathDoesNotRunTheStageAndSaysSo(@TempDir Path dir) {
    // The follower's own per-block sequence is not driven on --target in this workstream.
    long before = SettledCatchUpMetrics.fallbackCount(SettledCatchUpMetrics.Reason.TOO_FEW_PEERS);
    SettledCatchUpBoot.Report report = SettledCatchUpBoot.runSinglePeer(on());
    assertFalse(report.ran());
    assertEquals(SettledCatchUpMetrics.Reason.TOO_FEW_PEERS, report.fallbackReason());
    assertEquals(
        before + 1,
        SettledCatchUpMetrics.fallbackCount(SettledCatchUpMetrics.Reason.TOO_FEW_PEERS));
  }

  @Test
  void theSinglePeerPathIsSilentWhileTheSwitchIsOff() {
    long before = SettledCatchUpMetrics.fallbackCount(SettledCatchUpMetrics.Reason.TOO_FEW_PEERS);
    SettledCatchUpBoot.Report report =
        SettledCatchUpBoot.runSinglePeer(
            new SettledCatchUpBoot.Settings(name -> null, NO_ENV, 1_000L));
    assertFalse(report.ran());
    assertEquals(null, report.fallbackReason());
    assertEquals(
        before, SettledCatchUpMetrics.fallbackCount(SettledCatchUpMetrics.Reason.TOO_FEW_PEERS));
  }
}
