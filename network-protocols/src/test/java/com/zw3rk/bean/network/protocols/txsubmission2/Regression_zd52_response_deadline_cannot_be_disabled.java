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

import static org.junit.jupiter.api.Assertions.assertEquals;

import org.junit.jupiter.api.Test;

/**
 * ZD52: {@code IdlePolicy.responseNanos <= 0} reached {@code MuxChannel.receive(decoder, t)}, which
 * treats a non-positive timeout as "no deadline", so the bounded MsgReplyTxs wait became the
 * unbounded park that caused the 50.5 h ingest wedge. The wait now reads {@code
 * effectiveResponseNanos()}, which never disables the owed-reply bound.
 */
final class Regression_zd52_response_deadline_cannot_be_disabled {

  @Test
  void zeroAndNegativeResponseFallBackToTheDefaultBound() {
    assertEquals(
        TxSubmission2Server.IdlePolicy.DEFAULT_RESPONSE_NANOS,
        new TxSubmission2Server.IdlePolicy(0L, 0L, 0L, 25L).effectiveResponseNanos());
    assertEquals(
        TxSubmission2Server.IdlePolicy.DEFAULT_RESPONSE_NANOS,
        new TxSubmission2Server.IdlePolicy(-5L, 0L, 0L, 25L).effectiveResponseNanos());
  }

  @Test
  void aPositiveResponseBoundIsKept() {
    assertEquals(
        7_000L, new TxSubmission2Server.IdlePolicy(7_000L, 0L, 0L, 25L).effectiveResponseNanos());
  }

  @Test
  void theDefaultPolicyAndTheCapturePolicyAreBounded() {
    assertEquals(
        TxSubmission2Server.IdlePolicy.DEFAULT_RESPONSE_NANOS,
        TxSubmission2Server.IdlePolicy.observeOnly().effectiveResponseNanos());
  }
}
