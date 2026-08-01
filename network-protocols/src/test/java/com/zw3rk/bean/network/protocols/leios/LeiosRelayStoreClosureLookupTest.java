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

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.network.protocols.leios.demo.DemoLeiosFetch;
import com.zw3rk.bean.network.protocols.leios.demo.DemoPoint;
import com.zw3rk.bean.network.protocols.leios.demo.LeiosRelayStore;
import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * B3.4b (lode/plan/leios-block-adoption-milestone.md) — {@link LeiosRelayStore#txsFor} exposes a
 * demo-wire node's fetched EB tx bodies keyed by the EB's <b>(announce slot, EB hash)</b>, so an
 * {@code EbFoldingBlockSink} folds exactly the closure the CertRB certified. This is the demo-wire
 * counterpart to the CIP-wire capture ({@code LeiosProducerService.ebTxsFor}).
 *
 * <p><b>P1</b> ({@code lode/plan/leios-fork-recovery.md}): the lookup used to be keyed by the
 * announce slot alone and returned the FIRST EB stored at that slot. Two EBs can share an announce
 * slot, so a CertRB could have the wrong EB's transactions validated and folded — divergent state,
 * or a phase-1 false-reject that PARKs a good CertRB.
 */
final class LeiosRelayStoreClosureLookupTest {

  private static byte[] h(int seed) {
    byte[] b = new byte[32];
    for (int i = 0; i < 32; i++) {
      b[i] = (byte) (seed + i);
    }
    return b;
  }

  /** An EB whose ordered references are exactly {@code bodies} (the wire invariant). */
  private static DemoLeiosFetch.Block ebOver(List<byte[]> bodies) {
    return new DemoLeiosFetch.Block(
        bodies.stream()
            .map(
                b ->
                    new DemoLeiosFetch.TxRef(
                        com.zw3rk.bean.crypto.Blake2b.hash256(b), b.length))
            .toList());
  }

  @Test
  void servesTheFetchedEbBodiesForItsOwnPoint() {
    List<byte[]> txBodies = List.of(new byte[] {1, 2, 3}, new byte[] {4, 5});
    DemoLeiosFetch.Block eb = ebOver(txBodies);
    DemoPoint point = new DemoPoint(4242, eb.computeEbHash());

    LeiosRelayStore store = new LeiosRelayStore();
    store.putEb(point, eb); // followed EB body
    store.putTxs(point, txBodies); // its fetched tx bodies

    List<byte[]> got = store.txsFor(4242, point.ebHash()).orElseThrow();
    assertEquals(2, got.size(), "both fetched tx bodies retrievable by the EB's (slot, hash)");
    assertArrayEquals(txBodies.get(0), got.get(0));
    assertArrayEquals(txBodies.get(1), got.get(1));
  }

  @Test
  void isEmptyWhenNothingToFold() {
    LeiosRelayStore store = new LeiosRelayStore();
    assertTrue(store.txsFor(9999, h(3)).isEmpty(), "unknown EB ⇒ empty (RB-only apply)");

    // An EB present but with no tx bodies fetched yet ⇒ still nothing to fold.
    DemoLeiosFetch.Block eb = new DemoLeiosFetch.Block(List.of(new DemoLeiosFetch.TxRef(h(1), 1)));
    DemoPoint point = new DemoPoint(50, eb.computeEbHash());
    store.putEb(point, eb);
    assertTrue(store.txsFor(50, point.ebHash()).isEmpty(), "EB body present, no txs ⇒ empty");
    assertTrue(store.txsFor(50, null).isEmpty(), "a null EB hash never resolves");
  }

  @Test
  void twoEbsAtOneSlotEachServeTheirOwnClosure() {
    List<byte[]> first = List.of(new byte[] {0x0A});
    List<byte[]> second = List.of(new byte[] {0x0B}, new byte[] {0x0C});
    DemoLeiosFetch.Block ebFirst = ebOver(first);
    DemoLeiosFetch.Block ebSecond = ebOver(second);
    DemoPoint pFirst = new DemoPoint(700, ebFirst.computeEbHash());
    DemoPoint pSecond = new DemoPoint(700, ebSecond.computeEbHash());

    LeiosRelayStore store = new LeiosRelayStore();
    store.putEb(pFirst, ebFirst);
    store.putTxs(pFirst, first);
    store.putEb(pSecond, ebSecond);
    store.putTxs(pSecond, second);

    assertArrayEquals(first.get(0), store.txsFor(700, pFirst.ebHash()).orElseThrow().get(0));
    assertEquals(2, store.txsFor(700, pSecond.ebHash()).orElseThrow().size());
    assertTrue(
        store.txsFor(700, h(9)).isEmpty(),
        "a third EB hash at that slot resolves to NEITHER stored closure");
  }

  @Test
  void refusesAClosureThatDoesNotMatchTheEbsOrderedReferences() {
    // NEGATIVE: the fold must never receive a closure that is not the EB's ordered references.
    // (The fetch path hash-verifies on deposit; this is the fold-boundary defence in depth.)
    List<byte[]> declared = List.of(new byte[] {1}, new byte[] {2});
    DemoLeiosFetch.Block eb = ebOver(declared);
    DemoPoint point = new DemoPoint(31, eb.computeEbHash());

    LeiosRelayStore wrongOrder = new LeiosRelayStore();
    wrongOrder.putEb(point, eb);
    wrongOrder.putTxs(point, List.of(declared.get(1), declared.get(0)));
    assertTrue(wrongOrder.txsFor(31, point.ebHash()).isEmpty(), "reordered closure is refused");

    LeiosRelayStore short_ = new LeiosRelayStore();
    short_.putEb(point, eb);
    short_.putTxs(point, List.of(declared.get(0)));
    assertTrue(short_.txsFor(31, point.ebHash()).isEmpty(), "truncated closure is refused");

    LeiosRelayStore good = new LeiosRelayStore();
    good.putEb(point, eb);
    good.putTxs(point, declared);
    assertEquals(2, good.txsFor(31, point.ebHash()).orElseThrow().size(), "the real closure serves");
  }
}
