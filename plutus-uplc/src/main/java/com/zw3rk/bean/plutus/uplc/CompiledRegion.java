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
import java.lang.constant.MethodTypeDesc;
import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Level 3 of the Plutus script compilation cache: JIT regions for hot {@code Lambda}/{@code Delay}
 * nodes of a {@link CompiledProgram}, evaluated by {@link CompiledCek}.
 *
 * <p>A region compiles one hot node into a hidden class (JDK 25 {@link ClassFile} plus {@link
 * java.lang.invoke.MethodHandles.Lookup#defineHiddenClassWithClassData}) whose single static {@code
 * enter} method performs exactly the interpreter's action for that shape: charge the node's fused
 * group through {@link CostModel#chargeGroup} (the same call, so budgets — including the {@link
 * CostModel.BudgetExhausted} failure point and spent — are identical), then build the same {@link
 * CekMachine.CekValue.NodeClosure}. The node's own {@link CompiledProgram.Node} is the hidden
 * class's class data, anchoring each generated class to the node it serves; the installed {@link
 * Region} is published through the node's volatile {@code jit} slot, so evaluator threads pick it
 * up without locking.
 *
 * <p>Regions are trampolined CPS: generated code never calls back into the interpreter and never
 * recurses — it returns a {@link Step}, and {@link CompiledCek}'s loop drives it (a {@link
 * Step.Value} completes, a {@link Step.Enter} tail-calls the next node in place). JVM stack depth
 * therefore stays O(1) no matter how the source nests. The v1 generator emits only {@code Value}
 * leaves (the only shapes {@code Lambda}/{@code Delay} need); {@code Enter} is the forward protocol
 * for later multi-node shapes. Single-shot {@code ARG_LEAF} inlines stay interpreted (they never
 * reach the computing dispatch); only the computing-arm {@code Lambda}/{@code Delay} nodes served
 * by {@link CompiledCek} go hot.
 *
 * <p>Compilation never runs on an evaluator thread. A node that has built {@link #HOT_AFTER_HITS}
 * closures is offered once to a bounded (64-deep, drop-on-full) queue drained by a single daemon
 * compiler thread; a failed build leaves {@code jit} empty and is never retried, so the tier fails
 * closed to the interpreter. Gate: {@code -Dcardano.bean.plutus.region=true} cuts L3 in (it only
 * serves inside the compiled tier, so {@code -Dcardano.bean.plutus.ir=true} is required too); both
 * default off.
 */
public final class CompiledRegion {

  private static final System.Logger LOG = System.getLogger(CompiledRegion.class.getName());

  /**
   * System property gating the whole tier ({@code -Dcardano.bean.plutus.region=true} to cut in).
   */
  public static final String ENABLE_PROPERTY = "cardano.bean.plutus.region";

  /** Whether regions may build and serve. */
  public static boolean enabled() {
    return Boolean.parseBoolean(System.getProperty(ENABLE_PROPERTY, "false"));
  }

  /**
   * Closure creations at one node before it is offered to the compiler thread. Past L2's
   * program-level threshold (a compiled program exists from the 4th use): a lambda must fire
   * repeatedly within runs to earn a region.
   */
  static final int HOT_AFTER_HITS = 32;

  /** Bounded compiler-queue depth: offers past it drop, so evaluators never block or grow. */
  static final int QUEUE_CAPACITY = 64;

  /** One trampolined step produced by a region: complete with a value, or tail-call a node. */
  public sealed interface Step permits Step.Value, Step.Enter {
    /** The region completed: resume the CEK loop with this value. */
    record Value(CekMachine.CekValue value) implements Step {}

    /** The region tail-calls this node in this environment: no value yet, no stack grown. */
    record Enter(CompiledProgram.Node node, CekMachine.CekEnvironment env) implements Step {}
  }

  /** A compiled region: trampolined entry; failures propagate exactly as the interpreter's. */
  public interface Region {
    Step enter(RegionCtx ctx);
  }

  /** The region entry context: the live cost model, program, node served, and environment. */
  public record RegionCtx(
      CostModel cost,
      CompiledProgram program,
      CompiledProgram.Node node,
      CekMachine.CekEnvironment env) {}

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
   * Record one interpreted closure creation at {@code node}; offer it to the compiler thread
   * exactly once, when its racy hit count reaches {@link #HOT_AFTER_HITS}. Evaluator threads never
   * block here: starting the worker is lazy, and a full queue drops the offer.
   */
  static void noteHot(CompiledProgram.Node node) {
    if (!enabled()) {
      return;
    }
    if (++node.hits == HOT_AFTER_HITS) {
      JitWorker.PENDING.offer(node);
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

  /** Drain hot nodes forever: build, define, install — or count the refusal and move on. */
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
        FAILURES.incrementAndGet();
        LOG.log(
            System.Logger.Level.WARNING,
            "[plutus-region] compile refused, staying interpreted: " + t);
      }
    }
  }

  /**
   * Build the region class for a hot node and publish it on {@code node.jit}. Definition and
   * verification happen here, on the compiler thread: a bad class fails here, never on an
   * evaluator. Re-run safe: a lost race that finds {@code jit} set installs nothing.
   */
  private static void compileAndInstall(CompiledProgram.Node node)
      throws ReflectiveOperationException {
    if (!enabled()) {
      return;
    }
    int op = node.op;
    if (op != CompiledProgram.OP_LAMBDA && op != CompiledProgram.OP_DELAY) {
      return;
    }
    if (node.jit != null) {
      return;
    }
    byte[] bytes = buildRegion(op == CompiledProgram.OP_DELAY, node.group & 0xFFFF);
    MethodHandles.Lookup hidden =
        MethodHandles.lookup()
            .defineHiddenClassWithClassData(
                bytes, node, true, MethodHandles.Lookup.ClassOption.NESTMATE);
    MethodHandle mh =
        hidden.findStatic(
            hidden.lookupClass(), "enter", MethodType.methodType(Step.class, RegionCtx.class));
    Region region =
        ctx -> {
          try {
            return (Step) mh.invoke(ctx);
          } catch (RuntimeException | Error e) {
            throw e;
          } catch (Throwable t) {
            throw new IllegalStateException(t);
          }
        };
    node.jit = region;
    INSTALLED.incrementAndGet();
  }

  // ── bytecode ──────────────────────────────────────────────────────────────

  private static final ClassDesc CD_OBJECT = ClassDesc.of("java.lang.Object");
  private static final ClassDesc CD_REGION_CTX =
      ClassDesc.of("com.zw3rk.bean.plutus.uplc.CompiledRegion$RegionCtx");
  private static final ClassDesc CD_STEP =
      ClassDesc.of("com.zw3rk.bean.plutus.uplc.CompiledRegion$Step");
  private static final ClassDesc CD_STEP_VALUE =
      ClassDesc.of("com.zw3rk.bean.plutus.uplc.CompiledRegion$Step$Value");
  private static final ClassDesc CD_NODE =
      ClassDesc.of("com.zw3rk.bean.plutus.uplc.CompiledProgram$Node");
  private static final ClassDesc CD_NODE_CLOSURE =
      ClassDesc.of("com.zw3rk.bean.plutus.uplc.CekMachine$CekValue$NodeClosure");
  private static final ClassDesc CD_ENV =
      ClassDesc.of("com.zw3rk.bean.plutus.uplc.CekMachine$CekEnvironment");
  private static final ClassDesc CD_COST =
      ClassDesc.of("com.zw3rk.bean.plutus.uplc.CostModel");
  private static final ClassDesc CD_PROGRAM =
      ClassDesc.of("com.zw3rk.bean.plutus.uplc.CompiledProgram");

  private static final MethodTypeDesc MT_ENTER =
      MethodTypeDesc.ofDescriptor(
          "(Lcom/zw3rk/bean/plutus/uplc/CompiledRegion$RegionCtx;)"
              + "Lcom/zw3rk/bean/plutus/uplc/CompiledRegion$Step;");
  private static final MethodTypeDesc MT_COST =
      MethodTypeDesc.ofDescriptor("()Lcom/zw3rk/bean/plutus/uplc/CostModel;");
  private static final MethodTypeDesc MT_PROGRAM =
      MethodTypeDesc.ofDescriptor("()Lcom/zw3rk/bean/plutus/uplc/CompiledProgram;");
  private static final MethodTypeDesc MT_NODE =
      MethodTypeDesc.ofDescriptor("()Lcom/zw3rk/bean/plutus/uplc/CompiledProgram$Node;");
  private static final MethodTypeDesc MT_ENV =
      MethodTypeDesc.ofDescriptor("()Lcom/zw3rk/bean/plutus/uplc/CekMachine$CekEnvironment;");
  private static final MethodTypeDesc MT_CHARGE_GROUP =
      MethodTypeDesc.ofDescriptor("(Lcom/zw3rk/bean/plutus/uplc/CompiledProgram;I)V");
  private static final MethodTypeDesc MT_CLOSURE_INIT =
      MethodTypeDesc.ofDescriptor(
          "(Lcom/zw3rk/bean/plutus/uplc/CompiledProgram$Node;"
              + "Lcom/zw3rk/bean/plutus/uplc/CekMachine$CekEnvironment;Z)V");
  private static final MethodTypeDesc MT_VALUE_INIT =
      MethodTypeDesc.ofDescriptor("(Lcom/zw3rk/bean/plutus/uplc/CekMachine$CekValue;)V");

  /**
   * Build the hidden-class bytes for one closure shape: a final class with a single {@code public
   * static Step enter(RegionCtx)} method that charges the node's group, builds the closure over the
   * node's body in the entry environment, and returns it as a {@link Step.Value}. Straight-line
   * code (no branches), so no stack-map frames are needed.
   *
   * @param fromDelay whether the node is a {@code Delay} (thunk) rather than a {@code Lambda}
   * @param gid the node's fused group id, baked in as the {@code chargeGroup} argument
   */
  private static byte[] buildRegion(boolean fromDelay, int gid) {
    String name =
        "com.zw3rk.bean.plutus.uplc.CompiledRegion$L3_" + CLASS_SEQ.incrementAndGet();
    return ClassFile.of()
        .build(
            ClassDesc.of(name),
            clb -> {
              clb.withSuperclass(CD_OBJECT);
              clb.withFlags(ClassFile.ACC_PUBLIC | ClassFile.ACC_FINAL);
              clb.withMethod(
                  "enter",
                  MT_ENTER,
                  ClassFile.ACC_PUBLIC | ClassFile.ACC_STATIC,
                  (MethodBuilder mb) ->
                      mb.withCode(
                          (CodeBuilder cob) -> {
                            cob.aload(0);
                            cob.invokevirtual(CD_REGION_CTX, "cost", MT_COST);
                            cob.aload(0);
                            cob.invokevirtual(CD_REGION_CTX, "program", MT_PROGRAM);
                            cob.sipush(gid);
                            cob.invokevirtual(CD_COST, "chargeGroup", MT_CHARGE_GROUP);
                            cob.new_(CD_STEP_VALUE);
                            cob.dup();
                            cob.new_(CD_NODE_CLOSURE);
                            cob.dup();
                            cob.aload(0);
                            cob.invokevirtual(CD_REGION_CTX, "node", MT_NODE);
                            cob.getfield(CD_NODE, "a", CD_NODE);
                            cob.aload(0);
                            cob.invokevirtual(CD_REGION_CTX, "env", MT_ENV);
                            if (fromDelay) {
                              cob.iconst_1();
                            } else {
                              cob.iconst_0();
                            }
                            cob.invokespecial(CD_NODE_CLOSURE, "<init>", MT_CLOSURE_INIT);
                            cob.invokespecial(CD_STEP_VALUE, "<init>", MT_VALUE_INIT);
                            cob.areturn();
                          }));
            });
  }
}
