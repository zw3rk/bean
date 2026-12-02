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

import java.lang.invoke.MethodHandles;
import java.lang.invoke.VarHandle;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;

/**
 * Level 2b of the Plutus script compilation cache: the cost-model-independent superinstruction
 * graph of a validator.
 *
 * <p>A {@link CompiledProgram} is the closed validator {@code V} compiled once (on the fourth use
 * of its {@link PlutusProgramCache.Decoded} entry) into a graph of {@link Node}s evaluated by the
 * second interpreter loop ({@link CompiledCek}): the same CEK states and frame discipline as the
 * baseline, dispatched on one {@code int} tableswitch per node instead of pattern-matching terms,
 * with de Bruijn levels 1-3 read straight off the environment head and only-failable runs fused
 * into superinstructions. Every fused group carries the exact step-kind sequence it replaces (see
 * {@link #groupKinds}), charged through {@link CostModel#chargeGroup}, so budgets — including the
 * {@link CostModel.BudgetExhausted} failure point and spent — are identical to the baseline. Only
 * non-failable straight-line runs fuse; anything shape-unexpected falls back to the generic node
 * ops, which reproduce the baseline's errors through the shared {@link CekErrors} surface.
 *
 * <p>Superinstructions: {@link #OP_APPLY_N} (push {@code n} argument frames at once); {@link
 * #OP_ARG_LEAF} (a leaf argument evaluated inline at pop time, skipping the computing/returning
 * roundtrip); {@link #OP_FORCED_BUILTIN} ({@code FORCE^n} on a builtin, {@code n <= required});
 * {@link #OP_CALL_BUILTIN} (a saturated {@code [force^req b a..]}: group the dispatch, evaluate the
 * arguments, then the shared saturated call); {@link #OP_IF} (the {@code force[force(ifThenElse) c
 * (delay t)(delay e)]} shape: dispatch group, condition, delay group, the constant builtin cost,
 * the shared type-check message, then the branch); {@link #OP_LET} (an {@code [(lam x body) arg]}
 * beta-redex: evaluate the argument, extend, enter the body). Closures are {@link
 * CekMachine.CekValue.NodeClosure}s over nodes; tiers never mix (a prefix template is per tier).
 */
public final class CompiledProgram {

  /** System property gating the whole tier (default {@code true}; set {@code false} to revert). */
  public static final String ENABLE_PROPERTY = "cardano.bean.plutus.ir";

  /** Uses of a decoded entry before it compiles (spec N2). */
  public static final int COMPILE_AFTER_USES = 4;

  /** Whether the compiled tier may build and run (default ON; kill-switch {@code =false}). */
  public static boolean enabled() {
    return !"false".equalsIgnoreCase(System.getProperty(ENABLE_PROPERTY, "true"));
  }

  // ── node ops ──────────────────────────────────────────────────────────────

  public static final byte OP_VAR = 1;
  public static final byte OP_LAMBDA = 2;
  public static final byte OP_APPLY_N = 3;
  public static final byte OP_CONST = 4;
  public static final byte OP_BUILTIN = 5;
  public static final byte OP_DELAY = 6;
  public static final byte OP_FORCE = 7;
  public static final byte OP_ERROR = 8;
  public static final byte OP_CONSTR = 9;
  public static final byte OP_CASE = 10;
  public static final byte OP_ARG_LEAF = 11;
  public static final byte OP_FORCED_BUILTIN = 12;
  public static final byte OP_CALL_BUILTIN = 13;
  public static final byte OP_IF = 14;
  public static final byte OP_LET = 15;

