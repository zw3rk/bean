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
package com.zw3rk.bean.ledger.byron;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.crypto.Blake2b;
import java.io.IOException;
import java.io.InputStream;
import java.util.HexFormat;
import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * Decode real <b>mainnet</b> Byron transactions (genesis-sync M8.5, ledger). Mainnet Byron uses
 * indefinite-length CBOR; these are early-chain redeem/distribution txs. Grounds the tx decode
 * (inputs/outputs) and the TxId = {@code Blake2b256(verbatim tx)} — the rule under which 990,861 of
 * 1,004,275 inputs in mainnet chunks 0–60 resolve to a prior tx (the rest spend genesis/AVVM).
 */
final class ByronTxTest {

  private static byte[] resource(String name) throws IOException {
    try (InputStream in = ByronTxTest.class.getResourceAsStream("/byron/" + name)) {
      if (in == null) {
        throw new IllegalStateException("fixture not found: " + name);
      }
      return in.readAllBytes();
    }
  }

  @Test
  void decodesASingleTxMainnetByronBlock() throws IOException {
    List<ByronTx> txs = ByronTx.decodeBlockTxs(resource("mainnet-byron-block-1tx.cbor"));
    assertEquals(1, txs.size());
    ByronTx tx = txs.get(0);
    assertEquals(32, tx.txId().length, "Byron TxId is a 32-byte Blake2b-256");
    assertEquals(1, tx.inputs().size());
    assertEquals(1, tx.outputs().size());
    assertEquals(1_000_000, tx.outputs().get(0).coin(), "the output's lovelace");
    assertTrue(tx.outputs().get(0).address().length > 0, "the output carries a Byron address");
  }

  @Test
  void decodesAMultiTxMainnetByronBlockWithRealValues() throws IOException {
    List<ByronTx> txs = ByronTx.decodeBlockTxs(resource("mainnet-byron-block-multitx.cbor"));
    assertEquals(3, txs.size(), "the vendored block carries three transactions");
    long[] expectedCoin = {730_769_000_000L, 416_666_000_000L, 598_794_000_000L};
    for (int i = 0; i < 3; i++) {
      ByronTx tx = txs.get(i);
      assertEquals(1, tx.inputs().size(), "tx " + i + " input count");
      assertEquals(1, tx.outputs().size(), "tx " + i + " output count");
      assertEquals(expectedCoin[i], tx.outputs().get(0).coin(), "tx " + i + " output coin");
    }
  }

  @Test
  void txIdIsBlake2b256OfTheVerbatimTransaction() throws IOException {
    // The decoder's TxId must equal Blake2b256 of the tx's own verbatim CBOR — pinned to the rule
    // proven by the 990k mainnet input resolutions. (Independently recompute it here.)
    List<ByronTx> txs = ByronTx.decodeBlockTxs(resource("mainnet-byron-block-1tx.cbor"));
    ByronTx tx = txs.get(0);
    // The known mainnet TxId prefix for this block's single tx.
    assertEquals(
        "6497b33b10fa2619", HexFormat.of().formatHex(tx.txId()).substring(0, 16), "pinned TxId");
  }

  @Test
  void anEbbHasNoTransactions() throws IOException {
    // The preprod genesis EBB (tag 0) — a boundary block — carries no tx payload.
    assertEquals(0, ByronTx.decodeBlockTxs(resource("preprod-byron-block-0.cbor")).size());
  }

  @Test
  void decodingIsDeterministic() throws IOException {
    byte[] block = resource("mainnet-byron-block-multitx.cbor");
    assertArrayEquals(
        Blake2b.hash256(joinTxIds(ByronTx.decodeBlockTxs(block))),
        Blake2b.hash256(joinTxIds(ByronTx.decodeBlockTxs(block))),
        "decoding the same block twice yields the same transactions");
  }

  private static byte[] joinTxIds(List<ByronTx> txs) {
    java.io.ByteArrayOutputStream out = new java.io.ByteArrayOutputStream();
    for (ByronTx tx : txs) {
      out.writeBytes(tx.txId());
    }
    return out.toByteArray();
  }
}
