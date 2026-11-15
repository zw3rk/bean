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

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;

import java.math.BigInteger;
import java.util.Arrays;
import java.util.Random;
import net.jqwik.api.Example;
import net.jqwik.api.ForAll;
import net.jqwik.api.Property;

/**
 * Reference-free fuzz invariants for the UPLC engine (P-U4,
 * lode/research/fuzzing/uplc-attack-surface.md §4). The <em>differential</em> oracle (result + CPU
 * + memory vs the canonical {@code uplc} / PluC) lives in {@link UplcDifferentialProperties} and is
 * opt-in on a PluC binary; this suite is <b>always-on</b> and needs no oracle — it asserts the
 * robustness / DoS / determinism invariants that surface bugs the value-correctness corpus cannot.
 *
 * <p>For a Turing-complete evaluator the ExUnits budget is the only termination guarantee, so the
 * core invariants are: (1) <b>no host crash</b> — every input yields a value, a clean {@code
 * CekException}, or a {@code BudgetExhausted}, never a {@code StackOverflowError}/{@code
 * OutOfMemoryError}/hang; (2) <b>decode safety</b> — adversarial flat bytes decode or throw a
 * bounded, deterministic exception; (3) <b>determinism</b> — identical result + budget across runs;
 * (4) <b>charge-before-allocate</b> — a size-growing builtin debits the budget before materializing
 * its result; (5) <b>flat round-trip</b> — encode∘decode preserves evaluation semantics exactly.
 *
 * <p>The generator produces closed, well-scoped, type-directed UPLC programs (INT/BYTES/BOOL) over
 * a subset that includes the amplifying builtins the differential's "safe subset" deliberately
 * excludes ({@code multiplyInteger}, {@code appendByteString}, {@code consByteString}, …) at
 * occasionally-adversarial sizes (huge integers, larger bytestrings), so terms reach deep CEK
 * reduction rather than only decode errors. Real on-chain scripts are seeded into the differential
 * via {@code make onchain-diff}; here the flat mutator is seeded from generated terms + raw
 * garbage.
 */
class UplcFuzzProperties {

  /**
   * A bounded execution budget: large enough for the generated terms to reduce, small enough that a
   * runaway amplifying term trips {@code BudgetExhausted} (not OOM) and the suite stays fast.
   */
  private static final ExBudget BUDGET = new ExBudget(200_000_000L, 2_000_000L);

  // ── Invariant 1: no host crash on evaluation ────────────────────────────

  @Property(tries = 400)
  void generatedProgramsNeverCrashTheHost(@ForAll long seed) {
    String program = new Gen(new Random(seed)).program();
    UplcAst.Term term = deBruijn(program);
    try {
      var r = CekMachine.evaluateWithinBudget(term, BUDGET);
      // A success must respect the ceiling — never report a spend beyond the declared budget.
      org.junit.jupiter.api.Assertions.assertTrue(
          r.budget().cpu() <= BUDGET.cpu() && r.budget().memory() <= BUDGET.memory(),
          "spend exceeded the budget ceiling (seed=" + seed + "): " + program);
    } catch (CekMachine.CekException | CostModel.BudgetExhausted clean) {
      // The only acceptable failure modes: a clean evaluation error or budget exhaustion.
    } catch (Throwable bad) {
      // StackOverflowError, OutOfMemoryError, NPE, or any other leak — a real robustness bug.
      fail(
          "evaluation crashed the host with "
              + bad.getClass().getName()
              + " (seed="
              + seed
              + "): "
              + program,
          bad);
    }
  }

  // ── Invariant 3: determinism ─────────────────────────────────────────────

  @Property(tries = 300)
  void evaluationIsDeterministic(@ForAll long seed) {
    UplcAst.Term term = deBruijn(new Gen(new Random(seed)).program());
    assertEquals(
        outcomeKey(term), outcomeKey(term), "non-deterministic evaluation (seed=" + seed + ")");
  }

  // ── Invariant 5: flat round-trip preserves evaluation semantics ──────────

