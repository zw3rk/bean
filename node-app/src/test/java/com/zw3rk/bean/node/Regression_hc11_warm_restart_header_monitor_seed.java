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
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.consensus.runtime.EpochSchedule;
import com.zw3rk.bean.crypto.Blake2b;
import com.zw3rk.bean.ledger.conway.LedgerPoint;
import com.zw3rk.bean.ledger.conway.Nonce;
import com.zw3rk.bean.ledger.conway.PoolDistribution;
import com.zw3rk.bean.ledger.conway.PraosNonces;
import com.zw3rk.bean.ledger.conway.Ratio;
import com.zw3rk.bean.storage.ChainDb;
import com.zw3rk.bean.storage.ChainExtension;
import com.zw3rk.bean.storage.ImmutableDb;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * HC11 review follow-up: the single-peer {@link HeaderMonitor} may bound a first-seen op-cert
 * counter to upstream's baseline 0 only when its counter map is complete — the snapshot's map,
 * advanced by every header since the snapshot point. A warm restart re-seeds it from the snapshot
 * and does not replay the stored chain, so {@code StorageStage} arms the rule only when the store
 * holds nothing past the snapshot point.
 *
 * <p>DECISIONS-1116 HC11(a): that rule was written into the from-genesis arm of {@code
 * StorageStage.open}, where the header monitor is always {@code null}, so the snapshot boot never
 * armed it. The snapshot arm now passes its monitor through {@link
 * StorageStage#armHeaderMonitorOcertBaseline}; the tests below drive that seam with a cold and a
 * warm store and then feed the monitor an issuer's first header at counter 2.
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
      storeABlockPastTheSnapshot(db);
      assertFalse(
          StorageStage.holdsNothingPast(db, SNAPSHOT),
          "a stored block past the snapshot was never shown to the re-seeded monitor");
    }
  }

  private static final byte[] ISSUER = filled(32, 0xAB);

  /** A Conway header {@code [header_body, kes_sig]}: slot, issuer and op-cert counter set. */
  private static byte[] header(long slot, long opcertCounter) {
    return new CborWriter()
        .writeArrayHeader(2)
        .writeArrayHeader(10)
        .writeUInt(1)
        .writeUInt(slot)
        .writeNull()
        .writeBytes(ISSUER)
        .writeBytes(filled(32, 0x22))
        .writeArrayHeader(2)
        .writeBytes(filled(64, 0x33))
        .writeBytes(filled(80, 0x44))
        .writeUInt(4)
        .writeBytes(filled(32, 0x55))
        .writeArrayHeader(4)
        .writeBytes(filled(32, 0x66))
        .writeUInt(opcertCounter)
        .writeUInt(0)
        .writeBytes(filled(64, 0x77))
        .writeArrayHeader(2)
        .writeUInt(9)
        .writeUInt(0)
        .writeBytes(filled(448, 0x88))
        .toByteArray();
  }

  /**
   * A monitor seeded as SnapshotBoot seeds it: the snapshot's counter map, which has no entry for
   * {@link #ISSUER} (it registered after the snapshot).
   */
  private static HeaderMonitor snapshotMonitor() {
    byte[] poolId = Blake2b.hash224(ISSUER);
    PoolDistribution distr =
        new PoolDistribution(
            List.of(new PoolDistribution.PoolStake(poolId, filled(32, 0x01), 1, 100, 1_000_000)),
            1_000_000);
    PraosNonces nonces =
        new PraosNonces(
            new Nonce(filled(32, 0x0E)),
            Nonce.NEUTRAL,
            Nonce.NEUTRAL,
            Nonce.NEUTRAL,
            Nonce.NEUTRAL);
    return new HeaderMonitor(
        nonces,
        0,
        EpochSchedule.forNetwork("preview"),
        distr,
        Map.of(),
        Ratio.of(1, 20),
        HeaderMonitor.randomnessStabilisationWindow(432),
        129_600,
        62);
  }

  private static void storeABlockPastTheSnapshot(ChainDb db) {
    db.addBlock(
        new ChainDb.Block(
            SNAPSHOT_BLOCK_NO + 1,
            SNAPSHOT_SLOT + 50,
            filled(32, 0x51),
            SNAPSHOT_HASH,
            new byte[] {1},
            new byte[] {2}));
  }

  /**
   * (−) A cold snapshot boot arms the rule: an issuer absent from the snapshot's complete map gets
   * upstream's baseline 0, so its first counter 2 is a CONS-5 violation (ouroboros-consensus
   * 0ce94ef21 Protocol/Praos.hs:648-671). Before the fix the snapshot arm never armed the monitor.
   */
  @Test
  void aColdSnapshotBootArmsTheMonitorsBaseline(@TempDir Path dir) {
    try (ChainDb db = snapshotBootChain(dir)) {
      HeaderMonitor m = snapshotMonitor();
      assertSame(m, StorageStage.armHeaderMonitorOcertBaseline(m, db, SNAPSHOT));
      assertTrue(m.ocertBaselineComplete(), "the monitor will see every header since the snapshot");
      m.check(header(SNAPSHOT_SLOT + 10, 2));
      assertEquals(1, m.ocertViolationCount(), "first counter 2 against baseline 0");
    }
  }

  /**
   * (+) The warm {@code --target} restart: the store holds blocks past the snapshot that the
   * re-seeded monitor never saw, so the issuer's honest first counter 2 is recorded, not judged —
   * no false CONS-5 divergence. CONS-5 then applies from the recorded value.
   */
  @Test
  void aWarmRestartRecordsTheFirstCounterWithoutADivergence(@TempDir Path dir) {
    try (ChainDb db = snapshotBootChain(dir)) {
      storeABlockPastTheSnapshot(db);
      HeaderMonitor m = snapshotMonitor();
      assertSame(m, StorageStage.armHeaderMonitorOcertBaseline(m, db, SNAPSHOT));
      assertFalse(m.ocertBaselineComplete());
      m.check(header(SNAPSHOT_SLOT + 60, 2));
      assertEquals(0, m.ocertViolationCount(), "no false CONS-5 on the warm restart");
      m.check(header(SNAPSHOT_SLOT + 70, 4));
      assertEquals(1, m.ocertViolationCount(), "CONS-5 applies from the recorded 2");
    }
  }

  /** (+) No monitor (a network without a system start): nothing to arm, nothing thrown. */
  @Test
  void noMonitorIsLeftAlone(@TempDir Path dir) {
    try (ChainDb db = snapshotBootChain(dir)) {
      assertNull(StorageStage.armHeaderMonitorOcertBaseline(null, db, SNAPSHOT));
    }
  }
}
