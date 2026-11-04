// Copyright 2026 zw3rk pte. ltd.
// Copyright 2026 Moritz Angermann <moritz@zw3rk.com>
// SPDX-License-Identifier: Apache-2.0
package com.zw3rk.bean.plutus.uplc;

import static org.junit.jupiter.api.Assertions.*;

import java.math.BigInteger;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.function.Supplier;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * Wave 9 Phase 1 instrumentation tests for {@link UplcProfile}.
 *
 * <p>Verifies that the profiler records accurate counts when active (installed on the {@link
 * DeepStack} worker that runs the evaluation, in both {@code counts} and {@code timing} modes) and
 * that evaluation produces identical values and exact budgets with the profiler installed, removed,
 * or compiled out.
 */
@DisplayName("UPLC Phase 1 profiler")
class UplcProfileTest {

  private static UplcAst.Term var(int idx) {
    return new UplcAst.Term.Variable(UplcAst.Name.deBruijn(idx));
  }

  private static UplcAst.Term lam(UplcAst.Term body) {
    return new UplcAst.Term.Lambda(UplcAst.Name.deBruijn(0), body);
  }

  private static UplcAst.Term app(UplcAst.Term f, UplcAst.Term a) {
    return new UplcAst.Term.Apply(f, a);
  }

  private static UplcAst.Term conInt(long v) {
    return new UplcAst.Term.Constant(new UplcAst.Const.IntegerValue(BigInteger.valueOf(v)));
  }

  private static UplcAst.Term conBool(boolean v) {
    return new UplcAst.Term.Constant(new UplcAst.Const.BoolValue(v));
  }

  private static UplcAst.Term builtin(int index) {
    return new UplcAst.Term.Builtin(index);
  }

  private static UplcAst.Term builtinFn(UplcAst.BuiltinFunction f) {
    return new UplcAst.Term.Builtin(f.index());
  }

  private static UplcAst.Term conUnit() {
    return new UplcAst.Term.Constant(new UplcAst.Const.UnitValue());
  }

  private static UplcAst.Term intList(int... vs) {
    List<UplcAst.Const> elems = new ArrayList<>(vs.length);
    for (int v : vs) {
      elems.add(new UplcAst.Const.IntegerValue(BigInteger.valueOf(v)));
    }
    return new UplcAst.Term.Constant(
        new UplcAst.Const.ProtoList(UplcAst.Type.INTEGER, List.copyOf(elems)));
  }

  private static int intOf(CekMachine.EvalResult r) {
    return ((UplcAst.Const.IntegerValue) ((CekMachine.CekValue.Con) r.value()).value())
        .value()
        .intValueExact();
  }

  private static UplcAst.Term force(UplcAst.Term body) {
    return new UplcAst.Term.Force(body);
  }

  /** {@code addInteger 41 1}. Builtin index 0, arity 2, no forces. */
  private static UplcAst.Term add() {
    return app(app(builtin(0), conInt(41)), conInt(1));
  }

  /** {@code (lam x. addInteger x 1) 41}: exercises variable lookup and environments. */
  private static UplcAst.Term addLambda() {
    return app(lam(app(app(builtin(0), var(1)), conInt(1))), conInt(41));
  }

  /** {@code (force ifThenElse) True 10 20}: ifThenElse takes one force. */
  private static UplcAst.Term ifTrue() {
    return app(app(app(force(builtin(26)), conBool(true)), conInt(10)), conInt(20));
  }

  /** Box holding the window collector captured on the worker thread. */
  private static final class Box {
    UplcProfile.Collector collector;
  }

  /**
   * Evaluate {@code term} on the {@link DeepStack} worker with a fresh profiling window installed
   * (mode {@code mode}), returning the result and capturing the window into {@code box}.
   */
  private static CekMachine.EvalResult evalProfiled(UplcAst.Term term, String mode, Box box) {
    return DeepStack.run(
        "uplc-profile-test",
        () -> {
          UplcProfile.Collector c = UplcProfile.install(mode);
          box.collector = c;
          try {
            return CekMachine.evaluateWithBudget(term);
          } finally {
            UplcProfile.remove();
          }
        });
  }

  private static CekMachine.EvalResult evalProfiledWithin(
      UplcAst.Term term, ExBudget budget, String mode, Box box) {
    return DeepStack.run(
        "uplc-profile-test",
        () -> {
          UplcProfile.Collector c = UplcProfile.install(mode);
          box.collector = c;
          try {
            return CekMachine.evaluateWithinBudget(term, budget);
          } finally {
            UplcProfile.remove();
          }
        });
  }

