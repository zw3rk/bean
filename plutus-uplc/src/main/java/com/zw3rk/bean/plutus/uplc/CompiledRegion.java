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

import java.lang.classfile.ClassFile;
import java.lang.classfile.CodeBuilder;
import java.lang.classfile.MethodBuilder;
import java.lang.constant.ClassDesc;
import java.lang.constant.ConstantDescs;
import java.lang.constant.MethodTypeDesc;
import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Level 3 of the Plutus script compilation cache: JIT regions for hot nodes of a {@link
 * CompiledProgram}, served by {@link CompiledCek}.
 *
 * <p>Each region is a generated hidden class that directly implements {@link Region}: one instance
 * method {@code enter} performs exactly the interpreter's actions for its shape — charging the
 * fused groups through {@link CostModel#chargeGroup} with the pre-resolved {@code groupTable} (the
 * same call, so budgets — including the {@link CostModel.BudgetExhausted} failure point and spent —
 * are identical), then building the same {@link CekMachine.CekValue}s — and either returns the
 * completed value or tail-calls back into the {@link CompiledCek} loop through the caller-owned
 * {@code next} pair, so evaluator threads never allocate per call (no context record, no step
 * record, no {@code MethodHandle} invocation, no map lookup) and the JVM stack never grows.
 *
 * <p>Three shapes compile: a single {@code Lambda}/{@code Delay} closure leaf; a straight-line
 * chain of up to {@link #MAX_REGION_STEPS} {@code Let} bindings over compilable leaf arguments
 * (each binding extends the environment exactly as the {@code CK_LET} pop does) ending in either a
 * leaf value or a tail-call; and an {@code If} over a compilable leaf condition (the branch
 * selection charges the delay group and the constant builtin cost before the boolean check, exactly
 * as the {@code CK_IF} pop does, through the shared {@link CekErrors} surface).
 *
 * <p>Installation is a {@link java.lang.invoke.VarHandle} CAS state machine on the node's volatile
 * {@code jit} slot ({@code null} to {@code QUEUED}, owned by the single compiler thread
 * afterwards): no missed thresholds, no double-enqueues, and a full queue releases the claim so a
 * later hit retries once the queue drains. A refused or failed build pins {@code FAILED} and never
 * retries, so the tier fails closed to the interpreter. Compilation never runs on an evaluator
 * thread: hot nodes are offered to a bounded (64-deep, drop-on-full) queue drained by a single
 * daemon compiler thread. Gate: {@code -Dcardano.bean.plutus.region=true} cuts L3 in (it only
 * serves inside the compiled tier, so {@code -Dcardano.bean.plutus.ir=true} is required too); both
 * default off.
 */
public final class CompiledRegion {

  private static final System.Logger LOG = System.getLogger(CompiledRegion.class.getName());

  /**
   * System property gating the whole tier (default {@code true}; set {@code false} to revert).
   */
  public static final String ENABLE_PROPERTY = "cardano.bean.plutus.region";

  /** Whether regions may build and serve (default ON; kill-switch {@code =false}). */
  public static boolean enabled() {
    return !"false".equalsIgnoreCase(System.getProperty(ENABLE_PROPERTY, "true"));
  }

  /**
   * Closure creations at one node before it is offered to the compiler thread. Past L2's
   * program-level threshold (a compiled program exists from the 4th use): a lambda must fire
   * repeatedly within runs to earn a region.
   */
  static final int HOT_AFTER_HITS = 32;

  /** Bounded compiler-queue depth: offers past it release, so evaluators never block or grow. */
  static final int QUEUE_CAPACITY = 64;

  /** Longest straight-line {@code Let} chain one region compiles; longer chains tail-call out. */
  static final int MAX_REGION_STEPS = 32;

  /**
   * A compiled region: trampolined entry over the caller's operand slots. Executes this region
   * starting at {@code node} in {@code env}: returns a non-null {@link CekMachine.CekValue} when
   * the region completes with a value, or {@code null} to tail-call {@code (CompiledProgram.Node)
   * next[0]} in {@code (CekMachine.CekEnvironment) next[1]}. Failures propagate exactly as the
   * interpreter's (same charges, same order, same errors).
   */
  public interface Region {
    CekMachine.CekValue enter(
        CostModel cost,
        CompiledProgram program,
        CompiledProgram.GroupCosts[] groupTable,
        CompiledProgram.Node node,
        CekMachine.CekEnvironment env,
        Object[] next);
  }

  private CompiledRegion() {}

  // ── hotness + async compile ───────────────────────────────────────────────

  private static final AtomicLong CLASS_SEQ = new AtomicLong();
  private static final AtomicLong INSTALLED = new AtomicLong();
  private static final AtomicLong FAILURES = new AtomicLong();

  /** Regions installed so far (diagnostics). */
  public static long regionsInstalled() {
    return INSTALLED.get();
  }

  /** Region builds refused so far (each stays on the interpreter; never retried). */
  public static long regionFailures() {
    return FAILURES.get();
  }

  /** Builds currently waiting on the compiler thread (diagnostics). */
  public static int pendingRegions() {
    return JitWorker.PENDING.size();
  }

  /**
   * Record one interpreted evaluation at {@code node}; offer it to the compiler thread exactly
   * once, when its hit count reaches {@link #HOT_AFTER_HITS}. The {@code null} to {@code QUEUED}
   * claim is a CAS, so concurrent evaluators neither miss the threshold nor double-enqueue; a full
   * queue releases the claim so a later hit retries once the queue drains. Evaluator threads never
   * block here: starting the worker is lazy, and a full queue drops the offer.
   */
  static void noteHot(CompiledProgram.Node node) {
    if (!enabled()) {
      return;
    }
    if (node.jit != null) {
      return;
    }
    if (++node.hits >= HOT_AFTER_HITS
        && CompiledProgram.Node.casJit(node, null, CompiledProgram.Node.QUEUED)) {
      if (!JitWorker.PENDING.offer(node)) {
        // Queue full: release QUEUED so a later hit can retry once the queue drains.
        CompiledProgram.Node.casJit(node, CompiledProgram.Node.QUEUED, null);
      }
    }
  }

  /** Lazy holder: the daemon compiler thread starts only on the first hot offer. */
  private static final class JitWorker {
    static final BlockingQueue<CompiledProgram.Node> PENDING =
        new ArrayBlockingQueue<>(QUEUE_CAPACITY);

    static {
      Thread thread = new Thread(CompiledRegion::drain, "bean-uplc-region-jit");
      thread.setDaemon(true);
      thread.start();
    }
  }

  /** Drain hot nodes forever: build, define, install — or refuse and move on. */
  private static void drain() {
    for (; ; ) {
      CompiledProgram.Node node;
      try {
        node = JitWorker.PENDING.take();
      } catch (InterruptedException e) {
        Thread.currentThread().interrupt();
        return;
      }
      try {
        compileAndInstall(node);
      } catch (Throwable t) {
        // Defensive only: compileAndInstall refuses internally. Never let the loop die.
        try {
          node.jit = CompiledProgram.Node.FAILED;
        } catch (Throwable ignored) {
          // Nothing to pin; move on to the next node.
        }
        LOG.log(
            System.Logger.Level.WARNING,
            "[plutus-region] compile refused, staying interpreted: " + t);
      }
    }
  }

  /**
   * Build the region class for a hot node and publish it on {@code node.jit}. Definition and
   * verification happen here, on the compiler thread: a bad class fails here, never on an
   * evaluator. Only the compiler thread runs this for a node it owns (out of {@code QUEUED}), so
   * the terminal stores need no CAS.
   */
  private static void compileAndInstall(CompiledProgram.Node node) {
    if (!enabled()) {
      CompiledProgram.Node.casJit(node, CompiledProgram.Node.QUEUED, null);
      return;
    }
    try {
      Plan plan = scan(node);
      if (plan == null) {
        node.jit = CompiledProgram.Node.FAILED;
        return;
      }
      byte[] bytes = buildRegion(plan);
      MethodHandles.Lookup hidden =
          MethodHandles.lookup()
              .defineHiddenClass(bytes, true, MethodHandles.Lookup.ClassOption.NESTMATE);
      MethodHandle ctor =
          hidden
              .findConstructor(hidden.lookupClass(), MethodType.methodType(void.class))
              .asType(MethodType.methodType(Region.class));
      Region region = (Region) ctor.invokeExact();
      node.jit = region;
      INSTALLED.incrementAndGet();
    } catch (Throwable t) {
      node.jit = CompiledProgram.Node.FAILED;
      FAILURES.incrementAndGet();
      LOG.log(
          System.Logger.Level.WARNING, "[plutus-region] compile refused, staying interpreted: " + t);
    }
  }

  // ── compilation plans ─────────────────────────────────────────────────────

  /** A straight-line {@code Let} binding: the argument leaf and how to reach it. */
  private record Binding(boolean wrapped, byte leafOp, boolean fromDelay) {}

  /** How a {@code Let} chain ends: a leaf value, or a tail-call back into the CEK loop. */
  private sealed interface Tail permits TailLeaf, TailCall {}

  /** The chain's final body node is itself a compilable leaf: return its value directly. */
  private record TailLeaf(byte leafOp, boolean fromDelay) implements Tail {}

  /** The chain's final body node needs the interpreter: tail-call it with the extended env. */
  private record TailCall() implements Tail {}

  /** What one region executes: a closure leaf, a {@code Let} chain, or an {@code If}. */
  private sealed interface Plan permits LambdaPlan, LetPlan, IfPlan {}

  /** A single {@code Lambda}/{@code Delay} closure leaf. */
  private record LambdaPlan(boolean fromDelay) implements Plan {}

  /** A straight-line chain of {@code Let} bindings over leaf arguments plus its tail. */
  private record LetPlan(List<Binding> bindings, Tail tail) implements Plan {}

  /** An {@code If} over a compilable leaf condition. */
  private record IfPlan(boolean condWrapped, byte condOp, boolean condFromDelay) implements Plan {}

  /** Whether a node evaluates inline without touching the frame stack. */
  private static boolean isLeaf(byte op) {
    return op == CompiledProgram.OP_VAR
        || op == CompiledProgram.OP_CONST
        || op == CompiledProgram.OP_LAMBDA
        || op == CompiledProgram.OP_DELAY
        || op == CompiledProgram.OP_BUILTIN
        || op == CompiledProgram.OP_FORCED_BUILTIN;
  }

  /** Unwrap one {@code ARG_LEAF} layer; {@code null}-safe (a missing child refuses the plan). */
  private static CompiledProgram.Node unwrap(CompiledProgram.Node node) {
    if (node == null) {
      return null;
    }
    if (node.op == CompiledProgram.OP_ARG_LEAF) {
      return node.a;
    }
    return node;
  }

  /** Scan a hot entry node into a region plan, or {@code null} to refuse it (stays interpreted). */
  private static Plan scan(CompiledProgram.Node node) {
    if (node == null) {
      return null;
    }
    return switch (node.op) {
      case CompiledProgram.OP_LAMBDA -> new LambdaPlan(false);
      case CompiledProgram.OP_DELAY -> new LambdaPlan(true);
      case CompiledProgram.OP_LET -> scanLet(node);
      case CompiledProgram.OP_IF -> scanIf(node);
      default -> null;
    };
  }

  /**
   * Scan a {@code Let} chain: each binding's argument (at {@code kids[0]}, past one {@code
   * ARG_LEAF} wrapper) must be a compilable leaf. The chain walks the bodies ({@code a}); the
   * final body is a value when it is itself a leaf, else a tail-call.
   */
  private static Plan scanLet(CompiledProgram.Node entry) {
    List<Binding> bindings = new ArrayList<>();
    CompiledProgram.Node cur = entry;
    while (cur != null
        && cur.op == CompiledProgram.OP_LET
        && bindings.size() < MAX_REGION_STEPS) {
      if (cur.kids == null || cur.kids.length == 0) {
        return null;
      }
      CompiledProgram.Node raw = cur.kids[0];
      boolean wrapped = raw != null && raw.op == CompiledProgram.OP_ARG_LEAF;
      CompiledProgram.Node arg = wrapped ? raw.a : raw;
      if (arg == null || !isLeaf(arg.op)) {
        break;
      }
      bindings.add(new Binding(wrapped, arg.op, arg.op == CompiledProgram.OP_DELAY));
      cur = cur.a;
    }
    if (bindings.isEmpty() || cur == null) {
      return null;
    }
    CompiledProgram.Node tail = unwrap(cur);
    Tail end;
    if (tail != null && isLeaf(tail.op)) {
      end = new TailLeaf(tail.op, tail.op == CompiledProgram.OP_DELAY);
    } else {
      end = new TailCall();
    }
    return new LetPlan(List.copyOf(bindings), end);
  }

  /** Scan an {@code If}: the condition ({@code a}) must be a compilable leaf. */
  private static Plan scanIf(CompiledProgram.Node node) {
    boolean wrapped = node.a != null && node.a.op == CompiledProgram.OP_ARG_LEAF;
    CompiledProgram.Node cond = wrapped ? node.a.a : node.a;
    if (cond == null || !isLeaf(cond.op)) {
      return null;
    }
    return new IfPlan(wrapped, cond.op, cond.op == CompiledProgram.OP_DELAY);
  }

  // ── interpreter-parity helpers (called from generated bytecode) ──────────

  /**
   * The computing-arm {@code VAR} lookup: levels 1-3 off the head, exactly as {@link
   * CompiledCek}'s, throwing the baseline's error when unbound.
   */
  static CekMachine.CekValue lookupVar(CekMachine.CekEnvironment env, int ix) {
    CekMachine.CekValue value = CompiledCek.lookup(env, ix);
    if (value == null) {
      throw CekErrors.unboundVariable(ix);
    }
    return value;
  }

  /**
   * The {@code CK_LET} pop environment step: extend the entry environment unless it is empty (the
   * baseline represents the empty environment as {@code null}).
   */
  static CekMachine.CekEnvironment extendEnv(
      CekMachine.CekEnvironment env, CekMachine.CekValue value) {
    if (env != null) {
      return env.extend(value);
    }
    return new CekMachine.CekEnvironment(value, CekMachine.CekEnvironment.EMPTY);
  }

  /** The computing-arm {@code BUILTIN} value: an unapplied builtin closure (shared singleton). */
  static CekMachine.CekValue evalBuiltin(UplcAst.BuiltinFunction fn) {
    return CekMachine.initialBuiltinApp(fn);
  }

  /** The computing-arm {@code FORCED_BUILTIN} value: a force-pinned builtin closure. */
  static CekMachine.CekValue evalForcedBuiltin(UplcAst.BuiltinFunction fn, int forces) {
    var shared = CekMachine.forcedBuiltinApp(fn, forces);
    return shared != null
        ? shared
        : new CekMachine.CekValue.BuiltinApp(fn, CekMachine.BuiltinArgs.EMPTY, forces);
  }

  /**
   * The {@code CK_IF} pop branch selection: charge the delay group and the constant builtin cost
   * before the type check — the baseline's saturation order — then validate the condition is a
   * boolean with the baseline's exact error and return the taken branch node.
   */
  static CompiledProgram.Node selectIfBranch(
      CostModel cost,
      CompiledProgram program,
      CompiledProgram.GroupCosts[] table,
      CompiledProgram.Node node,
      CekMachine.CekValue condVal) {
    cost.chargeGroup(program, table, node.ix);
    cost.addBuiltinCost(UplcAst.BuiltinFunction.IF_THEN_ELSE, List.of());
    boolean cond;
    if (condVal instanceof CekMachine.CekValue.Con(var c)
        && c instanceof UplcAst.Const.BoolValue(var b)) {
      cond = b;
    } else {
      throw CekErrors.ifCondMustBeBool();
    }
    return cond ? node.b : node.kids[0];
  }

  // ── bytecode ──────────────────────────────────────────────────────────────

  /** Param/local slots of the generated {@code enter}: 0 is {@code this}. */
  private static final int SLOT_NODE = 4;

  private static final int SLOT_ENV = 5;

  private static final int SLOT_NEXT = 6;

  /** Scratch locals: the current chain node, then the argument/bound value. */
  private static final int LOCAL_CUR = 7;

  private static final int LOCAL_TMP = 8;

  private static final ClassDesc CD_OBJECT = ClassDesc.of("java.lang.Object");

  private static final ClassDesc CD_REGION =
      ClassDesc.of("com.zw3rk.bean.plutus.uplc.CompiledRegion$Region");

  private static final ClassDesc CD_CEKVALUE =
      ClassDesc.of("com.zw3rk.bean.plutus.uplc.CekMachine$CekValue");

  private static final ClassDesc CD_CON =
      ClassDesc.of("com.zw3rk.bean.plutus.uplc.CekMachine$CekValue$Con");

  private static final ClassDesc CD_NODE_CLOSURE =
      ClassDesc.of("com.zw3rk.bean.plutus.uplc.CekMachine$CekValue$NodeClosure");

  private static final ClassDesc CD_ENV =
      ClassDesc.of("com.zw3rk.bean.plutus.uplc.CekMachine$CekEnvironment");

  private static final ClassDesc CD_COST = ClassDesc.of("com.zw3rk.bean.plutus.uplc.CostModel");

  private static final ClassDesc CD_PROGRAM =
      ClassDesc.of("com.zw3rk.bean.plutus.uplc.CompiledProgram");

  private static final ClassDesc CD_GROUPCOSTS =
      ClassDesc.of("com.zw3rk.bean.plutus.uplc.CompiledProgram$GroupCosts");

  private static final ClassDesc CD_NODE =
      ClassDesc.of("com.zw3rk.bean.plutus.uplc.CompiledProgram$Node");

  private static final ClassDesc CD_CONST = ClassDesc.of("com.zw3rk.bean.plutus.uplc.UplcAst$Const");

  private static final ClassDesc CD_BUILTIN_FN =
      ClassDesc.of("com.zw3rk.bean.plutus.uplc.UplcAst$BuiltinFunction");

  private static final ClassDesc CD_SELF =
      ClassDesc.of("com.zw3rk.bean.plutus.uplc.CompiledRegion");

  private static final MethodTypeDesc MT_VOID = MethodTypeDesc.of(ConstantDescs.CD_void);

  private static final MethodTypeDesc MT_ENTER =
      MethodTypeDesc.of(
          CD_CEKVALUE,
          CD_COST,
          CD_PROGRAM,
          CD_GROUPCOSTS.arrayType(),
          CD_NODE,
          CD_ENV,
          CD_OBJECT.arrayType());

  private static final MethodTypeDesc MT_CHARGE_GROUP =
      MethodTypeDesc.of(
          ConstantDescs.CD_void, CD_PROGRAM, CD_GROUPCOSTS.arrayType(), ConstantDescs.CD_int);

  private static final MethodTypeDesc MT_LOOKUP_VAR =
      MethodTypeDesc.of(CD_CEKVALUE, CD_ENV, ConstantDescs.CD_int);

  private static final MethodTypeDesc MT_EXTEND_ENV =
      MethodTypeDesc.of(CD_ENV, CD_ENV, CD_CEKVALUE);

  private static final MethodTypeDesc MT_EVAL_BUILTIN =
      MethodTypeDesc.of(CD_CEKVALUE, CD_BUILTIN_FN);

  private static final MethodTypeDesc MT_EVAL_FORCED_BUILTIN =
      MethodTypeDesc.of(CD_CEKVALUE, CD_BUILTIN_FN, ConstantDescs.CD_int);

  private static final MethodTypeDesc MT_SELECT_BRANCH =
      MethodTypeDesc.of(
          CD_NODE, CD_COST, CD_PROGRAM, CD_GROUPCOSTS.arrayType(), CD_NODE, CD_CEKVALUE);

  private static final MethodTypeDesc MT_CON_OF = MethodTypeDesc.of(CD_CON, CD_CONST);

  private static final MethodTypeDesc MT_CLOSURE_INIT =
      MethodTypeDesc.of(
          ConstantDescs.CD_void, CD_NODE, CD_ENV, ConstantDescs.CD_boolean);

  /**
   * Build the hidden-class bytes for one plan: a final class directly implementing {@link Region}
   * with a public no-arg constructor, instantiated once on the compiler thread. The {@code enter}
   * body is straight-line code (every check the interpreter does lives in the static helpers
   * above), so no stack-map frames are needed. All node references walk the {@code node} parameter
   * at runtime; only leaf-op dispatch and delay flags bake in.
   */
  private static byte[] buildRegion(Plan plan) {
    String name = "com.zw3rk.bean.plutus.uplc.CompiledRegion$L3_" + CLASS_SEQ.incrementAndGet();
    ClassDesc self = ClassDesc.of(name);
    return ClassFile.of()
        .build(
            self,
            clb -> {
              clb.withSuperclass(CD_OBJECT);
              clb.withFlags(ClassFile.ACC_PUBLIC | ClassFile.ACC_FINAL);
              clb.withInterfaceSymbols(CD_REGION);
              clb.withMethod(
                  "<init>",
                  MT_VOID,
                  ClassFile.ACC_PUBLIC,
                  (MethodBuilder mb) ->
                      mb.withCode(
                          (CodeBuilder cob) -> {
                            cob.aload(0);
                            cob.invokespecial(CD_OBJECT, "<init>", MT_VOID);
                            cob.return_();
                          }));
              clb.withMethod(
                  "enter",
                  MT_ENTER,
                  ClassFile.ACC_PUBLIC,
                  (MethodBuilder mb) -> mb.withCode((CodeBuilder cob) -> emitEnter(cob, plan)));
            });
  }

  /** Emit the {@code enter} body for a plan (straight-line: charges, leaf evals, env extends). */
  private static void emitEnter(CodeBuilder cob, Plan plan) {
    switch (plan) {
      case LambdaPlan(var fromDelay) -> {
        emitCharge(cob, SLOT_NODE);
        emitLeaf(cob, SLOT_NODE, lambdaLeafOp(fromDelay), fromDelay);
        cob.areturn();
      }
      case LetPlan(var bindings, var tail) -> {
        cob.aload(SLOT_NODE);
        cob.astore(LOCAL_CUR);
        for (Binding binding : bindings) {
          // Charge this Let's group, then its argument's group — the interpreter's order.
          emitCharge(cob, LOCAL_CUR);
          emitArgLoad(cob, binding.wrapped());
          emitCharge(cob, LOCAL_TMP);
          emitLeaf(cob, LOCAL_TMP, binding.leafOp(), binding.fromDelay());
          cob.astore(LOCAL_TMP);
          cob.aload(SLOT_ENV);
          cob.aload(LOCAL_TMP);
          cob.invokestatic(CD_SELF, "extendEnv", MT_EXTEND_ENV);
          cob.astore(SLOT_ENV);
          cob.aload(LOCAL_CUR);
          cob.getfield(CD_NODE, "a", CD_NODE);
          cob.astore(LOCAL_CUR);
        }
        if (tail instanceof TailLeaf(var leafOp, var fromDelay)) {
          emitCharge(cob, LOCAL_CUR);
          emitLeaf(cob, LOCAL_CUR, leafOp, fromDelay);
          cob.areturn();
        } else {
          emitTailCall(cob);
        }
      }
      case IfPlan(var condWrapped, var condOp, var condFromDelay) -> {
        cob.aload(SLOT_NODE);
        cob.astore(LOCAL_CUR);
        emitCharge(cob, LOCAL_CUR);
        cob.aload(LOCAL_CUR);
        cob.getfield(CD_NODE, "a", CD_NODE);
        if (condWrapped) {
          cob.getfield(CD_NODE, "a", CD_NODE);
        }
        cob.astore(LOCAL_TMP);
        emitCharge(cob, LOCAL_TMP);
        emitLeaf(cob, LOCAL_TMP, condOp, condFromDelay);
        cob.astore(LOCAL_TMP);
        cob.aload(1);
        cob.aload(2);
        cob.aload(3);
        cob.aload(LOCAL_CUR);
        cob.aload(LOCAL_TMP);
        cob.invokestatic(CD_SELF, "selectIfBranch", MT_SELECT_BRANCH);
        cob.astore(LOCAL_CUR);
        emitTailCall(cob);
      }
    }
  }

  /** The leaf op a single-closure region evaluates (only the body kind varies). */
  private static byte lambdaLeafOp(boolean fromDelay) {
    return fromDelay ? CompiledProgram.OP_DELAY : CompiledProgram.OP_LAMBDA;
  }

  /** Charge one node's group through the pre-resolved table: no per-step map lookup. */
  private static void emitCharge(CodeBuilder cob, int nodeSlot) {
    cob.aload(1);
    cob.aload(2);
    cob.aload(3);
    cob.aload(nodeSlot);
    cob.getfield(CD_NODE, "group", ConstantDescs.CD_short);
    cob.invokevirtual(CD_COST, "chargeGroup", MT_CHARGE_GROUP);
  }

  /** Load a {@code Let} argument node (past one {@code ARG_LEAF} wrapper when baked in). */
  private static void emitArgLoad(CodeBuilder cob, boolean wrapped) {
    cob.aload(LOCAL_CUR);
    cob.getfield(CD_NODE, "kids", CD_NODE.arrayType());
    cob.iconst_0();
    cob.aaload();
    if (wrapped) {
      cob.getfield(CD_NODE, "a", CD_NODE);
    }
    cob.astore(LOCAL_TMP);
  }

  /**
   * Evaluate the leaf in {@code nodeSlot} onto the stack: the same value the computing arm builds
   * for that op (the group charge precedes it, exactly as the interpreter orders them).
   */
  private static void emitLeaf(CodeBuilder cob, int nodeSlot, byte leafOp, boolean fromDelay) {
    switch (leafOp) {
      case CompiledProgram.OP_VAR -> {
        cob.aload(SLOT_ENV);
        cob.aload(nodeSlot);
        cob.getfield(CD_NODE, "ix", ConstantDescs.CD_int);
        cob.invokestatic(CD_SELF, "lookupVar", MT_LOOKUP_VAR);
      }
      case CompiledProgram.OP_CONST -> {
        cob.aload(nodeSlot);
        cob.getfield(CD_NODE, "k", CD_OBJECT);
        cob.checkcast(CD_CONST);
        cob.invokestatic(CD_CON, "of", MT_CON_OF);
      }
      case CompiledProgram.OP_LAMBDA, CompiledProgram.OP_DELAY -> {
        cob.new_(CD_NODE_CLOSURE);
        cob.dup();
        cob.aload(nodeSlot);
        cob.getfield(CD_NODE, "a", CD_NODE);
        cob.aload(SLOT_ENV);
        if (fromDelay || leafOp == CompiledProgram.OP_DELAY) {
          cob.iconst_1();
        } else {
          cob.iconst_0();
        }
        cob.invokespecial(CD_NODE_CLOSURE, "<init>", MT_CLOSURE_INIT);
      }
      case CompiledProgram.OP_BUILTIN -> {
        cob.aload(nodeSlot);
        cob.getfield(CD_NODE, "k", CD_OBJECT);
        cob.checkcast(CD_BUILTIN_FN);
        cob.invokestatic(CD_SELF, "evalBuiltin", MT_EVAL_BUILTIN);
      }
      case CompiledProgram.OP_FORCED_BUILTIN -> {
        cob.aload(nodeSlot);
        cob.getfield(CD_NODE, "k", CD_OBJECT);
        cob.checkcast(CD_BUILTIN_FN);
        cob.aload(nodeSlot);
        cob.getfield(CD_NODE, "ix", ConstantDescs.CD_int);
        cob.invokestatic(CD_SELF, "evalForcedBuiltin", MT_EVAL_FORCED_BUILTIN);
      }
      default -> throw new IllegalStateException("ARG_LEAF wraps only leaves, got op " + leafOp);
    }
  }

  /**
   * Tail-call back into the CEK loop with zero allocation beyond the caller's pair: {@code next[0]}
   * is the node, {@code next[1]} the environment; returning {@code null} selects the tail path.
   */
  private static void emitTailCall(CodeBuilder cob) {
    cob.aload(SLOT_NEXT);
    cob.iconst_0();
    cob.aload(LOCAL_CUR);
    cob.aastore();
    cob.aload(SLOT_NEXT);
    cob.iconst_1();
    cob.aload(SLOT_ENV);
    cob.aastore();
    cob.aconst_null();
    cob.areturn();
  }
}