  @Property(tries = 400)
  void flatRoundTripPreservesSemantics(@ForAll long seed) {
    String program = new Gen(new Random(seed)).program();
    UplcAst.Program p1 = UplcParser.toDeBruijn(UplcParser.parse(program));
    byte[] bytes = UplcFlatEncoder.encode(p1);
    UplcAst.Program p2 = UplcFlatDecoder.decode(bytes);
    // encode∘decode must not change the result or the ex-unit spend.
    assertEquals(
        outcomeKey(p1.term()),
        outcomeKey(p2.term()),
        "flat round-trip changed evaluation (seed=" + seed + "): " + program);
  }

  // ── Invariant 2: adversarial / mutated flat bytes decode safely ──────────

  @Property(tries = 600)
  void mutatedFlatBytesDecodeSafely(@ForAll long seed) {
    Random r = new Random(seed);
    byte[] bytes;
    if (r.nextBoolean()) {
      // Seed from a valid encoding, then corrupt it — exercises the structured decode paths.
      UplcAst.Program p = UplcParser.toDeBruijn(UplcParser.parse(new Gen(r).program()));
      bytes = mutate(r, UplcFlatEncoder.encode(p));
    } else {
      // Pure garbage of bounded length.
      bytes = new byte[r.nextInt(96)];
      r.nextBytes(bytes);
    }
    try {
      UplcAst.Program decoded = UplcFlatDecoder.decode(bytes);
      // If it decoded, evaluating the result must also not crash the host.
      try {
        CekMachine.evaluateWithinBudget(decoded.term(), BUDGET);
      } catch (CekMachine.CekException | CostModel.BudgetExhausted ignore) {
        // clean
      }
    } catch (RuntimeException boundedFailure) {
      // A bounded, deterministic decode rejection (e.g. IllegalArgumentException) — acceptable.
    } catch (Throwable bad) {
      fail(
          "flat decode crashed the host with " + bad.getClass().getName() + " (seed=" + seed + ")",
          bad);
    }
  }

  // ── Invariant 4: charge-before-allocate (size-growing builtin) ───────────

  @Example
  void appendByteStringChainFailsClosedWithoutOom() {
    // Double a 1 KiB bytestring 30× via a shared lambda binding — a 1 TiB logical result. With
    // charge-before-allocate (U-5) the per-append memory cost is debited *before* the result is
    // built, so the budget is exhausted after ~a dozen doublings (peak heap ≈ the budget, ~tens of
    // MiB), throwing BudgetExhausted rather than OutOfMemoryError. cpu is unbounded so memory — the
    // quantity under test — is what trips. (lode/research/fuzzing/uplc-attack-surface.md §4 inv.
    // 4.)
    StringBuilder seed = new StringBuilder("(con bytestring #");
    for (int i = 0; i < 1024; i++) {
      seed.append("ab");
    }
    seed.append(")");
    String t = seed.toString();
    for (int k = 0; k < 30; k++) {
      // [ (lam x [ [ (builtin appendByteString) x ] x ]) <t> ]  — x evaluated once, appended to
      // itself
      t = "[ (lam x [ [ (builtin appendByteString) x ] x ]) " + t + " ]";
    }
    UplcAst.Term term = deBruijn("(program 1.0.0 " + t + ")");
    ExBudget memBound = new ExBudget(Long.MAX_VALUE, 2_000_000L);
    // Under a pre-D semantics variant (C: no ensurableByteString bound) nothing but the budget
    // limits the doublings, so the memory accounting is what must trip. The cost numbers are the
    // default (variant-E) model's; only the builtin semantics are C's.
    CostModel unbounded =
        new CostModel(
            new CostModelFromFlat.CostModelParts(CostModel.MACHINE, CostModel.BUILTINS),
            memBound,
            CostModelFromFlat.CostModelTemplate.VARIANT_C);
    assertThrows(
        CostModel.BudgetExhausted.class, () -> CekMachine.evaluateWithinBudget(term, unbounded));
    // Under the default variant (E, with plutus 1.71's 65,536-byte CByteString bound, abfa6ee5d)
    // the append fails closed first, as an evaluation failure, not an OutOfMemoryError.
    CekMachine.CekException overflow =
        assertThrows(
            CekMachine.CekException.class, () -> CekMachine.evaluateWithinBudget(term, memBound));
    assertTrue(
        overflow.getMessage().contains("ByteString overflow"),
        "expected the ByteString-overflow evaluation failure, got: " + overflow.getMessage());
  }

