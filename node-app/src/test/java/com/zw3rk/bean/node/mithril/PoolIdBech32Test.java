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
package com.zw3rk.bean.node.mithril;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.crypto.Blake2b;
import com.zw3rk.bean.crypto.Ed25519;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.Optional;
import org.junit.jupiter.api.Test;

/**
 * The {@link PoolIdBech32} codec that joins the aggregator's bech32 {@code party_id} with bean's
 * hex-keyed σ. Pinned against a <b>real</b> release-preprod signer id (so the checksum + charset are
 * validated against a live Cardano pool id, not a self-referential vector) plus a round-trip and the
 * fail-safe negatives the σ-join relies on (a bad id must yield no join key, never a throw).
 */
final class PoolIdBech32Test {

  // A real signer's party_id from the live release-preprod /epoch-settings (2026-07-20).
  private static final String REAL_POOL_ID =
      "pool1uzsnj4eu37efwm0trm6nggwvq23nl7894wsnpq6pqp2eu0xdm9x";

  @Test
  void decodesARealPoolIdToA28ByteHashAndBackAgain() {
    Optional<String> hex = PoolIdBech32.toPoolIdHex(REAL_POOL_ID);
    assertTrue(hex.isPresent(), "a valid pool1… id decodes");
    assertEquals(28 * 2, hex.get().length(), "a pool key hash is Blake2b-224 = 28 bytes");
    assertEquals(
        REAL_POOL_ID,
        PoolIdBech32.toBech32(hex.get()),
        "encode is the exact inverse of decode on a real pool id");
  }

  @Test
  void encodesTheHashOfAColdKeyThatDecodesBackToTheSameHash() {
    // The signer's authoritative id is hex(Blake2b-224(cold vkey)) — the value the σ-gate joins on.
    byte[] coldVk = Ed25519.derivePublicKey(fill(0x42));
    String poolIdHex = HexFormat.of().formatHex(Blake2b.hash224(coldVk));
    String bech32 = PoolIdBech32.toBech32(poolIdHex);
    assertTrue(bech32.startsWith("pool1"), "cold-key pool id renders under the pool HRP");
    assertEquals(poolIdHex, PoolIdBech32.toPoolIdHex(bech32).orElseThrow(), "round-trips exactly");
  }

  @Test
  void rejectsMalformedIdsWithoutThrowing() {
    assertFalse(PoolIdBech32.toPoolIdHex(null).isPresent());
    assertFalse(PoolIdBech32.toPoolIdHex("").isPresent());
    assertFalse(PoolIdBech32.toPoolIdHex("notbech32").isPresent());
    assertFalse(
        PoolIdBech32.toPoolIdHex("addr1qxy2example").isPresent(), "wrong HRP is not a pool id");
    // A corrupted checksum (flip the last char) must fail the checksum, not decode to garbage.
    String corrupt = REAL_POOL_ID.substring(0, REAL_POOL_ID.length() - 1) + "q";
    assertFalse(PoolIdBech32.toPoolIdHex(corrupt).isPresent(), "bad checksum ⇒ no join key");
    assertFalse(
        PoolIdBech32.toPoolIdHex(REAL_POOL_ID.toUpperCase()).isPresent(),
        "Cardano ids are lowercase; mixed/upper case is rejected");
  }

  private static byte[] fill(int b) {
    byte[] a = new byte[32];
    Arrays.fill(a, (byte) b);
    return a;
  }
}
