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
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.network.protocols.Point;
import com.zw3rk.bean.node.SettledCatchUpWiring;
import com.zw3rk.bean.node.sync.FastSyncTestSupport.RecordingSink;
import com.zw3rk.bean.node.sync.SyncTimers.Phase;
import com.zw3rk.bean.storage.ChainDb;
import com.zw3rk.bean.storage.ImmutableDb;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Fast-sync plan W0: the phases of the settled catch-up stage ({@code -Dcardano.bean.sync.timers}).
 * Off, the store installs nothing; on, each per-block phase is recorded once per block and the
 * batch phases once per batch, with the blocks they covered.
 */
final class Regression_fs_w0_stage_timers {

  private static final byte[] ISSUER = SyntheticConwayChain.filled(32, 0xA0);
  private static final byte[] SNAPSHOT_HASH = SyntheticConwayChain.filled(32, 0xB0);
  private static final Point SNAPSHOT = Point.at(100, SNAPSHOT_HASH);

  /** Every read of the wall clock moves it by 1 ms; CPU and bytes follow the wall clock. */
  private static final class StepClock implements SyncTimers.Clock {
    final AtomicLong t = new AtomicLong();

    @Override
    public long wallNanos() {
      return t.addAndGet(1_000_000L);
    }

    @Override
    public long cpuNanos() {
      return t.get() / 2;
    }

    @Override
    public long allocatedBytes() {
      return t.get() / 1000;
    }

    @Override
    public long gcMillis() {
      return 0;
    }

    @Override
    public double load() {
      return 1.0;
    }
  }

  private static List<byte[]> blocks(int n) {
    List<byte[]> out = new ArrayList<>();
    byte[] prev = SNAPSHOT_HASH;
    for (int i = 0; i < n; i++) {
      byte[] b = SyntheticConwayChain.block(i + 1, 101 + i, prev, 0x30 + i, ISSUER, 3);
      out.add(b);
      prev = SyntheticConwayChain.hashOf(b);
    }
    return out;
  }

  private static ChainDb open(Path dir) {
    return new ChainDb(new ImmutableDb(dir.resolve("chain")), 2160);
  }

  private static SettledCatchUpStore store(ChainDb db, SyncTimers timers, List<String> lines) {
    // The sink the applier folds into is the timed one, as the node's core sink is.
    var sink = timers.timedApply(new RecordingSink());
    SettledCatchUpStore.Checks checks =
        new SettledCatchUpStore.Checks(
            (block, header) -> {},
            header -> {},
            batch -> {},
            SettledCatchUpWiring.applier(db, sink));
    return new SettledCatchUpStore(db, SNAPSHOT, checks, p -> true, () -> null, () -> {}, timers);
  }

  @Test
  void withTheFlagUnsetNothingIsInstalledAndNothingIsRecorded(@TempDir Path dir) {
    assertNull(SyncTimers.OFF.start(), "off: no span is opened");
    SyncTimers.OFF.stop(Phase.STAGE_JUDGE, null, 5); // a null span is ignored
    SyncTimers.OFF.recordWait(Phase.STAGE_FETCH_WAIT, 1_000_000L, 5);
    SyncTimers.OFF.runStarted();
    SyncTimers.OFF.runEnded("x");
    for (Phase p : Phase.values()) {
      assertEquals(0, SyncTimers.OFF.recordedBlocks(p), p.token());
    }
    try (ChainDb db = open(dir)) {
      SettledCatchUpStore s = store(db, SyncTimers.OFF, new ArrayList<>());
      s.applyAndStore(blocks(4));
      assertEquals(4, s.storedBlocks());
    }
    for (Phase p : Phase.values()) {
      assertEquals(0, SyncTimers.OFF.recordedBlocks(p), "still nothing for " + p.token());
    }
  }

  @Test
  void withTheFlagSetEachPhaseIsRecordedOncePerBlockAndTheLineNamesThem(@TempDir Path dir) {
    List<String> lines = new ArrayList<>();
    SyncTimers timers = SyncTimers.enabledForTest(new StepClock(), lines::add);
    try (ChainDb db = open(dir)) {
      SettledCatchUpStore s = store(db, timers, lines);
      List<byte[]> all = blocks(8);
      timers.runStarted();
      s.applyAndStore(all.subList(0, 5));
      s.applyAndStore(all.subList(5, 8));
      timers.runEnded("settled-span stage");
      assertEquals(8, s.storedBlocks());
    }
    // Once per block.
    assertEquals(8, timers.recordedBlocks(Phase.STAGE_BODY_CHECK));
    assertEquals(8, timers.recordedBlocks(Phase.STAGE_HEADER_CHECK));
    assertEquals(8, timers.recordedBlocks(Phase.STAGE_STORE_FOLD));
    assertEquals(8, timers.recordedBlocks(Phase.STAGE_JUDGE), "the judge covered every block");
    assertEquals(8, timers.recordedBlocks(Phase.STAGE_CONFIRM), "the confirmation covered them");
    assertEquals(8, timers.recordedBlocks(Phase.STAGE_DECODE));
    // The fold is the composed sink's own phase, counted once per block as well.
    assertEquals(8, timers.recordedBlocks(Phase.APPLY));
    // The first batch has no predecessor to wait after: one wait, for the second batch (3 blocks).
    assertEquals(3, timers.recordedBlocks(Phase.STAGE_FETCH_WAIT));
    // The follow-path phases belong to the follower, not to the stage.
    assertEquals(0, timers.recordedBlocks(Phase.FOLLOW_REORG));

    String total =
        lines.stream()
            .filter(l -> l.contains("settled-span stage total"))
            .findFirst()
            .orElseThrow();
    for (String token :
        List.of(
            "stage.decode=",
            "stage.body-check=",
            "stage.header-check=",
            "stage.confirm=",
            "stage.judge=",
            "stage.store-fold=",
            "stage.store=",
            "stage.fetch-wait=")) {
      assertTrue(total.contains(token), token + " in: " + total);
    }
    assertFalse(total.contains("follow."), total);
  }