  // ── Helpers ──────────────────────────────────────────────────────────────

  private static UplcAst.Term deBruijn(String program) {
    return UplcParser.toDeBruijn(UplcParser.parse(program)).term();
  }

  /**
   * A stable key for an evaluation outcome: the rendered result + ex-unit spend on success, or the
   * failure class on a clean error/budget exhaustion. Any other throwable propagates (a no-crash
   * violation, caught by {@link #generatedProgramsNeverCrashTheHost}).
   */
  private static String outcomeKey(UplcAst.Term term) {
    try {
      var r = CekMachine.evaluateWithinBudget(term, BUDGET);
      return "OK:"
          + valueKey(r.value())
          + "|cpu="
          + r.budget().cpu()
          + "|mem="
          + r.budget().memory();
    } catch (CekMachine.CekException e) {
      return "ERR"; // error-term messages are not byte-stable; class-level identity is the
                    // invariant
    } catch (CostModel.BudgetExhausted e) {
      return "BUDGET";
    }
  }

  private static String valueKey(CekMachine.CekValue v) {
    if (v instanceof CekMachine.CekValue.Con(var c)) {
      return switch (c) {
        case UplcAst.Const.IntegerValue(var n) -> "I" + n;
        case UplcAst.Const.ByteStringValue(var b) -> "B" + bytesToHex(b);
        case UplcAst.Const.BoolValue(var x) -> "Z" + x;
        case UplcAst.Const.UnitValue u -> "U";
        default -> "C:" + c.getClass().getSimpleName();
      };
    }
    return "V:" + v.getClass().getSimpleName(); // Delayed / BuiltinApp / ConstrApp at top level
  }

  private static String bytesToHex(byte[] b) {
    StringBuilder sb = new StringBuilder(b.length * 2);
    for (byte x : b) {
      sb.append(String.format("%02x", x));
    }
    return sb.toString();
  }

  /** Corrupt flat bytes: bit-flip, truncate, append garbage, or sprinkle random bytes. */
  private static byte[] mutate(Random r, byte[] in) {
    byte[] b = in.clone();
    switch (r.nextInt(4)) {
      case 0 -> {
        if (b.length > 0) {
          b[r.nextInt(b.length)] ^= (byte) (1 << r.nextInt(8));
        }
        return b;
      }
      case 1 -> {
        return b.length > 1 ? Arrays.copyOf(b, r.nextInt(b.length)) : b;
      }
      case 2 -> {
        byte[] e = Arrays.copyOf(b, b.length + 1 + r.nextInt(16));
        for (int i = b.length; i < e.length; i++) {
          e[i] = (byte) r.nextInt(256);
        }
        return e;
      }
      default -> {
        for (int i = 0; i < b.length; i++) {
          if (r.nextInt(5) == 0) {
            b[i] = (byte) r.nextInt(256);
          }
        }
        return b;
      }
    }
  }

  // ── Type-directed generator of closed, well-scoped UPLC programs ─────────

  private enum Ty {
    INT,
    BYTES,
    BOOL
  }

  /**
   * Generates closed, well-scoped textual UPLC programs of a random result type. Only INT variables
   * are bound (named {@code v0, v1, …} by binding depth), so every referenced variable resolves —
   * the term is always closed and de-Bruijn-translatable. Builtins are applied force/arity-correct.
   * Some operations (out-of-range {@code consByteString} byte, OOB {@code indexByteString}) can
   * error at runtime — a deliberate, clean {@code CekException} path the fuzzer wants to cover.
   */
  private static final class Gen {
    private final Random r;
    private static final int MAX_DEPTH = 5;
    private static final String[] ARITH = {"addInteger", "subtractInteger", "multiplyInteger"};
    private static final String[] CMP = {
      "lessThanInteger", "lessThanEqualsInteger", "equalsInteger"
    };

    Gen(Random r) {
      this.r = r;
    }

    String program() {
      Ty ty = Ty.values()[r.nextInt(Ty.values().length)];
      return "(program 1.0.0 " + expr(ty, MAX_DEPTH, 0) + ")";
    }