  /**
   * One compiled node: {@code op} dispatches the interpreter, {@code ix} is the de Bruijn index
   * (VAR), the force count (FORCED_BUILTIN) or the second group id (IF delays); {@code a}/{@code
   * b}/{@code kids} are sub-nodes per op; {@code k} is the constant (CONST), builtin
   * (BUILTIN/FORCED_BUILTIN/CALL_BUILTIN), constructor tag (CONSTR, a {@link java.math.BigInteger})
   * or source branch list (CASE); {@code group} is the fused step-kind sequence in {@link
   * #groupKinds}; {@code hits} is the racy L3 hotness heuristic; {@code jit} is the L3 region
   * anchor.
   */
  public static final class Node {
    public final byte op;
    public final int ix;
    public final Node a;
    public final Node b;
    public final Node[] kids;
    public final Object k;
    public final short group;
    int hits;
    volatile Object jit;

    /**
     * Level 3 installation state machine on {@link #jit}: {@code null} is cold and eligible for
     * queuing, {@link #QUEUED} is offered to the compiler queue or being compiled, a {@link
     * com.zw3rk.bean.plutus.uplc.CompiledRegion.Region} is installed and serving, and {@link
     * #FAILED} is refused or failed and never retried. Only the {@code null} to {@link #QUEUED}
     * transition races across evaluator threads, so only it needs a CAS; the compiler thread owns
     * every transition out of {@link #QUEUED}.
     */
    static final Object QUEUED = new Object();

    /** Terminal refusal marker: compilation of this node was refused or failed. Never retried. */
    static final Object FAILED = new Object();

    private static final VarHandle JIT;

    static {
      try {
        JIT = MethodHandles.lookup().findVarHandle(Node.class, "jit", Object.class);
      } catch (ReflectiveOperationException e) {
        throw new ExceptionInInitializerError(e);
      }
    }

    /** CAS the {@link #jit} slot; the only racy L3 transition (cold to queued). */
    static boolean casJit(Node node, Object expected, Object update) {
      return JIT.compareAndSet(node, expected, update);
    }

    Node(byte op, int ix, Node a, Node b, Node[] kids, Object k, short group) {
      this.op = op;
      this.ix = ix;
      this.a = a;
      this.b = b;
      this.kids = kids;
      this.k = k;
      this.group = group;
    }
  }

  /** The per-(program, model) costing key: machine halves by value, plus the text measure. */
  public record GroupKey(
      CostModel.CekMachineCosts machine, BuiltinCostModel builtins, boolean textByBytes) {}

  /** Totals and running peaks of one group, plus whether any charge saturated. */
  public record GroupCosts(long cpu, long mem, long peakCpu, long peakMem, boolean overflow) {}

  /** The validator root. */
  public final Node root;

  /** The fused step-kind sequence per group id (a fresh {@code byte[]} per group). */
  public final byte[][] groupKinds;

  /** A shared single-CONSTANT group for the per-evaluation argument nodes. */
  private final short constGroup;

  private final ConcurrentHashMap<GroupKey, GroupCosts[]> groupMemo = new ConcurrentHashMap<>();

  private CompiledProgram(Node root, short constGroup, byte[][] groupKinds) {
    this.root = root;
    this.constGroup = constGroup;
    this.groupKinds = groupKinds;
  }

  /** The shared single-CONSTANT group id for ephemeral argument nodes. */
  short constGroup() {
    return constGroup;
  }

  /**
   * The group costings for a model, memoized per (machine, builtins, text measure). Simulated once
   * per key: totals plus peaks over the signed running sums; any saturation flags the exact replay
   * path.
   */
  GroupCosts[] costsFor(
      CostModel.CekMachineCosts machine, BuiltinCostModel builtins, boolean textByBytes) {
    return groupMemo.computeIfAbsent(
        new GroupKey(machine, builtins, textByBytes),
        key -> {
          GroupCosts[] table = new GroupCosts[groupKinds.length];
          long[] stepCpu = machine.stepCpu();
          long[] stepMem = machine.stepMem();
          for (int gid = 0; gid < groupKinds.length; gid++) {
            long[] cpuState = {0, 0, 0};
            long[] memState = {0, 0, 0};
            for (byte kind : groupKinds[gid]) {
              PrefixTemplate.ChargeLog.fold(cpuState, stepCpu[kind & 0xFF]);
              PrefixTemplate.ChargeLog.fold(memState, stepMem[kind & 0xFF]);
            }
            table[gid] =
                new GroupCosts(
                    cpuState[0],
                    memState[0],
                    cpuState[1],
                    memState[1],
                    cpuState[2] != 0 || memState[2] != 0);
          }
          return table;
        });
  }

