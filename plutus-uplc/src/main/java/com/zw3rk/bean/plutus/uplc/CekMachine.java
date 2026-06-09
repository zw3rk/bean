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

import java.util.ArrayList;
import java.util.List;

/**
 * The CEK (Control/Environment/Continuation) machine evaluator for UPLC.
 *
 * <p>Implements a small-step CEK machine that evaluates UPLC terms to CEK values.
 * The machine uses a linked-list environment for de Bruijn index lookup, a stack
 * of frames for continuation, and a state-driven evaluation loop.
 *
 * <p>Everything is immutable — values, environments, frames — and all evaluation
 * is driven by an exhaustive pattern-matching switch on the current state.
 *
 * <p>For now, builtin evaluation throws {@link UnsupportedOperationException};
 * builtins will be wired up in a subsequent step.
 *
 * @see <a href="https://plutus.readthedocs.io/en/latest/">Plutus Core specification</a>
 */
public final class CekMachine {

    private CekMachine() {}

    // ── CEK Values ──────────────────────────────────────────────────────────

    /** A CEK value: the result of partial or full evaluation. */
    public sealed interface CekValue
            permits CekValue.Con, CekValue.Delayed, CekValue.BuiltinApp, CekValue.ConstrApp {

        /** A constant value (literal). */
        record Con(UplcAst.Const value) implements CekValue {}

        /**
         * A suspended computation — used for both lambda closures and delay thunks.
         * The {@code env} is the lexical environment at the point of suspension.
         */
        record Delayed(UplcAst.Term body, CekEnvironment env) implements CekValue {}

        /**
         * A partially-applied builtin function. Arguments are collected until
         * the arity is reached, at which point the builtin is evaluated.
         */
        record BuiltinApp(UplcAst.BuiltinFunction builtin, List<CekValue> args) implements CekValue {
            public BuiltinApp withArg(CekValue arg) {
                var newArgs = new ArrayList<>(args);
                newArgs.add(arg);
                return new BuiltinApp(builtin, newArgs);
            }
        }

        /** A constructor value: a tag and its evaluated field values. */
        record ConstrApp(int tag, List<CekValue> args) implements CekValue {
            public ConstrApp withArg(CekValue arg) {
                var newArgs = new ArrayList<>(args);
                newArgs.add(arg);
                return new ConstrApp(tag, newArgs);
            }
        }
    }

    // ── CEK Environment ─────────────────────────────────────────────────────

    /**
     * An immutable linked-list environment for de Bruijn index lookup.
     * De Bruijn index 1 is the head, index n is n-1 cons cells deep.
     * An empty environment is represented by {@code null}.
     */
    public record CekEnvironment(CekValue head, CekEnvironment tail) {

        /** Extend the environment with a new value bound at de Bruijn index 1. */
        public CekEnvironment extend(CekValue value) {
            return new CekEnvironment(value, this);
        }

        /**
         * Look up a value by its de Bruijn index (1-based).
         * Returns {@code null} if the index is out of bounds.
         */
        public CekValue lookup(int deBruijnIndex) {
            if (deBruijnIndex <= 0) {
                return null;
            }
            CekEnvironment cur = this;
            for (int i = 1; i < deBruijnIndex && cur != null; i++) {
                cur = cur.tail();
            }
            return cur != null ? cur.head() : null;
        }

        /** The empty environment. */
        public static final CekEnvironment EMPTY = null;
    }

    // ── CEK Frames ──────────────────────────────────────────────────────────

