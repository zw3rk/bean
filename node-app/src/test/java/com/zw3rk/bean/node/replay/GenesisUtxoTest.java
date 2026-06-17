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
package com.zw3rk.bean.node.replay;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.crypto.Blake2b;
import com.zw3rk.bean.node.genesis.ByronGenesis;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import org.junit.jupiter.api.Test;

/**
 * Build the from-genesis initial UTxO from the real Preview byron-genesis (M8.3). Grounds the
 * structure (one entry per funded balance; total = the genesis funding) and the upstream-pinned
 * TxIn derivation (TxId = Blake2b256(address CBOR), index 0; deterministic; distinct per address).
 * The derivation's end-to-end correctness is established later by the full genesis→snapshot replay.
 */
final class GenesisUtxoTest {

  private static ByronGenesis previewByron() throws IOException {
    try (InputStream in =
        GenesisUtxoTest.class.getResourceAsStream("/genesis/preview-byron-genesis.json")) {
      if (in == null) {
        throw new IllegalStateException("fixture not found");
      }
      return ByronGenesis.parse(new String(in.readAllBytes(), StandardCharsets.UTF_8));
    }
  }

  @Test
  void buildsOneEntryPerBalanceWithTheFullFundingTotal() throws IOException {
    List<GenesisUtxo.Entry> utxo = GenesisUtxo.fromByronGenesis(previewByron());
    assertEquals(8, utxo.size(), "one genesis output per nonAvvmBalances entry");
    assertEquals(30_000_000_000_000_000L, GenesisUtxo.totalLovelace(utxo), "genesis funding total");
  }

  @Test
  void txInIsBlake2b256OfTheAddressCborAtIndexZero() throws IOException {
    Set<String> txIds = new HashSet<>();
    for (GenesisUtxo.Entry e : GenesisUtxo.fromByronGenesis(previewByron())) {
      assertEquals(0, e.outputIndex());
      assertEquals(32, e.txId().length, "Byron TxId is Blake2b-256 (32 bytes)");
      // The TxId is exactly Blake2b256 of the output address's CBOR (upstream fromBalances).
      assertArrayEquals(Blake2b.hash256(e.address().toCbor()), e.txId());
      txIds.add(java.util.HexFormat.of().formatHex(e.txId()));
    }
    assertEquals(8, txIds.size(), "distinct genesis TxIns (distinct addresses)");
  }

  @Test
  void exactlyOneEntryHoldsTheWholeSupply() throws IOException {
    long funded =
        GenesisUtxo.fromByronGenesis(previewByron()).stream().filter(e -> e.lovelace() > 0).count();
    assertEquals(1, funded, "Preview: one funded genesis output, the rest zero placeholders");
    assertTrue(GenesisUtxo.totalLovelace(GenesisUtxo.fromByronGenesis(previewByron())) > 0);
  }
}
