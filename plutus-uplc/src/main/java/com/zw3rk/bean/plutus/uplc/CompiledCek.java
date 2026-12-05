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

import java.math.BigInteger;
import java.util.ArrayList;
import java.util.List;

/**
 * Level 2b evaluation tier: the second CEK loop, over a {@link CompiledProgram} graph instead of
 * terms.
 *
 * <p>The driver mirrors the baseline's unboxed loop state-for-state — the same computing/returning
 * discipline over the same flat parallel frame arrays — but dispatches on one {@code int}
 * tableswitch over node ops, reads de Bruijn levels 1-3 straight off the environment head, and
 * charges fused groups through {@link CostModel#chargeGroup}. Every failure (unbound variables,
 * misapplied/mis-forced values, missing case branches, builtin errors, budget exhaustion) goes
 * through the shared {@link CekErrors} surface with the baseline's exact messages, and the
 * top-level halt check is the shared one, so verdicts and budgets are identical to the plain path.
 * (The {@code -Dcardano.bean.cek.trace} builtin trace is a diagnostics backdoor the compiled loop
 * does not emit; it never affects verdicts or budgets.)
 *
 * <p>{@link #runApplied} evaluates an application the way the baseline does: charge startup, trace
 * the validator root to its function value (no halt arity check mid-trace, as with {@link
 * CekMachine#evaluatePrefix}), push one argument frame per constant, and run to the normal halt.
 */
public final class CompiledCek {

  private CompiledCek() {}

  private static final byte CK_APPLY_FUN = 1;
  private static final byte CK_APPLY_ARG = 2;
  private static final byte CK_FORCE = 3;
  private static final byte CK_CONSTR_ARG = 4;
  private static final byte CK_CASE = 5;
  private static final byte CK_APP_VALUE = 6;
  private static final byte CK_CALL_ARG = 7;
  private static final byte CK_IF = 8;
  private static final byte CK_LET = 9;

  /** Collecting constructor fields left-to-right over child nodes. */
  private record ConstrFrame(
      CekMachine.CekEnvironment env,
      BigInteger tag,
      List<CekMachine.CekValue> collected,
      CompiledProgram.Node[] kids,
      int next) {
    ConstrFrame next(int at) {
      return new ConstrFrame(env, tag, collected, kids, at);
    }
  }

  /** A pending case dispatch: the source branches plus the compiled bodies, index-aligned. */
  private record CaseFrame(
      CekMachine.CekEnvironment env,
      List<UplcAst.Term.Branch> branches,
      CompiledProgram.Node[] bodies) {}

  /** Collecting saturated-builtin arguments left-to-right over child nodes. */
  private static final class CallFrame {
    final UplcAst.BuiltinFunction fn;
    final CekMachine.CekEnvironment env;
    final List<CekMachine.CekValue> collected;
    final CompiledProgram.Node[] kids;
    int next;

    CallFrame(
        UplcAst.BuiltinFunction fn, CekMachine.CekEnvironment env, CompiledProgram.Node[] kids) {
      this.fn = fn;
      this.env = env;
      this.kids = kids;
      this.collected = new ArrayList<>(kids.length);
      // kids[0] evaluates directly (the runner starts computing on it), so collection resumes
      // at kids[1] — exactly as the baseline evaluates the first argument before collecting.
      this.next = 1;
    }
  }

  /** A pending ifThenElse branch selection. */
  private record IfFrame(
      CompiledProgram.Node thenNode,
      CompiledProgram.Node elseNode,
      int delays,
      CekMachine.CekEnvironment env) {}

  /** A pending let body with the environment the argument was evaluated in. */
  private record LetFrame(CompiledProgram.Node body, CekMachine.CekEnvironment env) {}