  /**
   * Fetch-or-compile the program for a decoded entry that reached {@link #COMPILE_AFTER_USES} uses.
   * Returns {@code null} when the tier is disabled or the entry is not yet hot.
   *
   * <p>Compilation never runs on the caller: once hot, the first call enqueues the build on the
   * bounded daemon compiler pool and returns {@code null} immediately, so the adoption thread falls
   * back to the deterministic L1 CEK without blocking. Later uses serve the installed program (or
   * {@code null} forever when the tier declined). Races build twice and keep one winner (equivalent
   * programs, benign).
   */
  public static CompiledProgram forUses(PlutusProgramCache.Decoded decoded, int uses) {
    if (!enabled() || uses < COMPILE_AFTER_USES) {
      return null;
    }
    CompiledProgram program = decoded.ir();
    if (program != null) {
      return program;
    }
    if (decoded.irRefused()) {
      return null;
    }
    // The validator AST is immutable once decoded, so sharing the term reference with the worker
    // is the snapshot: compilation reads nothing else (no cost model, no budget, no caller state).
    UplcAst.Term term = decoded.program().term();
    if (!IN_FLIGHT.add(decoded)) {
      return null;
    }
    try {
      COMPILER.execute(new CompileTask(decoded, term));
    } catch (RuntimeException e) {
      IN_FLIGHT.remove(decoded);
    }
    return null;
  }

  /**
   * Test hook: wait until the background compiler is idle (nothing in flight, queue drained, no
   * active build), or {@code timeoutMs} elapses. Returns without failing on timeout; the caller
   * then observes whatever the fast path serves.
   */
  static void awaitPendingForTest(long timeoutMs) throws InterruptedException {
    long deadline = System.currentTimeMillis() + timeoutMs;
    while (System.currentTimeMillis() < deadline) {
      if (IN_FLIGHT.isEmpty()
          && COMPILER.getQueue().isEmpty()
          && COMPILER.getActiveCount() == 0) {
        return;
      }
      Thread.sleep(1);
    }
  }

  /** Decoded entries with a compile queued or running (dedup: at most one build each). */
  private static final Set<PlutusProgramCache.Decoded> IN_FLIGHT =
      ConcurrentHashMap.newKeySet();

  /**
   * Bounded daemon compiler pool: 2 threads, 64-deep queue, drop-on-full. A discarded offer also
   * drops its in-flight claim (see the handler), so a later use retries once the queue drains.
   * Never a {@code CallerRunsPolicy}: evaluator threads must not block on compilation.
   */
  private static final ThreadPoolExecutor COMPILER =
      new ThreadPoolExecutor(
          2,
          2,
          60L,
          TimeUnit.SECONDS,
          new ArrayBlockingQueue<>(64),
          r -> {
            Thread thread = new Thread(r, "bean-uplc-ir-compile");
            thread.setDaemon(true);
            return thread;
          },
          new ThreadPoolExecutor.DiscardPolicy() {
            @Override
            public void rejectedExecution(Runnable r, ThreadPoolExecutor e) {
              super.rejectedExecution(r, e);
              if (r instanceof CompileTask task) {
                IN_FLIGHT.remove(task.decoded);
              }
            }
          });