    /** A stack frame representing a continuation. */
    public sealed interface CekFrame
            permits CekFrame.ApplyFun, CekFrame.ApplyArg, CekFrame.Force,
                   CekFrame.ConstrArg, CekFrame.Case, CekFrame.AppValue {

        /**
         * Evaluating the function part of an application.
         * Once the function value returns, we evaluate the {@code arg}
         * in the saved environment.
         */
        record ApplyFun(CekEnvironment env, UplcAst.Term arg) implements CekFrame {}

        /**
         * Evaluating the argument part of an application.
         * Once the argument value returns, we apply the {@code fun} to it.
         */
        record ApplyArg(CekEnvironment env, CekValue fun) implements CekFrame {}

        /** Forcing a delayed computation. When the value returns, force it. */
        record Force() implements CekFrame {}

        /**
         * Collecting constructor arguments left-to-right.
         * {@code collected} are already-evaluated field values,
         * {@code remaining} are the unevaluated field terms.
         */
        record ConstrArg(CekEnvironment env, int tag,
                         List<CekValue> collected,
                         List<UplcAst.Term> remaining) implements CekFrame {}

        /**
         * Evaluating the scrutinee of a case expression.
         * Once the scrutinee evaluates to a constructor,
         * we dispatch to the matching branch.
         */
        record Case(CekEnvironment env, List<UplcAst.Term> branches) implements CekFrame {}

        /**
         * Apply a pre-evaluated argument to a function. Used by case dispatch
         * to apply constructor fields to the selected branch without re-evaluating them.
         */
        record AppValue(CekValue arg) implements CekFrame {}
    }

    // ── CEK State ───────────────────────────────────────────────────────────

    /** The state of the CEK machine. */
    public sealed interface CekState
            permits CekState.Computing, CekState.Returning,
                   CekState.Error, CekState.Halted {

        /** The machine is evaluating a term in an environment. */
        record Computing(UplcAst.Term term, CekEnvironment env) implements CekState {}

        /** The machine has a computed value and is about to pop the stack. */
        record Returning(CekValue value) implements CekState {}

        /** Evaluation halted with an error. */
        record Error(String message) implements CekState {}

        /** Evaluation completed successfully with a result. */
        record Halted(CekValue result) implements CekState {}
    }

    // ── Evaluation ──────────────────────────────────────────────────────────

    /**
     * Evaluate a UPLC term to a CEK value.
     *
     * <p>This is the main entry point. It runs the CEK machine loop until
     * the evaluation halts (either successfully with a value, or with an error).
     *
     * @param term the UPLC term to evaluate
     * @return the CEK value result
     * @throws CekException if the term cannot be evaluated (error, type mismatch, etc.)
     */
    public static CekValue evaluate(UplcAst.Term term) {
        return evaluate(term, CekEnvironment.EMPTY);
    }

    /**
     * Evaluate a UPLC term with an initial environment.
     * The term is expected to be in de Bruijn form.
     */
    public static CekValue evaluate(UplcAst.Term term, CekEnvironment initialEnv) {
        CekState state = new CekState.Computing(term, initialEnv);
        List<CekFrame> stack = new ArrayList<>();

        while (true) {
            state = switch (state) {
                case CekState.Computing(UplcAst.Term t, CekEnvironment env) -> {
                    yield switch (t) {
                        case UplcAst.Term.Variable(var name) -> {
                            CekValue val = env != null ? env.lookup(name.deBruijnIndex()) : null;
                            if (val == null) {
                                yield new CekState.Error(
                                    "Unbound variable at de Bruijn index " + name.deBruijnIndex());
                            }
                            yield new CekState.Returning(val);
                        }

                        case UplcAst.Term.Lambda(var name, var body) ->
                            new CekState.Returning(new CekValue.Delayed(t, env));

                        case UplcAst.Term.Apply(var fn, var arg) -> {
                            stack.add(new CekFrame.ApplyFun(env, arg));
                            yield new CekState.Computing(fn, env);
                        }

                        case UplcAst.Term.Constant(var constVal) ->
                            new CekState.Returning(new CekValue.Con(constVal));

                        case UplcAst.Term.Builtin(int index, var forceTypes) -> {
                            var builtin = UplcAst.BuiltinFunction.byIndex(index);
                            yield new CekState.Returning(
                                new CekValue.BuiltinApp(builtin, List.of()));
                        }

                        case UplcAst.Term.Delay(var body) ->
                            new CekState.Returning(new CekValue.Delayed(body, env));

                        case UplcAst.Term.Force(var body) -> {
                            stack.add(new CekFrame.Force());
                            yield new CekState.Computing(body, env);
                        }

                        case UplcAst.Term.Error() ->
                            new CekState.Error("Encountered error term");

                        case UplcAst.Term.Constr(int tag, var fields) -> {
                            if (fields.isEmpty()) {
                                yield new CekState.Returning(
                                    new CekValue.ConstrApp(tag, List.of()));
                            }
                            var remaining = new ArrayList<>(fields);
                            var first = remaining.removeFirst();
                            stack.add(new CekFrame.ConstrArg(env, tag, List.of(), remaining));
                            yield new CekState.Computing(first, env);
                        }
                    };
                }

                case CekState.Returning(CekValue value) -> {
                    if (stack.isEmpty()) {
                        yield new CekState.Halted(value);
                    }
                    var frame = stack.removeLast();
                    yield handleReturn(value, frame, stack);
                }

                case CekState.Halted _, CekState.Error _ -> state; // terminal
            };
        }
    }