  private static CekMachine.EvalResult evalPlain(UplcAst.Term term) {
    return CekMachine.evaluateWithBudget(term);
  }

  @Test
  @DisplayName("counts mode records dispatches, lookups, builtins and cache events")
  void countsRecordedWhenActive() {
    UplcAst.Term term = addPartial();
    CekMachine.EvalResult baseline = evalPlain(term);

    Box box = new Box();
    CekMachine.EvalResult profiled = evalProfiled(term, "counts", box);
    UplcProfile.Collector c = box.collector;

    assertNotNull(c);
    assertEquals(baseline.value(), profiled.value());
    assertEquals(baseline.budget(), profiled.budget());

    if (!UplcProfile.ENABLED) {
      assertEquals(0, c.totalTermDispatch());
      assertEquals(0, c.evalStarted);
      return;
    }
    assertEquals(1, c.evalStarted);
    assertEquals(1, c.evalSucceeded);
    assertEquals(0, c.evalFailed);
    assertEquals(1, c.builtinCalls[UplcAst.BuiltinFunction.ADD_INTEGER.ordinal()]);
    // addPartial saturates through a partial application, so the prefix route fires.
    assertEquals(
        1,
        c.builtinRoute[UplcAst.BuiltinFunction.ADD_INTEGER.ordinal()][UplcProfile.ROUTE_PREFIX2]);
    assertEquals(0, c.builtin2DirectLeaf);
    assertEquals(0, c.choiceFused);
    assertEquals(1, c.builtinChargeStarted[UplcAst.BuiltinFunction.ADD_INTEGER.ordinal()]);
    assertEquals(1, c.builtinChargeSucceeded[UplcAst.BuiltinFunction.ADD_INTEGER.ordinal()]);
    assertEquals(1, c.builtinDenotationStarted[UplcAst.BuiltinFunction.ADD_INTEGER.ordinal()]);
    assertEquals(1, c.builtinDenotationSucceeded[UplcAst.BuiltinFunction.ADD_INTEGER.ordinal()]);
    assertTrue(c.totalTermDispatch() > 0);
    assertTrue(c.totalFrameDispatch() > 0);
    // The body applies a variable through the hot lookupVar path.
    assertTrue(c.lookupCalls[0] > 0);
    assertEquals(0, c.lookupInvalid[0]);
    assertTrue(c.envConstructed > 0);
    // Leaf interning saw the integer constants.
    assertTrue(c.conHits + c.conMisses > 0);
    // The partial application was built through the instrumented probes.
    long rejects = 0;
    for (long v : c.fusionReject) {
      rejects += v;
    }
    assertTrue(rejects > 0);
    // No nested window leaked onto this thread.
    assertNull(UplcProfile.current());
  }

  @Test
  @DisplayName("direct-2 fusion saturates with no continuation dispatch")
  void directFusionEliminatesFrames() {
    UplcAst.Term term = addLambda();
    CekMachine.EvalResult baseline = evalPlain(term);

    Box box = new Box();
    CekMachine.EvalResult profiled = evalProfiled(term, "counts", box);
    UplcProfile.Collector c = box.collector;

    assertNotNull(c);
    assertEquals(baseline.value(), profiled.value());
    assertEquals(baseline.budget(), profiled.budget());

    if (!UplcProfile.ENABLED) {
      return;
    }
    assertEquals(1, c.evalStarted);
    assertEquals(1, c.evalSucceeded);
    assertEquals(1, c.builtinCalls[UplcAst.BuiltinFunction.ADD_INTEGER.ordinal()]);
    assertEquals(
        1,
        c.builtinRoute[UplcAst.BuiltinFunction.ADD_INTEGER.ordinal()][UplcProfile.ROUTE_DIRECT2]);
    assertEquals(1, c.builtin2DirectLeaf);
    // Every continuation was fused in place: the machine halts with an empty stack.
    assertEquals(0, c.totalFrameDispatch());
    assertTrue(c.totalTermDispatch() > 0);
  }

  /** {@code (lam p. p 2) (addInteger 1)}: saturates through a partial application. */
  private static UplcAst.Term addPartial() {
    return app(lam(app(var(1), conInt(2))), app(builtin(0), conInt(1)));
  }

