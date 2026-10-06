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
package com.zw3rk.bean.testkit.cbordataset;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.regex.Pattern;
import java.util.stream.Stream;

/**
 * The fetched corpus of one era, walked once. Layout (dataset README, <em>Output layout</em>):
 *
 * <pre>
 *   &lt;root&gt;/dataset/&lt;era&gt;/&lt;rule&gt;/valid/NNNNN-&lt;sha&gt;.input.cbor  (+ .expected.cbor beside it)
 *   &lt;root&gt;/dataset/&lt;era&gt;/&lt;rule&gt;/invalid-zap-N/NNNNN-&lt;sha&gt;.input.cbor
 *   &lt;root&gt;/dataset/reports/&lt;era&gt;/latest.json      the Haskell reference report
 *   &lt;root&gt;/normalization-vectors/                    the dataset's own normaliser vectors
 *   &lt;root&gt;/.verified-commit                          written by {@code make cbor-dataset-fetch}
 * </pre>
 *
 * Opening a corpus that is absent, not at the pin, or malformed throws {@link CorpusException}; it
 * never yields an empty corpus (CBD rule 3).
 */
public final class Corpus {

  private static final Pattern CATEGORY = Pattern.compile("valid|invalid-zap-\\d+");
  private static final Pattern SAMPLE_FILE =
      Pattern.compile("(\\d{5}-[0-9a-f]+)\\.(input|expected)\\.cbor");
  private static final String FETCH_HINT =
      "run `make cbor-dataset-fetch` (the check never fetches)";

  private final Path root;
  private final String era;
  private final Map<String, List<Sample>> samples = new TreeMap<>();
  private final EraContext context;
  private final Map<String, Object> referenceRules;

  private Corpus(
      Path root,
      String era,
      Map<String, List<Sample>> samples,
      EraContext context,
      Map<String, Object> referenceRules) {
    this.root = root;
    this.era = era;
    this.samples.putAll(samples);
    this.context = context;
    this.referenceRules = referenceRules;
  }

  /** Open and walk the corpus of {@code era}, verifying the cache against the pin. */
  public static Corpus open(DatasetConfig cfg, String era) {
    Path root = cfg.root();
    Path eraDir = root.resolve("dataset").resolve(era);
    if (!Files.isDirectory(eraDir)) {
      throw new CorpusException("CBOR dataset corpus not found at " + eraDir + "; " + FETCH_HINT);
    }
    verifyPin(cfg);
    Map<String, List<Sample>> samples = new TreeMap<>();
    try (Stream<Path> rules = Files.list(eraDir)) {
      for (Path ruleDir : (Iterable<Path>) rules.sorted()::iterator) {
        if (!Files.isDirectory(ruleDir)) {
          throw new CorpusException("unexpected file in the corpus: " + ruleDir);
        }
        samples.put(ruleDir.getFileName().toString(), walkRule(ruleDir));
      }
    } catch (IOException e) {
      throw new UncheckedIOException(e);
    }
    if (samples.isEmpty()) {
      throw new CorpusException("the corpus at " + eraDir + " holds no rules; " + FETCH_HINT);
    }
    Path report = root.resolve("dataset/reports").resolve(era).resolve("latest.json");
    if (!Files.isRegularFile(report)) {
      throw new CorpusException("the reference report " + report + " is missing; " + FETCH_HINT);
    }
    try {
      @SuppressWarnings("unchecked")
      Map<String, Object> ref =
          (Map<String, Object>) MiniJson.parse(Files.readString(report, StandardCharsets.UTF_8));
      @SuppressWarnings("unchecked")
      Map<String, Object> rules = (Map<String, Object>) ref.get("rules");
      EraContext ctx =
          new EraContext(era, (String) ref.get("protocol_version"), (String) ref.get("corpus"));
      return new Corpus(root, era, samples, ctx, rules);
    } catch (IOException e) {
      throw new UncheckedIOException(e);
    }
  }

