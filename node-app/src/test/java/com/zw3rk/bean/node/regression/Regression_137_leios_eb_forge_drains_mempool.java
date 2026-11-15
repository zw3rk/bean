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
package com.zw3rk.bean.node.regression;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.ledger.conway.Mempool;
import com.zw3rk.bean.ledger.conway.ProtocolParams;
import com.zw3rk.bean.ledger.conway.Transaction;
import com.zw3rk.bean.ledger.conway.UtxoEntry;
import com.zw3rk.bean.network.protocols.leios.LeiosProducerStore;
import com.zw3rk.bean.node.leios.LeiosProducerNotifier;
import java.util.Arrays;
import java.util.HashMap;
import java.util.Map;
import org.junit.jupiter.api.Test;

/**
 * Regression for #137 + H-10: the Leios EB forge must prevent a packed transaction from entering a
 * second live EB, without removing it before the announcing block commits. The original regression
 * asserted immediate removal and therefore encoded H-10's pre-commit loss bug. A bounded
 * reservation now supplies the same duplicate-prevention invariant non-destructively.
 *
 * <p>The next tick still yields no duplicate EB, while rollback/abort can release the reservation
 * because the transaction remains present.
 */
final class Regression_137_leios_eb_forge_drains_mempool {

  @Test
  void aSecondForgeTickAfterReservationYieldsNoDuplicateEb() {
    byte[] in0 = filled(32, 0x0A);
    byte[] in1 = filled(32, 0x0B);
    Mempool mempool = mempoolWith(in0, in1);
    LeiosProducerStore store = new LeiosProducerStore();
    LeiosProducerNotifier notifier = new LeiosProducerNotifier(mempool, store, 1 << 20);

    assertTrue(
        notifier.onForgeTick(100L).isPresent(), "the first tick forges an EB from the mempool");
    assertEquals(2, mempool.size(), "pre-commit construction leaves packed txs live");
    assertTrue(
        notifier.onForgeTick(200L).isEmpty(),
        "reserved txs yield no EB on the next tick (was: re-forged the same txs)");
  }

  // ---- helpers (mirror LeiosProducerNotifierTest) ----------------------------------------------

  private static byte[] filled(int n, int b) {
    byte[] a = new byte[n];
    Arrays.fill(a, (byte) b);
    return a;
  }

  private static byte[] standaloneTx(byte[] inputId, long coin) {
    byte[] body =
        new CborWriter()
            .writeMapHeader(3)
            .writeUInt(0)
            .writeArrayHeader(1)
            .writeArrayHeader(2)
            .writeBytes(inputId)
            .writeUInt(0)
            .writeUInt(1)
            .writeArrayHeader(1)
            .writeMapHeader(2)
            .writeUInt(0)
            .writeBytes(com.zw3rk.bean.testkit.TestAddresses.enterprise(0x10))
            .writeUInt(1)
            .writeUInt(coin)
            .writeUInt(2)
            .writeUInt(0)
            .toByteArray();
    byte[] wits = new CborWriter().writeMapHeader(0).toByteArray();
    return new CborWriter()
        .writeArrayHeader(4)
        .writeEncoded(body)
        .writeEncoded(wits)
        .writeBool(true)
        .writeNull()
        .toByteArray();
  }

  private static Mempool mempoolWith(byte[]... inputIds) {
    Map<Transaction.Input, UtxoEntry> tip = new HashMap<>();
    for (byte[] in : inputIds) {
      tip.put(new Transaction.Input(in, 0), UtxoEntry.ofCoin(5000));
    }
    Mempool mempool = new Mempool(tip, new ProtocolParams(0, 0), -1, 1 << 20);
    for (byte[] in : inputIds) {
      mempool.add(Mempool.Tx.decode(standaloneTx(in, 5000)));
    }
    return mempool;
  }
}