  @Test
  @DisplayName("partial-application and fused-choice routes are attributed exactly")
  void prefixAndChoiceRoutes() {
    Box partial = new Box();
    CekMachine.EvalResult partialResult = evalProfiled(addPartial(), "counts", partial);
    assertEquals(
        3,
        ((UplcAst.Const.IntegerValue) ((CekMachine.CekValue.Con) partialResult.value()).value())
            .value()
            .intValueExact());

    Box choice = new Box();
    CekMachine.EvalResult choiceResult = evalProfiled(ifTrue(), "counts", choice);
    assertEquals(
        10,
        ((UplcAst.Const.IntegerValue) ((CekMachine.CekValue.Con) choiceResult.value()).value())
            .value()
            .intValueExact());

    if (!UplcProfile.ENABLED) {
      return;
    }
    UplcProfile.Collector p = partial.collector;
    assertNotNull(p);
    assertEquals(1, p.builtinCalls[UplcAst.BuiltinFunction.ADD_INTEGER.ordinal()]);
    assertEquals(
        1,
        p.builtinRoute[UplcAst.BuiltinFunction.ADD_INTEGER.ordinal()][UplcProfile.ROUTE_PREFIX2]);
    assertEquals(0, p.builtin2DirectLeaf);
    long rejects = 0;
    for (long v : p.fusionReject) {
      rejects += v;
    }
    assertTrue(rejects > 0);

    UplcProfile.Collector c = choice.collector;
    assertNotNull(c);
    int ite = UplcAst.BuiltinFunction.IF_THEN_ELSE.ordinal();
    assertEquals(1, c.builtinCalls[ite]);
    assertEquals(1, c.builtinRoute[ite][UplcProfile.ROUTE_FUSED_CHOICE]);
    assertEquals(1, c.choiceFused);
  }

  @Test
  @DisplayName("evaluation results and exact budgets match with and without the profiler")
  void identicalResultsAndBudgets() {
    List<Supplier<UplcAst.Term>> terms =
        List.of(
            UplcProfileTest::add,
            UplcProfileTest::addLambda,
            UplcProfileTest::ifTrue,
            () -> new UplcAst.Term.Force(new UplcAst.Term.Delay(conInt(3))),
            () ->
                new UplcAst.Term.Case(
                    new UplcAst.Term.Constr(BigInteger.ZERO, List.of(conInt(7))),
                    List.of(new UplcAst.Term.Branch(0, List.of(), lam(var(1))))),
            () -> UplcAst.Term.Error.INSTANCE);
    for (Supplier<UplcAst.Term> sup : terms) {
      UplcAst.Term term = sup.get();
      Object baselineValue = null;
      ExBudget baselineBudget = null;
      RuntimeException baselineError = null;
      try {
        CekMachine.EvalResult r = evalPlain(term);
        baselineValue = r.value();
        baselineBudget = r.budget();
      } catch (RuntimeException e) {
        baselineError = e;
      }
      Box box = new Box();
      Object profiledValue = null;
      ExBudget profiledBudget = null;
      RuntimeException profiledError = null;
      try {
        CekMachine.EvalResult r = evalProfiled(term, "counts", box);
        profiledValue = r.value();
        profiledBudget = r.budget();
      } catch (RuntimeException e) {
        profiledError = e;
      }
      assertEquals(baselineError == null, profiledError == null);
      if (baselineError != null) {
        assertEquals(baselineError.getClass(), profiledError.getClass());
        assertEquals(baselineError.getMessage(), profiledError.getMessage());
      } else {
        assertEquals(baselineValue, profiledValue);
        assertEquals(baselineBudget, profiledBudget);
      }
    }
  }