    /**
     * Handle a value being returned against the top-of-stack frame.
     */
    static CekState handleReturn(CekValue value, CekFrame frame,
                                  List<CekFrame> stack) {
        return switch (frame) {
            case CekFrame.ApplyFun(CekEnvironment env, UplcAst.Term arg) -> {
                stack.add(new CekFrame.ApplyArg(env, value));
                yield new CekState.Computing(arg, env);
            }

            case CekFrame.ApplyArg(CekEnvironment env, CekValue fun) -> {
                yield applyFunToArg(fun, value, env, stack);
            }

            case CekFrame.Force() -> {
                yield switch (value) {
                    case CekValue.Delayed(UplcAst.Term body, CekEnvironment closureEnv) ->
                        new CekState.Computing(body, closureEnv);
                    default ->
                        new CekState.Error("Cannot force value of type: " +
                            value.getClass().getSimpleName());
                };
            }

            case CekFrame.ConstrArg(CekEnvironment env, int tag,
                                    List<CekValue> collected,
                                    List<UplcAst.Term> remaining) -> {
                var newCollected = new ArrayList<>(collected);
                newCollected.add(value);
                if (remaining.isEmpty()) {
                    yield new CekState.Returning(
                        new CekValue.ConstrApp(tag, newCollected));
                }
                var newRemaining = new ArrayList<>(remaining);
                var next = newRemaining.removeFirst();
                stack.add(new CekFrame.ConstrArg(env, tag, newCollected, newRemaining));
                yield new CekState.Computing(next, env);
            }

            case CekFrame.Case(CekEnvironment env, List<UplcAst.Term> branches) -> {
                yield switch (value) {
                    case CekValue.ConstrApp(int tag, List<CekValue> args) -> {
                        if (tag < 0 || tag >= branches.size()) {
                            yield new CekState.Error(
                                "Case tag " + tag + " out of bounds (have " +
                                branches.size() + " branches)");
                        }
                        var branch = branches.get(tag);
                        // Push APP_VALUE frames in reverse order so they're applied left-to-right
                        for (int i = args.size() - 1; i >= 0; i--) {
                            stack.add(new CekFrame.AppValue(args.get(i)));
                        }
                        yield new CekState.Computing(branch, env);
                    }
                    default ->
                        new CekState.Error(
                            "Case scrutinee must be a constructor, got: " +
                            value.getClass().getSimpleName());
                };
            }

            case CekFrame.AppValue(CekValue arg) -> {
                yield applyFunToArg(value, arg, CekEnvironment.EMPTY, stack);
            }
        };
    }

    /**
     * Apply a function value to an argument value. If the function is a
     * {@link CekValue.Delayed} wrapping a lambda, perform beta-reduction.
     * If it's a {@link CekValue.BuiltinApp}, collect the argument and
     * evaluate when saturated.
     */
    static CekState applyFunToArg(CekValue fun, CekValue arg,
                                    CekEnvironment callEnv,
                                    List<CekFrame> stack) {
        return switch (fun) {
            case CekValue.Delayed(UplcAst.Term body, CekEnvironment closureEnv) -> {
                yield switch (body) {
                    case UplcAst.Term.Lambda(var name, var lambdaBody) -> {
                        var newEnv = (closureEnv != null
                            ? closureEnv.extend(arg)
                            : new CekEnvironment(arg, CekEnvironment.EMPTY));
                        yield new CekState.Computing(lambdaBody, newEnv);
                    }
                    default ->
                        new CekState.Error("Cannot apply non-function value");
                };
            }

            case CekValue.BuiltinApp(var builtin, var args) -> {
                var newBuiltin = fun; // need to copy
                if (fun instanceof CekValue.BuiltinApp ba) {
                    newBuiltin = ba.withArg(arg);
                }
                var ba = (CekValue.BuiltinApp) newBuiltin;
                if (ba.args().size() == builtin.arity()) {
                    try {
                        yield new CekState.Returning(
                            evalBuiltin(builtin, ba.args()));
                    } catch (UnsupportedOperationException e) {
                        yield new CekState.Error(
                            "Builtin not implemented: " + builtin.name());
                    }
                }
                yield new CekState.Returning(ba);
            }

            default ->
                new CekState.Error("Cannot apply value of type: " +
                    fun.getClass().getSimpleName());
        };
    }

