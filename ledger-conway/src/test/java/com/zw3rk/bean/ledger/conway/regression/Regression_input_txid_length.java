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

import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.ledger.conway.ConwayTx;
import com.zw3rk.bean.ledger.conway.Mempool;
import java.util.Arrays;
import org.junit.jupiter.api.Test;

/**
 * Regression: a transaction whose input {@code transaction_id} is not exactly 32 bytes (it is
 * {@code hash32}) must be rejected at decode — never accepted (nor truncated). cardano-node's
 * {@code Hash} decoder fails on a wrong-length hash, so bean accepting one was an over-lenient
 * divergence: a relaxed mempool would admit and diffuse a transaction the network rejects at
 * deserialization.
 *
 * <p>This is the "Poison-Piggy" class (Nov-2025 mainnet partition: an over-length hash mishandled),
 * surfaced by the transaction fuzzer (lode/research/fuzzing/). Fixed in {@code
 * ConwayTx.decodeInputs} by enforcing the 32-byte length when reading each input id.
 */
final class Regression_input_txid_length {

  /**
   * A standalone Conway tx spending one input whose {@code transaction_id} is {@code txIdLen}
   * bytes.
   */
  private static byte[] txWithInputTxIdLength(int txIdLen) {
    byte[] txId = new byte[txIdLen];
    Arrays.fill(txId, (byte) 0x0A);
    byte[] scriptAddr = new byte[29];
    Arrays.fill(scriptAddr, (byte) 0x10);
    scriptAddr[0] = 0x71; // enterprise, script credential
    byte[] body =
        new CborWriter()
            .writeMapHeader(3)
            .writeUInt(0)
            .writeArrayHeader(1)
            .writeArrayHeader(2)
            .writeBytes(txId)
            .writeUInt(0)
            .writeUInt(1)
            .writeArrayHeader(1)
            .writeMapHeader(2)
            .writeUInt(0)
            .writeBytes(scriptAddr)
            .writeUInt(1)
            .writeUInt(1_000)
            .writeUInt(2)
            .writeUInt(0)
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
  void wrongLengthInputTxIdFailsToDecode() {
    assertThrows(
        RuntimeException.class,
        () -> ConwayTx.decodeTransaction(txWithInputTxIdLength(33)),
        "a 33-byte input transaction_id must fail to decode");
    assertThrows(
        RuntimeException.class,
        () -> ConwayTx.decodeTransaction(txWithInputTxIdLength(31)),
        "a 31-byte input transaction_id must fail to decode");
  }

  @Test
  void strictMempoolRejectsWrongLengthInputTxIdButAdmitsTheCorrectOne() {
    assertInstanceOf(
        Mempool.Rejected.class,
        Mempool.witnessesValid(1 << 20).admit(txWithInputTxIdLength(33)),
        "the strict mempool must reject a wrong-length input txid");
    // The fix must not over-reject: a correct 32-byte id still decodes and admits.
    assertInstanceOf(
        Mempool.Accepted.class,
        Mempool.witnessesValid(1 << 20).admit(txWithInputTxIdLength(32)),
        "a valid 32-byte input txid is still admitted");
  }
}
