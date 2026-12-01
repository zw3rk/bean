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
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.stream.Collectors;
import org.junit.jupiter.api.Test;

/**
 * Pins the two public architecture manifests against the real source tree.
 *
 * <p>Both manifests are provider-only: they describe the surface <em>this</em> repository offers and
 * carry no consumer identity, module layout, or consumer source path. The properties asserted here
 * are therefore stated in provider terms — every declared symbol resolves to a tracked file inside
 * the module that claims it, every enumeration value comes from a legal set, the pinned base commit
 * is uniform, ids are unique and sorted, and the migration ledger's seams are exactly the census
 * rows for those seams' top-level symbols.
 *
 * <p>Three properties of the earlier combined-inventory version have no provider-side equivalent and
 * are deliberately gone rather than weakened: the per-owner and per-consumer-project row counts, the
 * per-adoption-site uniqueness of (owner, project, path, purpose), and the assertion that each
 * consumer path is absent from this checkout. All three asserted things about the <em>consumers</em>
 * and belong to the owner repositories' own manifests. What they protected on this side — that the
 * census and the ledger agree, and that both agree with the tracked tree — is preserved and extended
 * below: source resolution, provider-project containment, and group consistency now apply to all 623
 * census rows, where the owner-scoped version only reached the 84 rows carrying a downstream owner
 * tag.
 */
final class NetworkProviderMigrationLedgerTest {

  private static final String CENSUS_PATH = "config/architecture/bean-provider-api.tsv";
  private static final String LEDGER_PATH = "config/architecture/bean-provider-migration.tsv";

  private static final List<String> CENSUS_HEADER =
      List.of(
          "id",
          "kind",
          "base_sha",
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
          "purpose", "base_sha", "provider_top", "provider_source", "provider_state", "wire_state");

  private static final String NETWORK_PROTOCOLS = "network-protocols";
  private static final String CURRENT_BASE = "e5879a0517b48a499eeba751a0cf5df6bdeee076";
  private static final String ARTIFACT_VERSION = "0.0.1-SNAPSHOT";
  private static final String PROVIDER_PACKAGE = "com.zw3rk.bean.";
  /** Rows whose provider is the build itself rather than a module symbol. */
  private static final String BUILD_PROVIDER = "gradle";

  private static final String NONE = "-";

  /** The neutral seams R12 resolved, and the top-level symbol plus file that carries each one. */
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

  /**
   * How many distinct symbols each seam exposes: the top-level type plus the nested types reachable
   * through its signature. This is the provider-side stand-in for the removed per-consumer adoption
   * counts — it pins the exposed surface rather than who consumes it.
   */
  private static final Map<String, Long> FAMILY_SURFACE =
      Map.of(
          "inbound-n2n-listener", 7L,
          "n2n-responder-session", 8L,
          "leios-observation-session", 5L,
          "outbound-n2n-capture-transport", 18L,
          "peer-delivery-observer", 3L,
          "peer-selection-runtime", 7L,
          "txsubmission2-wire-sizes", 1L);

  /** Purposes retired by R12; a network-protocols row must never carry one again. */
  private static final Set<String> HISTORICAL_PURPOSES =
      Set.of(
          "api-signature-adapter-required",
          "leios-observation-seam",
          "leios-wire-projection",
          "internal-implementation-not-api");

  private static final Set<String> KINDS =
      Set.of("type", "closure", "artifact", "native", "service", "meta");
  private static final Set<String> CLASSIFICATIONS =
      Set.of(
          "proposed-supported",
          "current-closure",
          "adapter-needed",
          "overapproximation",
          "proposal-only",
          "required");
  private static final Set<String> STATUSES =
      Set.of("PROPOSED", "BLOCKED-D06", "OVERAPPROXIMATION");

