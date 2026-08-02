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
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.function.Function;
import java.util.stream.Collectors;
import org.junit.jupiter.api.Test;

final class NetworkProviderMigrationLedgerTest {

  private static final List<String> CENSUS_HEADER =
      List.of(
          "id",
          "kind",
          "base_sha",
          "consumer_owner",
          "consumer_project",
          "consumer_path",
          "provider_project",
          "provider_symbol",
          "provider_source",
          "classification",
          "purpose",
          "artifact",
          "compatibility",
          "closure",
          "evidence",
          "remediation",
          "decision",
          "status");

  private static final List<String> LEDGER_HEADER =
      List.of(
          "id",
          "base_sha",
          "purpose",
          "provider_top",
          "provider_source",
          "provider_state",
          "consumer_state",
          "wire_state",
          "consumer_owner",
          "consumer_project",
          "consumer_path");

  private static final String NETWORK_PROTOCOLS = "network-protocols";
  private static final String CURRENT_BASE = "b948bb5224cfd4f16d944f279bbb5fa95d1b8594";

  private static final Map<String, Family> FAMILIES =
      Map.of(
          "inbound-n2n-listener",
              new Family(
                  "com.zw3rk.bean.network.protocols.api.InboundN2nListener",
                  "network-protocols/src/main/java/com/zw3rk/bean/network/protocols/api/InboundN2nListener.java"),
          "n2n-responder-session",
              new Family(
                  "com.zw3rk.bean.network.protocols.api.N2nResponderSession",
                  "network-protocols/src/main/java/com/zw3rk/bean/network/protocols/api/N2nResponderSession.java"),
          "leios-observation-session",
              new Family(
                  "com.zw3rk.bean.network.protocols.api.LeiosObservationSession",
                  "network-protocols/src/main/java/com/zw3rk/bean/network/protocols/api/LeiosObservationSession.java"),
          "outbound-n2n-capture-transport",
              new Family(
                  "com.zw3rk.bean.network.protocols.api.OutboundN2nCaptureTransport",
                  "network-protocols/src/main/java/com/zw3rk/bean/network/protocols/api/OutboundN2nCaptureTransport.java"),
          "peer-delivery-observer",
              new Family(
                  "com.zw3rk.bean.network.protocols.api.PeerDeliveryObserver",
                  "network-protocols/src/main/java/com/zw3rk/bean/network/protocols/api/PeerDeliveryObserver.java"),
          "peer-selection-runtime",
              new Family(
                  "com.zw3rk.bean.network.protocols.api.PeerSelectionRuntime",
                  "network-protocols/src/main/java/com/zw3rk/bean/network/protocols/api/PeerSelectionRuntime.java"),
          "txsubmission2-wire-sizes",
              new Family(
                  "com.zw3rk.bean.network.protocols.txsubmission2.TxSubmission2WireSizes",
                  "network-protocols/src/main/java/com/zw3rk/bean/network/protocols/txsubmission2/TxSubmission2WireSizes.java"));

  private static final Set<String> HISTORICAL_PURPOSES =
      Set.of(
          "api-signature-adapter-required",
          "leios-observation-seam",
          "leios-wire-projection",
          "internal-implementation-not-api");

