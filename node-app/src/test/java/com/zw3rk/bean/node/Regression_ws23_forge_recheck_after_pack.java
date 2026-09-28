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
package com.zw3rk.bean.node;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.consensus.BlockPacker;
import com.zw3rk.bean.consensus.ForgeTelemetrySink;
import com.zw3rk.bean.crypto.Blake2b;
import com.zw3rk.bean.ledger.conway.Mempool;
import com.zw3rk.bean.ledger.conway.ProtocolParams;
import com.zw3rk.bean.ledger.conway.RawTx;
import com.zw3rk.bean.ledger.conway.Transaction;
import com.zw3rk.bean.ledger.conway.UtxoEntry;
import com.zw3rk.bean.network.protocols.era.Era;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.LongFunction;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

/**
 * WS23. The forge copies its snapshot, then packs. A protocol-parameter rebuild that arms during
 * that pack must not be signed: the body and the EB overflow are both dropped.
 */
final class Regression_ws23_forge_recheck_after_pack {

  private static final long SLOT = 1_000L;

  @AfterEach
  void clearProbe() {
    ProducerWiring.forgePackProbe = null;
  }

  @Test
  void aRebuildArmedInsideThePackDropsTheStaleBody() {
    byte[] raw = tx(filled(32, 0x41));
    Mempool mempool = mempoolWith(List.of(filled(32, 0x41)), raw);
    AtomicBoolean armed = new AtomicBoolean();
    AtomicReference<List<Mempool.Tx>> overflow = new AtomicReference<>();
    ProducerWiring.forgePackProbe =
        () -> {
          armed.set(true);
          mempool.setProtocolParams(new ProtocolParams(1, 0));
        };

    List<RawTx> body = supplier(mempool, overflow).apply(SLOT);

    assertTrue(armed.get(), "the pack probe did not run, so the body assert would be vacuous");
    assertTrue(
        body.isEmpty(),
        "a rebuild armed inside the pack must not return the pre-rebuild body. Packed "
            + body.size());
    assertTrue(
        overflow.get() != null && overflow.get().isEmpty(),
        "the EB overflow copied before the rebuild must be dropped");
  }

  private static LongFunction<List<RawTx>> supplier(
      Mempool mempool, AtomicReference<List<Mempool.Tx>> overflow) {
    return ProducerWiring.productionForgeBodySupplier(
        mempool,
        new AtomicBoolean(),
        () -> new BlockPacker.Limits(1 << 20, 0, 0),
        () -> Era.CONWAY.protocolMajorLow(),
        null,
        null,
        overflow,
        new AtomicReference<>(ForgeTelemetrySink.DIRECT));
  }

  private static Mempool mempoolWith(List<byte[]> chainInputs, byte[]... txs) {
    Map<Transaction.Input, UtxoEntry> tip = new HashMap<>();
    for (byte[] id : chainInputs) {
      tip.put(new Transaction.Input(id, 0), UtxoEntry.ofCoin(5_000));
    }
    Mempool mempool = new Mempool(tip, new ProtocolParams(0, 0), -1, 1 << 20);
    for (byte[] raw : txs) {
      Mempool.Result admitted = mempool.admit(raw);
      assertTrue(admitted instanceof Mempool.Accepted, "fixture: the mempool admits it: " + admitted);
    }
    assertEquals(txs.length, mempool.size(), "fixture: every candidate is held");
    return mempool;
  }

  private static final byte[] ALWAYS =
      new CborWriter().writeArrayHeader(2).writeUInt(1).writeArrayHeader(0).toByteArray();

  private static byte[] alwaysAddress() {
    byte[] tagged = new byte[ALWAYS.length + 1];
    System.arraycopy(ALWAYS, 0, tagged, 1, ALWAYS.length);
    byte[] address = new byte[29];
    address[0] = 0x70;
    System.arraycopy(Blake2b.hash224(tagged), 0, address, 1, 28);
    return address;
  }

  /** Spends a chain input. No validity bound, so the forge slot keeps it. */
  private static byte[] tx(byte[] inputId) {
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
            .writeBytes(alwaysAddress())
            .writeUInt(1)
            .writeUInt(5_000)
            .writeUInt(2)
            .writeUInt(0)
            .toByteArray();
    return new CborWriter()
        .writeArrayHeader(4)
        .writeEncoded(body)
        .writeEncoded(new CborWriter().writeMapHeader(0).toByteArray())
        .writeBool(true)
        .writeNull()
        .toByteArray();
  }

  private static byte[] filled(int n, int b) {
    byte[] a = new byte[n];
    Arrays.fill(a, (byte) b);
    return a;
  }
}
