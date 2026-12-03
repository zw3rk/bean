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
import static org.junit.jupiter.api.Assertions.assertInstanceOf;

import com.zw3rk.bean.network.protocols.leios.demo.DemoLeiosFetch;
import com.zw3rk.bean.network.protocols.leios.demo.DemoLeiosNotify;
import com.zw3rk.bean.network.protocols.leios.demo.DemoPoint;
import com.zw3rk.bean.network.protocols.leios.demo.LeiosRelayStore;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/** A content-valid fabricated body cannot suppress the genuine EB at the same slot. */
final class LeiosUnauthenticatedBodyEquivocationTest {
  @Test
  @Timeout(10)
  void fabricatedBodyDoesNotPoisonGenuineBodyStorageOrServing() throws Exception {
    LeiosRelayStore store = new LeiosRelayStore();
    var subscriber = store.notificationSource();
    byte[] fakeTx = new byte[32];
    byte[] realTx = new byte[32];
    realTx[0] = 1;
    var fabricated = new DemoLeiosFetch.Block(List.of(new DemoLeiosFetch.TxRef(fakeTx, 10)));
    var genuine = new DemoLeiosFetch.Block(List.of(new DemoLeiosFetch.TxRef(realTx, 20)));
    DemoPoint fakePoint = new DemoPoint(123, fabricated.computeEbHash());
    DemoPoint realPoint = new DemoPoint(123, genuine.computeEbHash());

    store.putEb(fakePoint, fabricated);
    store.putEb(realPoint, genuine);
    store.putEb(realPoint, genuine); // duplicate remains idempotent

    assertEquals(fabricated, store.block(fakePoint).orElseThrow());
    assertEquals(genuine, store.block(realPoint).orElseThrow());
    assertEquals(0, store.equivocationRefusals());
    store.putVotes(List.of(new DemoLeiosNotify.Vote(realPoint.ebHash(), 0, new byte[48])));
    assertEquals(fakePoint,
        assertInstanceOf(DemoLeiosNotify.BlockOffer.class, subscriber.next()).point());
    assertEquals(realPoint,
        assertInstanceOf(DemoLeiosNotify.BlockOffer.class, subscriber.next()).point());
    assertInstanceOf(DemoLeiosNotify.Votes.class, subscriber.next());
  }
}
