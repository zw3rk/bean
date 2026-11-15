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
package com.zw3rk.bean.ledger.conway.regression;

import static com.zw3rk.bean.ledger.conway.regression.Ndc4DelegFixture.KEY_DEPOSIT;
import static com.zw3rk.bean.ledger.conway.regression.Ndc4DelegFixture.held;
import static com.zw3rk.bean.ledger.conway.regression.Ndc4DelegFixture.input;
import static com.zw3rk.bean.ledger.conway.regression.Ndc4DelegFixture.regStake;
import static com.zw3rk.bean.ledger.conway.regression.Ndc4DelegFixture.tx;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.ledger.conway.Cert;
import com.zw3rk.bean.ledger.conway.Credential;
import com.zw3rk.bean.ledger.conway.Mempool;
import com.zw3rk.bean.ledger.conway.MempoolTxs;
import java.util.List;
import java.util.OptionalLong;
import org.junit.jupiter.api.Test;

/**
 * MEM26-1: an incremental {@link Mempool#revalidate()} evicts a held transaction whose age passed
 * the TTL backstop at the new slot — removing it from the held set and rebuilding the working view
 * — instead of leaving it held.
 */
final class Regression_sec19_mem26_1_incremental_revalidate_evicts {

  private static Cert regOtherStake() {
    // A test-ring key (HC29): the registration carries its credential's real witness.
    return new Cert.RegStaking(
        Credential.keyHash(MempoolTxs.keyHash(0x90)), OptionalLong.of(KEY_DEPOSIT));
  }

  @Test
  void incrementalRevalidateEvictsAnAgedOutHeldTransaction() {
    Ndc4DelegFixture.Tip tip = new Ndc4DelegFixture.Tip();
    Mempool mempool = tip.mempool(10, input(1), input(2));
    mempool.setMaxAgeSlots(100);
    assertTrue(mempool.add(held(tx(71, input(1), List.of(regStake())))));
    assertTrue(mempool.add(held(tx(72, input(2), List.of(regOtherStake())))));
    assertEquals(2, mempool.snapshot().size());

    mempool.setCurrentSlot(1_000);
    mempool.revalidate();

    assertEquals(
        0, mempool.snapshot().size(), "the incremental pass evicts what aged out at the new slot");
  }

  @Test
  void incrementalRevalidateKeepsWhatIsStillFresh() {
    Ndc4DelegFixture.Tip tip = new Ndc4DelegFixture.Tip();
    Mempool mempool = tip.mempool(10, input(3));
    mempool.setMaxAgeSlots(100);
    assertTrue(mempool.add(held(tx(73, input(3), List.of(regStake())))));

    mempool.setCurrentSlot(50);
    mempool.revalidate();

    assertEquals(1, mempool.snapshot().size(), "a fresh held transaction survives the pass");
  }

  @Test
  void anEvictedInputIsSpendableAgain() {
    Ndc4DelegFixture.Tip tip = new Ndc4DelegFixture.Tip();
    Mempool mempool = tip.mempool(10, input(4));
    mempool.setMaxAgeSlots(100);
    assertTrue(mempool.add(held(tx(74, input(4), List.of(regStake())))));

    mempool.setCurrentSlot(1_000);
    mempool.revalidate();
    assertEquals(0, mempool.snapshot().size());

    assertTrue(
        mempool.add(held(tx(75, input(4), List.of(regStake())))),
        "the evicted transaction left no spend behind: its input admits again");
  }
}