  @Test
  @DisplayName("timing mode samples argument prep, charge, denotation and wrap together")
  void timingModeSamplesBuiltinTime() {
    UplcAst.Term term = addLambda();
    CekMachine.EvalResult baseline = evalPlain(term);
    int ord = UplcAst.BuiltinFunction.ADD_INTEGER.ordinal();
    // Enough repetitions in one timing window that the ~1/2^shift sampler fires deterministically
    // at the default density (expected draws/64 samples); the same decision gates all four
    // phase timers, so their sample counts must agree exactly.
    int iters = 4096;
    Box box = new Box();
    CekMachine.EvalResult profiled =
        DeepStack.run(
            "uplc-profile-test",
            () -> {
              UplcProfile.Collector c = UplcProfile.install("timing");
              box.collector = c;
              try {
                CekMachine.EvalResult last = null;
                for (int i = 0; i < iters; i++) {
                  last = CekMachine.evaluateWithBudget(term);
                }
                return last;
              } finally {
                UplcProfile.remove();
              }
            });
    UplcProfile.Collector c = box.collector;

    assertEquals(baseline.value(), profiled.value());
    assertEquals(baseline.budget(), profiled.budget());
    if (!UplcProfile.ENABLED) {
      return;
    }
    assertNotNull(c);
    assertEquals(iters, c.builtinCalls[ord]);
    assertEquals(iters, c.builtinChargeStarted[ord]);
    assertEquals(iters, c.builtinChargeSucceeded[ord]);
    assertEquals(iters, c.builtinDenotationStarted[ord]);
    assertEquals(iters, c.builtinDenotationSucceeded[ord]);
    assertTrue(c.builtinChargeSamples[ord] > 0, "no charge samples in 4096 draws");
    assertEquals(c.builtinChargeSamples[ord], c.builtinArgPrepSamples[ord]);
    assertEquals(c.builtinChargeSamples[ord], c.builtinDenotationSamples[ord]);
    assertEquals(c.builtinChargeSamples[ord], c.builtinWrapSamples[ord]);
    assertTrue(c.builtinChargeNs[ord] >= 0);
    assertTrue(c.builtinDenotationNs[ord] >= 0);
    assertTrue(c.builtinArgPrepNs[ord] >= 0);
    assertTrue(c.builtinWrapNs[ord] >= 0);
  }

  @Test
  @DisplayName("flat decode records request, term and constant counters")
  void decodeCountersWhenActive() {
    UplcAst.Program orig = new UplcAst.Program(UplcAst.Version.V1_0_0, addLambda());
    byte[] flat = UplcFlatEncoder.encode(orig);
    Box box = new Box();
    UplcAst.Program decoded =
        DeepStack.run(
            "uplc-profile-test",
            () -> {
              UplcProfile.Collector c = UplcProfile.install("counts");
              try {
                UplcAst.Program p = UplcFlatDecoder.decode(flat);
                box.collector = c;
                return p;
              } finally {
                UplcProfile.remove();
              }
            });
    assertEquals(orig.term(), decoded.term());
    // The decoded program evaluates to the same value as the original term.
    assertEquals(evalPlain(orig.term()).value(), evalPlain(decoded.term()).value());

    UplcProfile.Collector c = box.collector;
    assertNotNull(c);
    if (!UplcProfile.ENABLED) {
      assertEquals(0, c.decodeReq);
      return;
    }
    assertEquals(1, c.decodeReq);
    assertEquals(1, c.decodeOk);
    assertEquals(0, c.decodeFail);
    assertEquals(flat.length, c.decodeInputBytes);
    long tags = 0;
    for (long v : c.termTags) {
      tags += v;
    }
    assertTrue(tags > 0);
    // addLambda's constants: integers 41 and 1 (two ground integer constants).
    assertTrue(c.groundConsts[0] >= 2);
  }

  @Test
  @DisplayName("special builtin budget exhaustion attributes to failedCharge, not failedValidation")
  void specialBudgetExhaustionChargesToCharge() {
    // (force chooseUnit) unit 7: a special builtin on the evalSaturated special path.
    UplcAst.Term term =
        app(app(force(builtinFn(UplcAst.BuiltinFunction.CHOOSE_UNIT)), conUnit()), conInt(7));
    CekMachine.EvalResult exact = evalPlain(term);
    assertEquals(7, intOf(exact));
    ExBudget full = exact.budget();
    ExBudget oneShort = new ExBudget(full.cpu() - 1, full.memory());

    RuntimeException plainError =
        assertThrows(RuntimeException.class, () -> CekMachine.evaluateWithinBudget(term, oneShort));
    Box box = new Box();
    RuntimeException profiledError =
        assertThrows(
            RuntimeException.class, () -> evalProfiledWithin(term, oneShort, "counts", box));
    assertEquals(plainError.getClass(), profiledError.getClass());
    assertEquals(plainError.getMessage(), profiledError.getMessage());
    assertInstanceOf(CostModel.BudgetExhausted.class, profiledError);

    if (!UplcProfile.ENABLED) {
      return;
    }
    UplcProfile.Collector c = box.collector;
    assertNotNull(c);
    int ord = UplcAst.BuiltinFunction.CHOOSE_UNIT.ordinal();
    // The exhaustion happens inside the special builtin charge (phase 1), after the charge
    // started and before it succeeded: never misclassified as a validation failure.
    assertEquals(1, c.builtinChargeStarted[ord]);
    assertEquals(0, c.builtinChargeSucceeded[ord]);
    assertEquals(1, c.builtinFailedCharge[ord]);
    assertEquals(0, c.builtinFailedValidation[ord]);
    assertEquals(0, c.builtinFailedDenotation[ord]);
    assertEquals(1, c.evalFailed);
    assertEquals(1, c.evalFailedBudget);
  }

