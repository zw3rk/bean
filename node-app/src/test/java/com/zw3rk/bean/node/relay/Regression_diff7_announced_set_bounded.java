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

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.ledger.conway.Mempool;
import com.zw3rk.bean.network.protocols.txsubmission2.TxProvider;
import java.util.Arrays;
import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * DIFF-7 / PERF-10 — {@link MempoolTxProvider}'s announced-txid dedup set must stay bounded to the
 * LIVE mempool snapshot, not grow one entry per tx ever announced. On a long-lived producer↔relay
 * duplex the mempool churns thousands of txs a day; the pre-fix set never pruned drained txids, so
 * it leaked one 64-char String per tx forever — tens of MB/day, a slow OOM on the 256&nbsp;MB fly
 * tier. This drives many admit→announce→drain rounds through the production {@code entriesFrom}
 * path and asserts the dedup set does not grow with the total number of txs ever seen.
 */
final class Regression_diff7_announced_set_bounded {

  private static final int ROUNDS = 500;

  @Test
  void announcedSetStaysBoundedAcrossManyDrainedRounds() {
    Mempool mempool = Mempool.witnessesValid(1 << 20);
    MempoolTxProvider provider = MempoolTxProvider.unsafeAllowRelaxed(mempool);

    for (int i = 0; i < ROUNDS; i++) {
      Mempool.Tx tx = Mempool.Tx.decode(standaloneTx(input(i)));
      assertTrue(mempool.add(tx), "relaxed mempool holds the witness-valid tx");
      List<TxProvider.Entry> announced = provider.entriesFrom(0, 10);
      assertEquals(1, announced.size(), "each fresh tx is announced exactly once");
      // The tx lands in a block and drains from the mempool. A drained txid can never be served
      // again, so it must not linger in the dedup set forever.
      mempool.remove(List.of(tx.transaction().txId()));
    }

    // Pre-fix: the set holds ~ROUNDS txids (a leak that grows without bound). Post-fix: it is
    // retained to the live snapshot each round, so after 500 drained txs it holds at most the last
    // round's single still-tracked txid — never a count that scales with total-txs-ever.
    assertTrue(
        provider.announcedCount() <= 1,
        "announced dedup set must be bounded to the live snapshot, was "
            + provider.announcedCount()
            + " (≈ total txs ever announced)");
  }

  /** A distinct 32-byte input id per round, so each synthesized tx has a distinct txid. */
  private static byte[] input(int i) {
    byte[] id = new byte[32];
    id[0] = (byte) i;
    id[1] = (byte) (i >> 8);
    return id;
  }

  /**
   * A minimal standalone Conway tx (1 input, 1 output, empty witness set) — mirrors the fixtures.
   */
  private static byte[] standaloneTx(byte[] inputId) {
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
            .writeUInt(1_000_000)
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
