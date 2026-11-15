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
import com.zw3rk.bean.ledger.conway.TxAdmissionSeam;
import com.zw3rk.bean.network.mux.NodeFatal;
import com.zw3rk.bean.network.protocols.txsubmission2.TxConsumer;
import java.util.Arrays;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CopyOnWriteArrayList;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * DEEP-STACK: a peer's transaction whose decode overflowed the thread stack halted the node — the
 * {@link StackOverflowError} escaped {@code Mempool.admit} and {@link
 * MempoolTxConsumer#admitNodeWide} sent every Error to {@link NodeFatal}. Any peer could do it
 * repeatedly with one transaction. The decode is pure (it runs before admission writes anything),
 * so the overflow is now that transaction's: it is REJECTED (the TxSubmission2 registry's reject
 * penalty against the peer) and the node goes on. WS81's halt for an Error inside the stateful part
 * of admission is unchanged ({@code Regression_ws81_shared_state_on_peer_threads}).
 */
final class Regression_deep_stack_peer_tx_is_not_node_fatal {

  private final List<Integer> halts = new CopyOnWriteArrayList<>();
  private NodeFatal.Halter previousHalter;

  @BeforeEach
  void arm() {
    previousHalter = NodeFatal.arm(halts::add);
  }

  @AfterEach
  void restore() {
    NodeFatal.arm(previousHalter);
  }

  /** (-) The overflowing transaction is rejected, nothing halts, and the next one is admitted. */
  @Test
  void aDecodeStackOverflowRejectsTheTransactionAndDoesNotHalt() {
    Mempool mempool = Mempool.witnessesValid(1 << 20);
    mempool.setDijkstraTip(() -> true); // a Dijkstra tip consults the admission seam's decode
    mempool.setTxAdmissionSeam(
        new TxAdmissionSeam() {
          @Override
          public boolean claims(byte[] rawBody, byte[] rawWitnessSet) {
            return false;
          }

          @Override
          public Optional<Mempool.Tx> decode(byte[] standaloneTxCbor, int protocolMajor) {
            throw new StackOverflowError(); // what a recursive walk over a deep tx threw
          }
        });
    MempoolTxConsumer consumer = new MempoolTxConsumer(mempool);

    assertEquals(TxConsumer.Verdict.REJECTED, consumer.admit(tx(0x21)));
    assertEquals(List.of(), halts, "one transaction's decode is not node-wide");
    assertEquals(1, consumer.rejectedByMempool());
    assertEquals(1, mempool.decodeStackOverflows());
    assertEquals(0, mempool.size());

    // The node goes on: an ordinary transaction is admitted afterwards.
    mempool.setTxAdmissionSeam(TxAdmissionSeam.CONWAY);
    mempool.setDijkstraTip(() -> false);
    assertEquals(TxConsumer.Verdict.ACCEPTED, consumer.admit(tx(0x22)));
    assertEquals(1, mempool.size());
    assertTrue(halts.isEmpty());
  }

  /** A minimal Conway transaction the relaxed mempool admits: one input, one output, a fee. */
  private static byte[] tx(int tag) {
    byte[] txIn = new byte[32];
    Arrays.fill(txIn, (byte) tag);
    byte[] address = new byte[29];
    address[0] = 0x60;
    Arrays.fill(address, 1, 29, (byte) 0x22);
    return new CborWriter()
        .writeArrayHeader(4)
        .writeMapHeader(3)
        .writeUInt(0)
        .writeArrayHeader(1)
        .writeArrayHeader(2)
        .writeBytes(txIn)
        .writeUInt(0)
        .writeUInt(1)
        .writeArrayHeader(1)
        .writeMapHeader(2)
        .writeUInt(0)
        .writeBytes(address)
        .writeUInt(1)
        .writeUInt(4_000_000L)
        .writeUInt(2)
        .writeUInt(200_000L)
        .writeMapHeader(0)
        .writeBool(true)
        .writeNull()
        .toByteArray();
  }
}
