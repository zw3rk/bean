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
package com.zw3rk.bean.ledger.conway;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.Arrays;
import java.util.HashMap;
import java.util.Map;
import org.junit.jupiter.api.Test;

/** The diff-sequence ledger db: apply forward, roll back, and the depth-k bound. */
final class LedgerDbTest {

  private static Transaction.Input in(int b) {
    byte[] h = new byte[32];
    Arrays.fill(h, (byte) b);
    return new Transaction.Input(h, 0);
  }

  private static LedgerPoint point(long slot, int b) {
    byte[] h = new byte[32];
    Arrays.fill(h, (byte) b);
    return new LedgerPoint(slot, h);
  }

  /** A diff that spends {@code from} and produces {@code to} (chaining a 100-coin entry). */
  private static LedgerDiff move(Transaction.Input from, Transaction.Input to) {
    return new LedgerDiff(
        Map.of(from, UtxoEntry.ofCoin(100)), Map.of(to, UtxoEntry.ofCoin(100)));
  }

  @Test
  void appliesForwardAndRollsBack() {
    Transaction.Input a = in(0x0A);
    Transaction.Input b = in(0x0B);
    Transaction.Input c = in(0x0C);
    Map<Transaction.Input, UtxoEntry> utxo = new HashMap<>();
    utxo.put(a, UtxoEntry.ofCoin(100));
    LedgerPoint start = point(0, 0x00);
    LedgerDb db = new LedgerDb(utxo, start, 10);

    LedgerPoint p1 = point(1, 0x01);
    LedgerPoint p2 = point(2, 0x02);
    db.apply(p1, move(a, b));
    db.apply(p2, move(b, c));
    assertTrue(db.contains(c) && !db.contains(a) && !db.contains(b));
    assertEquals(p2, db.tip());

    db.rollbackTo(p1); // undo the second block
    assertTrue(db.contains(b) && !db.contains(c), "rollback restores B, removes C");
    assertEquals(p1, db.tip());

    db.rollbackTo(start); // undo the first block too
    assertTrue(db.contains(a) && !db.contains(b), "rollback to origin restores A");
    assertEquals(start, db.tip());
  }

  @Test
  void rollbackToTipIsNoOp() {
    Map<Transaction.Input, UtxoEntry> utxo = new HashMap<>();
    utxo.put(in(0x0A), UtxoEntry.ofCoin(100));
    LedgerPoint start = point(0, 0x00);
    LedgerDb db = new LedgerDb(utxo, start, 10);
    db.apply(point(1, 0x01), move(in(0x0A), in(0x0B)));
    db.rollbackTo(db.tip()); // no-op
    assertTrue(db.contains(in(0x0B)));
  }

  @Test
  void rejectsRollbackBeyondK() {
    Transaction.Input a = in(0x0A);
    Transaction.Input b = in(0x0B);
    Transaction.Input c = in(0x0C);
    Transaction.Input d = in(0x0D);
    Map<Transaction.Input, UtxoEntry> utxo = new HashMap<>();
    utxo.put(a, UtxoEntry.ofCoin(100));
    LedgerPoint start = point(0, 0x00);
    LedgerDb db = new LedgerDb(utxo, start, 2); // keep only 2 diffs

    LedgerPoint p1 = point(1, 0x01);
    db.apply(p1, move(a, b));
    db.apply(point(2, 0x02), move(b, c));
    db.apply(point(3, 0x03), move(c, d)); // start falls off; anchor advances to p1

    assertThrows(IllegalStateException.class, () -> db.rollbackTo(start), "start is beyond depth k");

    db.rollbackTo(p1); // p1 is the anchor: rolling back to it is still allowed
    assertEquals(p1, db.tip());
    assertTrue(db.contains(b), "at p1 the UTxO holds B (state after the first block)");
  }
}