    /**
     * Evaluate a builtin function with its arguments.
     * For now, throws UnsupportedOperationException — builtins will be
     * implemented in a subsequent step.
     */
    static CekValue evalBuiltin(UplcAst.BuiltinFunction builtin,
                                  List<CekValue> args) {
        throw new UnsupportedOperationException(
            "Builtin not implemented: " + builtin.name());
    }

    // ── Exception ───────────────────────────────────────────────────────────

    /** Thrown when CEK evaluation encounters an unrecoverable error. */
    public static final class CekException extends RuntimeException {
        CekException(String message) {
            super(message);
        }
    }

    /**
     * Evaluate a term and throw a {@link CekException} on error,
     * for callers that prefer exceptions over checking the state.
     */
    public static CekValue evaluateOrThrow(UplcAst.Term term) {
        CekState state = new CekState.Computing(term, CekEnvironment.EMPTY);
        List<CekFrame> stack = new ArrayList<>();

        while (true) {
            if (state instanceof CekState.Halted(var result)) {
                return result;
            }
            if (state instanceof CekState.Error(var msg)) {
                throw new CekException(msg);
            }
            state = transition(state, stack);
        }
    }

    /** Single step transition helper for evaluateOrThrow. */
    private static CekState transition(CekState state, List<CekFrame> stack) {
        return switch (state) {
            case CekState.Computing(UplcAst.Term t, CekEnvironment env) -> {
                yield switch (t) {
                    case UplcAst.Term.Variable(var name) -> {
                        CekValue val = env != null ? env.lookup(name.deBruijnIndex()) : null;
                        if (val == null) {
                            yield new CekState.Error(
                                "Unbound variable at de Bruijn index " + name.deBruijnIndex());
                        }
                        yield new CekState.Returning(val);
                    }
                    case UplcAst.Term.Lambda(var name, var body) ->
                        new CekState.Returning(new CekValue.Delayed(t, env));
                    case UplcAst.Term.Apply(var fn, var arg) -> {
                        stack.add(new CekFrame.ApplyFun(env, arg));
                        yield new CekState.Computing(fn, env);
                    }
                    case UplcAst.Term.Constant(var constVal) ->
                        new CekState.Returning(new CekValue.Con(constVal));
                    case UplcAst.Term.Builtin(int index, var forceTypes) -> {
                        var builtin = UplcAst.BuiltinFunction.byIndex(index);
                        yield new CekState.Returning(
                            new CekValue.BuiltinApp(builtin, List.of()));
                    }
                    case UplcAst.Term.Delay(var body) ->
                        new CekState.Returning(new CekValue.Delayed(body, env));
                    case UplcAst.Term.Force(var body) -> {
                        stack.add(new CekFrame.Force());
                        yield new CekState.Computing(body, env);
                    }
                    case UplcAst.Term.Error() ->
                        new CekState.Error("Encountered error term");
                    case UplcAst.Term.Constr(int tag, var fields) -> {
                        if (fields.isEmpty()) {
                            yield new CekState.Returning(
                                new CekValue.ConstrApp(tag, List.of()));
                        }
                        var remaining = new ArrayList<>(fields);
                        var first = remaining.removeFirst();
                        stack.add(new CekFrame.ConstrArg(env, tag, List.of(), remaining));
                        yield new CekState.Computing(first, env);
                    }
                };
            }
            case CekState.Returning(CekValue value) -> {
                if (stack.isEmpty()) {
                    yield new CekState.Halted(value);
                }
                var frame = stack.removeLast();
                yield handleReturn(value, frame, stack);
            }
            case CekState.Halted _, CekState.Error _ -> state;
        };
    }
}
