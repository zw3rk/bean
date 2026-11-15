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

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.ledger.conway.Mempool;
import com.zw3rk.bean.ledger.conway.ProtocolParams;
import com.zw3rk.bean.ledger.conway.Transaction;
import com.zw3rk.bean.ledger.conway.UtxoEntry;
import com.zw3rk.bean.network.protocols.leios.EndorserBlock;
import com.zw3rk.bean.network.protocols.leios.LeiosProducerStore;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.Test;

/**
 * LEI44-1: when an overflow candidate is skipped (here: reserved by an earlier EB), a subsequent
 * candidate spending its output must be skipped too — cascading down the overflow list — instead of
 * being packed into an EB whose closure cannot resolve its parent.
 */
final class Regression_LeiosProducerNotifier_skipped_parent_cascade {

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

  @Test
  void reservedParentCascadesSkipToDependentChild() {
    byte[] ext = filled(32, 0x0A);
    Mempool.Tx parent = Mempool.Tx.decode(standaloneTx(ext, 5000));
    Mempool.Tx child = Mempool.Tx.decode(standaloneTx(parent.transaction().txId(), 4000));

    Map<Transaction.Input, UtxoEntry> tip =
        Map.of(new Transaction.Input(ext, 0), UtxoEntry.ofCoin(5000));
    Mempool mempool = new Mempool(tip, new ProtocolParams(0, 0), -1, 1 << 20);
    LeiosProducerNotifier notifier =
        new LeiosProducerNotifier(mempool, new LeiosProducerStore(), /* maxEbTxBytes */ 1 << 20);

    // First EB packs the parent, reserving its id.
    Optional<EndorserBlock> first = notifier.forgeFrom(100L, List.of(parent));
    assertTrue(first.isPresent(), "setup: the parent alone forges an EB");
    assertEquals(1, first.get().referenceCount());

    // The overflow round sees the reserved parent first, then its dependent child.
    Optional<EndorserBlock> second = notifier.forgeFrom(101L, List.of(parent, child));
    assertTrue(
        second.isEmpty(),
        "the reserved parent is skipped and its dependent child is skipped with it");

    // Positive control: with no reservation in the way, parent and child both pack.
    LeiosProducerNotifier fresh =
        new LeiosProducerNotifier(mempool, new LeiosProducerStore(), /* maxEbTxBytes */ 1 << 20);
    Optional<EndorserBlock> control = fresh.forgeFrom(100L, List.of(parent, child));
    assertTrue(control.isPresent(), "the child itself is forgeable once its parent is packed");
    assertEquals(2, control.get().referenceCount(), "parent and child both pack when unreserved");
  }

  @Test
  void independentTxStillPacksAfterAReservedSkip() {
    byte[] extA = filled(32, 0x0A);
    byte[] extB = filled(32, 0x0B);
    Mempool.Tx parent = Mempool.Tx.decode(standaloneTx(extA, 5000));
    Mempool.Tx independent = Mempool.Tx.decode(standaloneTx(extB, 5000));

    Map<Transaction.Input, UtxoEntry> tip =
        Map.of(
            new Transaction.Input(extA, 0),
            UtxoEntry.ofCoin(5000),
            new Transaction.Input(extB, 0),
            UtxoEntry.ofCoin(5000));
    Mempool mempool = new Mempool(tip, new ProtocolParams(0, 0), -1, 1 << 20);
    LeiosProducerNotifier notifier =
        new LeiosProducerNotifier(mempool, new LeiosProducerStore(), /* maxEbTxBytes */ 1 << 20);

    assertTrue(notifier.forgeFrom(100L, List.of(parent)).isPresent());
    // The reserved parent is skipped, but the cascade must not swallow an unrelated candidate.
    Optional<EndorserBlock> second = notifier.forgeFrom(101L, List.of(parent, independent));
    assertTrue(second.isPresent(), "an independent candidate still packs after a reserved skip");
    assertEquals(1, second.get().referenceCount());
  }
}
