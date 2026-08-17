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
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.ledger.conway.Mempool;
import com.zw3rk.bean.network.protocols.localtxmonitor.LocalTxMonitorHandler;
import java.util.Arrays;
import org.junit.jupiter.api.Test;

/**
 * {@link MempoolTxMonitor} maps the node's {@link Mempool} to a LocalTxMonitor snapshot: the held
 * transactions as HardFork GenTx ({@code [eraIndex, #6.24(tx)]}) and GenTxIds ({@code [eraIndex,
 * bstr(txid)]}), with the byte capacity and used bytes — what {@code cardano-cli query tx-mempool}
 * reads.
 *
 * <p>A-MED-25a: the era arm is per transaction, derived from the shape the mempool stored — Conway's
 * 4-element {@code [body, wits, is_valid, aux]} vs Dijkstra's 3-element {@code [body, wits, aux]}.
 * Hardcoding index 6 made {@code tx-exists} answer <b>false</b> for a genuinely-held Dijkstra
 * transaction on magic-164, because {@code HasTx} is a byte comparison of the GenTxId.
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
    // (+) tx-exists for the Conway id a Conway cli sends still matches, byte for byte.
    byte[] txId = mempool.snapshot().get(0).transaction().txId();
    assertTrue(
        hasTx(snapshot, GenTx.genTxId(GenTx.CONWAY_ERA_INDEX, txId)),
        "a Conway client's GenTxId matches the served one");
  }

  // ---- A-MED-25a: the era arm follows the transaction, not a hardcoded constant ----------------

  @Test
  void dijkstraShapedTxIsReportedUnderTheDijkstraEraArm() {
    // The magic-164 path: the tip is past the Conway→Dijkstra fork, so the mempool re-wraps the
    // vendored Conway cli's 4-element submission to the native 3-element Dijkstra shape at
    // admission. What we serve must be labelled with Dijkstra's telescope index (7), not Conway's.
    Mempool mempool = Mempool.witnessesValid(4L << 20);
    mempool.setDijkstraTip(() -> true);
    assertInstanceOf(Mempool.Accepted.class, mempool.admit(standaloneTx(0)));
    assertEquals(
        3,
        GenTx.standaloneArity(mempool.snapshot().get(0).standaloneCbor().orElseThrow()),
        "the mempool stored the native Dijkstra 3-element shape");

    LocalTxMonitorHandler.Snapshot snapshot = new MempoolTxMonitor(mempool).snapshot();
    assertEquals(1, snapshot.txs().size());
    // GenTx = [7, #6.24(tx)] => prefix 82 07 d8 18.
    assertArrayEquals(
        new byte[] {(byte) 0x82, 0x07, (byte) 0xd8, 0x18},
        Arrays.copyOf(snapshot.txs().get(0), 4),
        "NextTx must serve the Dijkstra era arm, not an era-mislabelled Conway GenTx");
    // GenTxId = [7, bstr(32-byte txid)] => prefix 82 07 58 20.
    assertArrayEquals(
        new byte[] {(byte) 0x82, 0x07, 0x58, 0x20},
        Arrays.copyOf(snapshot.txIds().get(0), 4),
        "the GenTxId HasTx byte-matches must carry Dijkstra's index");
  }

  @Test
  void txExistsAnswersTrueForAHeldDijkstraTx() {
    // The reported failure: `query tx-exists <txid>` on a Dijkstra chain answered false for a tx the
    // node genuinely held, because HasTx byte-compares the GenTxId and we served Conway's index.
    Mempool mempool = Mempool.witnessesValid(4L << 20);
    mempool.setDijkstraTip(() -> true);
    assertInstanceOf(Mempool.Accepted.class, mempool.admit(standaloneTx(7)));
    byte[] txId = mempool.snapshot().get(0).transaction().txId();

    LocalTxMonitorHandler.Snapshot snapshot = new MempoolTxMonitor(mempool).snapshot();
    assertTrue(
        hasTx(snapshot, GenTx.genTxId(GenTx.DIJKSTRA_ERA_INDEX, txId)),
        "a Dijkstra client's [7, txid] must match the held tx (tx-exists = true)");
    assertFalse(
        hasTx(snapshot, GenTx.genTxId(GenTx.CONWAY_ERA_INDEX, txId)),
        "a Conway-labelled id must NOT match a Dijkstra-era tx — the arms are distinct GenTxIds");
    // (-) an id for a tx that is not held stays false in either era.
    byte[] absent = new byte[32];
    assertFalse(hasTx(snapshot, GenTx.genTxId(GenTx.DIJKSTRA_ERA_INDEX, absent)));
  }

  /**
   * {@code HasTx} as {@code LocalTxMonitorServer} answers it: a byte comparison of the client's
   * GenTxId against the ids in the acquired snapshot.
   */
  private static boolean hasTx(LocalTxMonitorHandler.Snapshot snapshot, byte[] genTxIdCbor) {
    return snapshot.txIds().stream().anyMatch(id -> Arrays.equals(id, genTxIdCbor));
  }
}