  private static void verifyPin(DatasetConfig cfg) {
    String pinned;
    try {
      pinned = Files.readString(cfg.pinFile(), StandardCharsets.UTF_8).trim();
    } catch (IOException e) {
      throw new CorpusException(
          "cannot read the pin file " + cfg.pinFile() + ": " + e.getMessage());
    }
    if (!pinned.matches("[0-9a-f]{40}")) {
      throw new CorpusException(
          "the pin file " + cfg.pinFile() + " must hold a full 40-hex commit id");
    }
    Path marker = cfg.root().resolve(".verified-commit");
    String have;
    try {
      have =
          Files.isRegularFile(marker)
              ? Files.readString(marker, StandardCharsets.UTF_8).trim()
              : "";
    } catch (IOException e) {
      throw new UncheckedIOException(e);
    }
    if (!have.equals(pinned)) {
      throw new CorpusException(
          "the cached corpus is at "
              + (have.isEmpty() ? "no verified commit" : have)
              + " but the pin is "
              + pinned
              + "; "
              + FETCH_HINT);
    }
  }

  private static List<Sample> walkRule(Path ruleDir) throws IOException {
    String rule = ruleDir.getFileName().toString();
    List<Sample> out = new ArrayList<>();
    try (Stream<Path> cats = Files.list(ruleDir)) {
      for (Path catDir : (Iterable<Path>) cats.sorted()::iterator) {
        String category = catDir.getFileName().toString();
        if (!Files.isDirectory(catDir) || !CATEGORY.matcher(category).matches()) {
          throw new CorpusException("unexpected entry in the corpus: " + catDir);
        }
        try (Stream<Path> files = Files.list(catDir)) {
          List<Path> sorted = files.sorted().toList();
          for (Path f : sorted) {
            var m = SAMPLE_FILE.matcher(f.getFileName().toString());
            if (!m.matches()) {
              throw new CorpusException("unexpected file in the corpus: " + f);
            }
            String name = m.group(1);
            if (m.group(2).equals("expected")) {
              if (!category.equals("valid")
                  || !Files.isRegularFile(f.resolveSibling(name + ".input.cbor"))) {
                throw new CorpusException("an .expected.cbor without a valid input: " + f);
              }
              continue;
            }
            Sample s = new Sample(rule, category, name, f);
            if (s.valid() && !Files.isRegularFile(s.expected())) {
              throw new CorpusException("a valid sample without its .expected.cbor: " + f);
            }
            out.add(s);
          }
        }
      }
    }
    return out;
  }

  /** The era, protocol version and corpus name the reference report states. */
  public EraContext context() {
    return context;
  }

  /** The rule names found in the corpus, sorted. */
  public List<String> rules() {
    return List.copyOf(samples.keySet());
  }

  /** The samples of {@code rule}, in path order. */
  public List<Sample> samples(String rule) {
    return samples.get(rule);
  }

  /** The directory of the dataset's own normalisation vectors. */
  public Path normalizationVectors() {
    return root.resolve("normalization-vectors");
  }

  /** The corpus era. */
  public String era() {
    return era;
  }

  /**
   * Fail unless every rule's sample counts equal what the Haskell reference report says it
   * generated. A truncated or partly fetched corpus cannot pass.
   */
  public List<String> referenceCountProblems() {
    List<String> problems = new ArrayList<>();
    for (String rule : samples.keySet()) {
      Object o = referenceRules.get(rule);
      if (!(o instanceof Map<?, ?> ref)) {
        problems.add(rule + ": not in the reference report");
        continue;
      }
      long valid = samples.get(rule).stream().filter(Sample::valid).count();
      long zap0 =
          samples.get(rule).stream().filter(s -> s.category().equals("invalid-zap-0")).count();
      long zap = samples.get(rule).size() - valid - zap0;
      compare(problems, rule, "valid", valid, ref.get("generated_decoded_reencoded_expected"));
      compare(
          problems, rule, "invalid-zap-0", zap0, ref.get("generated_must_be_rejected_expected"));
      compare(problems, rule, "invalid-zap-1..", zap, ref.get("zap_must_be_rejected_expected"));
    }
    for (String rule : referenceRules.keySet()) {
      if (!samples.containsKey(rule)) {
        problems.add(rule + ": in the reference report but absent from the corpus");
      }
    }
    return problems;
  }

  private static void compare(
      List<String> problems, String rule, String what, long walked, Object ref) {
    if (!(ref instanceof Long expected) || expected != walked) {
      problems.add(rule + " " + what + ": corpus has " + walked + ", reference report says " + ref);
    }
  }
}