  @Test
  void ledgerSeamsAreExactlyTheCensusTopSymbolsWithoutStabilizingLeiosWire() throws IOException {
    Path root = repositoryRoot();
    Map<String, CensusRow> census = censusRows(root.resolve(CENSUS_PATH));
    Map<String, LedgerRow> ledger = ledgerRows(root.resolve(LEDGER_PATH));

    // The ledger's seams are exactly the seams the census declares a top-symbol row for, one row
    // each. Neither side may carry a seam the other does not.
    Map<String, CensusRow> tops = new LinkedHashMap<>();
    for (CensusRow row : census.values()) {
      Family family = FAMILIES.get(row.purpose());
      if (row.kind().equals("type") && family != null && row.providerSymbol().equals(family.top())) {
        assertTrue(tops.put(row.purpose(), row) == null, row.id());
      }
    }
    assertEquals(7, ledger.size());
    assertEquals(FAMILIES.keySet(), ledger.keySet());
    assertEquals(FAMILIES.keySet(), tops.keySet());

    for (LedgerRow seam : ledger.values()) {
      CensusRow row = tops.get(seam.purpose());
      Family family = FAMILIES.get(seam.purpose());
      assertEquals(CURRENT_BASE, seam.baseSha(), seam.purpose());
      assertEquals(seam.baseSha(), row.baseSha(), seam.purpose());
      assertEquals(family.top(), seam.providerTop(), seam.purpose());
      assertEquals(family.source(), seam.providerSource(), seam.purpose());
      assertEquals(seam.providerTop(), row.providerSymbol(), seam.purpose());
      assertEquals(seam.providerSource(), row.providerSource(), seam.purpose());
      assertEquals(NETWORK_PROTOCOLS, row.providerProject(), seam.purpose());
      assertEquals("proposed-supported", row.classification(), seam.purpose());
      assertEquals(artifactOf(NETWORK_PROTOCOLS), row.artifact(), seam.purpose());
      assertEquals("compile+runtime;api-only-jdeps-enforced", row.closure(), seam.purpose());
      assertEquals(NONE, row.remediation(), seam.purpose());
      assertEquals("PROPOSED", row.status(), seam.purpose());
      assertEquals("RESOLVED", seam.providerState(), seam.purpose());
      // The Leios observation seam is API-settled and wire-unsettled; every other seam has no wire
      // contract of its own. Losing this distinction would silently promise a stable Leios wire.
      assertEquals(
          seam.purpose().equals("leios-observation-session") ? "DEFERRED" : "NOT-APPLICABLE",
          seam.wireState(),
          seam.purpose());
      assertTrue(Files.isRegularFile(root.resolve(seam.providerSource())), seam.purpose());
    }

    // Every seam member resolves to the seam's own top-level file, and the seam's exposed surface is
    // exactly the pinned size.
    List<CensusRow> familyRows =
        census.values().stream()
            .filter(row -> row.kind().equals("type"))
            .filter(row -> FAMILIES.containsKey(row.purpose()))
            .toList();
    assertEquals(49, familyRows.size());
    for (CensusRow row : familyRows) {
      Family family = FAMILIES.get(row.purpose());
      assertTrue(
          row.providerSymbol().equals(family.top())
              || row.providerSymbol().startsWith(family.top() + "."),
          row.id());
      assertEquals(family.source(), row.providerSource(), row.id());
      assertEquals("proposed-supported", row.classification(), row.id());
      assertEquals("PROPOSED", row.status(), row.id());
    }
    Map<String, Long> surface =
        familyRows.stream()
            .map(CensusRow::providerSymbol)
            .distinct()
            .collect(
                Collectors.groupingBy(
                    NetworkProviderMigrationLedgerTest::seamOfSymbol,
                    TreeMap::new,
                    Collectors.counting()));
    assertEquals(FAMILY_SURFACE, surface);

    // A symbol nested under a seam top must carry that seam's purpose, and a seam purpose must never
    // be attached to a symbol outside its top. Both directions in one assertion.
    for (CensusRow row : census.values()) {
      if (!row.kind().equals("type")) {
        continue;
      }
      assertEquals(
          seamOfSymbol(row.providerSymbol()),
          FAMILIES.containsKey(row.purpose()) ? row.purpose() : null,
          row.id());
    }

    // R12 removed the adapter/projection purposes and the server-implementation rows from the
    // network-protocols surface; neither may come back.
    for (CensusRow row : census.values()) {
      if (!row.providerProject().equals(NETWORK_PROTOCOLS)) {
        continue;
      }
      assertFalse(HISTORICAL_PURPOSES.contains(row.purpose()), row.id());
      assertFalse(isHistoricalImplementation(row), row.id());
    }
  }

