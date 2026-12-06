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
package com.zw3rk.bean.node;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.List;
import java.util.Set;
import java.util.TreeSet;
import java.util.stream.Collectors;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;

/**
 * Architecture guardrails — build-breaking tests that enforce ADR-0008 (native access confined) and
 * ADR-0009 (consensus isolation).
 *
 * <p><b>These were rewritten because they were checking nothing (BEAN-AR-20260818-39).</b> They used
 * ArchUnit over compiled classes, and ArchUnit 1.3.0's bundled ASM cannot parse Java 25 class files
 * (major version 69): it imported <em>zero</em> classes from a directory holding 627 of them, through
 * every API form, and {@code allowEmptyShould(true)} turned that into a green. So both ADRs have been
 * unenforced since the Java 25 toolchain landed, and the finding's "vacuous after a clean" was
 * optimistic — they were vacuous on a fully built tree.
 *
 * <p>Upgrading ArchUnit is not available here (network fetch plus lockfile and
 * verification-metadata churn, which the offline strict-verification posture blocks), so these scan
 * <b>sources</b> instead. That is a real substitute for these two rules specifically: a Java source
 * cannot reference a type without naming it, by import or by fully-qualified use, and both are
 * audited below. It does not see transitive or reflective dependencies, which is stated here rather
 * than implied.
 *
 * <p>Every check asserts its input is non-empty first. An architecture rule that holds over nothing
 * is the defect being fixed, not a pass.
 */
class ArchitectureTest {

  private static final String CONSENSUS_PKG = "com.zw3rk.bean.consensus";
  private static final String NETWORK_PKG = "com.zw3rk.bean.network";
  private static final String SODIUM_PKG = "com.zw3rk.bean.crypto.sodium";
  private static final String LEIOS_DEMO_PKG = "com.zw3rk.bean.network.protocols.leios.demo";

  /** Repo root, found by walking up to the settings file rather than assuming a working directory. */
  private static Path repoRoot() {
    Path p = Paths.get("").toAbsolutePath();
    for (Path c = p; c != null; c = c.getParent()) {
      if (Files.isRegularFile(c.resolve("settings.gradle.kts"))) {
        return c;
      }
    }
    throw new AssertionError("could not locate the repository root above " + p);
  }

  /** Every main-source Java file of {@code module}; fails rather than returning an empty list. */
  private static List<Path> mainSources(Path root, String module) {
    Path dir = root.resolve(module).resolve("src/main/java");
    assertTrue(Files.isDirectory(dir), () -> "not a source directory: " + dir);
    try (Stream<Path> s = Files.walk(dir)) {
      List<Path> files =
          s.filter(f -> f.toString().endsWith(".java")).collect(Collectors.toList());
      assertTrue(!files.isEmpty(), () -> "no Java sources under " + dir + " — the rule would be vacuous");
      return files;
    } catch (IOException e) {
      throw new UncheckedIOException(e);
    }
  }

  private static boolean references(Path file, String pkg) {
    try {
      // Import or fully-qualified use; a name-clash dodge by FQN is still a dependency. This is the
      // same both-forms audit the node-diagnostics consumer gate performs.
      return Files.readString(file, StandardCharsets.UTF_8).contains(pkg + ".");
    } catch (IOException e) {
      throw new UncheckedIOException(e);
    }
  }

  /** ADR-0009: ledger-conway must not reference consensus classes (the dependency runs downward). */
  @Test
  void consensusDoesNotLeakIntoLedgerConway() {
    Path root = repoRoot();
    List<Path> sources = mainSources(root, "ledger-conway");
    List<String> offenders =
        sources.stream()
            .filter(f -> references(f, CONSENSUS_PKG))
            .map(f -> root.relativize(f).toString())
            .sorted()
            .collect(Collectors.toList());
    assertEquals(
        List.of(),
        offenders,
        "ADR-0009: ledger-conway must not depend on consensus — the dependency runs downward only");
  }

  /**
   * F5a: consensus must not reference the pre-freeze Leios demo wire.
   *
   * <p>{@code leios/demo} is explicitly unstable — the provider facade "intentionally does not
   * stabilize the working Leios message-record hierarchy" ({@code
   * api/LeiosObservationSession.java:52}) and ADR-0035 gates its byte codecs on the CDDL freeze.
   * Until 61da2b98c those records sat in consensus METHOD SIGNATURES ({@code LeiosEbTx},
   * {@code LeiosVoteTally}), so testnet format churn reached into a core module's API. They were
   * replaced by the consensus-owned {@code CastVote} record and a conversion at the node-app
   * boundary.
   *
   * <p>This rule exists because nothing else can catch the regression. The
   * dependency-direction gate reasons about MODULE edges, and {@code consensus →
   * network-protocols} is entirely legitimate — the demo package is a sub-package of a dependency
   * consensus is supposed to have. Only a package-level rule distinguishes them.
   */
  @Test
  void leiosDemoWireDoesNotLeakIntoConsensus() {
    Path root = repoRoot();
    List<String> offenders =
        mainSources(root, "consensus").stream()
            .filter(f -> references(f, LEIOS_DEMO_PKG))
            .map(f -> root.relativize(f).toString())
            .sorted()
            .collect(Collectors.toList());
    assertEquals(
        List.of(),
        offenders,
        "F5a: consensus must not import "
            + LEIOS_DEMO_PKG
            + " — it is pre-freeze testnet wire (ADR-0035). Convert at the node-app boundary into a"
            + " consensus-owned record, as LeiosProducerService.RbContext.castOf does for CastVote.");
  }

