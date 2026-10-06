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

import com.zw3rk.bean.testkit.cbordataset.Divergence.Verdict;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.List;
import java.util.Set;
import java.util.function.Consumer;
import java.util.function.Function;

/**
 * Runs one era of the CBOR dataset against bean's decoders and compares the result with the Haskell
 * decoder's verdict, which is the sample's directory (CBD rules 3, 4, 5, 6, 8, 10).
 *
 * <p>The era's test class supplies one {@link RuleMapping} per corpus rule. {@link #run} walks the
 * corpus, runs every mapped sample under the per-sample bound, writes the report and returns the
 * result; {@link #runAndVerify} adds the ratchet.
 */
public final class EraCheck {

  private static final HexFormat HEX = HexFormat.of();
  private static final int REASON_HEX_LIMIT = 96;

  private EraCheck() {}

  /** Builds the mappings once the era's protocol version is known from the reference report. */
  @FunctionalInterface
  public interface Mappings extends Function<EraContext, List<RuleMapping>> {}

  /** Run the era, write its report, compare with the ratchet, and fail on any difference. */
  public static EraResult runAndVerify(
      DatasetConfig cfg, String era, Mappings mappings, Consumer<String> out) {
    EraResult result = run(cfg, era, mappings, out);
    if (cfg.writeBaseline()) {
      Ratchet.writeBaseline(cfg.acknowledgedDir(), result);
      out.accept(era + ": acknowledged files rewritten from this run (cbor.dataset.writeBaseline)");
      return result;
    }
    List<String> problems = Ratchet.problems(cfg.acknowledgedDir(), result);
    if (!problems.isEmpty()) {
      problems.forEach(out); // the console shows these; the assertion carries them to the report
      throw new AssertionError(
          era
              + ": the divergences differ from the acknowledged set"
              + " (conformance/cbor-dataset/acknowledged/"
              + era
              + "/):\n"
              + String.join("\n", problems));
    }
    out.accept(
        era + ": ratchet exact (" + result.divergences().size() + " acknowledged divergences)");
    return result;
  }

  /** Run the era against the corpus; failures of the corpus or the mapping throw. */
  public static EraResult run(
      DatasetConfig cfg, String era, Mappings mappings, Consumer<String> out) {
    Corpus corpus = Corpus.open(cfg, era);
    NormalizationVectors.verify(corpus.normalizationVectors());
    List<String> countProblems = corpus.referenceCountProblems();
    if (!countProblems.isEmpty()) {
      throw new CorpusException(
          "the corpus does not match the Haskell reference report (truncated fetch?):\n  "
              + String.join("\n  ", countProblems));
    }
    EraContext ctx = corpus.context();
    List<RuleMapping> list = mappings.apply(ctx);
    checkCoverage(corpus, list);
    out.accept(era + ": corpus " + ctx.corpus() + ", protocol version " + ctx.protocolVersion());
    EraResult result = new EraResult(ctx);
    try (SampleRunner runner = new SampleRunner(cfg.sampleTimeout())) {
      for (RuleMapping m : list) {
        RuleResult r = runRule(corpus, m, runner);
        result.put(m.rule(), r);
        out.accept(summary(era, r));
      }
      if (runner.abandonedWorkers() > 0) {
        out.accept(
            era + ": " + runner.abandonedWorkers() + " worker thread(s) abandoned after a HANG");
      }
    }
    out.accept(totals(era, result));
    ReportWriter.write(result, cfg.reportDir());
    return result;
  }

  private static void checkCoverage(Corpus corpus, List<RuleMapping> list) {
    Set<String> mapped = new HashSet<>();
    List<String> problems = new ArrayList<>();
    for (RuleMapping m : list) {
      if (!mapped.add(m.rule())) {
        problems.add("rule mapped twice: " + m.rule());
      }
    }
    for (String rule : corpus.rules()) {
      if (!mapped.contains(rule)) {
        problems.add("corpus rule has no mapping (not even UNMAPPED): " + rule);
      }
    }
    for (String rule : mapped) {
      if (!corpus.rules().contains(rule)) {
        problems.add("mapping for a rule that is not in the corpus: " + rule);
      }
    }
    if (!problems.isEmpty()) {
      throw new IllegalStateException(
          corpus.era()
              + ": the mappings and the corpus disagree:\n  "
              + String.join("\n  ", problems));
    }
  }

  private static RuleResult runRule(Corpus corpus, RuleMapping m, SampleRunner runner) {
    RuleResult result = new RuleResult(m);
    for (Sample s : corpus.samples(m.rule())) {
      if (m.state() == RuleMapping.State.UNMAPPED) {
        result.recordNotRun(s);
        continue;
      }
      try {
        byte[] input = Files.readAllBytes(s.input());
        SampleRunner.Result r = runner.run(m, input);
        byte[] expected = s.valid() ? Files.readAllBytes(s.expected()) : null;
        result.record(s, r.outcome(), judge(m, s, input, expected, r, runner));
      } catch (IOException e) {
        throw new UncheckedIOException(e);
      }
    }
    return result;
  }