  @Test
  void providerCensusIsSelfConsistentAndResolvesToTheTrackedSourceTree() throws IOException {
    Path root = repositoryRoot();
    Map<String, CensusRow> census = censusRows(root.resolve(CENSUS_PATH));
    assertEquals(625, census.size());

    Map<String, List<CensusRow>> groups = new LinkedHashMap<>();
    for (CensusRow row : census.values()) {
      assertTrue(KINDS.contains(row.kind()), row.id());
      assertTrue(CLASSIFICATIONS.contains(row.classification()), row.id());
      assertTrue(STATUSES.contains(row.status()), row.id());
      assertEquals(CURRENT_BASE, row.baseSha(), row.id());
      assertEquals("lockstep-0.x", row.compatibility(), row.id());
      assertEquals("D-02A", row.decision(), row.id());

      String project = row.providerProject();
      if (project.equals(NONE)) {
        // The pinned-census anchor row names no provider surface of its own.
        assertEquals("meta", row.kind(), row.id());
        assertEquals(NONE, row.providerSymbol(), row.id());
        assertEquals(NONE, row.providerSource(), row.id());
      } else if (project.equals(BUILD_PROVIDER)) {
        assertTrue(Files.isRegularFile(root.resolve(row.providerSource())), row.id());
      } else {
        // A provider project must be a module of this repository, and its declared source must live
        // inside that module. This is what structurally keeps a foreign path out of the manifest,
        // without the manifest having to name anything foreign.
        assertTrue(Files.isRegularFile(root.resolve(project).resolve("build.gradle.kts")), row.id());
        assertTrue(row.providerSource().startsWith(project + "/"), row.id());
        if (row.kind().equals("native")) {
          // A native binding names the tree that declares it, which may be a package directory.
          assertTrue(Files.exists(root.resolve(row.providerSource())), row.id());
        } else {
          assertTrue(Files.isRegularFile(root.resolve(row.providerSource())), row.id());
        }
        if (isJavaSymbol(row)) {
          // Every declared symbol lives in this repository's package space and resolves to the file
          // that declares its top-level class.
          assertTrue(row.providerSymbol().startsWith(PROVIDER_PACKAGE), row.id());
          String topLevel = topLevelClass(row.providerSymbol());
          assertNotNull(topLevel, row.id());
          assertEquals(
              topLevel + ".java", Path.of(row.providerSource()).getFileName().toString(), row.id());
        }
      }
      assertTrue(row.artifact().equals(NONE) || row.artifact().equals(artifactOf(project)), row.id());

      groups
          .computeIfAbsent(
              row.kind() + " " + project + " " + row.providerSymbol(), key -> new ArrayList<>())
          .add(row);
    }

    // One provider fact may have been measured more than one way, so a symbol can carry several
    // rows. Those rows must differ ONLY in how the reference was detected (`evidence`) or whether
    // the api-only jdeps enforcement covered that edge (`closure`); every other column must agree.
    long multi = 0;
    for (Map.Entry<String, List<CensusRow>> entry : groups.entrySet()) {
      List<CensusRow> rows = entry.getValue();
      if (rows.size() == 1) {
        continue;
      }
      multi += 1;
      CensusRow first = rows.getFirst();
      for (CensusRow row : rows) {
        assertEquals(first.providerSource(), row.providerSource(), entry.getKey());
        assertEquals(first.classification(), row.classification(), entry.getKey());
        assertEquals(first.purpose(), row.purpose(), entry.getKey());
        assertEquals(first.artifact(), row.artifact(), entry.getKey());
        assertEquals(first.remediation(), row.remediation(), entry.getKey());
        assertEquals(first.status(), row.status(), entry.getKey());
      }
    }
    // 573 distinct (kind, project, symbol) facts, 48 of which were measured more than one way.
    assertEquals(573, groups.size());
    assertEquals(48, multi);
  }

  private static boolean isJavaSymbol(CensusRow row) {
    return row.kind().equals("type") || row.kind().equals("closure");
  }

  private static String artifactOf(String project) {
    return "project::" + project + "@" + ARTIFACT_VERSION;
  }

