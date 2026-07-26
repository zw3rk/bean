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
package com.zw3rk.bean.node.mithril.regression;

import static org.junit.jupiter.api.Assertions.assertEquals;

import com.zw3rk.bean.consensus.runtime.LedgerStateTracker;
import com.zw3rk.bean.ledger.conway.LedgerState;
import com.zw3rk.bean.ledger.conway.StakeSnapshot;
import com.zw3rk.bean.network.protocols.era.Era;
import com.zw3rk.bean.node.mithril.BeanMithrilChainObserver;
import com.zw3rk.bean.storage.ImmutableDb;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Regression for #12 — {@link BeanMithrilChainObserver}'s beacon {@code immutable_file_number}
 * divided the settled-tip slot by the wrong constant.
 *
 * <p>The old code divided by {@code EpochSchedule.byronSlotsPerEpoch()}, which for a
 * <b>Byron-less</b> network (preview, magic 2) is the network's <em>epoch</em> length (86400) — NOT
 * the cardano-node {@code ImmutableDB} chunk size. S2 established the chunk size is the Byron
 * genesis {@code 10*k}: for preview {@code k = 432 ⇒ 4320} (the whole chain uses the first era's
 * {@code ChunkInfo}, ouroboros-consensus HFC {@code InitStorage} — {@code
 * lode/plan/bean-native-mithril.md} §6.3). The empirical anchor: a real preview immutable trio
 * {@code 27201.chunk/.primary/.secondary} holds the block at slot {@code 117508327}, and {@code
 * 117508327 / 4320 = 27201} — the file number — whereas the buggy divisor gives {@code 117508327 /
 * 86400 = 1360}. On mainnet/preprod the bug was invisible because there {@code byronSlotsPerEpoch
 * == 21600 == the chunk size}.
 */
final class Regression_12_observer_immutable_chunk_size {

  @TempDir Path tempDir;

  private static LedgerStateTracker trackerAtEpoch(long epoch) {
    LedgerState ledger = new LedgerState();
    StakeSnapshot empty = new StakeSnapshot(Map.of(), Map.of());
    ledger.seedSnapshots(empty, empty, empty, epoch);
    return new LedgerStateTracker(ledger);
  }

  private static byte[] filled(int n, int b) {
    byte[] a = new byte[n];
    Arrays.fill(a, (byte) b);
    return a;
  }

  @Test
  void previewImmutableFileNumberUsesTheByronChunkSizeNotTheEpochLength() {
    LedgerStateTracker tracker = trackerAtEpoch(999L);
    try (ImmutableDb db = new ImmutableDb(tempDir.resolve("immutable"))) {
      // A real preview block: slot 117508327 lives in cardano-node chunk 27201 (S2's vendored
      // trio).
      db.append(0L, 117_508_327L, filled(32, 0x01), filled(90, 0x02), filled(10, 0x03));
      BeanMithrilChainObserver observer =
          new BeanMithrilChainObserver(
              tracker, db, 2L /* preview */, () -> Era.CONWAY, Optional::empty);

      assertEquals("preview", observer.beacon().network());
      assertEquals(
          27_201L,
          observer.beacon().immutableFileNumber(),
          "117508327 / 4320 (Byron 10*k chunk size) = 27201 — the real file number, not"
              + " 117508327 / 86400 (the preview epoch length) = 1360");
    }
  }
}