  @Test
  @DisplayName("fused choice unbound branch variable attributes to failedValidation only")
  void fusedChoiceUnboundBranchIsValidationFailure() {
    // (force (force chooseList)) [] <unbound var 5> 0 (chooseList takes two forces): the
    // scrutinee is a constant so the fused-choice probe fires, and branch-leaf validation throws
    // before any builtin charge happens.
    UplcAst.Term term =
        app(
            app(
                app(force(force(builtinFn(UplcAst.BuiltinFunction.CHOOSE_LIST))), intList()),
                var(5)),
            conInt(0));
    // chooseList arity is 3 (scrutinee + 2 branches): the failure happens in branch-leaf
    // validation, before any branch is selected or applied.
    RuntimeException plainError = assertThrows(RuntimeException.class, () -> evalPlain(term));
    Box box = new Box();
    RuntimeException profiledError =
        assertThrows(RuntimeException.class, () -> evalProfiled(term, "counts", box));
    assertEquals(plainError.getClass(), profiledError.getClass());
    assertEquals(plainError.getMessage(), profiledError.getMessage());

    if (!UplcProfile.ENABLED) {
      return;
    }
    UplcProfile.Collector c = box.collector;
    assertNotNull(c);
    int ord = UplcAst.BuiltinFunction.CHOOSE_LIST.ordinal();
    // The probe fired (choiceFused) but the charge never started: validation owns the failure.
    assertEquals(1, c.choiceFused);
    assertEquals(0, c.builtinChargeStarted[ord]);
    assertEquals(1, c.builtinFailedValidation[ord]);
    assertEquals(0, c.builtinFailedCharge[ord]);
    assertEquals(0, c.builtinFailedDenotation[ord]);
  }

  @Test
  @DisplayName("direct addInteger records its transient spine push in stackMaxDepth")
  void directAddIntegerRecordsStackDepth() {
    Box box = new Box();
    CekMachine.EvalResult r = evalProfiled(add(), "counts", box);
    assertEquals(42, intOf(r));

    if (!UplcProfile.ENABLED) {
      return;
    }
    UplcProfile.Collector c = box.collector;
    assertNotNull(c);
    // addInteger 41 1 pushes exactly one spine frame (popped before the next loop-top
    // observation): push-site accounting must see it.
    assertEquals(1, c.stackMaxDepth);
  }

  @Test
  @DisplayName("repeated tailList on one spine records a typed tail-cache hit")
  void typedTailCacheHit() {
    // (\t -> addInteger (headList (tailList t)) (headList (tailList t))) (tailList [1,2,3]):
    // the argument spine is evaluated once, so both tailList applications share one
    // DroppedHeadList: first a miss, then a hit. Result is 3 + 3.
    UplcAst.Term tailOfT = app(force(builtinFn(UplcAst.BuiltinFunction.TAIL_LIST)), var(1));
    UplcAst.Term headOfTail = app(force(builtinFn(UplcAst.BuiltinFunction.HEAD_LIST)), tailOfT);
    UplcAst.Term body =
        app(app(builtinFn(UplcAst.BuiltinFunction.ADD_INTEGER), headOfTail), headOfTail);
    UplcAst.Term term =
        app(lam(body), app(force(builtinFn(UplcAst.BuiltinFunction.TAIL_LIST)), intList(1, 2, 3)));
    Box box = new Box();
    CekMachine.EvalResult r = evalProfiled(term, "counts", box);
    assertEquals(6, intOf(r));

    if (!UplcProfile.ENABLED) {
      return;
    }
    UplcProfile.Collector c = box.collector;
    assertNotNull(c);
    assertEquals(3, c.builtinCalls[UplcAst.BuiltinFunction.TAIL_LIST.ordinal()]);
    assertEquals(1, c.tailCacheHit);
    assertEquals(2, c.tailCacheMiss);
  }

