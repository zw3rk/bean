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

import static org.junit.jupiter.api.Assertions.*;

import com.zw3rk.bean.cbor.CborWriter;
import java.math.BigInteger;
import java.util.Arrays;
import org.junit.jupiter.api.Test;

/**
 * {@link ConwayTx#decodeTxOutEntry} decodes the verbatim Conway TxOut bytes the off-heap store
 * keeps back into a {@link UtxoEntry}. Covers the post-Alonzo map form (ada-only and multi-asset),
 * the script vs key payment credential bit, and the legacy array form — the shapes a snapshot's
 * re-encoded outputs take.
 */
class ConwayTxOutEntryTest {

  private static byte[] fill(int len, int b) {
    byte[] a = new byte[len];
    Arrays.fill(a, (byte) b);
    return a;
  }

  /** A 57-byte CIP-19 base address: header ‖ 28-byte payment hash ‖ 28-byte stake hash. */
  private static byte[] baseAddress(int header, byte[] payHash, byte[] stakeHash) {
    byte[] addr = new byte[57];
    addr[0] = (byte) header;
    System.arraycopy(payHash, 0, addr, 1, 28);
    System.arraycopy(stakeHash, 0, addr, 29, 28);
    return addr;
  }

  @Test
  void decodesAdaOnlyMapForm() {
    byte[] payHash = fill(28, 0xAA);
    byte[] addr = baseAddress(0x00, payHash, fill(28, 0xBB)); // testnet, base, key payment
    byte[] txOut =
        new CborWriter()
            .writeMapHeader(2)
            .writeUInt(0)
            .writeBytes(addr)
            .writeUInt(1)
            .writeUInt(1_500_000)
            .toByteArray();

    UtxoEntry e = ConwayTx.decodeTxOutEntry(txOut);
    assertEquals(1_500_000, e.coin());
    assertFalse(e.paymentCredential().isScript());
    assertArrayEquals(payHash, e.paymentCredential().hash());
    assertTrue(e.assets().isEmpty());
  }

  @Test
  void decodesMultiAssetWithScriptCredential() {
    byte[] payHash = fill(28, 0x11);
    byte[] addr = baseAddress(0x10, payHash, fill(28, 0x22)); // 0x10 = script payment credential
    byte[] policy = fill(28, 0x33);
    byte[] name = {'T', 'O', 'K'};
    byte[] txOut =
        new CborWriter()
            .writeMapHeader(2)
            .writeUInt(0)
            .writeBytes(addr)
            .writeUInt(1)
            .writeArrayHeader(2) // [coin, multiasset]
            .writeUInt(42)
            .writeMapHeader(1)
            .writeBytes(policy)
            .writeMapHeader(1)
            .writeBytes(name)
            .writeUInt(7)
            .toByteArray();

    UtxoEntry e = ConwayTx.decodeTxOutEntry(txOut);
    assertEquals(42, e.coin());
    assertTrue(e.paymentCredential().isScript());
    assertArrayEquals(payHash, e.paymentCredential().hash());
    assertEquals(BigInteger.valueOf(7), e.assets().quantities().get(new AssetId(policy, name)));
  }

  @Test
  void decodesLegacyArrayForm() {
    byte[] addr = baseAddress(0x00, fill(28, 0x01), fill(28, 0x02));
    byte[] txOut =
        new CborWriter().writeArrayHeader(2).writeBytes(addr).writeUInt(99).toByteArray();

    UtxoEntry e = ConwayTx.decodeTxOutEntry(txOut);
    assertEquals(99, e.coin());
    assertFalse(e.paymentCredential().isScript());
    assertTrue(e.assets().isEmpty());
  }
}
