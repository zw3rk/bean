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
package com.zw3rk.bean.diagnostics.snapshot;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.consensus.utxo.LiveUtxo;
import com.zw3rk.bean.diagnostics.checkpoint.LedgerCheckpoint;
import com.zw3rk.bean.diagnostics.checkpoint.LedgerCheckpointResume;
import com.zw3rk.bean.ledger.conway.LedgerPoint;
import com.zw3rk.bean.ledger.conway.LedgerState;
import com.zw3rk.bean.ledger.conway.LedgerStateCheckpointCodec;
import com.zw3rk.bean.ledger.conway.StakeSnapshot;
import com.zw3rk.bean.ledger.conway.Transaction;
import com.zw3rk.bean.ledger.conway.UtxoEntry;
import com.zw3rk.bean.network.protocols.Point;
import com.zw3rk.bean.storage.RawUtxoStore;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.Test;

final class SnapshotLedgerStateFactoryTrustFailClosedTest {

  @Test
  void malformedSigmaAbortsTrustResumeInsteadOfReturningSnapshotFallback() {
    TestUtxo utxo = new TestUtxo(null);
    IllegalStateException failure =
        assertThrows(
            IllegalStateException.class,
            () -> build(utxo, Optional.of(resume(new byte[] {1}))));

    assertTrue(failure.getMessage().contains("TRUST resume"));
    assertNotNull(failure.getCause());
    assertEquals(0, utxo.scans);
  }

  @Test
  void resumedOverlayScanFailureAbortsBootAndPreservesItsCause() {
    RuntimeException scanFailure = new IllegalStateException("checkpoint overlay scan failed");
    TestUtxo utxo = new TestUtxo(scanFailure);
    LedgerState state = new LedgerState();
    StakeSnapshot empty = new StakeSnapshot(Map.of(), Map.of());
    state.seedSnapshots(empty, empty, empty, 7L);

    IllegalStateException failure =
        assertThrows(
            IllegalStateException.class,
            () ->
                build(
                    utxo,
                    Optional.of(resume(LedgerStateCheckpointCodec.encode(state.snapshot())))));

    assertSame(scanFailure, failure.getCause());
    assertEquals(1, utxo.scans, "must not scan the resumed overlay again for snapshot fallback");
  }

  @Test
  void withoutTrustResumeMalformedSnapshotRetainsFailSoftBehavior() {
    assertNull(build(new TestUtxo(null), Optional.empty()));
  }

  private static com.zw3rk.bean.consensus.runtime.LedgerStateTracker build(
      LiveUtxo utxo, Optional<LedgerCheckpointResume.Validated> resume) {
    return SnapshotLedgerStateFactory.build(
        new byte[] {1}, utxo, "preview", true, Optional.empty(), resume, 20L, 45_000_000L, 432);
  }

  private static LedgerCheckpointResume.Validated resume(byte[] sigma) {
    byte[] hash = new byte[32];
    return new LedgerCheckpointResume.Validated(
        new LedgerCheckpoint(Point.at(102L, hash), sigma, new byte[] {1}),
        new LedgerPoint(102L, hash));
  }

  private static final class TestUtxo implements LiveUtxo {
    private final RuntimeException scanFailure;
    private int scans;

    private TestUtxo(RuntimeException scanFailure) {
      this.scanFailure = scanFailure;
    }

    @Override
    public Map<Transaction.Input, UtxoEntry> liveView() {
      throw unused("liveView");
    }

    @Override
    public void forEachLiveOutput(LiveOutputVisitor visitor) {
      scans++;
      if (scanFailure != null) {
        throw scanFailure;
      }
    }

    @Override
    public LedgerPoint currentPoint() {
      return null;
    }

    @Override
    public void attachBaseStore(RawUtxoStore base) {
      throw unused("attachBaseStore");
    }

    @Override
    public void persist() {
      throw unused("persist");
    }

    @Override
    public void reset(LedgerPoint base) {
      throw unused("reset");
    }

    @Override
    public byte[] byTxIn(byte[] txInSetCbor) {
      throw unused("byTxIn");
    }

    @Override
    public byte[] byAddress(byte[] addressSetCbor) {
      throw unused("byAddress");
    }

    @Override
    public void applyBlock(LedgerPoint point, byte[] rawBlock) {
      throw unused("applyBlock");
    }

    @Override
    public void rollbackTo(LedgerPoint point) {
      throw unused("rollbackTo");
    }

    private static UnsupportedOperationException unused(String what) {
      return new UnsupportedOperationException(what);
    }
  }
}
