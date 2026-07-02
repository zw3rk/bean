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
package com.zw3rk.bean.index.http.scan;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.math.BigDecimal;
import java.net.URISyntaxException;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.stream.Stream;
import org.junit.jupiter.api.DynamicTest;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestFactory;
import org.opentest4j.AssertionFailedError;

/**
 * Deterministic <b>value-level</b> validation of the cardanoscan-compat surface (task #61). The
 * cardanoscan-parity test asserts only that routes are <em>wired</em> (SHAPE); {@code make
 * scan-diff} checks a hand-picked live entity against cardanoscan.io (an online oracle). This
 * closes the gap with a CI-able <b>golden corpus</b>: a set of hand-authored fixtures under {@code
 * src/test/resources/scan-golden/}, each an {@code {entity, input, expected}} triple whose expected
 * values are hand-computed from the synthetic input (the CLAUDE.md synthetic-ground-truth pattern —
 * no oracle, no network). {@link ScanGoldenScenario} runs the production reshaper over the SAME
 * input and this test asserts <b>partial</b> field-equality against the golden.
 *
 * <p><b>Partial + stub-masked, by design.</b> A golden lists only the fields it pins, and any field
 * currently registered in {@link ScanStubs#registeredKeys()} is <em>skipped</em> — so a fixture
 * never breaks when another agent starts serving a newly-derived field, and <em>un-stubbing</em> a
 * field (removing its key from {@code ScanStubs} + serving it for real) automatically re-enables
 * its golden check with no test edit. Real-oracle goldens (recorded via {@code
 * scripts/scan-capture.sh}) can be dropped into the same directory later; this corpus is the
 * deterministic floor. See lode/research/indexer/scan-golden-vectors.md.
 */
final class ScanGoldenVectorsTest {

  private static final String CORPUS_DIR = "/scan-golden";

  // ---- the corpus, executed --------------------------------------------------------------------

  @TestFactory
  Stream<DynamicTest> goldenVectors() {
    List<Fixture> corpus = loadCorpus();
    assertFalse(corpus.isEmpty(), "no golden fixtures found under " + CORPUS_DIR);
    Set<String> stubs = ScanStubs.registeredKeys();
    return corpus.stream()
        .map(
            fx ->
                DynamicTest.dynamicTest(
                    fx.entity + " / " + fx.name,
                    () -> {
                      Object actual =
                          MiniJson.parse(ScanGoldenScenario.render(fx.entity, fx.input));
                      new Comparator(fx.stubPrefix, stubs, fx.name)
                          .compare(fx.expected, actual, "$");
                    }));
  }

  /** The corpus must exercise every one of the eight cardanoscan reshapers at least once. */
  @Test
  void everyReshaperIsCovered() {
    Set<String> resources = new TreeSet<>();
    for (Fixture fx : loadCorpus()) {
      resources.add(reshaperOf(fx.entity));
    }
    assertEquals(
        Set.of(
            "ScanBlockApi",
            "ScanTxApi",
            "ScanPoolApi",
            "ScanAssetApi",
            "ScanAccountApi",
            "ScanGovApi",
            "ScanNetworkApi",
            "ScanEpochApi"),
        resources,
        "the golden corpus must cover all eight reshapers");
  }

  private static String reshaperOf(String entity) {
    return switch (entity) {
      case "block" -> "ScanBlockApi";
      case "transaction" -> "ScanTxApi";
      case "pool" -> "ScanPoolApi";
      case "asset" -> "ScanAssetApi";
      case "account" -> "ScanAccountApi";
      case "govAction", "drep" -> "ScanGovApi";
      case "networkParams", "networkState" -> "ScanNetworkApi";
      case "epoch" -> "ScanEpochApi";
      default -> throw new IllegalArgumentException("unknown entity: " + entity);
    };
  }

  // ---- the comparison engine, tested directly --------------------------------------------------

  /**
   * A field registered in {@link ScanStubs} is skipped — never a value mismatch — even when the
   * golden pins a deliberately-wrong value for it (this is what keeps partial goldens from breaking
   * when a stubbed field starts being served, and drives the un-stub auto-enable). A NON-stubbed
   * field with a wrong value <em>does</em> fail. Directly exercises the mask + comparator.
   */
  @Test
  void stubbedFieldsAreSkippedButServedFieldsAreCompared() {
    // "block.timestamp" is a live stubbed key; "block.slot" is not.
    assertTrue(ScanStubs.registeredKeys().contains("block.timestamp"));
    assertFalse(ScanStubs.registeredKeys().contains("block.slot"));

    Map<String, Object> actual = new LinkedHashMap<>();
    actual.put("slot", new BigDecimal(1000));
    actual.put("timestamp", MiniJson.NULL);

    Comparator cmp = new Comparator("block", ScanStubs.registeredKeys(), "unit");

    // A wrong value for the stubbed field is skipped (no failure).
    Map<String, Object> okExpected = new LinkedHashMap<>();
    okExpected.put("slot", new BigDecimal(1000));
    okExpected.put(
        "timestamp", "2020-01-01T00:00:00Z"); // deliberately wrong, but stubbed ⇒ skipped
    cmp.compare(okExpected, actual, "$");

    // A wrong value for the served field is a real mismatch.
    Map<String, Object> badExpected = new LinkedHashMap<>();
    badExpected.put("slot", new BigDecimal(999));
    assertThrows(AssertionFailedError.class, () -> cmp.compare(badExpected, actual, "$"));
  }

