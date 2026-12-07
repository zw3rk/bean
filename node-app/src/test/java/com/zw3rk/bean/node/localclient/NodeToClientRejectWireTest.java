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

import com.zw3rk.bean.cbor.CborReader;
import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.ledger.conway.ConwayApplyTxErr;
import com.zw3rk.bean.ledger.conway.HardForkApplyTxErrCodec;
import com.zw3rk.bean.ledger.conway.Mempool;
import java.lang.foreign.MemorySegment;
import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.Test;

/**
 * CN99 / CN105 / CN78 at the wire: the N2C {@code MsgRejectTx} payload is the reference {@code
 * ApplyTxError}, the whole list of predicate failures in the order the rules raise them, not the
 * first failure only.
 */
final class NodeToClientRejectWireTest {

  private static byte[] hash(int b) {
    byte[] h = new byte[28];
    java.util.Arrays.fill(h, (byte) b);
    return h;
  }

  private static final ConwayApplyTxErr WITNESS_SET =
      new ConwayApplyTxErr.MalformedScripts(List.of(hash(1)));
  private static final ConwayApplyTxErr REFERENCE_SET =
      new ConwayApplyTxErr.MalformedReferenceScripts(List.of(hash(2)));

  private static Mempool.Rejected rejected(ConwayApplyTxErr primary, ConwayApplyTxErr... more) {
    return new Mempool.Rejected("refused", Optional.of(primary), List.of(more));
  }

  /** The number of predicate failures under {@code [ [era, [pf, ...]] ]}. */
  private static int failureCount(byte[] wire) {
    CborReader r = new CborReader(MemorySegment.ofArray(wire));
    assertEquals(1, r.readArrayHeader());
    assertEquals(2, r.readArrayHeader());
    r.readUInt();
    return (int) r.readArrayHeader();
  }

  /** (+) CN99: a single failure still goes out as the one-element list, as before. */
  @Test
  void cn99ASingleFailureIsAOneElementList() {
    Mempool mempool = Mempool.witnessesValid(1 << 20);
    byte[] wire = NodeToClientServer.rejectReasonBytes(mempool, rejected(WITNESS_SET));
    assertArrayEquals(HardForkApplyTxErrCodec.encode(WITNESS_SET), wire);
    assertEquals(1, failureCount(wire));
  }

  /** (-) CN99: both malformed sets are on the wire, witnesses (Sum 16) then reference (Sum 17). */
  @Test
  void cn99BothMalformedSetsAreOnTheWireInTheReferenceOrder() {
    Mempool mempool = Mempool.witnessesValid(1 << 20);
    byte[] wire = NodeToClientServer.rejectReasonBytes(mempool, rejected(WITNESS_SET, REFERENCE_SET));
    assertEquals(2, failureCount(wire));
    assertArrayEquals(HardForkApplyTxErrCodec.encode(List.of(WITNESS_SET, REFERENCE_SET)), wire);
    assertFalse(java.util.Arrays.equals(HardForkApplyTxErrCodec.encode(WITNESS_SET), wire));
    // the order is the order the rules raised them, not a canonical one
    assertFalse(
        java.util.Arrays.equals(
            HardForkApplyTxErrCodec.encode(List.of(REFERENCE_SET, WITNESS_SET)), wire));
  }

  /** (regression, CN105) extraneous redeemers (Sum 15) lead, missing redeemers (Sum 10) follow. */
  @Test
  void cn105ExtraneousThenMissingRedeemersAreBothOnTheWire() {
    Mempool mempool = Mempool.witnessesValid(1 << 20);
    ConwayApplyTxErr extra =
        new ConwayApplyTxErr.ExtraneousRedeemers(
            List.of(new ConwayApplyTxErr.RedeemerPointer(0, 3)));
    ConwayApplyTxErr missing =
        new ConwayApplyTxErr.MissingRedeemers(
            List.of(
                new ConwayApplyTxErr.SpendRedeemer(
                    new com.zw3rk.bean.ledger.conway.Transaction.Input(new byte[32], 0), hash(3))));
    byte[] wire = NodeToClientServer.rejectReasonBytes(mempool, rejected(extra, missing));
    assertEquals(2, failureCount(wire));
    assertArrayEquals(HardForkApplyTxErrCodec.encode(List.of(extra, missing)), wire);
  }

  /** (-) no structured failure: the legacy text fallback is unchanged. */
  @Test
  void aFailureWithoutAStructuredFormStaysTheTextReason() {
    Mempool mempool = Mempool.witnessesValid(1 << 20);
    byte[] wire = NodeToClientServer.rejectReasonBytes(mempool, new Mempool.Rejected("nope"));
    assertArrayEquals(new CborWriter().writeText("nope").toByteArray(), wire);
  }

  /** (regression, CN78) a held duplicate answers the reference MempoolFailure on the wire. */
  @Test
  void cn78AHeldDuplicateIsTheMempoolFailureOnTheWire() {
    Mempool mempool = Mempool.witnessesValid(1 << 20);
    byte[] tx = standaloneTx();
    assertInstanceOf(Mempool.Accepted.class, mempool.admit(tx, true));
    Mempool.Rejected dup = assertInstanceOf(Mempool.Rejected.class, mempool.admit(tx, true));
    byte[] wire = NodeToClientServer.rejectReasonBytes(mempool, dup);
    ConwayApplyTxErr first = HardForkApplyTxErrCodec.decodeFirst(wire).orElseThrow();
    ConwayApplyTxErr.MempoolFailure f = assertInstanceOf(ConwayApplyTxErr.MempoolFailure.class, first);
    assertEquals(ConwayApplyTxErr.MempoolFailure.ALL_INPUTS_SPENT, f.text());
    assertTrue(Mempool.isHeldDuplicate(dup));
    assertEquals(1, failureCount(wire));
  }

  /**
   * (regression, CN78) N2N: a body for a txid already held is dropped as upstream's V2 inbound
   * drops it (late, never a mempool rejection): UNKNOWN, no REJECTED penalty; a fresh body is
   * ACCEPTED.
   */
  @Test
  void cn78ARelayedHeldDuplicateIsResolvedWithoutAPenalty() {
    Mempool mempool = Mempool.witnessesValid(1 << 20);
    com.zw3rk.bean.node.relay.MempoolTxConsumer consumer =
        new com.zw3rk.bean.node.relay.MempoolTxConsumer(mempool);
    byte[] tx = standaloneTx();
    assertEquals(
        com.zw3rk.bean.network.protocols.txsubmission2.TxConsumer.Verdict.ACCEPTED,
        consumer.admit(tx));
    assertEquals(
        com.zw3rk.bean.network.protocols.txsubmission2.TxConsumer.Verdict.UNKNOWN,
        consumer.admit(tx));
    assertEquals(1, mempool.size());
  }

  private static byte[] standaloneTx() {
    byte[] body =
        new CborWriter()
            .writeMapHeader(3)
            .writeUInt(0)
            .writeArrayHeader(1)
            .writeArrayHeader(2)
            .writeBytes(new byte[32])
            .writeUInt(0)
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
    return new CborWriter()
        .writeArrayHeader(4)
        .writeEncoded(body)
        .writeEncoded(new CborWriter().writeMapHeader(0).toByteArray())
        .writeBool(true)
        .writeNull()
        .toByteArray();
  }
}
