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
package com.zw3rk.bean.node.leios;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborReader;
import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.consensus.leios.LeiosParams;
import com.zw3rk.bean.consensus.leios.PoolStake;
import com.zw3rk.bean.ledger.conway.LeiosPrototype;
import com.zw3rk.bean.ledger.conway.Mempool;
import com.zw3rk.bean.ledger.conway.ProtocolParams;
import com.zw3rk.bean.ledger.conway.Transaction;
import com.zw3rk.bean.ledger.conway.UtxoEntry;
import com.zw3rk.bean.network.protocols.leios.LeiosProducerStore;
import com.zw3rk.bean.network.protocols.leios.LeiosResourceLimits.WireGeneration;
import java.lang.foreign.MemorySegment;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * A CIP-wire producer (demo generation left at W36) with W42 armed forges inside {@code S_EB}. The
 * cap follows {@link LeiosPrototype#active()}, not {@link
 * com.zw3rk.bean.node.leios.LeiosProducerService#setDemoWireGeneration}.
 */
final class LeiosProducerServiceW42EbCapTest {

  private static final long SLOT = 4_242L;

  @BeforeEach
  void unarmed() {
    System.clearProperty(LeiosPrototype.ALLOW_INCOMPLETE_W42);
    LeiosPrototype.resetForTesting();
  }

  @AfterEach
  void disarm() {
    System.clearProperty(LeiosPrototype.ALLOW_INCOMPLETE_W42);
    LeiosPrototype.resetForTesting();
  }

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
            .writeBytes(filled(29, 0x10))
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

  private static final List<byte[]> INPUTS =
      List.of(filled(32, 0x0A), filled(32, 0x0B), filled(32, 0x0C));

  private static Mempool mempool() {
    Map<Transaction.Input, UtxoEntry> tip = new HashMap<>();
    for (byte[] in : INPUTS) {
      tip.put(new Transaction.Input(in, 0), UtxoEntry.ofCoin(5000));
    }
    Mempool mempool = new Mempool(tip, new ProtocolParams(0, 0), -1, 1 << 20);
    for (byte[] in : INPUTS) {
      mempool.add(Mempool.Tx.decode(standaloneTx(in, 5000)));
    }
    return mempool;
  }

  private static long item(byte[] standalone) {
    long len = LeiosProducerNotifier.closureReference(standalone).txSize();
    return 34 + (len < 24 ? 1 : len < 0x100 ? 2 : len < 0x10000 ? 3 : 5);
  }

  private static LeiosProducerService producer(Mempool mempool, long sizeEb) {
    byte[] pool = new byte[28];
    for (int i = 0; i < pool.length; i++) {
      pool[i] = (byte) i;
    }
    return LeiosProducerService.build(
            0,
            LeiosTestStake.DEVNET_EPOCHS,
            LeiosTestStake.keyed(List.of(new PoolStake(pool, 100))),
            LeiosTestStake.operators(List.of(pool)),
            List.of(pool),
            new LeiosParams(2, 20, 40, 90_000, sizeEb, 10_000_000, 1, 1, 3, 4),
            mempool,
            new LeiosProducerStore())
        .orElseThrow();
  }

  private static long announcedSize(byte[] announcement) {
    CborReader r = new CborReader(MemorySegment.ofArray(announcement));
    assertEquals(2, r.readArrayHeader());
    r.readByteString();
    return r.readUInt();
  }

  @Test
  void cipWireWithW42ArmedStaysInsideTheReferenceCapacity() {
    long item = item(standaloneTx(INPUTS.get(0), 5000));
    long sizeEb = 5 + 2 * item;
    Mempool txs = mempool();
    LeiosProducerService svc = producer(txs, sizeEb);
    assertEquals(WireGeneration.W36, svc.demoWireGeneration());
    System.setProperty(LeiosPrototype.ALLOW_INCOMPLETE_W42, "true");
    LeiosPrototype.arm(LeiosPrototype.W42);
    long announced = announcedSize(svc.announceOverflow(SLOT, txs.snapshot()).orElseThrow());
    assertEquals(1 + 2 * item, announced);
    assertTrue(announced <= sizeEb);
    assertEquals(WireGeneration.W36, svc.demoWireGeneration());
  }
}
