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
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * Wave 3 J5 mempool rows. AD85: the direct {@code add(Tx)} funnel honours the armed tx-count cap.
 * AD86: it stores the canonical envelope of the tip's era. AD87: a rollback re-admit keeps the
 * original first-admission stamp, so the TTL/age backstop is not evaded by a drain cycle.
 */
final class Regression_w3j5_mempool_add_and_readmit {

  private static final long WINDOW = 100;

  private static Mempool.Tx tx(int b) {
    Transaction.Input in = Phase2AdmitFixture.input(b, 0);
    return Mempool.Tx.decode(Phase2AdmitFixture.transferTx(in, 2_000_000L));
  }

  /** AD85 (+): below the cap add() admits; (-) at the cap it rejects. */
  @Test
  void ad85_addHonoursTheCountCap() {
    Mempool mempool = Mempool.witnessesValid(1 << 26);
    mempool.setMaxTxCount(1);
    assertTrue(mempool.add(tx(0x71)), "below the cap");
    assertFalse(mempool.add(tx(0x72)), "AD85: at the armed count cap");
    assertEquals(1, mempool.size());
    mempool.setMaxTxCount(0); // default: unbounded
    assertTrue(mempool.add(tx(0x72)));
    assertEquals(2, mempool.size());
  }

  /** AD86 (+): on a Conway tip add() keeps the 4-element envelope; (-) on a Dijkstra tip: 3. */
  @Test
  void ad86_addStoresTheCanonicalEnvelope() {
    Mempool conway = Mempool.witnessesValid(1 << 26);
    assertTrue(conway.add(tx(0x73)));
    assertEquals(0x84, conway.snapshot().get(0).standaloneCbor().orElseThrow()[0] & 0xff);

    Mempool dijkstra = Mempool.witnessesValid(1 << 26);
    dijkstra.setDijkstraTip(() -> true);
    assertTrue(dijkstra.add(tx(0x73)));
    assertEquals(
        0x83,
        dijkstra.snapshot().get(0).standaloneCbor().orElseThrow()[0] & 0xff,
        "AD86: a Dijkstra tip holds and serves the 3-element envelope");
  }

  private static Mempool drainedAtSlot50() {
    Mempool mempool = Mempool.witnessesValid(1 << 26);
    mempool.setMaxAgeSlots(WINDOW);
    mempool.setCurrentSlot(0);
    assertInstanceOf(
        Mempool.Accepted.class,
        mempool.admit(Phase2AdmitFixture.transferTx(Phase2AdmitFixture.input(0x74, 0), 2_000_000L)));
    List<byte[]> ids = mempool.snapshot().stream().map(t -> t.transaction().txId()).toList();
    mempool.remove(ids, 50);
    mempool.setCurrentSlot(50);
    assertEquals(0, mempool.size());
    return mempool;
  }

  /** AD87 (+): within the window of its first admission the drained tx returns, stamp kept. */
  @Test
  void ad87_readmitKeepsTheOriginalStamp() {
    Mempool mempool = drainedAtSlot50();
    mempool.setCurrentSlot(90);
    assertEquals(1, mempool.reAdmitDrainedAbove(10));
    mempool.setCurrentSlot(150); // 150 - 0 > 100; a fresh stamp at 90 would keep it (60 <= 100)
    mempool.revalidate();
    assertEquals(0, mempool.size(), "AD87: ages out from the FIRST admission, not the re-admit");
  }

  /** AD87 (-): a drained tx already past the age window is not brought back. */
  @Test
  void ad87_overAgeDrainedTxIsNotReadmitted() {
    Mempool mempool = drainedAtSlot50();
    mempool.setCurrentSlot(150);
    assertEquals(0, mempool.reAdmitDrainedAbove(10));
    assertEquals(0, mempool.size());
  }
}
