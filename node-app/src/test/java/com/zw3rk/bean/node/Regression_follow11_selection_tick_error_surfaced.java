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

import static com.zw3rk.bean.node.FollowRegressionSupport.ourChain;
import static com.zw3rk.bean.node.FollowRegressionSupport.validatorFactory;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.consensus.ChainOrder;
import com.zw3rk.bean.consensus.MultiPeerSelection;
import com.zw3rk.bean.network.protocols.Point;
import com.zw3rk.bean.storage.ChainDb;
import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * FOLLOW-11 — the selection ticker must not swallow a {@link RuntimeException} silently.
 *
 * <p>{@code startSelectionTicker} caught every {@code RuntimeException} with an empty {@code
 * (ignored)} block, so a persistently-failing {@code selectAndMaybeSwitch} (a decode error at the
 * tip, a closed ChainDb) left the cross-peer fork choice <em>dead while the node still looked
 * alive</em> — invisible. The fix routes each tick through {@link MultiPeerFollower#runSelectionTick}
 * which counts the failure and emits one throttled stderr line, while never propagating the
 * exception (so the ticker loop survives).
 */
final class Regression_follow11_selection_tick_error_surfaced {

  private static MultiPeerFollower follower(ChainDb db) {
    return new MultiPeerFollower(
        db,
        new ReorgCoordinator(db, new FollowRegressionSupport.NoopSink()),
        new MultiPeerSelection(ChainOrder.conway()),
        validatorFactory(true),
        16,
        addr -> null, // the tick action is injected directly; no peer sessions needed
        Point.ORIGIN,
        0L);
  }

  @Test
  void aThrowingTickIsCountedAndLoggedButNeverPropagated(@TempDir java.nio.file.Path dir) {
    MultiPeerFollower follower = follower(ourChain(dir));
    assertEquals(0L, follower.selectionTickErrors(), "no tick has failed yet");

    ByteArrayOutputStream errBuf = new ByteArrayOutputStream();
    PrintStream savedErr = System.err;
    boolean threw;
    try {
      System.setErr(new PrintStream(errBuf, true));
      // A tick whose action throws: runSelectionTick must NOT let the exception escape (the loop
      // survives), must count it, and must log it.
      threw =
          follower.runSelectionTick(
              () -> {
                throw new IllegalStateException("boom at the tip");
              });
    } finally {
      System.setErr(savedErr);
    }

    assertTrue(threw, "runSelectionTick reports the tick threw (but did not propagate it)");
    assertEquals(1L, follower.selectionTickErrors(), "the failure is counted");
    String log = errBuf.toString();
    assertTrue(log.contains("[chain-select]"), "a diagnosable stderr line was emitted:\n" + log);
    assertTrue(log.contains("boom at the tip"), "the underlying cause is named:\n" + log);
  }

  @Test
  void aSucceedingTickRunsTheActionCountsNothingAndTheLoopContinuesAfterAFailure(
      @TempDir java.nio.file.Path dir) {
    MultiPeerFollower follower = follower(ourChain(dir));

    AtomicInteger goodRuns = new AtomicInteger();
    assertFalse(
        follower.runSelectionTick(goodRuns::incrementAndGet),
        "a clean tick reports no failure");
    assertEquals(1, goodRuns.get(), "the tick action ran");
    assertEquals(0L, follower.selectionTickErrors(), "a clean tick counts no error");

    // A failing tick, then another clean tick — the loop keeps making progress (the swallow bug
    // would also 'survive', but silently; here the failure is visible AND the next tick still runs).
    follower.runSelectionTick(
        () -> {
          throw new RuntimeException("transient");
        });
    assertEquals(1L, follower.selectionTickErrors(), "the transient failure is counted");
    assertFalse(follower.runSelectionTick(goodRuns::incrementAndGet), "the ticker recovers");
    assertEquals(2, goodRuns.get(), "the tick after a failure still ran (loop survives)");
  }
}
