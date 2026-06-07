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

import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HexFormat;
import java.util.Set;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * Loads the UTxO key set from the real Amaru Preview epoch-646 snapshot's
 * MemPack {@code tables/tvar}. Skipped unless present (~369 MB, gitignored).
 * Verifies the MemPack TxIn decode by asserting a known table entry is present.
 */
final class SnapshotUtxoIT {

  private static final String DEFAULT_TVAR =
      "/Users/angerman/Projects/iohk/cardano-bean/snapshots/preview/"
          + "55900798.fa9a65c8e47415e16e1409b9876f62848f9838cfffb60172dcd980c425a7d26f/tables/tvar";

  @Test
  @Timeout(120)
  void loadsUtxoKeysFromSnapshot() {
    Path tvar = Path.of(System.getProperty("snapshot.tvar", DEFAULT_TVAR));
    Assumptions.assumeTrue(Files.isRegularFile(tvar), "snapshot tables/tvar not present: " + tvar);

    Set<Transaction.Input> utxo = SnapshotLoader.loadUtxoInputs(tvar);
    System.out.println("[SnapshotUtxoIT] UTxO entries loaded: " + utxo.size());
    assertTrue(utxo.size() > 1000, "Preview UTxO should have many entries, got " + utxo.size());

    // The first entry observed in the table dump: txid 00000c33…7c0b, index 1.
    byte[] knownTxId =
        HexFormat.of().parseHex("00000c339a7d28e08060a69e3d9adf16846382f59a4d321f8b9580ffdb597c0b");
    assertTrue(
        utxo.contains(new Transaction.Input(knownTxId, 1)),
        "UTxO must contain the first table entry (verifies the MemPack TxIn decode)");
  }
}
