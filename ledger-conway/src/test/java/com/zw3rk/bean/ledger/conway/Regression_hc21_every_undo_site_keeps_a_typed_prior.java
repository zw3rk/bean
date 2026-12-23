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

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.TreeSet;
import java.util.concurrent.ConcurrentHashMap;
import java.util.regex.Pattern;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * HC21 completeness: every one of {@code LedgerState}'s undo sites ({@code recordUndo} and {@code
 * recordUndoOnNewestFrame}) must leave a typed prior, or a past-point view silently reads the
 * value after the block instead of the value at its point.
 *
 * <p>Runs every ledger-conway test that journals blocks, plus {@link
 * Hc21UndoSiteScenarios}, with the pin self-check on ({@code LedgerState.pinSelfCheck}): before
 * each block the state is recorded, after it a fresh pin at the block's parent must reproduce that
 * record exactly (checkpoint bytes and stake maps), and a bounded set of held pins is re-checked
 * after every block and rollback. It then requires that the probe saw every undo site listed in the
 * source, so a new site that no test reaches fails here until a scenario covers it.
 */
final class Regression_hc21_every_undo_site_keeps_a_typed_prior {

  private static final Path SOURCE =
      Path.of("src/main/java/com/zw3rk/bean/ledger/conway/LedgerState.java");

  /** {@code LedgerState.java:<line>} of every undo call in the source. */
  static Set<String> sourceSites() throws IOException {
    List<String> lines = Files.readAllLines(SOURCE);
    Set<String> sites = new TreeSet<>();
    Pattern call = Pattern.compile("(?<![\\w.])(recordUndo|recordUndoOnNewestFrame)\\(");
    for (int i = 0; i < lines.size(); i++) {
      String l = lines.get(i);
      String t = l.trim();
      if (call.matcher(l).find()
          && !t.startsWith("private void recordUndo")
          && !t.startsWith("*")
          && !t.startsWith("//")) {
        sites.add("LedgerState.java:" + (i + 1));
      }
    }
    return sites;
  }

  /** The ledger-conway test classes that enable the journal (they fold journaled blocks). */
  static List<String> journaledTestClasses() throws IOException {
    Path root = Path.of("src/test/java");
    List<String> out = new ArrayList<>();
    try (Stream<Path> files = Files.walk(root)) {
      for (Path f : files.filter(p -> p.toString().endsWith(".java")).toList()) {
        String text = Files.readString(f);
        String name = f.getFileName().toString();
        if (text.contains("enableJournal") && !name.startsWith("Regression_hc21_every_undo_site")) {
          String rel = root.relativize(f).toString();
          out.add(rel.substring(0, rel.length() - ".java".length()).replace('/', '.'));
        }
      }
    }
    out.add(Hc21UndoSiteScenarios.class.getName());
    return out;
  }

  private record Launched(long succeeded, long failures, String failed) {}