  /** The divergence of one sample, or {@code null} when bean agrees with the reference. */
  static Divergence judge(
      RuleMapping m,
      Sample s,
      byte[] input,
      byte[] expected,
      SampleRunner.Result r,
      SampleRunner runner) {
    Verdict want = s.valid() ? Verdict.ACCEPT : Verdict.REJECT;
    switch (r.outcome()) {
      case CRASH -> {
        String type = r.thrown().getClass().getName();
        return new Divergence(
            s.id(), m.rule(), want, Outcome.CRASH, type, "bean crashed: " + type, text(r.thrown()));
      }
      case HANG -> {
        return new Divergence(
            s.id(),
            m.rule(),
            want,
            Outcome.HANG,
            "-",
            "bean hung: exceeded the per-sample bound",
            "no result within the bound");
      }
      case REJECT -> {
        if (s.valid()) {
          return new Divergence(
              s.id(),
              m.rule(),
              want,
              Outcome.REJECT,
              "-",
              "bean rejected a sample the reference decoder accepts",
              text(r.thrown()));
        }
        return null;
      }
      default -> {
        if (!s.valid()) {
          return new Divergence(
              s.id(),
              m.rule(),
              want,
              Outcome.ACCEPT,
              "-",
              "bean accepted a sample the reference decoder rejects",
              "bean decoded " + input.length + " bytes the reference decoder rejects");
        }
        return m.state() == RuleMapping.State.ROUND_TRIP
            ? compareReencoding(m, s, input, expected, r)
            : null;
      }
    }
  }

  /** Bean's re-encoding against the reference: exact for a hashed rule, normalised otherwise. */
  private static Divergence compareReencoding(
      RuleMapping m, Sample s, byte[] input, byte[] expected, SampleRunner.Result r) {
    byte[] got = r.reencoded();
    if (got == null) {
      throw new IllegalStateException(
          m.rule() + ": a ROUND_TRIP codec returned no re-encoding for " + s.id());
    }
    String note = null;
    if (m.hashed()) {
      // The bytes are a hash preimage: no normalisation on either side, and the reference file
      // agrees with the original bytes (dataset README, "Rules whose bytes are hashed").
      if (!Arrays.equals(got, expected) || !Arrays.equals(got, input)) {
        note = "REENCODE_DIFFERS";
      }
    } else {
      try {
        if (!Arrays.equals(CborNormalizer.normalize(got), expected)) {
          note = "REENCODE_DIFFERS";
        }
      } catch (CborNormalizer.NormalizeException e) {
        return new Divergence(
            s.id(),
            m.rule(),
            Verdict.ACCEPT,
            Outcome.ACCEPT,
            "REENCODE_UNNORMALISABLE",
            "re-encoding is not one well-formed CBOR item",
            e.getMessage() + "\nbean wrote " + hexHead(got));
      }
    }
    if (note == null) {
      return null;
    }
    return new Divergence(
        s.id(),
        m.rule(),
        Verdict.ACCEPT,
        Outcome.ACCEPT,
        note,
        "re-encoding differs from the cbor reference",
        "re-encoding differs from the cbor reference\n\nexpected\n\n"
            + hexHead(expected)
            + "\n\nactual\n\n"
            + hexHead(got));
  }

  private static String hexHead(byte[] b) {
    String h = HEX.formatHex(b, 0, Math.min(b.length, REASON_HEX_LIMIT));
    return b.length > REASON_HEX_LIMIT ? h + "... (" + b.length + " bytes)" : h;
  }

  private static String text(Throwable t) {
    java.io.StringWriter w = new java.io.StringWriter();
    t.printStackTrace(new java.io.PrintWriter(w));
    String s = w.toString();
    return s.length() > 4000 ? s.substring(0, 4000) + "..." : s;
  }

  private static String summary(String era, RuleResult r) {
    RuleMapping m = r.mapping();
    String head = era + "/" + m.rule() + " [" + m.state() + "] ";
    if (m.state() == RuleMapping.State.UNMAPPED) {
      return head + "NOT RUN, " + r.notRun() + " samples: " + m.reason();
    }
    StringBuilder b = new StringBuilder(head);
    b.append("valid ").append(r.agree("valid", true)).append('/').append(r.total("valid", true));
    for (String cat : r.byCategory().keySet()) {
      if (!cat.equals("valid")) {
        b.append(' ').append(cat.replace("invalid-", ""));
        b.append(' ')
            .append(r.byCategory().get(cat).agree())
            .append('/')
            .append(r.byCategory().get(cat).total());
      }
    }
    for (Outcome o : Outcome.values()) {
      b.append(' ').append(o).append('=').append(r.outcomes().get(o));
    }
    return b.append(" divergences=").append(r.divergences().size()).toString();
  }

  private static String totals(String era, EraResult result) {
    int[] by = new int[Outcome.values().length];
    int notRun = 0;
    for (RuleResult r : result.rules().values()) {
      for (Outcome o : Outcome.values()) {
        by[o.ordinal()] += r.outcomes().get(o);
      }
      notRun += r.notRun();
    }
    StringBuilder b = new StringBuilder(era + ": TOTAL");
    for (Outcome o : Outcome.values()) {
      b.append(' ').append(o).append('=').append(by[o.ordinal()]);
    }
    return b.append(" NOT_RUN=")
        .append(notRun)
        .append(" divergences=")
        .append(result.divergences().size())
        .toString();
  }
}
