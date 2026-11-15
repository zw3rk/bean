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
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * LF4 (w41 step 8): under the rc-2026w41 wire the producer forges each EB within the reference
 * capacity of {@code maxEndorserBlockReferencesSize} ({@code S_EB}) in force at the slot.
 *
 * <p>The rule, ouroboros-consensus {@code 5cc95f4c} (rc-2026w41): the mempool hands the forge the
 * longest prefix whose references, {@code encodeLeiosEbItemSize} = {@code 34 + cborIntBytesSize
 * size} each, fit {@code leiosReferencesCapacity maxEndorserBlockReferencesSize = param - 5}
 * ({@code leiosEndorserBlockCapacity} and {@code txEbMeasureDijkstra}, {@code
 * ouroboros-consensus-cardano/src/shelley/Ouroboros/Consensus/Shelley/Ledger/Mempool.hs:835-871};
 * {@code ouroboros-consensus/src/ouroboros-consensus/Ouroboros/Consensus/Leios/Types.hs:222-267};
 * {@code Mempool/Impl/Common.hs:684-689}), and the header announces {@code encodeLeiosEbSize} of
 * that EB ({@code Shelley/Ledger/Forge.hs:176-187}). A w41 peer refuses a header whose announced
 * size is above the parameter ({@code LeiosEbTooBig}). The cardano-ledger trees the remediation
 * pins carry no forge rule. Under W36 (the default) the forge reads no reference bound: that stays.
 */
final class LeiosProducerServiceW41EbCapTest {

  private static final long SLOT = 4_242L;

  private static byte[] filled(int n, int b) {
    byte[] a = new byte[n];
    Arrays.fill(a, (byte) b);
    return a;
  }

  /** A minimal standalone Conway tx spending {@code inputId#0} (as the W41 announce test). */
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

  /** {@code encodeLeiosEbItemSize} of one closure entry: 34 and the length's minimal CBOR head. */
  private static long item(byte[] standalone) {
    long len = LeiosProducerNotifier.closureReference(standalone).txSize();
    return 34 + (len < 24 ? 1 : len < 0x100 ? 2 : len < 0x10000 ? 3 : 5);
  }

  /** The producer, with {@code S_EB} = {@code sizeEb} and a closure budget that binds nothing. */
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

  /** The header field 11 announcement {@code [announced_eb, announced_eb_size]}: its size. */
  private static long announcedSize(byte[] announcement) {
    CborReader r = new CborReader(MemorySegment.ofArray(announcement));
    assertEquals(2, r.readArrayHeader());
    r.readByteString();
    return r.readUInt();
  }

  /** The three closure entries cost the same: the size every expectation below is built from. */
  private static long oneItem() {
    long first = item(standaloneTx(INPUTS.get(0), 5000));
    for (byte[] in : INPUTS) {
      assertEquals(first, item(standaloneTx(in, 5000)));
    }
    return first;
  }

  @Test
  @DisplayName("(-) W41: the forged EB holds only what the reference capacity of S_EB admits")
  void w41ForgeStaysWithinTheReferenceCapacity() {
    long item = oneItem();
    long sizeEb = 5 + 2 * item; // room for two references, not three
    Mempool mempool = mempool();
    LeiosProducerService svc = producer(mempool, sizeEb);
    svc.setDemoWireGeneration(WireGeneration.W41);
    long announced = announcedSize(svc.announceOverflow(SLOT, mempool.snapshot()).orElseThrow());
    assertEquals(1 + 2 * item, announced, "two references: cborIntBytesSize 2 + two items");
    assertTrue(announced <= sizeEb, "the announced size is within S_EB");
  }

  @Test
  @DisplayName("(+) W41: S_EB that admits all three references forges all three")
  void w41ForgeTakesEverythingThatFits() {
    long item = oneItem();
    Mempool mempool = mempool();
    LeiosProducerService svc = producer(mempool, 5 + 3 * item);
    svc.setDemoWireGeneration(WireGeneration.W41);
    assertEquals(
        1 + 3 * item, announcedSize(svc.announceOverflow(SLOT, mempool.snapshot()).orElseThrow()));
  }

  @Test
  @DisplayName("(=) W36 (the default): the forge reads no reference bound, as before")
  void w36ForgeReadsNoReferenceBound() {
    long item = oneItem();
    Mempool mempool = mempool();
    LeiosProducerService svc = producer(mempool, 5 + 2 * item);
    assertEquals(
        1 + 3 * item, announcedSize(svc.announceOverflow(SLOT, mempool.snapshot()).orElseThrow()));
  }
}
