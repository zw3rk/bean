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
package com.zw3rk.bean.wallet.core;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;

import com.zw3rk.bean.cbor.CborWriter;
import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * Regression tests for parsing a {@code GetUTxOByAddress} result. The envelope is {@code [ { [txid,
 * ix] => txOut } ]}. txOuts come in the post-Alonzo map form and the legacy array form, and the
 * value may be a bare coin or {@code [coin, multiasset]} — the parser must handle all of these
 * without over-reading (a 2-element legacy txOut has no datum to skip).
 */
final class UtxoParserTest {

  private static byte[] txid(int fill) {
    byte[] b = new byte[32];
    java.util.Arrays.fill(b, (byte) fill);
    return b;
  }

  private static byte[] addr(int fill) {
    byte[] a = new byte[29];
    a[0] = 0x60; // enterprise, testnet
    java.util.Arrays.fill(a, 1, 29, (byte) fill);
    return a;
  }

  /**
   * {@code [ { [txid,0] => [address, coin] } ]} — legacy array txOut, no datum (the crash case).
   */
  @Test
  void parsesLegacyArrayFormTxOutWithoutDatum() {
    byte[] result =
        new CborWriter()
            .writeArrayHeader(1) // QueryIfCurrent envelope
            .writeMapHeader(1)
            .writeArrayHeader(2)
            .writeBytes(txid(0xAA))
            .writeUInt(0)
            .writeArrayHeader(2) // txOut = [address, coin]
            .writeBytes(addr(0xBB))
            .writeUInt(10_000_000_000L)
            .toByteArray();

    List<CoinSelector.Utxo> utxos = UtxoParser.parseUtxos(result);

    assertEquals(1, utxos.size(), "a 2-element legacy txOut must parse, not over-read");
    assertEquals(10_000_000_000L, utxos.get(0).lovelace());
    assertEquals(0, utxos.get(0).index());
    assertArrayEquals(addr(0xBB), utxos.get(0).address());
  }

  /**
   * Two array-form outputs in one map must both parse (the second mustn't be eaten by the first).
   */
  @Test
  void parsesTwoArrayFormOutputs() {
    byte[] result =
        new CborWriter()
            .writeArrayHeader(1)
            .writeMapHeader(2)
            .writeArrayHeader(2)
            .writeBytes(txid(0x11))
            .writeUInt(0)
            .writeArrayHeader(2)
            .writeBytes(addr(0x22))
            .writeUInt(10_000_000_000L)
            .writeArrayHeader(2)
            .writeBytes(txid(0x33))
            .writeUInt(0)
            .writeArrayHeader(2)
            .writeBytes(addr(0x22))
            .writeUInt(10_000_000_000L)
            .toByteArray();

    List<CoinSelector.Utxo> utxos = UtxoParser.parseUtxos(result);

    assertEquals(2, utxos.size());
    assertEquals(20_000_000_000L, utxos.stream().mapToLong(CoinSelector.Utxo::lovelace).sum());
  }

  /** Map-form txOut {@code {0: address, 1: coin}} must still parse. */
  @Test
  void parsesMapFormTxOut() {
    byte[] result =
        new CborWriter()
            .writeArrayHeader(1)
            .writeMapHeader(1)
            .writeArrayHeader(2)
            .writeBytes(txid(0xCC))
            .writeUInt(1)
            .writeMapHeader(2)
            .writeUInt(0)
            .writeBytes(addr(0xDD))
            .writeUInt(1)
            .writeUInt(7_500_000L)
            .toByteArray();

    List<CoinSelector.Utxo> utxos = UtxoParser.parseUtxos(result);

    assertEquals(1, utxos.size());
    assertEquals(7_500_000L, utxos.get(0).lovelace());
    assertEquals(1, utxos.get(0).index());
  }

  /** A multi-asset value {@code [coin, {policy: {asset: qty}}]} must yield the coin. */
  @Test
  void parsesMultiAssetValue() {
    byte[] result =
        new CborWriter()
            .writeArrayHeader(1)
            .writeMapHeader(1)
            .writeArrayHeader(2)
            .writeBytes(txid(0xEE))
            .writeUInt(0)
            .writeArrayHeader(2) // txOut = [address, value]
            .writeBytes(addr(0xFF))
            .writeArrayHeader(2) // value = [coin, multiasset]
            .writeUInt(2_000_000L)
            .writeMapHeader(0) // (no assets enumerated)
            .toByteArray();

    List<CoinSelector.Utxo> utxos = UtxoParser.parseUtxos(result);

    assertEquals(1, utxos.size());
    assertEquals(2_000_000L, utxos.get(0).lovelace(), "coin extracted from [coin, multiasset]");
  }
}
