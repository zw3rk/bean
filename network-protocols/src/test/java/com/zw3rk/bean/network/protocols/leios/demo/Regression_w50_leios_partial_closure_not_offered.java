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

import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * W50 (consensus#2513): a {@code BlockTxsOffer} must only go out once the store holds the EB's
 * FULL closure. Production depositors already deposit only complete, hash-verified closures
 * ({@code LeiosEbFollower.pullClosure} deposits solely at {@code missing == 0}), but {@code
 * LeiosRelayStore.putTxs} itself offered whatever list it was handed. The store now suppresses
 * the closure offer at every emission point (deposit, subscribe seed, W41 announce/offer, W36
 * delivery) whenever the held EB body's reference count is not exactly met. A following votes
 * batch is the deterministic sentinel: anything offered before it arrives first.
 */
final class Regression_w50_leios_partial_closure_not_offered {

  private static byte[] h(int seed) {
    byte[] b = new byte[32];
    for (int i = 0; i < 32; i++) {
      b[i] = (byte) (seed + i);
    }
    return b;
  }

  private static DemoLeiosFetch.Block ebWithRefs(int n) {
    java.util.List<DemoLeiosFetch.TxRef> refs = new java.util.ArrayList<>();
    for (int i = 0; i < n; i++) {
      refs.add(new DemoLeiosFetch.TxRef(h(i + 1), 3));
    }
    return new DemoLeiosFetch.Block(refs);
  }

  private static java.util.List<byte[]> txs(int n) {
    java.util.List<byte[]> out = new java.util.ArrayList<>();
    for (int i = 0; i < n; i++) {
      out.add(new byte[] {1, 2, 3});
    }
    return out;
  }

  private static void votesSentinel(LeiosRelayStore store, DemoPoint point) {
    store.putVotes(List.of(new DemoLeiosNotify.Vote(point.ebHash(), 0, new byte[48])));
  }

  @Test
  @Timeout(30)
  void aShortDepositAgainstAHeldEbIsNotOfferedUntilCompleted() throws Exception {
    LeiosRelayStore store = new LeiosRelayStore();
    DemoLeiosNotifyServer.Source sub = store.notificationSource();
    DemoLeiosFetch.Block eb = ebWithRefs(2);
    DemoPoint point = new DemoPoint(9, eb.computeEbHash());
    store.putEb(point, eb);
    store.putTxs(point, txs(1)); // partial: 1 of 2 references
    votesSentinel(store, point);

    assertEquals(DemoLeiosNotify.BlockOffer.class, sub.next().getClass(), "the body offer stands");
    assertEquals(
        DemoLeiosNotify.Votes.class,
        sub.next().getClass(),
        "no BlockTxsOffer for a partial closure may precede the sentinel");

    store.putTxs(point, txs(2)); // completed
    assertEquals(
        DemoLeiosNotify.BlockTxsOffer.class, sub.next().getClass(), "the full closure is offered");
  }

  @Test
  @Timeout(30)
  void aLateSubscriberIsNotSeededWithAPartialClosureOffer() throws Exception {
    LeiosRelayStore store = new LeiosRelayStore();
    DemoLeiosFetch.Block eb = ebWithRefs(2);
    DemoPoint point = new DemoPoint(9, eb.computeEbHash());
    store.putEb(point, eb);
    store.putTxs(point, txs(1)); // partial

    DemoLeiosNotifyServer.Source sub = store.notificationSource();
    votesSentinel(store, point);
    assertEquals(DemoLeiosNotify.BlockOffer.class, sub.next().getClass());
    assertEquals(
        DemoLeiosNotify.Votes.class, sub.next().getClass(), "the seed carries no partial offer");
  }

  @Test
  @Timeout(30)
  void aClosureDepositedBeforeItsEbBodyIsSuppressedOnceTheBodyShowsItShort() throws Exception {
    LeiosRelayStore store = new LeiosRelayStore();
    DemoLeiosNotifyServer.Source sub = store.notificationSource();
    DemoLeiosFetch.Block eb = ebWithRefs(2);
    DemoPoint point = new DemoPoint(9, eb.computeEbHash());
    store.putTxs(point, txs(1)); // no body held yet: unverifiable at deposit
    store.putEb(point, eb); // now the shortfall is known
    votesSentinel(store, point);

    assertEquals(DemoLeiosNotify.BlockOffer.class, sub.next().getClass());
    assertEquals(
        DemoLeiosNotify.Votes.class,
        sub.next().getClass(),
        "the pre-body offer node is suppressed at delivery");
  }
}
