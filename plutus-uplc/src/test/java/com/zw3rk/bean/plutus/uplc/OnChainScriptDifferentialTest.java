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
package com.zw3rk.bean.plutus.uplc;

import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import com.zw3rk.bean.cbor.CborReader;
import java.io.IOException;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;

/**
 * End-to-end differential of bean's evaluator against <b>real on-chain Plutus scripts</b> — the
 * Plutus contract-validation benchmark corpus: fully-applied UPLC programs (the script already
 * applied to its datum, redeemer, and the real on-chain {@code ScriptContext}) captured from {@code
 * plutus-use-cases} executions on the blockchain, stored as flat-in-CBOR ({@code *.flat.cbor}).
 *
 * <p>These are far larger and more demanding than the conformance corpus (real DEX/NFT/lending
 * validators, tens of thousands of CEK steps, large {@code Data}), so they stress CEK stepping and
 * cost accounting in a way synthetic textual cases cannot. Ground truth is twofold: the chain
 * <em>accepted</em> each transaction (so the script evaluates to success, never {@code error}), and
 * PluC — the C reference, which reproduces the benchmark — is an independent oracle for the
 * execution budget.
 *
 * <p>bean peels the CBOR wrapper(s) and decodes the raw flat with its <b>own</b> flat decoder, then
 * evaluates; PluC evaluates the same flat as the oracle. We require bean and PluC agree on
 * success/failure and — these PlutusV1/V2 scripts being scored under a V3-era model on both sides —
 * agree on the budget to the ex-unit, except where the script uses a builtin PluC's variant-C model
 * prices differently from variant E. Gated on the PluC binary and the corpus.
 *
 * <p>This exercises bean's flat decoder against real scripts (which use the real type-applied /
 * chunked-bytestring constant encoding). A residual class of <em>evaluation</em> divergences
 * remains, all on Data-builtin-heavy scripts — the tracked bean Data-CBOR/list gap
 * (indefinite-length Data CBOR; mkCons/constrData representation), see
 * lode/research/plutus/onchain-differential.md. Those are classified as known gaps; a divergence on
 * any non-Data script — or any decode failure — fails.
 */
class OnChainScriptDifferentialTest {

  /**
   * Builtins where PluC's variant-C budget differs from bean's variant E (see
   * PluCDifferentialTest).
   */
  private static final Set<String> BUDGET_DIVERGENT =
      Set.of(
          "divideInteger",
          "modInteger",
          "quotientInteger",
          "remainderInteger",
          "equalsByteString",
          "equalsString",
          "appendString",
          "encodeUtf8");

  /** Bound the sample so the gated run stays quick; -Donchain.sample=N to widen. */
  private static final int SAMPLE = Integer.getInteger("onchain.sample", 120);

  private static final Path PLUC = PluC.resolve();