  /** One background build: compile the snapshotted term, then install-or-decline exactly once. */
  private record CompileTask(PlutusProgramCache.Decoded decoded, UplcAst.Term term)
      implements Runnable {
    @Override
    public void run() {
      try {
        CompiledProgram fresh;
        try {
          fresh = DeepStack.run("uplc-compile", () -> compile(term));
        } catch (GroupCapExceeded e) {
          // HC38: a tier limit, not a script verdict — upstream has no such cap. Decline once and
          // for all; the caller evaluates on the prefix or plain tier, which give the verdict.
          decoded.refuseIr();
          return;
        } catch (RuntimeException | Error e) {
          // Compilation is a deterministic function of the term: anything else recurs forever, so
          // fail closed to the interpreted tiers rather than re-queueing on every hot use.
          decoded.refuseIr();
          return;
        }
        synchronized (decoded) {
          if (decoded.ir() == null) {
            decoded.installIr(fresh);
          }
        }
      } finally {
        IN_FLIGHT.remove(decoded);
      }
    }
  }

  /**
   * The program needs more than {@link Short#MAX_VALUE} fused groups, the {@code short} group id's
   * range. A limit of this tier only: {@link #forUses} declines to compile instead of failing.
   */
  static final class GroupCapExceeded extends IllegalStateException {
    GroupCapExceeded() {
      super("compiled program exceeds 32767 fused groups");
    }
  }

  /**
   * Compile a closed validator term. The caller must already be on a DeepStack thread. Throws
   * {@link GroupCapExceeded} for a program beyond the tier's group-id range.
   */
  public static CompiledProgram compile(UplcAst.Term term) {
    Compiler compiler = new Compiler();
    Node root = compiler.compileTerm(term);
    short constGroup = compiler.singleGroup(CostModel.STEP_CONSTANT);
    return new CompiledProgram(root, constGroup, compiler.takeGroups());
  }

  /** Single-pass term-to-graph compiler with per-group kind registration. */
  private static final class Compiler {
    private final List<byte[]> groups = new ArrayList<>();

    byte[][] takeGroups() {
      return groups.toArray(new byte[0][]);
    }

    private short newGroup(byte... kinds) {
      if (groups.size() >= Short.MAX_VALUE) {
        throw new GroupCapExceeded();
      }
      groups.add(kinds.clone());
      return (short) (groups.size() - 1);
    }

    private short singleGroup(int stepKind) {
      return newGroup((byte) stepKind);
    }

    /** Wrap a leaf argument so the runner evaluates it inline at pop time. */
    private Node wrapLeaf(Node node) {
      byte op = node.op;
      if (op == OP_VAR || op == OP_LAMBDA || op == OP_CONST || op == OP_BUILTIN || op == OP_DELAY) {
        int kind =
            switch (op) {
              case OP_VAR -> CostModel.STEP_VAR;
              case OP_LAMBDA -> CostModel.STEP_LAMBDA;
              case OP_CONST -> CostModel.STEP_CONSTANT;
              case OP_BUILTIN -> CostModel.STEP_BUILTIN;
              case OP_DELAY -> CostModel.STEP_DELAY;
              default -> throw new IllegalStateException("unreachable leaf op: " + op);
            };
        return new Node(OP_ARG_LEAF, 0, node, null, null, null, singleGroup(kind));
      }
      return node;
    }

