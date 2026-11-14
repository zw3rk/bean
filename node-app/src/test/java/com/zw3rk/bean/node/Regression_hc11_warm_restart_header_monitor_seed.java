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
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.ledger.conway.LedgerPoint;
import com.zw3rk.bean.storage.ChainDb;
import com.zw3rk.bean.storage.ChainExtension;
import com.zw3rk.bean.storage.ImmutableDb;
import java.nio.file.Path;
import java.util.Arrays;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * HC11 review follow-up: the single-peer {@link HeaderMonitor} may bound a first-seen op-cert
 * counter to upstream's baseline 0 only when its counter map is complete — the snapshot's map,
 * advanced by every header since the snapshot point. A warm restart re-seeds it from the snapshot
 * and does not replay the stored chain, so {@code StorageStage} arms the rule only when the store
 * holds nothing past the snapshot point.
 */
final class Regression_hc11_warm_restart_header_monitor_seed {

  private static final byte[] SNAPSHOT_HASH = filled(32, 0x44);
  private static final long SNAPSHOT_BLOCK_NO = 40;
  private static final long SNAPSHOT_SLOT = 400;
  private static final LedgerPoint SNAPSHOT = new LedgerPoint(SNAPSHOT_SLOT, SNAPSHOT_HASH);

  private static byte[] filled(int n, int b) {
    byte[] a = new byte[n];
    Arrays.fill(a, (byte) b);
    return a;
  }

  private static ChainDb snapshotBootChain(Path dir) {
    return new ChainDb(
        new ImmutableDb(dir.resolve("immutable")),
        2160,
        new ChainExtension.Parent(SNAPSHOT_BLOCK_NO, SNAPSHOT_SLOT, SNAPSHOT_HASH),
        false);
  }

  @Test
  void aColdSnapshotBootDeclaresTheMonitorsCountersComplete(@TempDir Path dir) {
    try (ChainDb db = snapshotBootChain(dir)) {
      assertTrue(StorageStage.holdsNothingPast(db, SNAPSHOT), "an empty store: every header ahead");
    }
  }

  @Test
  void aWarmRestartWithBlocksPastTheSnapshotDoesNot(@TempDir Path dir) {
    try (ChainDb db = snapshotBootChain(dir)) {
      db.addBlock(
          new ChainDb.Block(
              SNAPSHOT_BLOCK_NO + 1,
              SNAPSHOT_SLOT + 50,
              filled(32, 0x51),
              SNAPSHOT_HASH,
              new byte[] {1},
              new byte[] {2}));
      assertFalse(
          StorageStage.holdsNothingPast(db, SNAPSHOT),
          "a stored block past the snapshot was never shown to the re-seeded monitor");
    }
  }
}
