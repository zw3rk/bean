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

import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HexFormat;
import java.util.Map;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * Loads the full UTxO (TxIn → coin) from the real Amaru Preview epoch-646
 * snapshot's MemPack {@code tables/tvar}. Verifies the MemPack decode: a known
 * entry is present, all coins are positive, and the total is a plausible
 * lovelace amount. Skipped unless the snapshot is present (~369 MB, gitignored);
 * point at the file with {@code -Dsnapshot.tvar=…} or place it under the
 * {@link SnapshotFixtures} root.
 */
final class SnapshotUtxoIT {

  private static final String DEFAULT_TVAR =
      SnapshotFixtures.path(
          "preview/"
              + "55900798.fa9a65c8e47415e16e1409b9876f62848f9838cfffb60172dcd980c425a7d26f/"
              + "tables/tvar");

  @Test
  @Timeout(120)
  void loadsUtxoWithCoinsFromSnapshot() {
    Path tvar = Path.of(System.getProperty("snapshot.tvar", DEFAULT_TVAR));
    Assumptions.assumeTrue(Files.isRegularFile(tvar), "snapshot tables/tvar not present: " + tvar);

    Map<Transaction.Input, UtxoEntry> utxo = SnapshotLoader.loadUtxo(tvar);
    assertTrue(utxo.size() > 1000, "Preview UTxO should have many entries, got " + utxo.size());

    long total = 0;
    long maxCoin = 0;
    for (UtxoEntry entry : utxo.values()) {
      assertTrue(entry.coin() > 0, "every UTxO coin must be positive, got " + entry.coin());
      total += entry.coin();
      maxCoin = Math.max(maxCoin, entry.coin());
    }
    System.out.printf(
        "[SnapshotUtxoIT] entries=%d totalLovelace=%d maxCoin=%d%n", utxo.size(), total, maxCoin);

    // The first observed table entry (txid 00000c33…7c0b, index 1) must be present
    // with a positive coin — confirms the MemPack TxIn + TxOut-coin decode.
    byte[] knownTxId =
        HexFormat.of().parseHex("00000c339a7d28e08060a69e3d9adf16846382f59a4d321f8b9580ffdb597c0b");
    UtxoEntry known = utxo.get(new Transaction.Input(knownTxId, 1));
    assertNotNull(known, "UTxO must contain the first table entry");
    assertTrue(known.coin() > 0, "known entry coin must be positive, got " + known.coin());

    // Preview's total supply is ~45e15 lovelace; this UTxO subset must be within it.
    assertTrue(total > 0 && total < 46_000_000_000_000_000L, "implausible total lovelace: " + total);
  }
}