  @Test
  void ledgerCoversTheExactCurrentR12ProviderAdoptionsWithoutStabilizingLeiosWire()
      throws IOException {
    Path root = repositoryRoot();
    Map<String, CensusRow> census =
        censusRows(root.resolve("config/architecture/bean-supported-api.tsv"));
    Map<String, LedgerRow> ledger =
        ledgerRows(root.resolve("config/architecture/network-provider-migration.tsv"));

    Map<String, CensusRow> currentTopRows = new LinkedHashMap<>();
    for (CensusRow row : census.values()) {
      Family family = FAMILIES.get(row.purpose());
      if (isDownstream(row)) {
        assertEquals(family, familyForSymbol(row), row.id());
      }
      if (isDownstream(row) && family != null && row.providerSymbol().equals(family.top())) {
        currentTopRows.put(row.id(), row);
      }
    }

    assertEquals(18, ledger.size());
    assertEquals(currentTopRows.keySet(), ledger.keySet());
    assertEquals(
        Map.of("bitgongjakso", 4L, "kalxas", 14L),
        counts(ledger.values(), LedgerRow::consumerOwner));
    assertEquals(
        Map.of("relay-runtime", 4L, "bean-index", 6L, "sentry-protocol", 8L),
        counts(ledger.values(), LedgerRow::consumerProject));

    Set<Adoption> adoptions = new LinkedHashSet<>();
    for (LedgerRow migration : ledger.values()) {
      CensusRow row = currentTopRows.get(migration.id());
      Family family = FAMILIES.get(migration.purpose());
      assertEquals(CURRENT_BASE, migration.baseSha(), migration.id());
      assertEquals(migration.baseSha(), row.baseSha(), migration.id());
      assertEquals(family.top(), migration.providerTop(), migration.id());
      assertEquals(family.source(), migration.providerSource(), migration.id());
      assertEquals(migration.providerTop(), row.providerSymbol(), migration.id());
      assertEquals(migration.providerSource(), row.providerSource(), migration.id());
      assertEquals(migration.consumerOwner(), row.consumerOwner(), migration.id());
      assertEquals(migration.consumerProject(), row.consumerProject(), migration.id());
      assertEquals(migration.consumerPath(), row.consumerPath(), migration.id());
      assertEquals("proposed-supported", row.classification(), migration.id());
      assertEquals("project::network-protocols@0.0.1-SNAPSHOT", row.artifact(), migration.id());
      assertEquals("compile+runtime;api-only-jdeps-enforced", row.closure(), migration.id());
      assertEquals("-", row.remediation(), migration.id());
      assertEquals("PROPOSED", row.status(), migration.id());
      assertEquals("RESOLVED", migration.providerState(), migration.id());
      assertEquals("MIGRATED", migration.consumerState(), migration.id());
      assertEquals(
          migration.purpose().equals("leios-observation-session") ? "DEFERRED" : "NOT-APPLICABLE",
          migration.wireState(),
          migration.id());
      assertTrue(Files.isRegularFile(root.resolve(migration.providerSource())), migration.id());
      assertFalse(Files.exists(root.resolve(migration.consumerPath())), migration.id());
      assertTrue(
          adoptions.add(
              new Adoption(
                  migration.consumerOwner(),
                  migration.consumerProject(),
                  migration.consumerPath(),
                  migration.purpose())),
          migration.id());
    }

    List<CensusRow> familyRows =
        census.values().stream()
            .filter(NetworkProviderMigrationLedgerTest::isDownstream)
            .filter(row -> FAMILIES.containsKey(row.purpose()))
            .toList();
    assertEquals(84, familyRows.size());
    assertEquals(
        Map.of("bitgongjakso", 15L, "kalxas", 69L), counts(familyRows, CensusRow::consumerOwner));
    assertEquals(
        Map.of("relay-runtime", 15L, "bean-index", 18L, "sentry-protocol", 51L),
        counts(familyRows, CensusRow::consumerProject));
    assertEquals(
        Map.of(
            "inbound-n2n-listener", 16L,
            "n2n-responder-session", 21L,
            "leios-observation-session", 8L,
            "outbound-n2n-capture-transport", 24L,
            "peer-delivery-observer", 7L,
            "peer-selection-runtime", 7L,
            "txsubmission2-wire-sizes", 1L),
        counts(familyRows, CensusRow::purpose));

    for (CensusRow row : familyRows) {
      Family family = FAMILIES.get(row.purpose());
      assertTrue(
          row.providerSymbol().equals(family.top())
              || row.providerSymbol().startsWith(family.top() + "."),
          row.id());
      assertEquals(family.source(), row.providerSource(), row.id());
      assertEquals("proposed-supported", row.classification(), row.id());
      assertEquals("PROPOSED", row.status(), row.id());
      assertTrue(
          adoptions.contains(
              new Adoption(
                  row.consumerOwner(), row.consumerProject(), row.consumerPath(), row.purpose())),
          row.id());
    }

    for (CensusRow row : census.values()) {
      if (!row.providerProject().equals(NETWORK_PROTOCOLS)) {
        continue;
      }
      assertFalse(HISTORICAL_PURPOSES.contains(row.purpose()), row.id());
      assertFalse(isHistoricalImplementation(row), row.id());
    }
  }

