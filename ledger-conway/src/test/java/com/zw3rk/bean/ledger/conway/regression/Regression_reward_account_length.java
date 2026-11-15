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
package com.zw3rk.bean.ledger.conway.regression;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertThrows;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.ledger.conway.ConwayTx;
import java.util.Arrays;
import org.junit.jupiter.api.Test;

/**
 * Regression: a withdrawal {@code reward_account} must be a 29-byte stake address (1 header byte ‖
 * 28-byte credential); a wrong-length account must be rejected at decode (the wrong-length-hash /
 * Poison-Piggy class). bean read it with no length check. Surfaced by the transaction fuzzer; fixed
 * in {@code ConwayTx.sumWithdrawals} (via {@code readRewardAccount}).
 */
final class Regression_reward_account_length {

  private static byte[] fill(int n, int b) {
    byte[] a = new byte[n];
    Arrays.fill(a, (byte) b);
    return a;
  }

  /** A standalone tx with one withdrawal whose reward_account is {@code accountLen} bytes. */
  private static byte[] txWithWithdrawal(int accountLen) {
    byte[] body =
        new CborWriter()
            .writeMapHeader(4)
            .writeUInt(0)
            .writeArrayHeader(1)
            .writeArrayHeader(2)
            .writeBytes(fill(32, 0x0A))
            .writeUInt(0)
            .writeUInt(1)
            .writeArrayHeader(1)
            .writeMapHeader(2)
            .writeUInt(0)
            .writeBytes(com.zw3rk.bean.testkit.TestAddresses.enterprise(0x10))
            .writeUInt(1)
            .writeUInt(1_000_000)
            .writeUInt(2)
            .writeUInt(0)
            .writeUInt(5)
            .writeMapHeader(1)
            .writeBytes(fill(accountLen, 0xe1))
            .writeUInt(1_000)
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
  void wrongLengthRewardAccountFailsToDecode() {
    assertThrows(
        RuntimeException.class,
        () -> ConwayTx.decodeTransaction(txWithWithdrawal(28)),
        "a 28-byte reward_account must fail to decode");
    assertThrows(
        RuntimeException.class,
        () -> ConwayTx.decodeTransaction(txWithWithdrawal(30)),
        "a 30-byte reward_account must fail to decode");
  }

  @Test
  void correctLengthRewardAccountStillDecodes() {
    assertDoesNotThrow(() -> ConwayTx.decodeTransaction(txWithWithdrawal(29)));
  }
}