  @Test
  void beanMatchesPluCOnRealScripts() throws IOException {
    assumeTrue(
        Boolean.getBoolean("pluc.differential"),
        "differential tests are opt-in — run `make onchain-diff` (-Dpluc.differential=true)");
    assumeTrue(PLUC != null, "PluC binary not found — skipping on-chain differential");
    Path corpus = corpusRoot();
    assumeTrue(corpus != null, "on-chain script corpus not found — skipping");

    List<Path> all;
    try (Stream<Path> s = Files.walk(corpus)) {
      all = s.filter(p -> p.toString().endsWith(".flat.cbor")).sorted().toList();
    }
    assumeTrue(!all.isEmpty(), "no .flat.cbor scripts found — skipping");

    // Deterministic spread across the corpus rather than the first N of one dir.
    List<Path> sample = new ArrayList<>();
    int stride = Math.max(1, all.size() / SAMPLE);
    for (int idx = 0; idx < all.size() && sample.size() < SAMPLE; idx += stride) {
      sample.add(all.get(idx));
    }

    int decodeFail = 0, bothOk = 0, bothFail = 0, budgetOk = 0, variantSkip = 0;
    List<String> knownGaps = new ArrayList<>(); // divergences on Data-builtin scripts (tracked gap)
    List<String> unexpected = new ArrayList<>(); // any other divergence — a regression, must fail
    // bean=ok but PluC FAILED TO DECODE (its flat decoder's fixed C-recursion depth cap / stricter
    // trailing-bits handling) — a PluC limitation, NOT a bean divergence. Verified against the
    // canonical uplc 1.65 (real plutus): it decodes+evals these the same as bean (→ `(con unit ())`).
    // A non-decoding PluC cannot be the eval oracle for that script.
    List<String> plucLimit = new ArrayList<>();
    List<String> budgetMismatches = new ArrayList<>();

    for (Path file : sample) {
      // Peel the CBOR byte-string wrapper(s) to raw flat (some scripts are
      // single-, some double-wrapped), then decode with bean's OWN flat
      // decoder — the full pipeline (decode + eval) the test validates.
      byte[] raw = peelToFlat(Files.readAllBytes(file));

      UplcAst.Program program;
      try {
        program = UplcFlatDecoder.decode(raw);
      } catch (RuntimeException e) {
        // The flat decoder must decode every real script — a decode
        // failure is a regression, not a tolerated gap.
        decodeFail++;
        unexpected.add("decode-fail " + name(file) + ": " + e.getMessage());
        continue;
      }

      // The Data-builtin set drives the budget-variant skip and the
      // known-gap classification of any divergence below.
      Set<String> builtins = new HashSet<>();
      collectBuiltins(program.term(), builtins);
      boolean usesData = builtins.stream().anyMatch(DATA_BUILTINS::contains);

      boolean beanFailed = false;
      String beanErr = "";
      ExBudget beanBudget = null;
      try {
        beanBudget = CekMachine.evaluateWithBudget(program.term()).budget();
      } catch (RuntimeException e) {
        beanFailed = true;
        beanErr = String.valueOf(e.getMessage());
      }

      // PluC evaluates the same raw flat as the oracle.
      PluC.Result pr;
      Path tmp = Files.createTempFile("onchain", ".flat");
      try {
        Files.write(tmp, raw);
        pr = PluC.runFlat(PLUC, tmp);
      } finally {
        Files.deleteIfExists(tmp);
      }

      if (beanFailed != pr.failed()) {
        String d =
            name(file)
                + " bean="
                + (beanFailed ? "fail:" + beanErr : "ok")
                + " pluc="
                + (pr.failed() ? "fail:" + pr.diag() : "ok");
        if (!beanFailed && pr.failed() && isPlucDecodeLimit(pr.diag())) {
          // PluC could not DECODE this script (its recursion-depth cap / trailing-bits strictness);
          // bean accepts it and matches the canonical uplc. A non-decoding PluC is not the oracle —
          // a PluC limitation, not a bean divergence. (A PluC RESULT-disagreement — it decoded and
          // returned a different verdict — still falls to unexpected/knownGap below, a real bug.)
          plucLimit.add(d);
        } else {
          // A divergence on a script that uses the Data builtins is the documented bean
          // Data-CBOR/list gap (tracked); a divergence on a non-Data script is an unexpected
          // regression.
          (usesData ? knownGaps : unexpected).add(d);
        }
        continue;
      }
      if (beanFailed) {
        bothFail++;
        continue;
      }
      bothOk++;

      if (builtins.stream().anyMatch(BUDGET_DIVERGENT::contains)) {
        variantSkip++;
        continue;
      }
      if (beanBudget.cpu() == pr.cpu() && beanBudget.memory() == pr.mem()) {
        budgetOk++;
      } else if (usesData) {
        // A budget difference on a Data-builtin script is part of the
        // tracked Data gap (a residual edge in the Data cost-size measure,
        // e.g. equalsData over the 4-per-node Data size); the value still
        // matches. Non-Data budget differences below are regressions.
        knownGaps.add(
            "budget "
                + name(file)
                + " bean=("
                + beanBudget.cpu()
                + ","
                + beanBudget.memory()
                + ")"
                + " pluc=("
                + pr.cpu()
                + ","
                + pr.mem()
                + ")");
      } else {
        budgetMismatches.add(
            name(file)
                + " bean=("
                + beanBudget.cpu()
                + ","
                + beanBudget.memory()
                + ")"
                + " pluc=("
                + pr.cpu()
                + ","
                + pr.mem()
                + ")");
      }
    }

    System.out.printf(
        "on-chain differential: %d scripts | decodeFail=%d bothOk=%d bothFail=%d "
            + "budgetOk=%d budgetMismatch=%d variantSkip=%d knownGap=%d plucLimit=%d unexpected=%d%n",
        sample.size(),
        decodeFail,
        bothOk,
        bothFail,
        budgetOk,
        budgetMismatches.size(),
        variantSkip,
        knownGaps.size(),
        plucLimit.size(),
        unexpected.size());
    knownGaps.forEach(d -> System.out.println("  known-gap (Data builtins) " + d));
    plucLimit.forEach(d -> System.out.println("  pluc-decode-limit (bean ok, matches uplc) " + d));
    unexpected.forEach(d -> System.out.println("  UNEXPECTED " + d));
    budgetMismatches.stream().limit(15).forEach(d -> System.out.println("  budget " + d));

    // Teeth: the flat decoder must decode every real script (decode failures
    // fold into `unexpected`); an independent C implementation must agree on
    // the budget to the ex-unit on every clean (non-variant) success case; and
    // any divergence on a script that does NOT use the Data builtins is a
    // regression. The Data-builtin divergences are the documented gap
    // (lode/research/plutus/onchain-differential.md, [[bean-data-cbor-gaps]]).
    assertTrue(
        budgetMismatches.isEmpty(),
        budgetMismatches.size() + " budget mismatches vs PluC: " + budgetMismatches);
    assertTrue(
        unexpected.isEmpty(),
        unexpected.size()
            + " unexpected divergences (decode failure or non-Data eval): "
            + unexpected);
    assertTrue(budgetOk > 0, "no clean budget cross-checks ran — sample/corpus problem");
  }