    Node compileTerm(UplcAst.Term term) {
      return switch (term) {
        case UplcAst.Term.Variable(var name) ->
            new Node(
                OP_VAR,
                name.deBruijnIndex(),
                null,
                null,
                null,
                null,
                singleGroup(CostModel.STEP_VAR));
        case UplcAst.Term.Lambda(var name, var body) ->
            new Node(
                OP_LAMBDA,
                0,
                compileTerm(body),
                null,
                null,
                null,
                singleGroup(CostModel.STEP_LAMBDA));
        case UplcAst.Term.Apply(var fn, var arg) -> compileApplySpine(term);
        case UplcAst.Term.Constant(var value) ->
            new Node(OP_CONST, 0, null, null, null, value, singleGroup(CostModel.STEP_CONSTANT));
        case UplcAst.Term.Builtin(int index) -> {
          var fn = UplcAst.BuiltinFunction.byIndex(index);
          yield new Node(OP_BUILTIN, 0, null, null, null, fn, singleGroup(CostModel.STEP_BUILTIN));
        }
        case UplcAst.Term.Delay(var body) ->
            new Node(
                OP_DELAY,
                0,
                compileTerm(body),
                null,
                null,
                null,
                singleGroup(CostModel.STEP_DELAY));
        case UplcAst.Term.Force(var body) -> compileForce(term, body);
        case UplcAst.Term.Error() ->
            new Node(OP_ERROR, 0, null, null, null, null, singleGroup(CostModel.STEP_ERROR));
        case UplcAst.Term.Constr(var tag, var fields) -> {
          Node[] kids = new Node[fields.size()];
          for (int i = 0; i < kids.length; i++) {
            kids[i] = compileTerm(fields.get(i));
          }
          yield new Node(OP_CONSTR, 0, null, null, kids, tag, singleGroup(CostModel.STEP_CONSTR));
        }
        case UplcAst.Term.Case(var scrutinee, var branches) -> {
          Node[] bodies = new Node[branches.size()];
          for (int i = 0; i < bodies.length; i++) {
            bodies[i] = compileTerm(branches.get(i).body());
          }
          yield new Node(
              OP_CASE,
              0,
              compileTerm(scrutinee),
              null,
              bodies,
              branches,
              singleGroup(CostModel.STEP_CASE));
        }
      };
    }

    /** Compile a {@code Force} term: fuse force runs on builtins, match the IF shape. */
    private Node compileForce(UplcAst.Term term, UplcAst.Term body) {
      // Strip every leading force: (base term, force count).
      int forces = 1;
      UplcAst.Term base = body;
      while (base instanceof UplcAst.Term.Force(var inner)) {
        forces++;
        base = inner;
      }
      if (base instanceof UplcAst.Term.Builtin(int index)) {
        var fn = UplcAst.BuiltinFunction.byIndex(index);
        int req = CekMachine.requiredForceCount(fn);
        if (forces <= req) {
          byte[] kinds = new byte[forces + 1];
          for (int i = 0; i < forces; i++) {
            kinds[i] = (byte) CostModel.STEP_FORCE;
          }
          kinds[forces] = (byte) CostModel.STEP_BUILTIN;
          return new Node(OP_FORCED_BUILTIN, forces, null, null, null, fn, newGroup(kinds));
        }
      }
      // The ifThenElse shape lives one force out: force[force(b) c (delay t)(delay e)].
      if (forces == 1) {
        Node fused = tryIf(body);
        if (fused != null) {
          return fused;
        }
      }
      return new Node(
          OP_FORCE, 0, compileTerm(body), null, null, null, singleGroup(CostModel.STEP_FORCE));
    }

    /** Flatten an application spine into (head term, argument terms left-to-right). */
    private record Spine(UplcAst.Term head, List<UplcAst.Term> args) {}

    private static Spine spine(UplcAst.Term term) {
      List<UplcAst.Term> reversed = new ArrayList<>();
      UplcAst.Term head = term;
      while (head instanceof UplcAst.Term.Apply(var fn, var arg)) {
        reversed.add(arg);
        head = fn;
      }
      List<UplcAst.Term> args = new ArrayList<>(reversed.size());
      for (int i = reversed.size() - 1; i >= 0; i--) {
        args.add(reversed.get(i));
      }
      return new Spine(head, args);
    }