  /**
   * Run {@code classes} on the JUnit Platform launcher in this JVM. Reflective: the launcher is on
   * the test runtime classpath only, and adding it to the compile classpath would change the
   * locked dependency set for one test.
   */
  private static Launched launch(List<String> classes) {
    try {
      Class<?> selectors = Class.forName("org.junit.platform.engine.discovery.DiscoverySelectors");
      java.lang.reflect.Method selectClass = selectors.getMethod("selectClass", String.class);
      List<Object> selected = new ArrayList<>();
      for (String cls : classes) {
        selected.add(selectClass.invoke(null, cls));
      }
      Class<?> builderType =
          Class.forName("org.junit.platform.launcher.core.LauncherDiscoveryRequestBuilder");
      Object builder = builderType.getMethod("request").invoke(null);
      builderType.getMethod("selectors", List.class).invoke(builder, selected);
      Object request = builderType.getMethod("build").invoke(builder);
      Class<?> requestType = Class.forName("org.junit.platform.launcher.LauncherDiscoveryRequest");
      Class<?> listenerType = Class.forName("org.junit.platform.launcher.TestExecutionListener");
      Class<?> launcherType = Class.forName("org.junit.platform.launcher.Launcher");
      Object launcher =
          Class.forName("org.junit.platform.launcher.core.LauncherFactory")
              .getMethod("create")
              .invoke(null);
      Class<?> summaryListenerType =
          Class.forName("org.junit.platform.launcher.listeners.SummaryGeneratingListener");
      Object listener = summaryListenerType.getConstructor().newInstance();
      Object listeners = java.lang.reflect.Array.newInstance(listenerType, 1);
      java.lang.reflect.Array.set(listeners, 0, listener);
      launcherType
          .getMethod("execute", requestType, listeners.getClass())
          .invoke(launcher, request, listeners);
      Object summary = summaryListenerType.getMethod("getSummary").invoke(listener);
      Class<?> summaryType =
          Class.forName("org.junit.platform.launcher.listeners.TestExecutionSummary");
      long succeeded = (long) summaryType.getMethod("getTestsSucceededCount").invoke(summary);
      long failures = (long) summaryType.getMethod("getTotalFailureCount").invoke(summary);
      StringBuilder failed = new StringBuilder();
      Class<?> failureType =
          Class.forName("org.junit.platform.launcher.listeners.TestExecutionSummary$Failure");
      Class<?> identifierType = Class.forName("org.junit.platform.launcher.TestIdentifier");
      for (Object f : (List<?>) summaryType.getMethod("getFailures").invoke(summary)) {
        Object id = failureType.getMethod("getTestIdentifier").invoke(f);
        failed
            .append(identifierType.getMethod("getUniqueId").invoke(id))
            .append(": ")
            .append(failureType.getMethod("getException").invoke(f))
            .append('\n');
      }
      return new Launched(succeeded, failures, failed.toString());
    } catch (ReflectiveOperationException e) {
      throw new IllegalStateException("cannot launch the journaled tests", e);
    }
  }

  @Test
  @Timeout(1200)
  void everyUndoSiteIsReachedAndEveryPinReadsItsRecordedState() throws IOException {
    Set<String> expected = sourceSites();
    // DEBUG-EPOCHSTATE gate 1 adds the two DRep-anchor undo sites (putDRepAnchor,
    // removeDRepAnchor);
    // the W51A retired-pool reap record (#6379) adds one more.
    assertEquals(53, expected.size(), "the undo sites in LedgerState: " + expected);
    Set<String> seen = ConcurrentHashMap.newKeySet();
    boolean priorCheck = LedgerState.pinSelfCheck;
    LedgerState.pinSelfCheckFailures.clear();
    long checksBefore = LedgerState.pinSelfChecks.get();
    LedgerState.undoSiteProbe =
        site -> seen.add("LedgerState.java:" + site.substring(site.indexOf(':') + 1));
    LedgerState.pinSelfCheck = true;
    Launched run;
    try {
      run = launch(journaledTestClasses());
    } finally {
      LedgerState.undoSiteProbe = null;
      LedgerState.pinSelfCheck = priorCheck;
    }
    assertTrue(
        LedgerState.pinSelfCheckFailures.isEmpty(),
        "pin self-check failures: " + LedgerState.pinSelfCheckFailures + "\nin:\n" + run.failed());
    assertEquals(0, run.failures(), "journaled tests under the self-check:\n" + run.failed());
    assertTrue(run.succeeded() > 100, "ran " + run.succeeded());
    long checks = LedgerState.pinSelfChecks.get() - checksBefore;
    System.out.println(
        "HC21 self-check: "
            + checks
            + " pin checks, "
            + LedgerState.pinSelfCheckInvalidations.get()
            + " histories forgotten after a mutation outside a block frame");
    Set<String> missing = new TreeSet<>(expected);
    missing.removeAll(seen);
    assertTrue(
        missing.isEmpty(),
        "undo sites no pin verified in a journaled test: "
            + missing
            + " (pin checks "
            + checks
            + ")");
    assertTrue(checks >= 100, "pin checks ran: " + checks);
  }
}