  @Test
  @DisplayName("per-pair pseudorandom sampler is reproducible and does not alias sparse pairs")
  void samplerNonAliasing() {
    // The Collector sampler needs no profiling flag: it is pure arithmetic over the caller's
    // per-(builtin, route) occurrence index, so this test is meaningful in every configuration.
    int n = UplcAst.BuiltinFunction.values().length;
    int add = UplcAst.BuiltinFunction.ADD_INTEGER.ordinal();
    int unIData = UplcAst.BuiltinFunction.UN_I_DATA.ordinal();
    int draws = 6400;

    UplcProfile.Collector c = new UplcProfile.Collector(true, n);
    Set<Long> setA = new HashSet<>();
    Set<Long> setB = new HashSet<>();
    for (long i = 1; i <= draws; i++) {
      c.builtinRoute[add][UplcProfile.ROUTE_PREFIX2]++;
      if (c.nextSampled(add, UplcProfile.ROUTE_PREFIX2)) {
        setA.add(i);
      }
      c.builtinRoute[unIData][UplcProfile.ROUTE_PREFIX1]++;
      if (c.nextSampled(unIData, UplcProfile.ROUTE_PREFIX1)) {
        setB.add(i);
      }
    }
    // Both pairs are sampled near 1/64 (mean 100 per 6400 draws; bounds are +-5 sigma).
    assertTrue(
        setA.size() > draws / 128 && setA.size() < draws / 32,
        () -> "addInteger samples out of range: " + setA.size());
    assertTrue(
        setB.size() > draws / 128 && setB.size() < draws / 32,
        () -> "unIData samples out of range: " + setB.size());
    // A shared periodic sampler would sample identical occurrence positions for both pairs.
    assertNotEquals(setA, setB);

    // Determinism: a fresh collector replays the identical decision sequence.
    UplcProfile.Collector replay = new UplcProfile.Collector(true, n);
    Set<Long> setA2 = new HashSet<>();
    for (long i = 1; i <= draws; i++) {
      replay.builtinRoute[add][UplcProfile.ROUTE_PREFIX2]++;
      if (replay.nextSampled(add, UplcProfile.ROUTE_PREFIX2)) {
        setA2.add(i);
      }
    }
    assertEquals(setA, setA2);

    // Counts mode never samples.
    UplcProfile.Collector counts = new UplcProfile.Collector(false, n);
    counts.builtinRoute[add][UplcProfile.ROUTE_PREFIX2]++;
    assertFalse(counts.nextSampled(add, UplcProfile.ROUTE_PREFIX2));
  }

