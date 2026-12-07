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
import static org.junit.jupiter.api.Assertions.assertInstanceOf;

import com.zw3rk.bean.cbor.CborWriter;
import org.junit.jupiter.api.Test;

/**
 * NET-11: resubmitting an already-held transaction skips CBOR decode and witness pre-verification.
 * Without the fix every duplicate paid the full decode before the idempotency check, so a local
 * client looping a 1 MiB submission burned decode CPU per message.
 */
final class Regression_net11_mempool_duplicate_resubmission {

  /**
   * A standalone Conway tx [body, wits, true, null] with an empty witness set (relaxed-admissible,
   * mirroring the N2C submission test's vector).
   */
  private static byte[] standaloneConwayTx() {
    byte[] body =
        new CborWriter()
            .writeMapHeader(3)
            .writeUInt(0) // inputs
            .writeArrayHeader(1)
            .writeArrayHeader(2)
            .writeBytes(new byte[32])
            .writeUInt(0)
            .writeUInt(1) // outputs
            .writeArrayHeader(1)
            .writeMapHeader(2)
            .writeUInt(0)
            .writeBytes(com.zw3rk.bean.testkit.TestAddresses.enterprise(0)) // a 29-byte address
            .writeUInt(1)
            .writeUInt(1_000_000)
            .writeUInt(2) // fee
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
  void duplicateResubmissionSkipsDecode() {
    Mempool mempool = Mempool.witnessesValid(1 << 20);
    byte[] tx = standaloneConwayTx();

    assertInstanceOf(
        Mempool.Accepted.class, mempool.admit(tx, true), "first submission is accepted");
    assertEquals(1, mempool.preDecodeAttempts(), "first submission runs the pre-decode");

    // CN78: the duplicate is refused (was an idempotent Accepted); still without a decode.
    assertInstanceOf(
        Mempool.Rejected.class, mempool.admit(tx, true), "duplicate is refused as already held");
    assertEquals(
        1,
        mempool.preDecodeAttempts(),
        "duplicate resubmission must not run decode or witness pre-verification again");
  }
}