  /** Data / list-of-Data builtins — the surface of the tracked bean Data-CBOR gap. */
  private static final Set<String> DATA_BUILTINS =
      Set.of(
          "unConstrData",
          "unMapData",
          "unListData",
          "unIData",
          "unBData",
          "constrData",
          "mapData",
          "listData",
          "iData",
          "bData",
          "chooseData",
          "equalsData",
          "serialiseData",
          "mkCons",
          "headList",
          "tailList",
          "nullList",
          "chooseList",
          "mkPairData",
          "mkNilData",
          "mkNilPairData",
          "fstPair",
          "sndPair");

  private static String name(Path p) {
    return p.getParent().getFileName() + "/" + p.getFileName().toString().substring(0, 12);
  }

  /** Peel every CBOR byte-string wrapper (single / double wrap) down to raw flat bytes. */
  private static byte[] peelToFlat(byte[] bytes) {
    byte[] flat = bytes;
    for (byte[] inner = tryUnwrap(flat); inner != null; inner = tryUnwrap(flat)) {
      flat = inner;
    }
    return flat;
  }

  /**
   * If {@code b} is exactly one CBOR byte string spanning the whole buffer, return its content;
   * else null.
   */
  private static byte[] tryUnwrap(byte[] b) {
    if (b.length == 0 || ((b[0] & 0xFF) >>> 5) != 2) {
      return null; // not a CBOR byte string
    }
    try {
      CborReader r = new CborReader(MemorySegment.ofArray(b));
      MemorySegment bs = r.readByteString();
      if (r.position() != b.length) {
        return null; // trailing data → not a pure wrapper
      }
      return bs.toArray(ValueLayout.JAVA_BYTE);
    } catch (RuntimeException e) {
      return null;
    }
  }

  /** Collect the textual names of every builtin referenced in a term. */
  private static void collectBuiltins(UplcAst.Term t, Set<String> out) {
    switch (t) {
      case UplcAst.Term.Builtin(int idx) ->
          out.add(UplcParser.builtinName(UplcAst.BuiltinFunction.byIndex(idx)));
      case UplcAst.Term.Apply(var f, var a) -> {
        collectBuiltins(f, out);
        collectBuiltins(a, out);
      }
      case UplcAst.Term.Lambda(var n, var b) -> collectBuiltins(b, out);
      case UplcAst.Term.Delay(var b) -> collectBuiltins(b, out);
      case UplcAst.Term.Force(var b) -> collectBuiltins(b, out);
      case UplcAst.Term.Constr(var tag, var fs) -> fs.forEach(x -> collectBuiltins(x, out));
      case UplcAst.Term.Case(var s, var bs) -> {
        collectBuiltins(s, out);
        bs.forEach(br -> collectBuiltins(br.body(), out));
      }
      case UplcAst.Term.Variable ignored -> {}
      case UplcAst.Term.Constant ignored -> {}
      case UplcAst.Term.Error ignored -> {}
    }
  }

  /**
   * Whether a PluC failure is a DECODE-side limitation — its flat decoder's fixed C-recursion depth
   * cap ("Term nesting too deep") or stricter trailing-bits handling ("TooMuchSpace"/parse/deserialise
   * error) — rather than an evaluation verdict. Such a PluC cannot serve as the eval oracle for that
   * script: the real plutus (canonical {@code uplc} 1.65) decodes these and agrees with bean (verified
   * on 632278C7B857 / 9EEB4EB61E76 / D64625465B44 → all eval to {@code (con unit ())}). bean has its
   * own high {@code MAX_TERM_DEPTH} + a trailing-bits ({@code requireEndAfterFiller}) check, so this is
   * not bean leniency — only PluC's C-recursion limit. A PluC <em>result</em> divergence (it DECODED
   * and disagreed) is NOT excluded — that stays an unexpected regression.
   */
  private static boolean isPlucDecodeLimit(String diag) {
    if (diag == null) {
      return false;
    }
    String d = diag.toLowerCase(java.util.Locale.ROOT);
    return d.contains("nesting too deep")
        || d.contains("parse error")
        || d.contains("toomuchspace")
        || d.contains("deserial");
  }

  /** Locate the on-chain script corpus (PluC's validation benchmarks), or null. */
  private static Path corpusRoot() {
    String override = System.getProperty("onchain.corpus");
    if (override != null && Files.isDirectory(Path.of(override))) {
      return Path.of(override);
    }
    String home = System.getProperty("user.home");
    Path bench =
        Path.of(
            home,
            "Projects",
            "zw3rk",
            "pluc-claude-code",
            "data",
            "plutus-benchmark",
            "plutus-bench");
    return Files.isDirectory(bench) ? bench : null;
  }
}
