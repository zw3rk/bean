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
package com.zw3rk.bean.node.localclient;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.ledger.conway.Mempool;
import com.zw3rk.bean.network.protocols.localtxmonitor.LocalTxMonitorHandler;
import org.junit.jupiter.api.Test;

/**
 * NET5-2: the served snapshot pairs its transaction list with the byte total of the same mempool
 * state. {@link Mempool#snapshotWithCapacity()} captures both under one lock acquisition; the
 * monitor serves exactly that pair, so {@code GetSizes} and the {@code transaction_bytes} measure
 * can never describe a mempool state the snapshot's transaction list does not.
 */
final class Regression_NET5_2_snapshot_atomic {

  /** A minimal valid standalone Conway tx (one input, one output, a fee), no witnesses. */
  private static byte[] standaloneTx(int marker) {
    byte[] body =
        new CborWriter()
            .writeMapHeader(3)
            .writeUInt(0)
            .writeArrayHeader(1)
            .writeArrayHeader(2)
            .writeBytes(new byte[32])
            .writeUInt(marker)
            .writeUInt(1)
            .writeArrayHeader(1)
            .writeMapHeader(2)
            .writeUInt(0)
            .writeBytes(com.zw3rk.bean.testkit.TestAddresses.enterprise(0))
            .writeUInt(1)
            .writeUInt(1_000_000)
            .writeUInt(2)
            .writeUInt(170_000)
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
  void snapshotPairsOneState() {
    Mempool mempool = Mempool.witnessesValid(4L << 20);
    assertInstanceOf(Mempool.Accepted.class, mempool.admit(standaloneTx(0)));

    Mempool.SnapshotWithCapacity captured = mempool.snapshotWithCapacity();
    assertEquals(mempool.snapshot(), captured.txs(), "same transaction list, one acquisition");
    assertEquals(mempool.byteSize(), captured.usedBytes(), "same byte total, one acquisition");

    LocalTxMonitorHandler.Snapshot snapshot = new MempoolTxMonitor(mempool).snapshot();
    assertEquals(1, snapshot.txs().size());
    assertEquals(
        captured.usedBytes(),
        snapshot.sizeBytes(),
        "the served size is the byte total captured with the served transaction list");
    assertEquals(
        snapshot.sizeBytes(),
        snapshot.measures().stream()
            .filter(m -> m.name().equals("transaction_bytes"))
            .findFirst()
            .orElseThrow()
            .size(),
        "the transaction_bytes measure matches the served size");
  }

  @Test
  void emptyMempoolSnapshotIsStillPaired() {
    Mempool mempool = Mempool.witnessesValid(4L << 20);
    LocalTxMonitorHandler.Snapshot snapshot = new MempoolTxMonitor(mempool).snapshot();
    assertEquals(0, snapshot.txs().size());
    assertEquals(0, snapshot.sizeBytes());
  }
}
