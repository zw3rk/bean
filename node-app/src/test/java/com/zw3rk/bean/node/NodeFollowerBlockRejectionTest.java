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
package com.zw3rk.bean.node;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.ledger.conway.ConwayBlockBody;
import com.zw3rk.bean.ledger.conway.Transaction;
import com.zw3rk.bean.ledger.conway.UtxoEntry;
import com.zw3rk.bean.ledger.conway.ValidationException;
import com.zw3rk.bean.ledger.conway.WitnessSet;
import com.zw3rk.bean.network.protocols.chainsync.BlockHeader;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * WS64 item 1: {@link NodeFollower#rejectionFor} is the pure classifier behind {@link
 * NodeFollower#recordBlockRejection} — called from the follow loop's new catch around header
 * validation + block adoption (see {@code flushBatch}), BEFORE a rejection reaches the generic
 * {@code catch (RuntimeException disconnect)} that used to be the only place it was logged (as an
 * opaque "connection ended" line indistinguishable from a network blip).
 */
final class NodeFollowerBlockRejectionTest {

  private static byte[] filled(int n, int b) {
    byte[] a = new byte[n];
    Arrays.fill(a, (byte) b);
    return a;
  }

  private static BlockHeader header(long slot) {
    return BlockFixtures.decodedEmptyBlock(slot).view().header();
  }

  @Test
  void aHeaderRejectionReportsTheHeaderCauseAndNoSpecificSwitch() {
    BlockHeader hdr = header(99);
    HeaderValidationException rejected =
        new HeaderValidationException(99, hdr.rawHeader(), "Praos header validation failed");

    RejectedBlockForensics.Rejection r = NodeFollower.rejectionFor(null, hdr, rejected);

    assertEquals(RejectedBlockForensics.HEADER_CAUSE, r.cause());
    assertTrue(r.killSwitchProperty().isEmpty());
    assertArrayEquals(hdr.headerHash(), r.blockHash());
    assertEquals(99L, r.slot());
    assertEquals("Praos header validation failed", stripPrefix(rejected.getMessage()));
  }

  @Test
  void aLedgerRejectionWithNoBlockValidatorFallsBackToThePhase1BaselineCause() {
    BlockHeader hdr = header(1);
    ValidationException rejected = new ValidationException("input not found in UTxO");

    RejectedBlockForensics.Rejection r = NodeFollower.rejectionFor(null, hdr, rejected);

    assertEquals(BlockValidator.PHASE1_BASELINE_CAUSE, r.cause());
    assertTrue(r.killSwitchProperty().isEmpty());
    assertArrayEquals(hdr.headerHash(), r.blockHash());
  }

  @Test
  void aLedgerRejectionReadsTheCauseStraightOffTheLiveBlockValidator() {
    BlockHeader hdr = header(10);
    Transaction.Input ghost = new Transaction.Input(filled(32, 0xFF), 0);
    Transaction tx =
        new Transaction(
            filled(32, 2),
            List.of(ghost),
            List.of(new Transaction.Output(com.zw3rk.bean.testkit.TestAddresses.enterprise(0x10), Transaction.Value.ada(1000))),
            0);
    ConwayBlockBody.BlockTransaction bt =
        new ConwayBlockBody.BlockTransaction(
            tx, filled(10, 0), new WitnessSet(List.of()), filled(10, 0), null, true);
    ConwayBlockBody body = new ConwayBlockBody(List.of(bt));

    BlockValidator enforcing =
        new BlockValidator(new HashMap<Transaction.Input, UtxoEntry>(), null, -1, true);
    ValidationException rejected =
        assertThrows(ValidationException.class, () -> enforcing.check(10, hdr.headerHash(), body));

    RejectedBlockForensics.Rejection r = NodeFollower.rejectionFor(enforcing, hdr, rejected);

    assertEquals(enforcing.lastRejectionCause().orElseThrow(), r.cause());
    assertEquals(BlockValidator.PHASE1_BASELINE_CAUSE, r.cause());
  }

  /** The exception's own message carries a WS64 prefix the forensics line adds separately. */
  private static String stripPrefix(String message) {
    int colon = message.indexOf(": ");
    return colon < 0 ? message : message.substring(colon + 2);
  }
}