  /** Numbers compare numerically (a golden may write {@code 5001000} or {@code 5001000.0}). */
  @Test
  void numbersCompareNumerically() {
    Map<String, Object> actual = Map.of("coin", new BigDecimal("5001000"));
    Map<String, Object> expected = Map.of("coin", new BigDecimal("5001000.0"));
    new Comparator("x", Set.of(), "num").compare(expected, actual, "$");
  }

  /**
   * Skims a fixture: the reshaper output really is what the golden pins (a load-bearing smoke test
   * that {@link ScanGoldenScenario} wires the right reshaper for a known input).
   */
  @Test
  void aConwayBlockRendersItsHandComputedAggregates() {
    Fixture fx = byName("conway-block-mint-and-transfer");
    String json = ScanGoldenScenario.render(fx.entity, fx.input);
    assertTrue(json.contains("\"txCount\":2"), json);
    assertTrue(json.contains("\"assetTxCount\":2"), json);
    assertTrue(json.contains("\"totalFees\":370000"), json);
  }

  // ---- comparison implementation ---------------------------------------------------------------

  /** Partial, stub-masked structural comparison of a golden {@code expected} against the actual. */
  private static final class Comparator {
    private final String stubPrefix;
    private final Set<String> stubbed;
    private final String fixture;

    Comparator(String stubPrefix, Set<String> stubbed, String fixture) {
      this.stubPrefix = stubPrefix;
      this.stubbed = stubbed;
      this.fixture = fixture;
    }

    @SuppressWarnings("unchecked")
    void compare(Object expected, Object actual, String path) {
      if (expected == MiniJson.NULL) {
        assertEquals(MiniJson.NULL, actual, () -> fixture + ": " + path + " expected JSON null");
      } else if (expected instanceof Map<?, ?> em) {
        assertInstanceOf(Map.class, actual, () -> fixture + ": " + path + " expected an object");
        Map<String, Object> am = (Map<String, Object>) actual;
        for (Map.Entry<?, ?> e : em.entrySet()) {
          String key = (String) e.getKey();
          if (stubbed.contains(stubPrefix + "." + key)) {
            continue; // deliberately stubbed ⇒ never a mismatch (auto-enables when un-stubbed)
          }
          assertTrue(
              am.containsKey(key),
              () -> fixture + ": " + path + " is missing served field '" + key + "'");
          compare(e.getValue(), am.get(key), path + "." + key);
        }
      } else if (expected instanceof List<?> el) {
        assertInstanceOf(List.class, actual, () -> fixture + ": " + path + " expected an array");
        List<Object> al = (List<Object>) actual;
        assertEquals(el.size(), al.size(), () -> fixture + ": " + path + " array length");
        for (int i = 0; i < el.size(); i++) {
          compare(el.get(i), al.get(i), path + "[" + i + "]");
        }
      } else if (expected instanceof BigDecimal eb) {
        assertInstanceOf(
            BigDecimal.class, actual, () -> fixture + ": " + path + " expected a number");
        assertEquals(
            0, eb.compareTo((BigDecimal) actual), () -> fixture + ": " + path + " number mismatch");
      } else {
        assertEquals(expected, actual, () -> fixture + ": " + path + " scalar mismatch");
      }
    }
  }

  // ---- fixture loading -------------------------------------------------------------------------

  private record Fixture(
      String name, String entity, String stubPrefix, Map<String, Object> input, Object expected) {}

  @SuppressWarnings("unchecked")
  private static Fixture toFixture(Path file) {
    try {
      Map<String, Object> root =
          (Map<String, Object>) MiniJson.parse(Files.readString(file, StandardCharsets.UTF_8));
      String entity = (String) root.get("entity");
      String name =
          root.get("name") != null ? (String) root.get("name") : file.getFileName().toString();
      Object prefix = root.get("stubPrefix");
      String stubPrefix =
          (prefix != null && prefix != MiniJson.NULL)
              ? (String) prefix
              : ScanGoldenScenario.stubPrefix(entity);
      Map<String, Object> input = (Map<String, Object>) root.get("input");
      return new Fixture(name, entity, stubPrefix, input, root.get("expected"));
    } catch (IOException e) {
      throw new UncheckedIOException("reading golden fixture " + file, e);
    }
  }

  private static List<Fixture> loadCorpus() {
    Path dir = corpusDir();
    try (Stream<Path> files = Files.list(dir)) {
      List<Fixture> corpus = new ArrayList<>();
      files
          .filter(p -> p.getFileName().toString().endsWith(".json"))
          .sorted()
          .forEach(p -> corpus.add(toFixture(p)));
      return corpus;
    } catch (IOException e) {
      throw new UncheckedIOException("listing golden corpus " + dir, e);
    }
  }

  private static Path corpusDir() {
    URL url = ScanGoldenVectorsTest.class.getResource(CORPUS_DIR);
    if (url == null) {
      throw new IllegalStateException(
          "golden corpus resource " + CORPUS_DIR + " not on the classpath");
    }
    try {
      return Path.of(url.toURI());
    } catch (URISyntaxException e) {
      throw new IllegalStateException("bad corpus URI " + url, e);
    }
  }

  private static Fixture byName(String name) {
    return loadCorpus().stream()
        .filter(fx -> fx.name.equals(name))
        .findFirst()
        .orElseThrow(() -> new IllegalStateException("no fixture named " + name));
  }
}
