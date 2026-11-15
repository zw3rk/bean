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
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.ledger.conway.ConwayTx;
import com.zw3rk.bean.ledger.conway.Mempool;
import java.util.Arrays;
import org.junit.jupiter.api.Test;

/**
 * Regression: a certificate hash whose length is wrong must be rejected at decode — the exact
 * "Poison-Piggy" class (Nov-2025 mainnet partition: an over-length <em>pool-id</em> hash in a
 * delegation certificate, mishandled). cardano-node's {@code Hash} decoder fails on a wrong-length
 * hash (it never truncates); bean read pool/vrf key-hashes with no length check, so a relaxed
 * mempool would admit and diffuse a certificate the network rejects.
 *
 * <p>Surfaced by the transaction fuzzer (lode/research/fuzzing/). Fixed in {@code
 * ConwayTx.decodeCerts} by reading each pool/vrf key-hash through a fixed-size {@code hashOfSize}.
 */
final class Regression_pool_keyhash_length {

  /**
   * A standalone tx carrying a stake-delegation cert whose pool key-hash is {@code poolLen} bytes.
   */
  private static byte[] txWithPoolKeyhashLength(int poolLen) {
    byte[] cert =
        new CborWriter()
            .writeArrayHeader(3)
            .writeUInt(2) // stake_delegation
            .writeArrayHeader(2)
            .writeUInt(0) // key credential
            .writeBytes(fill(28, 0x33))
            .writeBytes(fill(poolLen, 0x44)) // pool_keyhash — hash28, length under test
            .toByteArray();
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
            .writeUInt(1_000)
            .writeUInt(2)
            .writeUInt(0)
            .writeUInt(4) // certs
            .writeArrayHeader(1)
            .writeEncoded(cert)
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

  private static byte[] fill(int n, int b) {
    byte[] a = new byte[n];
    Arrays.fill(a, (byte) b);
    return a;
  }

  @Test
  void wrongLengthPoolKeyhashFailsToDecode() {
    assertThrows(
        RuntimeException.class,
        () -> ConwayTx.decodeTransaction(txWithPoolKeyhashLength(27)),
        "a 27-byte pool key-hash must fail to decode");
    assertThrows(
        RuntimeException.class,
        () -> ConwayTx.decodeTransaction(txWithPoolKeyhashLength(29)),
        "a 29-byte pool key-hash must fail to decode");
  }

  @Test
  void correctLengthPoolKeyhashStillDecodesAndIsRejectedOnlyByStatefulChecks() {
    // The fix must not over-reject: a valid 28-byte pool key-hash decodes fine.
    assertDoesNotThrow(() -> ConwayTx.decodeTransaction(txWithPoolKeyhashLength(28)));
    // And a wrong-length one is rejected by the strict mempool (here: at decode).
    assertInstanceOf(
        Mempool.Rejected.class,
        Mempool.witnessesValid(1 << 20).admit(txWithPoolKeyhashLength(27)),
        "the strict mempool must reject a wrong-length pool key-hash");
  }
}
