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
package com.zw3rk.bean.ledger.conway;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborWriter;
import org.junit.jupiter.api.Test;

/**
 * CN78 (held-duplicate half): a transaction whose txid the mempool already holds is refused with
 * the MEMPOOL rule's {@code ConwayMempoolFailure "All inputs are spent. Transaction has probably
 * already been included"} (cardano-ledger {@code Conway/Rules/Mempool.hs:121-123}), not accepted
 * idempotently. Upstream has no origin notion, so a local re-submission no longer upgrades the held
 * tx to local origin.
 */
final class Regression_cn78_held_duplicate_is_refused {

  private static byte[] standaloneConwayTx(int fee) {
    return standaloneConwayTx(fee, new CborWriter().writeMapHeader(0).toByteArray());
  }

  private static byte[] standaloneConwayTx(int fee, byte[] wits) {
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
            .writeUInt(fee)
            .toByteArray();
    return new CborWriter()
        .writeArrayHeader(4)
        .writeEncoded(body)
        .writeEncoded(wits)
        .writeBool(true)
        .writeNull()
        .toByteArray();
  }

  /** (+) a fresh transaction is still admitted. */
  @Test
  void cn78AFreshTransactionIsAccepted() {
    Mempool mempool = Mempool.witnessesValid(1 << 20);
    assertInstanceOf(Mempool.Accepted.class, mempool.admit(standaloneConwayTx(170_000), false));
    assertEquals(1, mempool.size());
  }

  /** (-) the held duplicate is refused with the reference failure, on both admission paths. */
  @Test
  void cn78AHeldDuplicateIsRefusedWithTheMempoolFailure() {
    Mempool mempool = Mempool.witnessesValid(1 << 20);
    byte[] tx = standaloneConwayTx(170_000);
    assertInstanceOf(Mempool.Accepted.class, mempool.admit(tx, false));

    // fast path (raw-hash duplicate cache)
    Mempool.Rejected fast = assertInstanceOf(Mempool.Rejected.class, mempool.admit(tx, false));
    assertHeldDuplicate(fast);
    // normal path: the same body (same txid) under different raw bytes misses the raw-hash cache
    // and reaches the post-decode txid check
    byte[] sameIdOtherBytes = standaloneConwayTx(170_000, new byte[] {(byte) 0xbf, (byte) 0xff});
    Mempool.Rejected local =
        assertInstanceOf(Mempool.Rejected.class, mempool.admit(sameIdOtherBytes, true));
    assertHeldDuplicate(local);
    assertEquals(1, mempool.size(), "a refused duplicate leaves the mempool unchanged");
  }

  /** (regression, CN78) no local-origin upgrade: the refused re-submission must not mark origin. */
  @Test
  void cn78ARefusedLocalResubmissionDoesNotUpgradeTheOrigin() {
    Mempool mempool = Mempool.witnessesValid(1 << 20);
    byte[] tx = standaloneConwayTx(170_000);
    byte[] txId = ((Mempool.Accepted) mempool.admit(tx, false)).txId();
    assertFalse(mempool.isLocalOrigin(txId));
    assertInstanceOf(Mempool.Rejected.class, mempool.admit(tx, true));
    assertFalse(mempool.isLocalOrigin(txId), "upstream has no origin notion: no upgrade");
  }

  /** (regression, CN78) on a Dijkstra tip the refusal is AllInputsAreSpent, Sum 3 with no fields. */
  @Test
  void cn78TheDijkstraWireFormIsAllInputsAreSpent() {
    ConwayApplyTxErr f =
        new ConwayApplyTxErr.MempoolFailure(ConwayApplyTxErr.MempoolFailure.ALL_INPUTS_SPENT);
    byte[] wire = HardForkApplyTxErrCodec.encodeDijkstra(f);
    // [ [7, [ [3] ]] ]
    assertEquals("81" + "82" + "07" + "81" + "81" + "03", java.util.HexFormat.of().formatHex(wire));
    assertEquals(f, HardForkApplyTxErrCodec.decodeFirst(wire).orElseThrow());
  }

  private static void assertHeldDuplicate(Mempool.Rejected r) {
    assertTrue(Mempool.isHeldDuplicate(r), r.reason());
    ConwayApplyTxErr.MempoolFailure f =
        assertInstanceOf(ConwayApplyTxErr.MempoolFailure.class, r.structured().orElseThrow());
    assertEquals(ConwayApplyTxErr.MempoolFailure.ALL_INPUTS_SPENT, f.text());
    assertTrue(
        HardForkApplyTxErrCodec.decodeFirst(HardForkApplyTxErrCodec.encode(f)).isPresent(),
        "the refusal round-trips on the N2C wire");
  }
}
