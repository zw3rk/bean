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
package com.zw3rk.bean.network.protocols.leios;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.ByteBuffer;
import java.util.List;
import org.junit.jupiter.api.Test;

/** T144/T145 — the reuse set is bounded (drop-oldest) and dedups over binary hashes. */
final class LeiosSeenTxSetTest {

  private static byte[] h(int seed) {
    byte[] b = new byte[32];
    for (int i = 0; i < 32; i++) {
      b[i] = (byte) (seed + i);
    }
    return b;
  }

  @Test
  void evictsDropOldestPastTheCap() {
    LeiosSeenTxSet s = new LeiosSeenTxSet(3);
    assertTrue(s.markSeen(1, h(1)));
    assertTrue(s.markSeen(1, h(2)));
    assertTrue(s.markSeen(1, h(3)));
    assertEquals(3, s.size());
    assertTrue(s.markSeen(1, h(4)), "a new hash past the cap is still added");
    assertEquals(3, s.size(), "the set never grows past its cap");
    assertFalse(s.seen(h(1)), "the oldest entry is evicted first");
    assertTrue(s.seen(h(2)));
    assertTrue(s.seen(h(3)));
    assertTrue(s.seen(h(4)));
  }

  @Test
  void reMarkingDoesNotGrowOrEvict() {
    LeiosSeenTxSet s = new LeiosSeenTxSet(2);
    assertTrue(s.markSeen(1, h(1)));
    assertTrue(s.markSeen(1, h(2)));
    assertFalse(s.markSeen(1, h(1)), "already present");
    assertEquals(2, s.size(), "a re-mark evicts nothing");
    assertTrue(s.seen(h(1)));
    assertTrue(s.seen(h(2)));
  }

  @Test
  void evictedEntriesSimplyMiss() {
    LeiosSeenTxSet s = new LeiosSeenTxSet(1);
    s.markSeen(1, h(1));
    s.markSeen(1, h(2));
    assertFalse(s.seen(h(1)), "evicted: reported unseen, so it is re-validated on reappearance");
    assertTrue(s.markSeen(1, h(1)), "re-adding an evicted entry reports newly added");
  }

  @Test
  void rejectsANonPositiveCap() {
    assertThrows(IllegalArgumentException.class, () -> new LeiosSeenTxSet(0));
    assertThrows(IllegalArgumentException.class, () -> new LeiosSeenTxSet(-1));
  }

  @Test
  void binaryByteBufferProbesDedupWithoutHex() {
    LeiosSeenTxSet s = new LeiosSeenTxSet(8);
    assertTrue(s.markSeen(1, ByteBuffer.wrap(h(1))));
    // A probe over the same bytes — even with a nonzero position — hits without any hex String.
    ByteBuffer probe = ByteBuffer.allocate(40);
    probe.put((byte) 0x7F);
    probe.put(h(1));
    probe.flip();
    probe.get(); // skip the prefix: remaining == the 32 hash bytes
    assertTrue(s.seen(probe), "a ByteBuffer probe over the same bytes hits");
    assertEquals(32, probe.remaining(), "the probe position is unchanged");
    assertFalse(s.seen(ByteBuffer.wrap(h(2))), "an unseen hash misses");
    assertTrue(s.markSeen(1, ByteBuffer.wrap(h(2))));
    assertTrue(s.seen(h(2)), "ByteBuffer-marked entries are visible to byte[] probes");
    assertTrue(s.seen(ByteBuffer.wrap(h(2))), "and to ByteBuffer probes");
  }

  @Test
  void markAllSeenRespectsTheCap() {
    LeiosSeenTxSet s = new LeiosSeenTxSet(2);
    s.markAllSeen(
        1,
        new EndorserBlock(
            List.of(
                new EndorserBlock.TxRef(h(1), 10),
                new EndorserBlock.TxRef(h(2), 20),
                new EndorserBlock.TxRef(h(3), 30))));
    assertEquals(2, s.size(), "bulk marking evicts past the cap too");
    assertTrue(s.seen(h(2)));
    assertTrue(s.seen(h(3)));
  }

  // DC27: the marks are tied to the chain they were committed on.

  @Test
  void rollbackDropsOnlyMarksAboveTheRollbackSlot() {
    LeiosSeenTxSet s = new LeiosSeenTxSet();
    s.markSeen(10, h(1));
    s.markSeen(20, h(2));
    s.markSeen(30, h(3));
    s.rollbackTo(20);
    assertTrue(s.seen(h(1)), "committed below the rollback slot: still on the chain");
    assertTrue(s.seen(h(2)), "committed AT the rollback slot: still on the chain");
    assertFalse(s.seen(h(3)), "committed above the rollback slot: abandoned, applied again");
    assertEquals(2, s.size());
  }

  @Test
  void aReMarkKeepsTheEarliestCommitSoALaterRollbackDoesNotDropIt() {
    LeiosSeenTxSet s = new LeiosSeenTxSet();
    assertTrue(s.markSeen(10, h(1)));
    assertFalse(s.markSeen(30, h(1)), "a re-reference committed later is not a new mark");
    s.rollbackTo(20);
    assertTrue(s.seen(h(1)), "the commit at 10 that first applied it is still on the chain");
  }
}