  @Test
  @DisplayName("skew-binary environment jumps resolve deep indices in O(log N) hops")
  void environmentJumpLinksAreLogarithmic() {
    int depth = 1024;
    // A 1024-deep environment of distinct integer constants, built on this thread so the
    // thread-confined window observes every direct lookup below.
    UplcProfile.Collector c = UplcProfile.install("counts");
    CekMachine.CekEnvironment shared = CekMachine.CekEnvironment.EMPTY;
    CekMachine.CekValue[] vals = new CekMachine.CekValue[depth];
    try {
      for (int i = 0; i < depth; i++) {
        vals[i] = CekMachine.CekValue.Con.of(new UplcAst.Const.IntegerValue(BigInteger.valueOf(i)));
        shared = new CekMachine.CekEnvironment(vals[i], shared);
      }
      CekMachine.CekEnvironment env = shared;
      // Correctness on the direct entry point for every index (holds with or without profiling).
      for (int ix = 1; ix <= depth; ix++) {
        assertSame(vals[depth - ix], env.lookup(ix), "direct lookup of index " + ix);
      }
      // Unbound indices stay null.
      assertNull(env.lookup(0));
      assertNull(env.lookup(-1));
      assertNull(env.lookup(depth + 1));
      // Branching extensions from a shared ancestor resolve on both sides, including the
      // oldest binding through the shared spine.
      CekMachine.CekValue aHead =
          CekMachine.CekValue.Con.of(new UplcAst.Const.IntegerValue(BigInteger.valueOf(10000)));
      CekMachine.CekValue bHead =
          CekMachine.CekValue.Con.of(new UplcAst.Const.IntegerValue(BigInteger.valueOf(20000)));
      CekMachine.CekEnvironment a = new CekMachine.CekEnvironment(aHead, shared);
      CekMachine.CekEnvironment b = new CekMachine.CekEnvironment(bHead, shared);
      assertSame(aHead, a.lookup(1));
      assertSame(bHead, b.lookup(1));
      assertSame(vals[depth - 1], a.lookup(2));
      assertSame(vals[depth - 1], b.lookup(2));
      assertSame(vals[0], a.lookup(depth + 1));
      assertSame(vals[0], b.lookup(depth + 1));
    } finally {
      UplcProfile.remove();
    }

    // The hot lookupVar path: 1024 nested lambdas applied to 1024 constants, the body
    // referencing the outermost binder (index 1024), which must resolve to the first argument.
    UplcAst.Term body = var(depth);
    for (int i = 0; i < depth; i++) {
      body = lam(body);
    }
    UplcAst.Term applied = body;
    for (int i = 0; i < depth; i++) {
      applied = app(applied, conInt(i));
    }
    Box box = new Box();
    CekMachine.EvalResult r = evalProfiled(applied, "counts", box);
    assertEquals(0, intOf(r));

    if (!UplcProfile.ENABLED) {
      return;
    }
    // With degenerate jump links (jump == tail everywhere) every deep index traverses linearly
    // — 1023 hops for index 1024 and zero genuine jump transitions. Logarithmic links keep
    // every index within O(log N) hops on both entry points.
    assertTrue(c.lookupJumpHops[1] > 0, "no genuine jump transition on the direct path");
    assertTrue(c.lookupMaxHops[1] <= 20, "max direct-path hops: " + c.lookupMaxHops[1]);
    UplcProfile.Collector d = box.collector;
    assertNotNull(d);
    assertTrue(d.lookupJumpHops[0] > 0, "no genuine jump transition on the hot path");
    assertTrue(d.lookupMaxHops[0] <= 20, "max hot-path hops: " + d.lookupMaxHops[0]);
  }

  private static UplcAst.Term bytesConst(byte... bs) {
    return new UplcAst.Term.Constant(UplcAst.Const.ByteStringValue.fromOwnedBytes(bs.clone()));
  }

  /** Evaluate a closed builder term and return its constant: the checked way to mint Data. */
  private static UplcAst.Const evalConst(UplcAst.Term term) {
    CekMachine.EvalResult r = evalPlain(term);
    return ((CekMachine.CekValue.Con) r.value()).value();
  }

  private static UplcAst.Const dataOfInteger(long v) {
    return evalConst(app(builtinFn(UplcAst.BuiltinFunction.I_DATA), conInt(v)));
  }

  private static UplcAst.Const dataOfBytes(byte... bs) {
    return evalConst(app(builtinFn(UplcAst.BuiltinFunction.B_DATA), bytesConst(bs)));
  }

  private static UplcAst.Const dataOfConstr(long tag) {
    UplcAst.Term emptyDataList =
        new UplcAst.Term.Constant(new UplcAst.Const.ProtoList(UplcAst.Type.DATA, List.of()));
    return evalConst(
        app(app(builtinFn(UplcAst.BuiltinFunction.CONSTR_DATA), conInt(tag)), emptyDataList));
  }

  private static UplcAst.Const dataOfList() {
    UplcAst.Term emptyDataList =
        new UplcAst.Term.Constant(new UplcAst.Const.ProtoList(UplcAst.Type.DATA, List.of()));
    return evalConst(app(builtinFn(UplcAst.BuiltinFunction.LIST_DATA), emptyDataList));
  }

  @Test
  @DisplayName("worker-thread collector is removed on the worker that installed it")
  void workerThreadCollectorCleanup() {
    // Install/remove happen on the DeepStack worker; the assertion must observe the worker
    // thread, not the initiating test thread (asserting here alone proves nothing).
    boolean workerClean =
        DeepStack.run(
            "uplc-profile-test",
            () -> {
              UplcProfile.Collector c = UplcProfile.install("counts");
              try {
                CekMachine.evaluateWithBudget(add());
              } finally {
                UplcProfile.remove();
              }
              return UplcProfile.current() == null;
            });
    assertTrue(workerClean, "collector leaked on the DeepStack worker");
    assertNull(UplcProfile.current());
  }
}
