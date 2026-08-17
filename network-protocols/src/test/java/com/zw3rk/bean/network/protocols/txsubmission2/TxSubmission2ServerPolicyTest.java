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

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.network.protocols.ProtocolException;
import org.junit.jupiter.api.Test;

/**
 * The tx-ingest responder's admission rules and idle policy, tested directly rather than over a
 * bearer: what a {@code MsgReplyTxIds} must satisfy before it counts as ingest, and which {@link
 * TxSubmission2Server.IdlePolicy} values are a policy at all. The over-a-bearer behaviour lives in
 * {@code Regression_txsub2_ingest_idle_deadline}.
 */
final class TxSubmission2ServerPolicyTest {

  // -- what a reply must satisfy (BEAN-ADR-20260817-04) ---------------------------------------

  @Test
  void anEmptyReplyToABlockingRequestIsAProtocolFault() {
    // The NEGATIVE case. Every request this responder sends is blocking, and the protocol says a
    // blocking request is answered with at least one txid or MsgDone. Accepting an empty answer let
    // a peer spin one round-trip per iteration forever, deliver nothing, and keep the idle gauge
    // reading healthy — the 50.5 h outcome, through the mechanism meant to detect it.
    ProtocolException rejected =
        assertThrows(
            ProtocolException.class, () -> TxSubmission2Server.checkOfferedTxIds(true, 0));
    assertTrue(rejected.getMessage().contains("empty MsgReplyTxIds"), rejected.getMessage());
  }

  @Test
  void anEmptyReplyToANonBlockingRequestIsStillLegal() {
    // The POSITIVE case for the flag. A non-blocking request asks "what do you have right now"; the
    // peer is not obliged to wait, so "nothing" is a correct answer and must not be a fault. It is
    // merely not counted as ingest liveness.
    assertDoesNotThrow(() -> TxSubmission2Server.checkOfferedTxIds(false, 0));
  }

  @Test
  void aNonEmptyReplyWithinTheWindowIsAccepted() {
    // The POSITIVE case that matters most: ordinary ingest, blocking or not, is untouched.
    assertDoesNotThrow(() -> TxSubmission2Server.checkOfferedTxIds(true, 1));
    assertDoesNotThrow(
        () -> TxSubmission2Server.checkOfferedTxIds(true, TxSubmission2Server.MAX_UNACKED));
    assertDoesNotThrow(
        () -> TxSubmission2Server.checkOfferedTxIds(false, TxSubmission2Server.MAX_UNACKED));
  }

  @Test
  void aReplyOverTheRequestedWindowIsStillRejectedForEitherRequestKind() {
    // N2N-5, unchanged by the above: the provider must not exceed the window we asked for.
    assertThrows(
        ProtocolException.class,
        () -> TxSubmission2Server.checkOfferedTxIds(true, TxSubmission2Server.MAX_UNACKED + 1));
    assertThrows(
        ProtocolException.class,
        () -> TxSubmission2Server.checkOfferedTxIds(false, TxSubmission2Server.MAX_UNACKED + 1));
  }
}
