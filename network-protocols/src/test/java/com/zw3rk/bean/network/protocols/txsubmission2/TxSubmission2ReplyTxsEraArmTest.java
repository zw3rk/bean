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
package com.zw3rk.bean.network.protocols.txsubmission2;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;

import com.zw3rk.bean.cbor.CborReader;
import com.zw3rk.bean.cbor.CborWriter;
import java.lang.foreign.MemorySegment;
import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * WS75 — a decoded {@code MsgReplyTxs} keeps each transaction's HardFork era arm. The node decodes
 * a relayed transaction with the decoder of the era its arm names (Conway at version 9, Dijkstra at
 * 12), and the two versions frame a {@code RecD} record differently, so the ingest's envelope read
 * needs the arm (ouroboros-consensus {@code 0ce94ef21} {@code Shelley/Node/Serialisation.hs}, the
 * per-era {@code decodeGenTx}; cardano-ledger {@code a8202cd7f3} {@code Core/Era.hs:259-260}).
 */
final class TxSubmission2ReplyTxsEraArmTest {

  private static final byte[] TX_A = {(byte) 0x84, 0x01, 0x02, 0x03, 0x04};
  private static final byte[] TX_B = {(byte) 0x83, 0x05, 0x06, 0x07};

  private static TxSubmission2Message.ReplyTxs decode(byte[] wire) {
    return (TxSubmission2Message.ReplyTxs)
        TxSubmission2.decode(new CborReader(MemorySegment.ofArray(wire)));
  }

  @Test
  void aDecodedReplyKeepsEachTransactionsEraArm() {
    byte[] wire =
        new CborWriter()
            .writeArrayHeader(2)
            .writeUInt(3)
            .beginIndefiniteArray()
            .writeArrayHeader(2)
            .writeUInt(TxSubmission2.CONWAY_ERA)
            .writeCborInCbor(TX_A)
            .writeArrayHeader(2)
            .writeUInt(TxSubmission2.DIJKSTRA_ERA)
            .writeCborInCbor(TX_B)
            .writeBreak()
            .toByteArray();
    TxSubmission2Message.ReplyTxs reply = decode(wire);
    assertEquals(2, reply.txs().size());
    assertArrayEquals(TX_A, reply.txs().get(0));
    assertArrayEquals(TX_B, reply.txs().get(1));
    assertEquals(List.of(TxSubmission2.CONWAY_ERA, TxSubmission2.DIJKSTRA_ERA), reply.eras());
    assertEquals(TxSubmission2.CONWAY_ERA, reply.eraOf(0));
    assertEquals(TxSubmission2.DIJKSTRA_ERA, reply.eraOf(1));
  }

  @Test
  void theEncoderStillAppliesTheArmItIsGiven() {
    byte[] wire =
        TxSubmission2.encode(
            new TxSubmission2Message.ReplyTxs(List.of(TX_A)), TxSubmission2.DIJKSTRA_ERA);
    TxSubmission2Message.ReplyTxs reply = decode(wire);
    assertEquals(List.of(TxSubmission2.DIJKSTRA_ERA), reply.eras());
    assertArrayEquals(TX_A, reply.txs().get(0));
  }

  @Test
  void aReplyBuiltToSendHasNoArmYet() {
    TxSubmission2Message.ReplyTxs reply = new TxSubmission2Message.ReplyTxs(List.of(TX_A));
    assertEquals(List.of(), reply.eras());
    assertEquals(-1, reply.eraOf(0));
  }
}