  /**
   * AR4-14c: ledger-conway must not depend on the network layer either — the ledger is below both
   * consensus and network in the DAG. (The consensus→network edge for wire/domain types is a
   * separate, known upward edge, documented in lode/decisions; this rule guards the ledger, which
   * has no such dependency and must not grow one.)
   */
  @Test
  void networkDoesNotLeakIntoLedgerConway() {
    Path root = repoRoot();
    List<Path> sources = mainSources(root, "ledger-conway");
    assertTrue(!sources.isEmpty(), "precondition: ledger-conway has main sources to check");
    List<String> offenders =
        sources.stream()
            .filter(f -> references(f, NETWORK_PKG))
            .map(f -> root.relativize(f).toString())
            .sorted()
            .collect(Collectors.toList());
    assertEquals(
        List.of(),
        offenders,
        "AR4-14c: ledger-conway must not depend on the network layer — the dependency runs downward");
  }

  /**
   * ADR-0008: crypto-ffi-sodium is a leaf, and the set of modules reaching its native binding is
   * pinned in both directions.
   *
   * <p>The old rule's javadoc claimed "only node-app and storage may use it". Both halves were wrong
   * — {@code storage} does not reference it at all and three other modules do — which is precisely
   * what an unenforceable guard permits. The manifest records the real set with per-module reasons;
   * a new consumer must be added deliberately, and a module that stops using it must be pruned.
   */
  @Test
  void cryptoFfiSodiumConsumersAreExactlyTheDeclaredSet() {
    Path root = repoRoot();
    Path manifest = root.resolve("config/architecture/crypto-sodium-consumers.txt");
    assertTrue(Files.isRegularFile(manifest), () -> "missing manifest: " + manifest);

    Set<String> declared;
    try {
      declared =
          Files.readAllLines(manifest).stream()
              .map(l -> l.replaceAll("#.*$", "").trim())
              .filter(l -> !l.isEmpty())
              .collect(Collectors.toCollection(TreeSet::new));
    } catch (IOException e) {
      throw new UncheckedIOException(e);
    }
    assertTrue(!declared.isEmpty(), "the manifest declares no modules; it cannot vouch for anything");

    Set<String> actual = new TreeSet<>();
    try (Stream<Path> modules = Files.list(root)) {
      for (Path m : modules.filter(Files::isDirectory).collect(Collectors.toList())) {
        Path src = m.resolve("src/main/java");
        if (!Files.isDirectory(src)) {
          continue;
        }
        try (Stream<Path> s = Files.walk(src)) {
          if (s.filter(f -> f.toString().endsWith(".java")).anyMatch(f -> references(f, SODIUM_PKG))) {
            actual.add(m.getFileName().toString());
          }
        }
      }
    } catch (IOException e) {
      throw new UncheckedIOException(e);
    }
    assertTrue(!actual.isEmpty(), "found no consumer at all — the scan is broken, not the tree");

    assertEquals(
        declared,
        actual,
        "ADR-0008: the modules reaching "
            + SODIUM_PKG
            + " must match config/architecture/crypto-sodium-consumers.txt exactly. Adding a"
            + " consumer widens native-access reach and must be a reviewed edit; a declared module"
            + " that no longer uses it must be pruned, or the manifest stops describing anything.");
  }

  /**
   * DEF-6a/#125 invariant: no unbudgeted network read may run inside {@code selectionMonitor}.
   * Every {@code .fetchRange(} and {@code .fetchRangeDetailed(} in MultiPeerFollower must be either
   * the PeerSession adapter's delegation (not under the monitor) or inside a {@code
   * budgetedSessionFetch(...)} argument lambda — a new bare fetch under the monitor reintroduces
   * the #125 wedge class (a hung peer holding the monitor freezes the adopted tip → forge-on-fork
   * orphans). If this fails: route the new fetch through budgetedSessionFetch and update the
   * expected count.
   */
  @Test
  void everyMultiPeerFetchRangeIsBudgetedOrTheAdapterDelegation() {
    Path src =
        repoRoot()
            .resolve("node-app/src/main/java/com/zw3rk/bean/node/MultiPeerFollower.java");
    List<String> lines;
    try {
      lines = Files.readAllLines(src, StandardCharsets.UTF_8);
    } catch (IOException e) {
      throw new UncheckedIOException(e);
    }
    int total = 0;
    int justified = 0;
    for (int i = 0; i < lines.size(); i++) {
      String line = lines.get(i);
      // `.fetchRange(` does not match `.fetchRangeDetailed(`: the next character differs.
      boolean fetch = line.contains(".fetchRange(") || line.contains(".fetchRangeDetailed(");
      if (!fetch) {
        continue;
      }
      total++;
      if (line.contains("return blockFetch.fetchRange(")
          || line.contains("return blockFetch.fetchRangeDetailed(")) {
        justified++; // the PeerSession adapter delegation — not under selectionMonitor
        continue;
      }
      for (int j = Math.max(0, i - 8); j < i; j++) {
        if (lines.get(j).contains("budgetedSessionFetch(")) {
          justified++;
          break;
        }
      }
    }
    assertEquals(
        4, total, "a new fetchRange appeared in MultiPeerFollower — see the DEF-6a note");
    assertEquals(total, justified, "every fetchRange must be the adapter delegation or budgeted");
  }

}
