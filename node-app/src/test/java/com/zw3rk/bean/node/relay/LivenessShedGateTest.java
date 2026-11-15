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
package com.zw3rk.bean.node.relay;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.ledger.conway.Mempool;
import com.zw3rk.bean.ledger.conway.ProtocolParams;
import com.zw3rk.bean.ledger.conway.Transaction;
import com.zw3rk.bean.ledger.conway.UtxoEntry;
import com.zw3rk.bean.network.protocols.txsubmission2.TxProvider;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;
import org.junit.jupiter.api.Test;

/**
 * The #23 <b>tx-diffusion shed hook</b> on the serve path: while the follow loop is shedding
 * best-effort load (a self-inflicted consensus stall — tip frozen while busy), {@link
 * MempoolTxProvider#entriesFrom} must announce NOTHING to its peer, and it must RESUME the instant
 * the shed releases — the pause is reversible and never mutates the mempool. This is the SHED side
 * of the watchdog wired in {@code MultiPeerFollower.livenessTick}; the {@code TxSubmission2Client}
 * treats an empty result exactly like an empty mempool, so a shed simply holds the reply open.
 */
final class LivenessShedGateTest {

  @Test
  void shedPausesAnnouncing_andResumesWhenReleased() {
    // Two distinct full-validation txs; the mempool's UTxO backs both, tx1 is admitted up front.
    Mempool.Tx tx1 = Mempool.Tx.decode(standaloneTx(filled(32, 0x0A), 5_000));
    Mempool.Tx tx2 = Mempool.Tx.decode(standaloneTx(filled(32, 0x0B), 5_000));
    Mempool mempool = fullValidationMempoolFor(tx1, tx2);
    assertTrue(mempool.add(tx1), "tx1 admitted up front");

    // The shed switch the follow loop toggles (here an AtomicBoolean plays the
    // LivenessShedController
    // role: the provider only reads it as a BooleanSupplier).
    AtomicBoolean shedding = new AtomicBoolean(false);
    MempoolTxProvider provider = new MempoolTxProvider(mempool, shedding::get);

    // Flowing: tx1 is announced normally.
    List<TxProvider.Entry> flowing = provider.entriesFrom(0, 10);
    assertEquals(1, flowing.size(), "diffusion flowing ⇒ the mempool tx is announced");
    assertArrayEquals(tx1.transaction().txId(), flowing.get(0).txId());

    // SHED engaged: a tx submitted DURING the shed is NOT announced — outbound serving is paused.
    shedding.set(true);
    assertTrue(
        mempool.add(tx2), "tx2 admitted while shedding (the mempool is untouched by the shed)");
    assertTrue(
        provider.entriesFrom(0, 10).isEmpty(),
        "while shedding, the provider announces NOTHING (tx-diffusion paused)");
    assertEquals(2, mempool.size(), "the shed never mutates the mempool");

    // SHED released: diffusion resumes — tx2 (withheld during the shed) is now announced.
    shedding.set(false);
    List<TxProvider.Entry> resumed = provider.entriesFrom(0, 10);
    assertEquals(1, resumed.size(), "released ⇒ diffusion resumes; the withheld tx is announced");
    assertArrayEquals(tx2.transaction().txId(), resumed.get(0).txId());
  }

  @Test
  void noShedByDefault_diffusionFlows() {
    Mempool.Tx tx = Mempool.Tx.decode(standaloneTx(filled(32, 0x0B), 5_000));
    Mempool mempool = fullValidationMempoolFor(tx);
    assertTrue(mempool.add(tx), "fixture tx admitted");
    // The default constructor wires no shed ⇒ byte-identical to the pre-#23 provider.
    MempoolTxProvider provider = new MempoolTxProvider(mempool);
    assertEquals(1, provider.entriesFrom(0, 10).size(), "no shed wired ⇒ diffusion always flows");
  }

  private static Mempool fullValidationMempoolFor(Mempool.Tx... txs) {
    Map<Transaction.Input, UtxoEntry> tip = new HashMap<>();
    for (Mempool.Tx tx : txs) {
      for (Transaction.Input input : tx.transaction().inputs()) {
        tip.put(input, UtxoEntry.ofCoin(5_000));
      }
    }
    return new Mempool(tip, new ProtocolParams(0, 0), -1, 1 << 20);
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

  private static byte[] filled(int n, int b) {
    byte[] a = new byte[n];
    Arrays.fill(a, (byte) b);
    return a;
  }
}