  /**
   * Evaluate the validator {@code program} applied to {@code argConsts} (the script's constant
   * arguments) under {@code cost} and {@code parameters}. The caller charges nothing first: startup
   * is charged here, exactly once, as the baseline does.
   */
  public static CekMachine.CekValue runApplied(
      CompiledProgram program,
      List<UplcAst.Const> argConsts,
      CostModel cost,
      CekMachine.MachineParameters parameters) {
    // Re-entrant on a DeepStack worker (the phase-2 path already is one): runs in place.
    return DeepStack.run(
        "uplc-compiled",
        () -> {
          cost.chargeStartup();
          // The k argument applications charge before the validator trace — the baseline's
          // outermost-first Apply order — so budgets (including the exhaustion point) match.
          int nargs = argConsts.size();
          for (int i = 0; i < nargs; i++) {
            cost.addTermCost(CostModel.STEP_APPLY);
          }
          boolean computing = true;
          CompiledProgram.Node curNode = program.root;
          CekMachine.CekEnvironment curEnv = CekMachine.CekEnvironment.EMPTY;
          CekMachine.CekValue curVal = null;

          byte[] fk = new byte[64];
          Object[] fa = new Object[64];
          Object[] fb = new Object[64];
          int sp = 0;
          boolean argsPushed = false;
          CekMachine.SaturatedArgs scratch = new CekMachine.SaturatedArgs();
          // Resolve the per-(program, model) group costings once: every step below charges
          // through this table instead of re-resolving (and memoizing) it per step.
          CompiledProgram.GroupCosts[] groupTable =
              program.costsFor(cost.machineCosts(), cost.builtinModel(), cost.textByBytes());
          // One tail-call pair per evaluation, reused by every L3 region entry: regions either
          // return a value or tail-call through this pair, so serving never allocates per call.
          Object[] regionNext = new Object[2];

          while (true) {
            if (computing) {
              switch (curNode.op) {
                case CompiledProgram.OP_VAR -> {
                  cost.chargeGroup(program, groupTable, curNode.group & 0xFFFF);
                  CekMachine.CekValue val = lookup(curEnv, curNode.ix);
                  if (val == null) {
                    throw CekErrors.unboundVariable(curNode.ix);
                  }
                  curVal = val;
                  computing = false;
                }
                case CompiledProgram.OP_LAMBDA -> {
                  if (curNode.jit instanceof CompiledRegion.Region region) {
                    // L3 region: a value completes, a null tail-calls through regionNext,
                    // so the JVM stack never grows and serving allocates nothing.
                    CekMachine.CekValue done =
                        region.enter(cost, program, groupTable, curNode, curEnv, regionNext);
                    if (done != null) {
                      curVal = done;
                      computing = false;
                    } else {
                      curNode = (CompiledProgram.Node) regionNext[0];
                      curEnv = (CekMachine.CekEnvironment) regionNext[1];
                    }
                  } else {
                    CompiledRegion.noteHot(curNode);
                    cost.chargeGroup(program, groupTable, curNode.group & 0xFFFF);
                    curVal = new CekMachine.CekValue.NodeClosure(curNode.a, curEnv, false);
                    computing = false;
                  }
                }
                case CompiledProgram.OP_APPLY_N -> {
                  cost.chargeGroup(program, groupTable, curNode.group & 0xFFFF);
                  int n = curNode.kids.length;
                  if (sp + n > fk.length) {
                    int nextCap = fk.length;
                    while (nextCap < sp + n) {
                      nextCap <<= 1;
                    }
                    fk = java.util.Arrays.copyOf(fk, nextCap);
                    fa = java.util.Arrays.copyOf(fa, nextCap);
                    fb = java.util.Arrays.copyOf(fb, nextCap);
                  }
                  for (int i = n - 1; i >= 0; i--) {
                    fk[sp] = CK_APPLY_FUN;
                    fa[sp] = curEnv;
                    fb[sp] = curNode.kids[i];
                    sp++;
                  }
                  curNode = curNode.a;
                }
                case CompiledProgram.OP_CONST -> {
                  cost.chargeGroup(program, groupTable, curNode.group & 0xFFFF);
                  curVal = CekMachine.CekValue.Con.of((UplcAst.Const) curNode.k);
                  computing = false;
                }
                case CompiledProgram.OP_BUILTIN -> {
                  cost.chargeGroup(program, groupTable, curNode.group & 0xFFFF);
                  var fn = (UplcAst.BuiltinFunction) curNode.k;
                  curVal = new CekMachine.CekValue.BuiltinApp(fn, CekMachine.BuiltinArgs.EMPTY, 0);
                  computing = false;
                }
                case CompiledProgram.OP_DELAY -> {
                  if (curNode.jit instanceof CompiledRegion.Region region) {
                    // L3 region: see OP_LAMBDA above.
                    CekMachine.CekValue done =
                        region.enter(cost, program, groupTable, curNode, curEnv, regionNext);
                    if (done != null) {
                      curVal = done;
                      computing = false;
                    } else {
                      curNode = (CompiledProgram.Node) regionNext[0];
                      curEnv = (CekMachine.CekEnvironment) regionNext[1];
                    }
                  } else {
                    CompiledRegion.noteHot(curNode);
                    cost.chargeGroup(program, groupTable, curNode.group & 0xFFFF);
                    curVal = new CekMachine.CekValue.NodeClosure(curNode.a, curEnv, true);
                    computing = false;
                  }
                }
                case CompiledProgram.OP_FORCE -> {
                  cost.chargeGroup(program, groupTable, curNode.group & 0xFFFF);
                  if (sp == fk.length) {
                    int nextCap = fk.length << 1;
                    fk = java.util.Arrays.copyOf(fk, nextCap);
                    fa = java.util.Arrays.copyOf(fa, nextCap);
                    fb = java.util.Arrays.copyOf(fb, nextCap);
                  }
                  fk[sp] = CK_FORCE;
                  sp++;
                  curNode = curNode.a;
                }
                case CompiledProgram.OP_ERROR -> {
                  cost.chargeGroup(program, groupTable, curNode.group & 0xFFFF);
                  throw CekErrors.errorTerm();
                }
                case CompiledProgram.OP_CONSTR -> {
                  cost.chargeGroup(program, groupTable, curNode.group & 0xFFFF);
                  var tag = (BigInteger) curNode.k;
                  if (curNode.kids.length == 0) {
                    curVal = new CekMachine.CekValue.ConstrApp(tag, List.of());
                    computing = false;
                  } else {
                    if (sp == fk.length) {
                      int nextCap = fk.length << 1;
                      fk = java.util.Arrays.copyOf(fk, nextCap);
                      fa = java.util.Arrays.copyOf(fa, nextCap);
                      fb = java.util.Arrays.copyOf(fb, nextCap);
                    }
                    fk[sp] = CK_CONSTR_ARG;
                    fa[sp] =
                        new ConstrFrame(
                            curEnv, tag, new ArrayList<>(curNode.kids.length), curNode.kids, 1);
                    sp++;
                    curNode = curNode.kids[0];
                  }
                }
                case CompiledProgram.OP_CASE -> {
                  cost.chargeGroup(program, groupTable, curNode.group & 0xFFFF);
                  if (sp == fk.length) {
                    int nextCap = fk.length << 1;
                    fk = java.util.Arrays.copyOf(fk, nextCap);
                    fa = java.util.Arrays.copyOf(fa, nextCap);
                    fb = java.util.Arrays.copyOf(fb, nextCap);
                  }
                  fk[sp] = CK_CASE;
                  @SuppressWarnings("unchecked")
                  var branches = (List<UplcAst.Term.Branch>) curNode.k;
                  fa[sp] = new CaseFrame(curEnv, branches, curNode.kids);
                  sp++;
                  curNode = curNode.a;
                }
                case CompiledProgram.OP_ARG_LEAF -> {
                  cost.chargeGroup(program, groupTable, curNode.group & 0xFFFF);
                  curVal = evalLeaf(curNode.a, curEnv);
                  computing = false;
                }
                case CompiledProgram.OP_FORCED_BUILTIN -> {
                  cost.chargeGroup(program, groupTable, curNode.group & 0xFFFF);
                  var fn = (UplcAst.BuiltinFunction) curNode.k;
                  curVal =
                      new CekMachine.CekValue.BuiltinApp(
                          fn, CekMachine.BuiltinArgs.EMPTY, curNode.ix);
                  computing = false;
                }
                case CompiledProgram.OP_CALL_BUILTIN -> {
                  cost.chargeGroup(program, groupTable, curNode.group & 0xFFFF);
                  var fn = (UplcAst.BuiltinFunction) curNode.k;
                  if (sp == fk.length) {
                    int nextCap = fk.length << 1;
                    fk = java.util.Arrays.copyOf(fk, nextCap);
                    fa = java.util.Arrays.copyOf(fa, nextCap);
                    fb = java.util.Arrays.copyOf(fb, nextCap);
                  }
                  fk[sp] = CK_CALL_ARG;
                  fa[sp] = new CallFrame(fn, curEnv, curNode.kids);
                  sp++;
                  curNode = curNode.kids[0];
                }
                case CompiledProgram.OP_IF -> {
                  if (curNode.jit instanceof CompiledRegion.Region region) {
                    // L3 region: a leaf condition selects the branch; the region tail-calls it.
                    CekMachine.CekValue done =
                        region.enter(cost, program, groupTable, curNode, curEnv, regionNext);
                    if (done != null) {
                      curVal = done;
                      computing = false;
                    } else {
                      curNode = (CompiledProgram.Node) regionNext[0];
                      curEnv = (CekMachine.CekEnvironment) regionNext[1];
                    }
                  } else {
                    CompiledRegion.noteHot(curNode);
                    cost.chargeGroup(program, groupTable, curNode.group & 0xFFFF);
                    if (sp == fk.length) {
                      int nextCap = fk.length << 1;
                      fk = java.util.Arrays.copyOf(fk, nextCap);
                      fa = java.util.Arrays.copyOf(fa, nextCap);
                      fb = java.util.Arrays.copyOf(fb, nextCap);
                    }
                    fk[sp] = CK_IF;
                    fa[sp] = new IfFrame(curNode.b, curNode.kids[0], curNode.ix, curEnv);
                    sp++;
                    curNode = curNode.a;
                  }
                }
                case CompiledProgram.OP_LET -> {
                  if (curNode.jit instanceof CompiledRegion.Region region) {
                    // L3 region: the chain extends the env inline, then either returns the leaf
                    // tail value or tail-calls the remaining body through regionNext.
                    CekMachine.CekValue done =
                        region.enter(cost, program, groupTable, curNode, curEnv, regionNext);
                    if (done != null) {
                      curVal = done;
                      computing = false;
                    } else {
                      curNode = (CompiledProgram.Node) regionNext[0];
                      curEnv = (CekMachine.CekEnvironment) regionNext[1];
                    }
                  } else {
                    CompiledRegion.noteHot(curNode);
                    cost.chargeGroup(program, groupTable, curNode.group & 0xFFFF);
                    if (sp == fk.length) {
                      int nextCap = fk.length << 1;
                      fk = java.util.Arrays.copyOf(fk, nextCap);
                      fa = java.util.Arrays.copyOf(fa, nextCap);
                      fb = java.util.Arrays.copyOf(fb, nextCap);
                    }
                    fk[sp] = CK_LET;
                    fa[sp] = new LetFrame(curNode.a, curEnv);
                    sp++;
                    curNode = curNode.kids[0];
                  }
                }
                default -> throw new IllegalStateException("Unknown compiled op: " + curNode.op);
              }
            } else {
              if (sp == 0) {
                if (!argsPushed) {
                  // The validator traced to its function value: push one frame per constant
                  // argument (outermost last, as the term spine applies them) and resume.
                  argsPushed = true;
                  int k = argConsts.size();
                  if (sp + k > fk.length) {
                    int nextCap = fk.length;
                    while (nextCap < sp + k) {
                      nextCap <<= 1;
                    }
                    fk = java.util.Arrays.copyOf(fk, nextCap);
                    fa = java.util.Arrays.copyOf(fa, nextCap);
                    fb = java.util.Arrays.copyOf(fb, nextCap);
                  }
                  for (int i = k - 1; i >= 0; i--) {
                    fk[sp] = CK_APPLY_FUN;
                    fa[sp] = null;
                    fb[sp] =
                        new CompiledProgram.Node(
                            CompiledProgram.OP_CONST,
                            0,
                            null,
                            null,
                            null,
                            argConsts.get(i),
                            program.constGroup());
                    sp++;
                  }
                  continue;
                }
                CekErrors.checkHalt(curVal);
                return curVal;
              }
              int top = sp - 1;
              byte kind = fk[top];
              switch (kind) {
                case CK_APPLY_FUN -> {
                  CekMachine.CekEnvironment env = (CekMachine.CekEnvironment) fa[top];
                  CompiledProgram.Node arg = (CompiledProgram.Node) fb[top];
                  fk[top] = CK_APPLY_ARG;
                  fa[top] = curVal;
                  fb[top] = null;
                  curNode = arg;
                  curEnv = env;
                  computing = true;
                }
                case CK_APPLY_ARG, CK_APP_VALUE -> {
                  CekMachine.CekValue fun;
                  CekMachine.CekValue arg;
                  if (kind == CK_APPLY_ARG) {
                    fun = (CekMachine.CekValue) fa[top];
                    arg = curVal;
                  } else {
                    fun = curVal;
                    arg = (CekMachine.CekValue) fa[top];
                  }
                  fa[top] = null;
                  sp = top;
                  switch (fun) {
                    case CekMachine.CekValue.NodeClosure(
                            var body,
                            var closureEnv,
                            boolean fromDelay) -> {
                      if (fromDelay) {
                        throw CekErrors.cannotApplyDelayed();
                      }
                      curEnv =
                          closureEnv != null
                              ? closureEnv.extend(arg)
                              : new CekMachine.CekEnvironment(arg, CekMachine.CekEnvironment.EMPTY);
                      curNode = body;
                      computing = true;
                    }
                    case CekMachine.CekValue.Delayed ignored ->
                        throw CekErrors.cannotApplyType("Delayed");
                    case CekMachine.CekValue.BuiltinApp app -> {
                      var builtin = app.builtin();
                      var args = (CekMachine.BuiltinArgs) app.args();
                      var f = app.forces();
                      int reqForces = CekMachine.requiredForceCount(builtin);
                      if (f != reqForces) {
                        throw CekErrors.applyBuiltinForces(builtin.name(), reqForces, f);
                      }
                      if (args.size() + 1 != builtin.arity()) {
                        curVal = new CekMachine.CekValue.BuiltinApp(builtin, args.append(arg), f);
                      } else {
                        curVal = CekErrors.callSaturated(builtin, args, arg, cost, scratch);
                      }
                    }
                    default -> throw CekErrors.cannotApplyType(fun.getClass().getSimpleName());
                  }
                }
                case CK_FORCE -> {
                  sp = top;
                  switch (curVal) {
                    case CekMachine.CekValue.NodeClosure(
                            var body,
                            var closureEnv,
                            boolean fromDelay) -> {
                      if (!fromDelay) {
                        throw CekErrors.cannotForceLambda();
                      }
                      curNode = body;
                      curEnv = closureEnv;
                      computing = true;
                    }
                    case CekMachine.CekValue.Delayed ignored ->
                        throw CekErrors.cannotForceType("Delayed");
                    case CekMachine.CekValue.BuiltinApp(var b, var a, var f) -> {
                      int req = CekMachine.requiredForceCount(b);
                      if (f >= req || !a.isEmpty()) {
                        throw CekErrors.cannotForceBuiltin(b.name(), req, f, a.size());
                      }
                      curVal = new CekMachine.CekValue.BuiltinApp(b, a, f + 1);
                    }
                    default -> throw CekErrors.cannotForceType(curVal.getClass().getSimpleName());
                  }
                }
                case CK_CONSTR_ARG -> {
                  ConstrFrame frame = (ConstrFrame) fa[top];
                  frame.collected().add(curVal);
                  if (frame.next() >= frame.kids().length) {
                    fa[top] = null;
                    sp = top;
                    curVal = new CekMachine.CekValue.ConstrApp(frame.tag(), frame.collected());
                  } else {
                    fa[top] = frame.next(frame.next() + 1);
                    curNode = frame.kids()[frame.next()];
                    curEnv = frame.env();
                    computing = true;
                  }
                }
                case CK_CASE -> {
                  CaseFrame frame = (CaseFrame) fa[top];
                  fa[top] = null;
                  sp = top;
                  List<UplcAst.Term.Branch> branches = frame.branches();
                  CompiledProgram.Node[] bodies = frame.bodies();
                  switch (curVal) {
                    case CekMachine.CekValue.ConstrApp(var tag, var args) -> {
                      int branchIndex = findBranch(branches, tag);
                      if (branchIndex < 0) {
                        throw CekErrors.caseNoBranch(tag);
                      }
                      int nArgs = args.size();
                      if (sp + nArgs > fk.length) {
                        int nextCap = fk.length;
                        while (nextCap < sp + nArgs) {
                          nextCap <<= 1;
                        }
                        fk = java.util.Arrays.copyOf(fk, nextCap);
                        fa = java.util.Arrays.copyOf(fa, nextCap);
                        fb = java.util.Arrays.copyOf(fb, nextCap);
                      }
                      for (int i = nArgs - 1; i >= 0; i--) {
                        fk[sp] = CK_APP_VALUE;
                        fa[sp] = args.get(i);
                        sp++;
                      }
                      curNode = bodies[branchIndex];
                      curEnv = frame.env();
                      computing = true;
                    }
                    case CekMachine.CekValue.Con(var c) -> {
                      if (!CekErrors.caseOnConstantsAvailable(cost)) {
                        throw CekErrors.caseConstUnsupported();
                      }
                      CekErrors.ConstCase cc =
                          CekErrors.reflectConstForCase(
                              c, CekErrors.caseOnDataAvailable(parameters));
                      if (cc == null) {
                        throw CekErrors.caseScrutinee(curVal.getClass().getSimpleName());
                      }
                      if (cc.maxCtors() >= 0 && branches.size() > cc.maxCtors()) {
                        throw CekErrors.caseBranchCount(branches.size(), cc.maxCtors());
                      }
                      if (cc.tag().signum() < 0
                          || cc.tag().compareTo(BigInteger.valueOf(branches.size())) >= 0) {
                        throw CekErrors.caseTagOutOfRange(cc.tag(), branches.size());
                      }
                      int branchIndex = cc.tag().intValueExact();
                      List<CekMachine.CekValue> fields = cc.fields();
                      int nFields = fields.size();
                      if (sp + nFields > fk.length) {
                        int nextCap = fk.length;
                        while (nextCap < sp + nFields) {
                          nextCap <<= 1;
                        }
                        fk = java.util.Arrays.copyOf(fk, nextCap);
                        fa = java.util.Arrays.copyOf(fa, nextCap);
                        fb = java.util.Arrays.copyOf(fb, nextCap);
                      }
                      for (int i = nFields - 1; i >= 0; i--) {
                        fk[sp] = CK_APP_VALUE;
                        fa[sp] = fields.get(i);
                        sp++;
                      }
                      curNode = bodies[branchIndex];
                      curEnv = frame.env();
                      computing = true;
                    }
                    default -> throw CekErrors.caseScrutinee(curVal.getClass().getSimpleName());
                  }
                }
                case CK_CALL_ARG -> {
                  CallFrame frame = (CallFrame) fa[top];
                  frame.collected.add(curVal);
                  if (frame.next >= frame.kids.length) {
                    fa[top] = null;
                    sp = top;
                    int total = frame.collected.size();
                    CekMachine.BuiltinArgs prefix;
                    CekMachine.CekValue last;
                    if (total == 1) {
                      prefix = CekMachine.BuiltinArgs.EMPTY;
                      last = frame.collected.get(0);
                    } else {
                      prefix = CekMachine.BuiltinArgs.of(frame.collected.subList(0, total - 1));
                      last = frame.collected.get(total - 1);
                    }
                    curVal = CekErrors.callSaturated(frame.fn, prefix, last, cost, scratch);
                  } else {
                    curNode = frame.kids[frame.next++];
                    curEnv = frame.env;
                    computing = true;
                  }
                }
                case CK_IF -> {
                  IfFrame frame = (IfFrame) fa[top];
                  fa[top] = null;
                  sp = top;
                  // The two delays and the constant builtin cost are charged before the
                  // condition type check — the baseline's saturation order.
                  cost.chargeGroup(program, groupTable, frame.delays());
                  cost.addBuiltinCost(UplcAst.BuiltinFunction.IF_THEN_ELSE, List.of());
                  boolean cond;
                  if (curVal instanceof CekMachine.CekValue.Con(var c)
                      && c instanceof UplcAst.Const.BoolValue(var b)) {
                    cond = b;
                  } else {
                    throw CekErrors.ifCondMustBeBool();
                  }
                  curEnv = frame.env();
                  curNode = cond ? frame.thenNode() : frame.elseNode();
                  computing = true;
                }
                case CK_LET -> {
                  LetFrame frame = (LetFrame) fa[top];
                  fa[top] = null;
                  sp = top;
                  curEnv =
                      frame.env() != null
                          ? frame.env().extend(curVal)
                          : new CekMachine.CekEnvironment(curVal, CekMachine.CekEnvironment.EMPTY);
                  curNode = frame.body();
                  computing = true;
                }
                default -> throw new IllegalStateException("Unexpected frame kind: " + kind);
              }
            }
          }
        });
  }

