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
package com.zw3rk.bean.network.protocols.leios.demo;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.crypto.Blake2b;
import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * P26: putTxs charged a closure onto the point's old retention slot, so the same call could evict
 * that very point, and still offered it. Bean-internal relay-store accounting; no Haskell
 * counterpart (cardano-ledger a8202cd7f3 and conway-1.22.1.0 have no LeiosNotify relay store).
 */
final class LeiosRelayStorePutTxsEvictionTest {

  private static final long BUDGET = 64 * 1024;

  private static DemoLeiosFetch.Block ebOf(byte[] tx) {
    return new DemoLeiosFetch.Block(
        List.of(new DemoLeiosFetch.TxRef(Blake2b.hash256(tx), tx.length)));
  }

  private static byte[] tx(int size, int tag) {
    byte[] t = new byte[size];
    t[0] = (byte) tag;
    return t;
  }

  /** Red before the fix: a BlockTxsOffer was appended for a point the same call evicted. */
  @Test
  void aClosureEvictedByItsOwnDepositIsNotOffered() throws Exception {
    LeiosRelayStore store = new LeiosRelayStore(System::currentTimeMillis, BUDGET);
    byte[] bigA = tx(100 * 1024, 1);
    byte[] txB = tx(1024, 2);
    DemoLeiosFetch.Block ebA = ebOf(bigA);
    DemoLeiosFetch.Block ebB = ebOf(txB);
    DemoPoint a = new DemoPoint(1, ebA.computeEbHash());
    DemoPoint b = new DemoPoint(2, ebB.computeEbHash());
    DemoLeiosNotifyServer.Source sub = store.notificationSource();
    store.putEb(a, ebA);
    store.putEb(b, ebB);
    sub.next(); // BlockOffer(a)
    sub.next(); // BlockOffer(b)

    store.putTxs(a, List.of(bigA)); // pushes the oldest point (a) over the budget: a is evicted
    assertFalse(store.hasTxs(a));

    DemoLeiosFetch.Block ebC = ebOf(tx(8, 3));
    DemoPoint c = new DemoPoint(3, ebC.computeEbHash());
    store.putEb(c, ebC); // sentinel: the next notification the subscriber sees
    DemoLeiosNotify first = sub.next();
    assertEquals(new DemoLeiosNotify.BlockOffer(c, ebC.totalTxBytes()), first);
  }

  /** The valid neighbour: a retained closure is still offered. */
  @Test
  void aRetainedClosureIsStillOffered() throws Exception {
    LeiosRelayStore store = new LeiosRelayStore(System::currentTimeMillis, BUDGET);
    byte[] t = tx(1024, 4);
    DemoLeiosFetch.Block eb = ebOf(t);
    DemoPoint p = new DemoPoint(5, eb.computeEbHash());
    DemoLeiosNotifyServer.Source sub = store.notificationSource();
    store.putEb(p, eb);
    sub.next(); // BlockOffer(p)
    store.putTxs(p, List.of(t));
    assertTrue(store.hasTxs(p));
    assertEquals(new DemoLeiosNotify.BlockTxsOffer(p), sub.next());
  }
}