  private static boolean isDownstream(CensusRow row) {
    return row.providerProject().equals(NETWORK_PROTOCOLS)
        && Set.of("bitgongjakso", "kalxas").contains(row.consumerOwner());
  }

  private static boolean isHistoricalImplementation(CensusRow row) {
    String symbol = row.providerSymbol();
    return symbol.matches(
            ".*\\.(Responders|RelayServer|KeepAliveServer|BlockFetchServer|ChainSyncServer|"
                + "PeerSharingServer|TxSubmission2Server)$")
        || symbol.matches(".*\\.(PeerSelectionLoop|MutablePeerMetrics)$")
        || symbol.contains(".leios.");
  }

  private static Family familyForSymbol(CensusRow row) {
    List<Family> matches =
        FAMILIES.values().stream()
            .filter(
                family ->
                    row.providerSymbol().equals(family.top())
                        || row.providerSymbol().startsWith(family.top() + "."))
            .toList();
    assertTrue(matches.size() <= 1, row.id());
    return matches.isEmpty() ? null : matches.getFirst();
  }

  private static Map<String, CensusRow> censusRows(Path path) throws IOException {
    Map<String, String[]> parsed = strictTsv(path, CENSUS_HEADER);
    Map<String, CensusRow> rows = new LinkedHashMap<>();
    parsed.forEach(
        (id, fields) ->
            rows.put(
                id,
                new CensusRow(
                    fields[0],
                    fields[2],
                    fields[3],
                    fields[4],
                    fields[5],
                    fields[6],
                    fields[7],
                    fields[8],
                    fields[9],
                    fields[10],
                    fields[11],
                    fields[13],
                    fields[15],
                    fields[17])));
    return rows;
  }

  private static Map<String, LedgerRow> ledgerRows(Path path) throws IOException {
    Map<String, String[]> parsed = strictTsv(path, LEDGER_HEADER);
    Map<String, LedgerRow> rows = new LinkedHashMap<>();
    parsed.forEach(
        (id, fields) ->
            rows.put(
                id,
                new LedgerRow(
                    fields[0],
                    fields[1],
                    fields[2],
                    fields[3],
                    fields[4],
                    fields[5],
                    fields[6],
                    fields[7],
                    fields[8],
                    fields[9],
                    fields[10])));
    return rows;
  }

  private static Map<String, String[]> strictTsv(Path path, List<String> expectedHeader)
      throws IOException {
    String text = Files.readString(path);
    assertTrue(text.endsWith("\n"), path + " lacks a final newline");
    assertFalse(text.contains("\r") || text.indexOf('\u0000') >= 0, path + " contains CR or NUL");
    String[] lines = text.split("\n", -1);
    assertEquals(expectedHeader, List.of(lines[0].split("\t", -1)), path + " header");

    Map<String, String[]> rows = new LinkedHashMap<>();
    String previous = null;
    for (int index = 1; index < lines.length - 1; index++) {
      String[] fields = lines[index].split("\t", -1);
      assertEquals(expectedHeader.size(), fields.length, path + ":" + (index + 1));
      for (String field : fields) {
        assertFalse(field.isEmpty(), path + ":" + (index + 1));
      }
      assertTrue(previous == null || previous.compareTo(fields[0]) < 0, fields[0]);
      assertTrue(rows.put(fields[0], fields) == null, fields[0]);
      previous = fields[0];
    }
    return rows;
  }

  private static <T> Map<String, Long> counts(Collection<T> rows, Function<T, String> classifier) {
    return rows.stream()
        .collect(Collectors.groupingBy(classifier, TreeMap::new, Collectors.counting()));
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

  private record Family(String top, String source) {}

  private record Adoption(
      String consumerOwner, String consumerProject, String consumerPath, String purpose) {}

  private record CensusRow(
      String id,
      String baseSha,
      String consumerOwner,
      String consumerProject,
      String consumerPath,
      String providerProject,
      String providerSymbol,
      String providerSource,
      String classification,
      String purpose,
      String artifact,
      String closure,
      String remediation,
      String status) {}

  private record LedgerRow(
      String id,
      String baseSha,
      String purpose,
      String providerTop,
      String providerSource,
      String providerState,
      String consumerState,
      String wireState,
      String consumerOwner,
      String consumerProject,
      String consumerPath) {}
}