  /** Evaluate a leaf node inline (ARG_LEAF): charge already taken by the caller. */
  private static CekMachine.CekValue evalLeaf(
      CompiledProgram.Node node, CekMachine.CekEnvironment env) {
    return switch (node.op) {
      case CompiledProgram.OP_VAR -> {
        CekMachine.CekValue val = lookup(env, node.ix);
        if (val == null) {
          throw CekErrors.unboundVariable(node.ix);
        }
        yield val;
      }
      case CompiledProgram.OP_LAMBDA -> new CekMachine.CekValue.NodeClosure(node.a, env, false);
      case CompiledProgram.OP_CONST -> CekMachine.CekValue.Con.of((UplcAst.Const) node.k);
      case CompiledProgram.OP_BUILTIN ->
          new CekMachine.CekValue.BuiltinApp(
              (UplcAst.BuiltinFunction) node.k, CekMachine.BuiltinArgs.EMPTY, 0);
      case CompiledProgram.OP_DELAY -> new CekMachine.CekValue.NodeClosure(node.a, env, true);
      default -> throw new IllegalStateException("ARG_LEAF wraps only leaves, got op " + node.op);
    };
  }

  /**
   * De Bruijn lookup with levels 1-3 read straight off the environment head; deeper levels use the
   * skip-8 chain. Returns {@code null} for an unbound index, as the baseline does.
   */
  static CekMachine.CekValue lookup(CekMachine.CekEnvironment env, int ix) {
    if (env == null || ix <= 0) {
      return null;
    }
    if (ix <= 3) {
      CekMachine.CekEnvironment cur = env;
      for (int i = 1; i < ix; i++) {
        cur = cur.tail();
        if (cur == null) {
          return null;
        }
      }
      return cur.head();
    }
    return env.lookup(ix);
  }

  /** Branch-index dispatch identical to the baseline: positional fast path, else tag scan. */
  private static int findBranch(List<UplcAst.Term.Branch> branches, BigInteger tag) {
    if (tag.bitLength() <= 63) {
      long target = tag.longValue();
      if (branches instanceof UplcFlatDecoder.PositionalBranches) {
        if (target >= 0 && target < branches.size()) {
          return (int) target;
        }
        return -1;
      }
      for (int i = 0, n = branches.size(); i < n; i++) {
        if (branches.get(i).constrTag() == target) {
          return i;
        }
      }
    }
    return -1;
  }
}
