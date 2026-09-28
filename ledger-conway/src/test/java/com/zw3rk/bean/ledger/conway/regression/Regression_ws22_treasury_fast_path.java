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

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.ledger.conway.Certificates;
import com.zw3rk.bean.ledger.conway.Mempool;
import com.zw3rk.bean.ledger.conway.MultiAsset;
import com.zw3rk.bean.ledger.conway.ProtocolParams;
import com.zw3rk.bean.ledger.conway.Transaction;
import com.zw3rk.bean.ledger.conway.UtxoEntry;
import com.zw3rk.bean.ledger.conway.WitnessSet;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.OptionalLong;
import org.junit.jupiter.api.Test;

/**
 * WS20 High 2. {@code incrementalDropReason} re-judges a declared {@code current_treasury_value},
 * but {@code isAccountRelevant} did not, so {@code -Dcardano.bean.mempool.reval.noop} skipped that
 * re-check. A boundary that moved the treasury left the transaction held and forge-eligible.
 */
final class Regression_ws22_treasury_fast_path {

  private static final long COIN = 2_000_000L;
  private static final long TREASURY = 1_000L;

  @Test
  void noopDetectorStillDropsAStaleTreasuryDeclaration() {
    long[] treasury = {TREASURY};
    Map<Transaction.Input, UtxoEntry> base = new HashMap<>();
    base.put(input(0x01), UtxoEntry.ofCoin(COIN));
    Mempool mempool = new Mempool(base, new ProtocolParams(0, 0), 0, 1 << 20);
    mempool.setProtocolMajor(10);
    mempool.setTreasury(epoch -> OptionalLong.of(treasury[0]));
    // The production default stays off. This test arms the fast path the way the producer does.
    mempool.setRevalNoopDetector(true);
    mempool.setCurrentSlot(10);

    Mempool.Tx held = treasuryTx(0x11, input(0x01), TREASURY);
    assertTrue(mempool.add(held), "declared treasury matches at admission");

    treasury[0] = TREASURY + 1;
    long passes = mempool.revalidationPasses();
    byte[] foreign = filled(32, 0x99);
    mempool.pruneConfirmed(List.of(foreign), List.of(input(0x02)), 11);

    assertEquals(
        passes + 1, mempool.revalidationPasses(), "a treasury declaration must disable the fast path");
    assertFalse(mempool.hasTx(held.transaction().txId()), "the stale declaration is dropped");
    assertTrue(
        mempool.forgeSnapshot().stream()
            .noneMatch(tx -> Arrays.equals(tx.transaction().txId(), held.transaction().txId())),
        "the dropped tx is not forge-eligible");
    assertEquals(0, mempool.size());
  }

  private static Mempool.Tx treasuryTx(int id, Transaction.Input spend, long declared) {
    Transaction body =
        new Transaction(
            filled(32, id),
            List.of(spend),
            List.of(new Transaction.Output(filled(29, 0x60), Transaction.Value.ada(COIN))),
            0L,
            0L,
            0L,
            Certificates.NONE,
            Transaction.Collateral.NONE,
            List.of(),
            Transaction.ValidityInterval.ALWAYS,
            MultiAsset.EMPTY,
            List.of(),
            -1,
            declared,
            List.of(),
            List.of());
    return new Mempool.Tx(body, new WitnessSet(List.of()), 200);
  }

  private static Transaction.Input input(int b) {
    return new Transaction.Input(filled(32, b), 0);
  }

  private static byte[] filled(int n, int b) {
    byte[] a = new byte[n];
    Arrays.fill(a, (byte) b);
    return a;
  }
}