    private String expr(Ty ty, int depth, int scope) {
      return switch (ty) {
        case INT -> intExpr(depth, scope);
        case BYTES -> bytesExpr(depth, scope);
        case BOOL -> boolExpr(depth, scope);
      };
    }

    private String intExpr(int depth, int scope) {
      int c = depth <= 0 ? r.nextInt(2) : r.nextInt(8);
      return switch (c) {
        case 0 -> intLit();
        case 1 -> scope > 0 ? "v" + r.nextInt(scope) : intLit();
        case 2 -> "[ (builtin lengthOfByteString) " + bytesExpr(depth - 1, scope) + " ]";
        case 3, 4 ->
            app2(
                "(builtin " + ARITH[r.nextInt(ARITH.length)] + ")",
                intExpr(depth - 1, scope),
                intExpr(depth - 1, scope));
        case 5 ->
            app3(
                "(force (builtin ifThenElse))",
                boolExpr(depth - 1, scope),
                intExpr(depth - 1, scope),
                intExpr(depth - 1, scope));
        case 6 ->
            app2(
                "(builtin indexByteString)",
                bytesExpr(depth - 1, scope),
                intExpr(depth - 1, scope));
        default ->
            "[ (lam v"
                + scope
                + " "
                + intExpr(depth - 1, scope + 1)
                + ") "
                + intExpr(depth - 1, scope)
                + " ]";
      };
    }

    private String bytesExpr(int depth, int scope) {
      int c = depth <= 0 ? 0 : r.nextInt(5);
      return switch (c) {
        case 0 -> bytesLit();
        case 1, 2 ->
            app2(
                "(builtin appendByteString)",
                bytesExpr(depth - 1, scope),
                bytesExpr(depth - 1, scope));
        case 3 -> app2("(builtin consByteString)", consByteLit(), bytesExpr(depth - 1, scope));
        default ->
            app3(
                "(force (builtin ifThenElse))",
                boolExpr(depth - 1, scope),
                bytesExpr(depth - 1, scope),
                bytesExpr(depth - 1, scope));
      };
    }

    private String boolExpr(int depth, int scope) {
      int c = depth <= 0 ? r.nextInt(2) : r.nextInt(5);
      return switch (c) {
        case 0 -> "(con bool " + (r.nextBoolean() ? "True" : "False") + ")";
        case 1, 2 ->
            app2(
                "(builtin " + CMP[r.nextInt(CMP.length)] + ")",
                intExpr(depth - 1, scope),
                intExpr(depth - 1, scope));
        case 3 ->
            app2(
                "(builtin equalsByteString)",
                bytesExpr(depth - 1, scope),
                bytesExpr(depth - 1, scope));
        default ->
            app3(
                "(force (builtin ifThenElse))",
                boolExpr(depth - 1, scope),
                boolExpr(depth - 1, scope),
                boolExpr(depth - 1, scope));
      };
    }

    private String app2(String f, String a, String b) {
      return "[ [ " + f + " " + a + " ] " + b + " ]";
    }

    private String app3(String f, String a, String b, String c) {
      return "[ [ [ " + f + " " + a + " ] " + b + " ] " + c + " ]";
    }

    private String intLit() {
      if (r.nextInt(8) == 0) {
        // Adversarial: an integer far past 64 bits (stresses BigInteger arithmetic + costing).
        BigInteger big =
            BigInteger.TWO.pow(64 + r.nextInt(200)).add(BigInteger.valueOf(r.nextInt(1000)));
        return "(con integer " + (r.nextBoolean() ? big : big.negate()) + ")";
      }
      return "(con integer " + (r.nextInt(39) - 19) + ")";
    }

    /** A cons byte — usually a valid 0–255 byte, occasionally out of range (a clean error path). */
    private String consByteLit() {
      return "(con integer " + r.nextInt(260) + ")";
    }

    private String bytesLit() {
      int n = r.nextInt(10) == 0 ? 8 + r.nextInt(120) : r.nextInt(8); // occasionally larger
      StringBuilder sb = new StringBuilder("(con bytestring #");
      for (int i = 0; i < n; i++) {
        sb.append(String.format("%02x", r.nextInt(256)));
      }
      return sb.append(")").toString();
    }
  }
}