  /** The seam a symbol belongs to, or {@code null} when it is outside every seam. */
  private static String seamOfSymbol(String symbol) {
    String found = null;
    for (Map.Entry<String, Family> entry : FAMILIES.entrySet()) {
      String top = entry.getValue().top();
      if (symbol.equals(top) || symbol.startsWith(top + ".")) {
        assertTrue(found == null, symbol);
        found = entry.getKey();
      }
    }
    return found;
  }

  /** The first capitalised segment of a dotted symbol: its top-level class. */
  private static String topLevelClass(String symbol) {
    for (String part : symbol.split("\\.", -1)) {
      if (!part.isEmpty() && Character.isUpperCase(part.charAt(0))) {
        return part;
      }
    }
    return null;
  }

  private static boolean isHistoricalImplementation(CensusRow row) {
    String symbol = row.providerSymbol();
    return symbol.matches(
            ".*\\.(Responders|RelayServer|KeepAliveServer|BlockFetchServer|ChainSyncServer|"
                + "PeerSharingServer|TxSubmission2Server)$")
        || symbol.matches(".*\\.(PeerSelectionLoop|MutablePeerMetrics)$")
        || symbol.contains(".leios.");
  }

  private static Map<String, CensusRow> censusRows(Path path) throws IOException {
    Map<String, String[]> parsed = strictTsv(path, CENSUS_HEADER);
    Map<String, CensusRow> rows = new LinkedHashMap<>();
    parsed.forEach(
        (id, f) ->
            rows.put(
                id,
                new CensusRow(
                    f[0], f[1], f[2], f[3], f[4], f[5], f[6], f[7], f[8], f[9], f[10], f[11], f[12],
                    f[13], f[14])));
    return rows;
  }

  private static Map<String, LedgerRow> ledgerRows(Path path) throws IOException {
    Map<String, String[]> parsed = strictTsv(path, LEDGER_HEADER);
    Map<String, LedgerRow> rows = new LinkedHashMap<>();
    parsed.forEach(
        (purpose, f) -> rows.put(purpose, new LedgerRow(f[0], f[1], f[2], f[3], f[4], f[5])));
    return rows;
  }

  /**
   * Parses one manifest. A leading {@code #} block documents what the file is and what it omits; it
   * is required, and no comment may appear once the header row has been read. Rows are keyed by
   * their first column, which must be unique and strictly ascending.
   */
  private static Map<String, String[]> strictTsv(Path path, List<String> expectedHeader)
      throws IOException {
    String text = Files.readString(path);
    assertTrue(text.endsWith("\n"), path + " lacks a final newline");
    assertFalse(text.contains("\r") || text.indexOf(0) >= 0, path + " contains CR or NUL");
    assertTrue(text.startsWith("#"), path + " lacks its leading provenance comment");
    String[] lines = text.split("\n", -1);

    int cursor = 0;
    while (cursor < lines.length && lines[cursor].startsWith("#")) {
      cursor += 1;
    }
    assertEquals(expectedHeader, List.of(lines[cursor].split("\t", -1)), path + " header");

    Map<String, String[]> rows = new LinkedHashMap<>();
    String previous = null;
    for (int index = cursor + 1; index < lines.length - 1; index++) {
      assertFalse(lines[index].startsWith("#"), path + ":" + (index + 1) + " comment after header");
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

  private static Path repositoryRoot() {
    Path cursor = Path.of("").toAbsolutePath();
    while (cursor != null) {
      if (Files.isRegularFile(cursor.resolve(CENSUS_PATH))) {
        return cursor;
      }
      cursor = cursor.getParent();
    }
    throw new IllegalStateException("cannot locate repository root");
  }

  private record Family(String top, String source) {}

  private record CensusRow(
      String id,
      String kind,
      String baseSha,
      String providerProject,
      String providerSymbol,
      String providerSource,
      String classification,
      String purpose,
      String artifact,
      String compatibility,
      String closure,
      String evidence,
      String remediation,
      String decision,
      String status) {}

  private record LedgerRow(
      String purpose,
      String baseSha,
      String providerTop,
      String providerSource,
      String providerState,
      String wireState) {}
}
