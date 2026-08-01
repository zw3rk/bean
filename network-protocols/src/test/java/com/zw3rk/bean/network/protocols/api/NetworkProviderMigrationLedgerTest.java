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
package com.zw3rk.bean.network.protocols.api;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.Test;

final class NetworkProviderMigrationLedgerTest {

  @Test
  void ledgerCoversTheExactR12FrontierWithoutStabilizingLeiosWire() throws IOException {
    Path root = repositoryRoot();
    Map<String, String[]> census = rows(root.resolve("config/architecture/bean-supported-api.tsv"));
    Map<String, String[]> ledger =
        rows(root.resolve("config/architecture/network-provider-migration.tsv"));
    Set<String> expected = new LinkedHashSet<>();
    for (var entry : census.entrySet()) {
      String[] row = entry.getValue();
      String symbol = row[7];
      String classification = row[9];
      String purpose = row[10];
      if (row[6].equals("network-protocols")
          && (symbol.matches(
                  ".*\\.(Responders|RelayServer|KeepAliveServer|BlockFetchServer|"
                      + "ChainSyncServer|PeerSharingServer|TxSubmission2Server)$")
              || symbol.matches(".*\\.(PeerSelectionLoop|MutablePeerMetrics)$")
              || purpose.equals("leios-observation-seam")
              || purpose.equals("leios-wire-projection")
              || (classification.equals("prohibited") && symbol.contains(".leios.")))) {
        expected.add(entry.getKey());
      }
    }

    assertEquals(62, expected.size());
    assertEquals(expected, ledger.keySet());
    assertEquals("MIGRATED", ledger.get("API-R12-1462")[4]);
    assertEquals("MIGRATED", ledger.get("API-R12-1463")[4]);
    for (int id = 1233; id <= 1254; id++) {
      assertEquals("MIGRATED", ledger.get("API-R12-" + id)[4]);
    }
    assertEquals("MIGRATED", ledger.get("API-R12-1287")[4]);
    assertEquals("MIGRATED", ledger.get("API-R12-1301")[4]);
    assertEquals("MIGRATED", ledger.get("API-R12-1305")[4]);
    for (String id : expected) {
      String[] source = census.get(id);
      String[] migration = ledger.get(id);
      assertEquals("RESOLVED", migration[3], id + " provider seam");
      assertTrue(
          Set.of("MIGRATED", "DEFERRED", "EXCLUDED").contains(migration[4]),
          id + " consumer disposition");
      boolean preFreeze =
          source[7].contains(".leios.")
              || source[10].equals("leios-observation-seam")
              || source[10].equals("leios-wire-projection");
      assertEquals(preFreeze ? "DEFERRED" : "NOT-APPLICABLE", migration[5], id + " wire state");
      if (preFreeze) {
        assertTrue(
            !migration[2].toLowerCase().contains("verbatim")
                && !migration[2].toLowerCase().contains("raw-wire"),
            id + " must not claim byte-verbatim capture for canonical re-encoded CBOR");
      }
    }
  }

  private static Map<String, String[]> rows(Path path) throws IOException {
    Map<String, String[]> rows = new LinkedHashMap<>();
    try (var lines = Files.lines(path)) {
      lines
          .skip(1)
          .filter(line -> !line.isBlank())
          .forEach(
              line -> {
                String[] fields = line.split("\\t", -1);
                if (rows.put(fields[0], fields) != null) {
                  throw new IllegalArgumentException("duplicate row " + fields[0]);
                }
              });
    }
    return rows;
  }

  private static Path repositoryRoot() {
    Path cursor = Path.of("").toAbsolutePath();
    while (cursor != null) {
      if (Files.isRegularFile(cursor.resolve("config/architecture/bean-supported-api.tsv"))) {
        return cursor;
      }
      cursor = cursor.getParent();
    }
    throw new IllegalStateException("cannot locate repository root");
  }
}