  // ---- F1: the timer is stopped on the refusal path too; null timers are refused ----

  private static SettledCatchUpStore storeWith(
      ChainDb db, SyncTimers timers, SettledCatchUpStore.Checks checks) {
    return new SettledCatchUpStore(db, SNAPSHOT, checks, p -> true, () -> null, () -> {}, timers);
  }

  private static SettledCatchUpStore.Checks checks(
      ChainDb db,
      SyncTimers timers,
      SettledCatchUpStore.BodyCheck body,
      SettledCatchUpStore.HeaderCheck header,
      SettledCatchUpStore.LedgerJudge ledger) {
    return new SettledCatchUpStore.Checks(
        body, header, ledger, SettledCatchUpWiring.applier(db, timers.timedApply(new RecordingSink())));
  }

  @Test
  void aRefusedBodyCheckIsStillTimed(@TempDir Path dir) {
    SyncTimers timers = SyncTimers.enabledForTest(new StepClock(), l -> {});
    try (ChainDb db = open(dir)) {
      var checks =
          checks(
              db,
              timers,
              (block, header) -> {
                throw new IllegalStateException("bad body");
              },
              header -> {},
              batch -> {});
      assertThrows(
          SettledCatchUpStore.Refusal.class, () -> storeWith(db, timers, checks).applyAndStore(blocks(2)));
    }
    assertEquals(1, timers.recordedBlocks(Phase.STAGE_BODY_CHECK), "the refused check is a span");
  }

  @Test
  void aRefusedHeaderCheckIsStillTimed(@TempDir Path dir) {
    SyncTimers timers = SyncTimers.enabledForTest(new StepClock(), l -> {});
    try (ChainDb db = open(dir)) {
      var checks =
          checks(
              db,
              timers,
              (block, header) -> {},
              header -> {
                throw new IllegalStateException("bad header");
              },
              batch -> {});
      assertThrows(
          SettledCatchUpStore.Refusal.class, () -> storeWith(db, timers, checks).applyAndStore(blocks(2)));
    }
    assertEquals(1, timers.recordedBlocks(Phase.STAGE_HEADER_CHECK));
    assertEquals(1, timers.recordedBlocks(Phase.STAGE_BODY_CHECK), "the passing body check too");
  }

  @Test
  void aRefusedLedgerJudgeIsStillTimed(@TempDir Path dir) {
    SyncTimers timers = SyncTimers.enabledForTest(new StepClock(), l -> {});
    try (ChainDb db = open(dir)) {
      var checks =
          checks(
              db,
              timers,
              (block, header) -> {},
              header -> {},
              batch -> {
                throw new IllegalStateException("ledger says no");
              });
      assertThrows(
          SettledCatchUpStore.Refusal.class, () -> storeWith(db, timers, checks).applyAndStore(blocks(3)));
    }
    assertEquals(3, timers.recordedBlocks(Phase.STAGE_JUDGE), "the judge span covers the leg");
  }

  @Test
  void aFailedApplyIsStillTimed(@TempDir Path dir) {
    SyncTimers timers = SyncTimers.enabledForTest(new StepClock(), l -> {});
    try (ChainDb db = open(dir)) {
      var checks =
          new SettledCatchUpStore.Checks(
              (block, header) -> {},
              header -> {},
              batch -> {},
              (b, point, raw) -> {
                throw new IllegalStateException("fold failed");
              });
      assertThrows(
          SettledCatchUpStore.Refusal.class, () -> storeWith(db, timers, checks).applyAndStore(blocks(2)));
    }
    assertEquals(1, timers.recordedBlocks(Phase.STAGE_STORE_FOLD));
  }

  @Test
  void nullTimersAreRefusedNotSilentlyAccepted(@TempDir Path dir) {
    try (ChainDb db = open(dir)) {
      var checks = checks(db, SyncTimers.OFF, (b, h) -> {}, h -> {}, batch -> {});
      assertThrows(
          NullPointerException.class,
          () ->
              new SettledCatchUpStore(
                  db, SNAPSHOT, checks, p -> true, () -> null, () -> {}, null));
    }
  }

  @Test
  void theHandoffIsAPhaseOfItsOwn() {
    List<String> lines = new ArrayList<>();
    SyncTimers timers = SyncTimers.enabledForTest(new StepClock(), lines::add);
    SyncTimers.Span span = timers.start();
    timers.stop(Phase.STAGE_HANDOFF, span, 1);
    assertEquals(1, timers.recordedBlocks(Phase.STAGE_HANDOFF));
    assertEquals("stage.handoff", Phase.STAGE_HANDOFF.token());
  }
}
