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

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.ledger.conway.Mempool;
import com.zw3rk.bean.network.protocols.localtxmonitor.LocalTxMonitorHandler;
import java.util.Arrays;
import org.junit.jupiter.api.Test;

/**
 * {@link MempoolTxMonitor} maps the node's {@link Mempool} to a LocalTxMonitor snapshot: the held
 * transactions as Conway HardFork GenTx ({@code [6, #6.24(tx)]}) and GenTxIds ({@code [6,
 * bstr(txid)]}), with the byte capacity and used bytes — what {@code cardano-cli query tx-mempool}
 * reads.
 */
final class MempoolTxMonitorTest {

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
            .writeBytes(new byte[29])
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
  void emptyMempoolReportsCapacityAndZeroTxs() {
    Mempool mempool = Mempool.witnessesValid(4L << 20);
    LocalTxMonitorHandler.Snapshot snapshot = new MempoolTxMonitor(mempool).snapshot();
    assertEquals(0, snapshot.txs().size());
    assertEquals(0, snapshot.txIds().size());
    assertEquals(4L << 20, snapshot.capacityBytes());
    assertEquals(0, snapshot.sizeBytes());
  }

  @Test
  void heldTxIsReportedAsEraWrappedGenTxAndGenTxId() {
    Mempool mempool = Mempool.witnessesValid(4L << 20);
    assertInstanceOf(Mempool.Accepted.class, mempool.admit(standaloneTx(0)));

    LocalTxMonitorHandler.Snapshot snapshot = new MempoolTxMonitor(mempool).snapshot();
    assertEquals(1, snapshot.txs().size());
    assertEquals(mempool.byteSize(), snapshot.sizeBytes());

    // GenTx is the Conway HardFork wrap [6, #6.24(tx)] => prefix 82 06 d8 18 (array(2), 6, tag 24).
    assertArrayEquals(
        new byte[] {(byte) 0x82, 0x06, (byte) 0xd8, 0x18},
        Arrays.copyOf(snapshot.txs().get(0), 4));
    // GenTxId is [6, bstr(32-byte txid)] => prefix 82 06 58 20 (array(2), 6, bytes(32)).
    assertArrayEquals(
        new byte[] {(byte) 0x82, 0x06, 0x58, 0x20},
        Arrays.copyOf(snapshot.txIds().get(0), 4));
  }
}
