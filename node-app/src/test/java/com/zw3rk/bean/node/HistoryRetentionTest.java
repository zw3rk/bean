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
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.storage.ChainDb;
import com.zw3rk.bean.storage.ImmutableDb;
import com.zw3rk.bean.storage.RetentionPolicy;
import com.zw3rk.bean.storage.SealPolicy;
import java.nio.file.Path;
import java.util.OptionalLong;
import java.util.concurrent.atomic.AtomicBoolean;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** Tests the {@code --history-retention} CLI wiring: spec resolution per network + pruner start. */
final class HistoryRetentionTest {

  private static final NetworkTarget PREVIEW = NetworkTarget.resolve("preview");
  private static final NetworkTarget MAINNET = NetworkTarget.resolve("mainnet");

  @Test
  void omittedFlagIsArchival() {
    assertTrue(HistoryRetention.policy(null, PREVIEW).archival());
  }

  @Test
  void resolvesTimeUnits() {
    assertEquals(
        OptionalLong.of(14L * 86_400), HistoryRetention.policy("14d", PREVIEW).windowSlots());
  }

  @Test
  void epochUnitsUseTheNetworkEpochLength() {
    assertEquals(
        OptionalLong.of(2L * 86_400), HistoryRetention.policy("2epochs", PREVIEW).windowSlots());
    assertEquals(
        OptionalLong.of(2L * 432_000), HistoryRetention.policy("2epochs", MAINNET).windowSlots());
  }

  @Test
  void malformedSpecFailsFast() {
    assertThrows(
        IllegalArgumentException.class, () -> HistoryRetention.policy("nonsense", PREVIEW));
  }

  @Test
  void defaultSealPolicyChunksByBytesAndEpoch() {
    SealPolicy p = HistoryRetention.sealPolicy(null, PREVIEW);
    assertEquals(SealPolicy.DEFAULT_BYTE_BUDGET, p.byteBudget());
    assertEquals(86_400, p.epochAlignSlots(), "epoch-aligned using the preview epoch length");
  }

  @Test
  void sealPolicySpecUsesTheNetworkEpoch() {
    assertEquals(2L * 86_400, HistoryRetention.sealPolicy("2epochs", PREVIEW).spanSlots());
    assertEquals(2L * 432_000, HistoryRetention.sealPolicy("2epochs", MAINNET).spanSlots());
    assertEquals(512L << 20, HistoryRetention.sealPolicy("512MB", PREVIEW).byteBudget());
  }

  @Test
  void malformedChunkSpecFailsFast() {
    assertThrows(
        IllegalArgumentException.class, () -> HistoryRetention.sealPolicy("bogus", PREVIEW));
  }

  @Test
  void archivalPolicyStartsNoPruner(@TempDir Path dir) {
    try (ChainDb db = new ChainDb(new ImmutableDb(dir.resolve("immutable")), 2)) {
      assertNull(
          HistoryRetention.startPruner(RetentionPolicy.none(), db, () -> true),
          "archival ⇒ no pruner thread");
    }
  }

  @Test
  void nonArchivalPolicyStartsAPrunerThatStops(@TempDir Path dir) throws Exception {
    try (ChainDb db = new ChainDb(new ImmutableDb(dir.resolve("immutable")), 2)) {
      AtomicBoolean running = new AtomicBoolean(true);
      Thread pruner = HistoryRetention.startPruner(RetentionPolicy.ofSlots(100), db, running::get);
      assertNotNull(pruner, "a window ⇒ a pruner thread");
      running.set(false);
      pruner.interrupt(); // wake it from the inter-tick sleep
      pruner.join(2_000);
      assertFalse(pruner.isAlive(), "pruner stops on running=false");
    }
  }
}
