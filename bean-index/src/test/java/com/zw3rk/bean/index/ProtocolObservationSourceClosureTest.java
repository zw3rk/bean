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
package com.zw3rk.bean.index;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.Map;
import java.util.regex.Pattern;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;

final class ProtocolObservationSourceClosureTest {

  @Test
  void exactSixConsumersUseTheReviewedOwnerNeutralFacades() throws IOException {
    Path root = repositoryRoot();
    assertSource(
        root,
        "bean-index/src/main/java/com/zw3rk/bean/index/http/scan/ScanBlockApi.java",
        "\\bHeaderFacts\\b",
        "\\bConsensusHeaderProjection\\b");
    assertSource(
        root,
        "bean-index/src/main/java/com/zw3rk/bean/index/ingest/MultiEraBlockDecoder.java",
        "\\bHeaderFacts\\b",
        "\\bConsensusHeaderProjection\\.issuerPoolId\\b");
    assertSource(
        root,
        "bean-index/src/main/java/com/zw3rk/bean/index/leios/LeiosEbFollower.java",
        "network\\.(mux|protocols\\.(handshake|leios))"
            + "|\\b(Mux|HandshakeClient|LeiosFetchClient|LeiosVotesClient|LeiosBlockNotifyClient)\\b",
        "\\bLeiosObservationSession\\b");
    assertSource(
        root,
        "bean-index/src/main/java/com/zw3rk/bean/index/leios/LeiosWireAdapter.java",
        "network\\.protocols\\.leios\\.",
        "LeiosObservationSession\\.Observation");
    assertSource(
        root,
        "bean-index/src/main/java/com/zw3rk/bean/index/rollback/ScriptedRollbackChainSyncServer.java",
        "network\\.mux|network\\.protocols\\.(Responders|chainsync)"
            + "|\\b(MuxChannel|ChainSyncRequest)\\b",
        "InboundN2nListener\\.ChainView");
    assertSource(
        root,
        "bean-index/src/main/java/com/zw3rk/bean/index/rollback/ScriptedRollbackPeer.java",
        "network\\.mux|network\\.protocols\\.(blockfetch|handshake|keepalive)|\\bServerSocket\\b",
        "\\bInboundN2nListener\\b.*\\bN2nResponderSession\\b");
  }

  @Test
  void coordinatorLedgerRetainsTheReviewedMigrationRowsWhenPresent() throws IOException {
    Path root = repositoryRoot();
    Path supportedApi = root.resolve("config/architecture/bean-supported-api.tsv");
    Path migrationPath = root.resolve("config/architecture/network-provider-migration.tsv");
    boolean supportedApiPresent = Files.isRegularFile(supportedApi);
    boolean migrationPresent = Files.isRegularFile(migrationPath);
    assertTrue(
        supportedApiPresent == migrationPresent,
        "coordinator ledgers must either both be present or both be absent");
    Assumptions.assumeTrue(
        supportedApiPresent, "coordinator ledgers are intentionally absent from standalone Kalxas");
    Map<String, String[]> migration = rows(migrationPath);
    for (int id = 1233; id <= 1254; id++) {
      assertMigrated(migration, "API-R12-" + id);
    }
    assertMigrated(migration, "API-R12-1287");
    assertMigrated(migration, "API-R12-1301");
    assertMigrated(migration, "API-R12-1305");
  }

  private static void assertSource(Path root, String relative, String forbidden, String required)
      throws IOException {
    String source = Files.readString(root.resolve(relative));
    assertFalse(Pattern.compile(forbidden).matcher(source).find(), relative + " retains raw reach");
    assertTrue(
        Pattern.compile(required, Pattern.DOTALL).matcher(source).find(),
        relative + " lacks reviewed facade");
  }

  private static void assertMigrated(Map<String, String[]> rows, String id) {
    assertTrue(rows.containsKey(id), id + " is missing from the migration ledger");
    assertTrue("MIGRATED".equals(rows.get(id)[4]), id + " is not MIGRATED");
  }

  private static Map<String, String[]> rows(Path path) throws IOException {
    Map<String, String[]> rows = new HashMap<>();
    try (var lines = Files.lines(path)) {
      lines
          .skip(1)
          .filter(line -> !line.isBlank())
          .forEach(
              line -> {
                String[] fields = line.split("\\t", -1);
                rows.put(fields[0], fields);
              });
    }
    return rows;
  }

  private static Path repositoryRoot() {
    Path cursor = Path.of("").toAbsolutePath();
    while (cursor != null) {
      if (Files.isDirectory(cursor.resolve("bean-index"))) {
        return cursor;
      }
      cursor = cursor.getParent();
    }
    throw new IllegalStateException("cannot locate repository root");
  }
}
