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

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.ledger.conway.ConwayTx;
import com.zw3rk.bean.ledger.conway.UtxoEntry;
import java.util.Arrays;
import org.junit.jupiter.api.Test;

/**
 * Regression: the Preview block at slot 114551628 carries an output whose value is encoded as the
 * {@code [coin, multiasset]} form with an EMPTY asset map ({@code [coin, {}]}). The Haskell ledger
 * accepts this (it is just ada), so the block is on-chain — but bean's {@code ConwayTx.decodeValue}
 * threw "output value with an empty multiasset is malformed", which wedged the node follower (it
 * could not decode the block and crash-looped, frozen behind the tip).
 *
 * <p>An empty multiasset must decode as the bare-coin (ada-only) value, not throw.
 */
final class Regression_preview_114551628_empty_multiasset_value {

  /** A 57-byte CIP-19 base address: header ‖ 28-byte payment hash ‖ 28-byte stake hash. */
  private static byte[] baseAddress() {
    byte[] addr = new byte[57];
    addr[0] = 0x00; // testnet, base, key payment credential
    Arrays.fill(addr, 1, 29, (byte) 0xAA);
    Arrays.fill(addr, 29, 57, (byte) 0xBB);
    return addr;
  }

  @Test
  void anEmptyMultiassetValueDecodesAsAda() {
    // {0: address, 1: [coin, {}]} — the post-Alonzo map output with an empty multiasset map.
    byte[] txOut =
        new CborWriter()
            .writeMapHeader(2)
            .writeUInt(0)
            .writeBytes(baseAddress())
            .writeUInt(1)
            .writeArrayHeader(2) // [coin, multiasset]
            .writeUInt(2_000_000)
            .writeMapHeader(0) // empty multiasset
            .toByteArray();

    UtxoEntry e = ConwayTx.decodeTxOutEntry(txOut);
    assertEquals(2_000_000, e.coin(), "the coin is decoded from the [coin, {}] form");
    assertTrue(e.assets().isEmpty(), "an empty multiasset is ada-only, not a decode error");
  }
}