    /** Compile an Apply term: LET, CALL_BUILTIN, IF-in-spine, else a fused APPLY_N. */
    private Node compileApplySpine(UplcAst.Term term) {
      Spine spine = spine(term);
      UplcAst.Term head = spine.head();
      List<UplcAst.Term> args = spine.args();
      // LET: a single-argument beta-redex.
      if (head instanceof UplcAst.Term.Lambda(var name, var lambdaBody) && args.size() == 1) {
        Node[] kids = {wrapLeaf(compileTerm(args.get(0)))};
        return new Node(
            OP_LET,
            0,
            compileTerm(lambdaBody),
            null,
            kids,
            null,
            newGroup((byte) CostModel.STEP_APPLY, (byte) CostModel.STEP_LAMBDA));
      }
      // Strip forces off the head: a saturated forced builtin is one CALL node.
      int forces = 0;
      UplcAst.Term base = head;
      while (base instanceof UplcAst.Term.Force(var inner)) {
        forces++;
        base = inner;
      }
      if (base instanceof UplcAst.Term.Builtin(int index)) {
        var fn = UplcAst.BuiltinFunction.byIndex(index);
        if (forces == CekMachine.requiredForceCount(fn) && args.size() == fn.arity()) {
          Node[] kids = new Node[args.size()];
          for (int i = 0; i < kids.length; i++) {
            kids[i] = wrapLeaf(compileTerm(args.get(i)));
          }
          byte[] kinds = new byte[args.size() + forces + 1];
          for (int i = 0; i < args.size(); i++) {
            kinds[i] = (byte) CostModel.STEP_APPLY;
          }
          for (int i = 0; i < forces; i++) {
            kinds[args.size() + i] = (byte) CostModel.STEP_FORCE;
          }
          kinds[kinds.length - 1] = (byte) CostModel.STEP_BUILTIN;
          return new Node(OP_CALL_BUILTIN, forces, null, null, kids, fn, newGroup(kinds));
        }
      }
      // Generic spine: push all argument frames at once.
      Node headNode = compileTerm(head);
      Node[] kids = new Node[args.size()];
      for (int i = 0; i < kids.length; i++) {
        kids[i] = wrapLeaf(compileTerm(args.get(i)));
      }
      byte[] kinds = new byte[args.size()];
      java.util.Arrays.fill(kinds, (byte) CostModel.STEP_APPLY);
      return new Node(OP_APPLY_N, 0, headNode, null, kids, null, newGroup(kinds));
    }

    /**
     * Match {@code Apply(Apply(Apply(Force(Builtin ifThenElse), c), Delay t), Delay e)}: the only
     * fused shape with two charge points (dispatch, then the two delays after the condition).
     */
    private Node tryIf(UplcAst.Term body) {
      Spine spine = spine(body);
      List<UplcAst.Term> args = spine.args();
      if (args.size() != 3) {
        return null;
      }
      if (!(spine.head() instanceof UplcAst.Term.Force(var forced))
          || !(forced instanceof UplcAst.Term.Builtin(int index))
          || UplcAst.BuiltinFunction.byIndex(index) != UplcAst.BuiltinFunction.IF_THEN_ELSE) {
        return null;
      }
      if (!(args.get(1) instanceof UplcAst.Term.Delay(var thenBody))
          || !(args.get(2) instanceof UplcAst.Term.Delay(var elseBody))) {
        return null;
      }
      byte[] dispatch = {
        (byte) CostModel.STEP_FORCE,
        (byte) CostModel.STEP_APPLY,
        (byte) CostModel.STEP_APPLY,
        (byte) CostModel.STEP_APPLY,
        (byte) CostModel.STEP_FORCE,
        (byte) CostModel.STEP_BUILTIN
      };
      short dispatchGroup = newGroup(dispatch);
      int delaysGroup = newGroup((byte) CostModel.STEP_DELAY, (byte) CostModel.STEP_DELAY);
      Node[] kids = {compileTerm(elseBody)};
      return new Node(
          OP_IF,
          delaysGroup,
          compileTerm(args.get(0)),
          compileTerm(thenBody),
          kids,
          null,
          dispatchGroup);
    }
  }
}
