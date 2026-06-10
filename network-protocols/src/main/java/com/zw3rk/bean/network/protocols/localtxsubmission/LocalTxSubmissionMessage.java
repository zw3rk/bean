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
package com.zw3rk.bean.network.protocols.localtxsubmission;

/**
 * The Node-to-Client LocalTxSubmission messages (mini-protocol 6), per
 * {@code local-tx-submission.cddl}:
 *
 * <pre>
 *   msgSubmitTx = [0, tx]          ; client → server (Idle → Busy)
 *   msgAcceptTx = [1]              ; server → client (Busy → Idle)
 *   msgRejectTx = [2, rejectReason]; server → client (Busy → Idle)
 *   msgDone     = [3]              ; client → server (Idle → done)
 * </pre>
 *
 * {@code tx} is the era-wrapped {@code GenTx} the client submits; {@code rejectReason} is the
 * era's tx-application error, carried as raw CBOR.
 */
public sealed interface LocalTxSubmissionMessage {

  /** A submitted transaction (the era-wrapped GenTx CBOR, verbatim). */
  record SubmitTx(byte[] tx) implements LocalTxSubmissionMessage {
    public SubmitTx {
      tx = tx.clone();
    }
  }

  /** The server accepted the transaction into its mempool. */
  record AcceptTx() implements LocalTxSubmissionMessage {}

  /** The server rejected the transaction; {@code reason} is the raw CBOR of the era error. */
  record RejectTx(byte[] reason) implements LocalTxSubmissionMessage {
    public RejectTx {
      reason = reason.clone();
    }
  }

  /** The client is done submitting and closes the protocol. */
  record Done() implements LocalTxSubmissionMessage {}
}
