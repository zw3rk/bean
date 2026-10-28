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

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.consensus.ForgeLoop;
import com.zw3rk.bean.consensus.runtime.BlockSink;
import com.zw3rk.bean.ledger.conway.LedgerPoint;
import com.zw3rk.bean.storage.ChainDb;
import com.zw3rk.bean.storage.ImmutableDb;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

/**
 * T16: chain selection and the forge path never take the chainDb monitor and the adoption lock in
 * opposite orders. Since E21 the order is adoption lock -&gt; chainDb monitor (the monitor is taken
 * last and briefly), so a reorg racing a self-adopt can never ABBA. Two threads hammer the two
 * paths in a tight loop — reorgs alternating between two branches via {@link
 * ReorgCoordinator#reorgReportingGuarded} while the forge path adopts through {@link
 * ProducerWiring#selfAdoptForged} — and both must finish without deadlock or error. The sink-reads-
 * the-store variant (the harder ABBA) is {@code
 * Regression_e21_forge_append_not_blocked_by_adoption}.
 */
final class Regression_t16_reorg_selfadopt_lock_order {

  private static final byte[] P_HASH = filled(32, 0x50);
  private static final byte[] F_HASH = filled(32, 0xF0);
  private static final byte[] C_HASH = filled(32, 0xC0);
  private static final LedgerPoint P_POINT = new LedgerPoint(300, P_HASH);
  private static final LedgerPoint F_POINT = new LedgerPoint(400, F_HASH);
  private static final LedgerPoint C_POINT = new LedgerPoint(390, C_HASH);
  private static final int ITERATIONS = 300;
  private static final long JOIN_MILLIS = 60_000;

  /** A sink that records applies without touching any chain. */
  private static final class Recording implements BlockSink {
    final List<LedgerPoint> applied = new ArrayList<>();

    @Override
    public void applyBlock(LedgerPoint point, byte[] rawBlock) {
      applied.add(point);
    }

    @Override
    public void rollbackTo(LedgerPoint point) {}
  }

  private static byte[] filled(int n, int b) {
    byte[] a = new byte[n];
    Arrays.fill(a, (byte) b);
    return a;
  }

  private static byte[] raw(int slot) {
    return ("forged@" + slot).getBytes(StandardCharsets.UTF_8);
  }

  private static ForgeLoop.Forged forged() {
    return new ForgeLoop.Forged(1, 400, F_HASH, new byte[] {4}, raw(4), new byte[] {9}, P_HASH);
  }

  private static ReorgCoordinator.ForkBlock toC() {
    return new ReorgCoordinator.ForkBlock(
        new ChainDb.Block(2, 390, C_HASH, P_HASH, new byte[] {5}, raw(5)), C_POINT, raw(5));
  }

  private static ReorgCoordinator.ForkBlock toF() {
    return new ReorgCoordinator.ForkBlock(
        new ChainDb.Block(1, 400, F_HASH, P_HASH, new byte[] {4}, raw(4)), F_POINT, raw(4));
  }

  @Test
  @Timeout(120)
  void reorgAndSelfAdoptNeverDeadlock(@TempDir Path dir) throws Exception {
    ChainDb db = new ChainDb(new ImmutableDb(dir.resolve("chain.db")), 100);
    assertTrue(db.addBlock(new ChainDb.Block(0, 300, P_HASH, new byte[0], new byte[] {3}, raw(3))));
    assertTrue(db.addBlock(new ChainDb.Block(1, 400, F_HASH, P_HASH, new byte[] {4}, raw(4))));
    Recording recording = new Recording();
    AdoptionSinkCoordinator adoption = new AdoptionSinkCoordinator(recording);
    ReorgCoordinator coordinator = new ReorgCoordinator(db, adoption);
    ForgeLoop.Forged forged = forged();

    AtomicReference<Throwable> reorgFailure = new AtomicReference<>();
    AtomicReference<Throwable> forgeFailure = new AtomicReference<>();
    Thread reorg =
        new Thread(
            () -> {
              try {
                for (int i = 0; i < ITERATIONS; i++) {
                  // Alternate branches so every iteration switches the store under contention.
                  boolean onF = db.tip().map(t -> Arrays.equals(t.hash(), F_HASH)).orElse(false);
                  if (onF) {
                    coordinator.reorgReportingGuarded(
                        P_HASH, P_POINT, List.of(toC()), false, () -> true, List::of);
                  } else {
                    coordinator.reorgReportingGuarded(
                        P_HASH, P_POINT, List.of(toF()), false, () -> true, List::of);
                  }
                }
              } catch (Throwable t) {
                reorgFailure.set(t);
              }
            },
            "chain-select");
    Thread forge =
        new Thread(
            () -> {
              try {
                for (int i = 0; i < ITERATIONS; i++) {
                  ProducerWiring.selfAdoptForged(adoption, forged, db, () -> {});
                }
              } catch (Throwable t) {
                forgeFailure.set(t);
              }
            },
            "block-producer");
    reorg.start();
    forge.start();
    reorg.join(JOIN_MILLIS);
    forge.join(JOIN_MILLIS);
    assertFalse(reorg.isAlive(), "chain selection deadlocked against the forge path");
    assertFalse(forge.isAlive(), "the forge path deadlocked against chain selection");
    assertNull(reorgFailure.get(), "chain selection threw: " + reorgFailure.get());
    assertNull(forgeFailure.get(), "self-adopt threw: " + forgeFailure.get());
  }
}
