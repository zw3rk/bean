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

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.util.Base64;
import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * The Byron UTxO replay fold (genesis-sync M8.5) — engine mechanics on synthetic transactions:
 * seeding an AVVM genesis output, spending it (no dangling, fee = input − output surplus), and
 * spending an unknown input (counted as dangling). The full no-dangling guarantee over real mainnet
 * Byron is exercised by {@code MainnetByronUtxoReplayIT}.
 */
final class ByronUtxoReplayTest {

  private static final byte[] PK =
      Base64.getUrlDecoder().decode("-0BJDi-gauylk4LptQTgjMeo7kY9lTCbZv12vwOSTZk=");

  private static byte[] txid(int b) {
    byte[] id = new byte[32];
    id[31] = (byte) b;
    return id;
  }

  @Test
  void seedsGenesisAndSpendsItWithoutDangling() {
    ByronUtxoReplay replay = new ByronUtxoReplay();
    replay.seedAvvm(PK, 1_000);
    assertEquals(1, replay.utxoSize(), "one seeded genesis output");

    // Spend the genesis AVVM output (index 0), producing two outputs summing to 900 → fee 100.
    ByronTx.Input genesisInput = ByronGenesisUtxo.avvmEntry(PK, 1_000).input();
    ByronTx spend =
        new ByronTx(
            txid(1),
            List.of(genesisInput),
            List.of(
                new ByronTx.Output(new byte[] {1}, 600), new ByronTx.Output(new byte[] {2}, 300)),
            List.of());

    assertEquals(0, replay.apply(spend), "the genesis input resolves — no dangling");
    assertEquals(2, replay.utxoSize(), "genesis output consumed, two new outputs produced");
    assertEquals(1, replay.txCount());
    assertEquals(100, replay.totalFees(), "fee = 1000 − (600 + 300)");
  }

  @Test
  void countsAnUnknownInputAsDangling() {
    ByronUtxoReplay replay = new ByronUtxoReplay();
    ByronTx orphan =
        new ByronTx(
            txid(9),
            List.of(new ByronTx.Input(txid(42), 0)),
            List.of(new ByronTx.Output(new byte[] {1}, 50)),
            List.of());

    assertEquals(1, replay.apply(orphan), "an input with no matching UTxO is dangling");
    assertEquals(1, replay.utxoSize(), "the output is still produced");
    assertEquals(0, replay.totalFees(), "fee is undefined when an input is unresolved");
  }
}
