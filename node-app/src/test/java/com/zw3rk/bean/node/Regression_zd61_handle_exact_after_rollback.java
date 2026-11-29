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
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.consensus.utxo.MultiForkUtxoSink;
import com.zw3rk.bean.ledger.conway.LedgerPoint;
import com.zw3rk.bean.storage.MultiForkUtxo;
import com.zw3rk.bean.storage.SettledStore;
import com.zw3rk.bean.storage.UtxoLookup;
import com.zw3rk.bean.storage.UtxoRun;
import java.util.Map;
import org.junit.jupiter.api.Test;

/**
 * ZD61: after a rollback onto an on-chain point for which no handle was retained (here a block
 * that carried no diff), {@link MultiForkUtxoSink} used to latch {@code currentHandleExact} false
 * for good: no further handles were recorded and {@code handleAt} answered nothing below the tip,
 * so every non-forward branch was STATE_UNAVAILABLE. The sink now records the (slot, hash) of every
 * applied block, so the slot-truncated handle at a recorded point is hash-exact.
 */
final class Regression_zd61_handle_exact_after_rollback {

  private static LedgerPoint p(long slot) {
    return new LedgerPoint(slot, new byte[] {(byte) slot, 1});
  }

  private static MultiForkUtxoSink sink() {
    SettledStore settled =
        new SettledStore() {
          @Override
          public UtxoLookup lookup(byte[] txId, long ix) {
            return UtxoLookup.ABSENT;
          }

          @Override
          public void put(byte[] txId, long ix, byte[] value, long slot) {}

          @Override
          public void delete(byte[] txId, long ix, long slot) {}

          @Override
          public UtxoRun flush(long slot) {
            return null;
          }

          @Override
          public long highestFlushedSlot() {
            return Long.MIN_VALUE;
          }
        };
    return new MultiForkUtxoSink(new MultiForkUtxo(settled, "main"), "main", null, p(10), 8, 8);
  }

  /** (+) rollback onto a recorded diff-less block stays exact and records onward. */
  @Test
  void rollbackOntoRecordedPointWithoutHandleStaysExactAndRecordsOnward() {
    MultiForkUtxoSink s = sink();
    s.applyForwardDiff(p(20), Map.of());
    s.applyForwardDiff(p(30), null); // on-chain block with no diff: no retained handle
    s.applyForwardDiff(p(40), Map.of());
    s.applyForwardDiff(p(50), Map.of());

    s.rollbackTo(p(30));
    assertTrue(s.handleAt(p(30)).isPresent(), "the rollback target is hash-exact");
    assertTrue(s.handleAt(p(20)).isPresent(), "the ancestor stays available");
    assertEquals(p(30), s.appliedPoint().orElseThrow());

    s.applyForwardDiff(p(60), Map.of());
    s.applyForwardDiff(p(70), Map.of());
    assertTrue(s.handleAt(p(70)).isPresent(), "the new tip is available");
    assertTrue(s.handleAt(p(60)).isPresent(), "handles are recorded again after the rollback");
    assertTrue(s.handleAt(p(30)).isPresent(), "the rollback point is still available");
    assertTrue(s.handleAt(p(20)).isPresent(), "the ancestor is still available");
    assertFalse(s.handleAt(p(40)).isPresent(), "a rolled-back block is gone");
  }

  /** (-) a point that was never recorded (or a same-slot sibling) is not served as exact. */
  @Test
  void rollbackOntoUnrecordedPointIsNotExact() {
    MultiForkUtxoSink s = sink();
    s.applyForwardDiff(p(20), Map.of());
    s.applyForwardDiff(p(40), Map.of());

    LedgerPoint sibling = new LedgerPoint(20, new byte[] {99, 99});
    s.rollbackTo(sibling);
    assertFalse(s.handleAt(sibling).isPresent(), "an unrecorded sibling is never exact");
    assertFalse(s.handleAt(p(20)).isPresent(), "the displaced block is gone");

    s.applyForwardDiff(p(50), Map.of());
    assertFalse(s.handleAt(p(50)).isPresent(), "no exact claim on an inexact base");
  }

  /** (-) a rollback below the settled base is not exact either. */
  @Test
  void rollbackBelowTheBaseIsNotExact() {
    MultiForkUtxoSink s = sink();
    s.applyForwardDiff(p(20), Map.of());
    s.rollbackTo(p(5));
    assertFalse(s.handleAt(p(5)).isPresent());
  }
}
