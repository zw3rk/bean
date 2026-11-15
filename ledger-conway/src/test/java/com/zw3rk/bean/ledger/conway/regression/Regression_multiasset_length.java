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
 * Regression: a multiasset value's {@code policy_id} must be 28 bytes ({@code hash28}) and each
 * {@code asset_name} at most 32 bytes ({@code bytes .size 0..32}); an off-grammar length must be
 * rejected at decode (the wrong-length-hash / Poison-Piggy class). bean built the {@code AssetId}
 * with no length check, so a relaxed mempool would admit a value the network rejects at
 * deserialization. Surfaced by the transaction fuzzer (lode/research/fuzzing/); fixed in {@code
 * ConwayOutputCodec.decodeMultiAsset}.
 */
final class Regression_multiasset_length {

  private static byte[] fill(int n, int b) {
    byte[] a = new byte[n];
    Arrays.fill(a, (byte) b);
    return a;
  }

  /**
   * A standalone tx with one output whose multiasset has {@code policyLen}/{@code nameLen} fields.
   */
  private static byte[] txWithMultiasset(int policyLen, int nameLen) {
    byte[] value =
        new CborWriter()
            .writeArrayHeader(2)
            .writeUInt(1_000_000)
            .writeMapHeader(1)
            .writeBytes(fill(policyLen, 0x55))
            .writeMapHeader(1)
            .writeBytes(fill(nameLen, 0x66))
            .writeUInt(1)
            .toByteArray();
    byte[] output =
        new CborWriter()
            .writeMapHeader(2)
            .writeUInt(0)
            .writeBytes(com.zw3rk.bean.testkit.TestAddresses.enterprise(0x10))
            .writeUInt(1)
            .writeEncoded(value)
            .toByteArray();
    byte[] body =
        new CborWriter()
            .writeMapHeader(3)
            .writeUInt(0)
            .writeArrayHeader(1)
            .writeArrayHeader(2)
            .writeBytes(fill(32, 0x0A))
            .writeUInt(0)
            .writeUInt(1)
            .writeArrayHeader(1)
            .writeEncoded(output)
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
  void wrongLengthPolicyIdOrAssetNameFailsToDecode() {
    assertThrows(
        RuntimeException.class,
        () -> ConwayTx.decodeTransaction(txWithMultiasset(27, 4)),
        "a 27-byte policy_id must fail to decode");
    assertThrows(
        RuntimeException.class,
        () -> ConwayTx.decodeTransaction(txWithMultiasset(28, 33)),
        "a 33-byte asset_name must fail to decode");
  }

  @Test
  void validPolicyIdAndAssetNameStillDecode() {
    // 28-byte policy, 32-byte (max) name and a 0-byte name both decode — no over-rejection.
    assertDoesNotThrow(() -> ConwayTx.decodeTransaction(txWithMultiasset(28, 32)));
    assertDoesNotThrow(() -> ConwayTx.decodeTransaction(txWithMultiasset(28, 0)));
  }
}
