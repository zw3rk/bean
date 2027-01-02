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

import java.util.AbstractList;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.RandomAccess;

/**
 * The CEK (Control/Environment/Continuation) machine evaluator for UPLC.
 *
 * <p>Implements a small-step CEK machine that evaluates UPLC terms to CEK values. The machine uses
 * a linked-list environment for de Bruijn index lookup, a stack of frames for continuation, and a
 * state-driven evaluation loop.
 *
 * <p>CEK values, environments, and frames are immutable records; the continuation is a mutable
 * {@link java.util.ArrayList} stack used as a per-evaluation scratch buffer for performance. All
 * evaluation is driven by an exhaustive pattern-matching switch on the current state, in a single
 * stepper ({@link #step}) entered exactly once per evaluation ({@link #run}) — so there is exactly
 * one place that interprets terms, and the driver never recurses on the native stack.
 *
 * @see <a href="https://plutus.readthedocs.io/en/latest/">Plutus Core specification</a>
 */
public final class CekMachine {

  private static final System.Logger LOG = System.getLogger(CekMachine.class.getName());

  /**
   * The single shared force frame. Force frames carry no data, so every {@code Force} step reuses
   * this instance instead of allocating.
   */
  private CekMachine() {}

  // ── CEK Values ──────────────────────────────────────────────────────────

  /** A CEK value: the result of partial or full evaluation. */
  public sealed interface CekValue
      permits CekValue.Con,
          CekValue.Delayed,
          CekValue.NodeClosure,
          CekValue.BuiltinApp,
          CekValue.ConstrApp {

    /** A constant value (literal). */
    record Con(UplcAst.Const value) implements CekValue {
      static final Con UNIT = new Con(UplcAst.Const.UnitValue.INSTANCE);
      static final Con TRUE = new Con(UplcAst.Const.BoolValue.TRUE);
      static final Con FALSE = new Con(UplcAst.Const.BoolValue.FALSE);
      static final Con EMPTY_BS = new Con(UplcAst.Const.ByteStringValue.EMPTY);

      private static final int INT_CACHE_MIN = -1024;
      private static final int INT_CACHE_MAX = 4096;
      private static final Con[] INT_CACHE = buildIntCache();

      // Slice 5.4: 4,096-slot direct-mapped identity cache for bounded non-integer
      // constants. Keyed by identity (the same instance), so no equals/hashCode cost.
      private static final int CON_CACHE_MASK = 4095;
      private static final Con[] CON_CACHE = new Con[4096];

      static {
        seedConCache();
      }

      private static void seedConCache() {
        seedCon(UNIT);
        seedCon(TRUE);
        seedCon(FALSE);
        seedCon(EMPTY_BS);
        for (Con c : INT_CACHE) {
          seedCon(c);
        }
      }

      private static void seedCon(Con c) {
        CON_CACHE[System.identityHashCode(c.value) & CON_CACHE_MASK] = c;
      }

      private static Con[] buildIntCache() {
        Con[] arr = new Con[INT_CACHE_MAX - INT_CACHE_MIN + 1];
        for (int i = INT_CACHE_MIN; i <= INT_CACHE_MAX; i++) {
          arr[i - INT_CACHE_MIN] = new Con(UplcAst.Const.IntegerValue.of(i));
        }
        return arr;
      }

      // Wave 10 Commit 4: tiny profile-dispatching entry so `resolveLeaf -> Con.of`
      // inlines under C2's cold MaxInlineSize (35 B). The unprofiled twin stays
      // out of line at cold nested sites, keeping the expanded tree under
      // DesiredMethodLimit; the profiled twin preserves every counter.
      static Con of(UplcAst.Const value) {
        if (PROFILE) {
          return ofProfiled(value);
        }
        return ofUnprofiled(value);
      }

      private static Con ofUnprofiled(UplcAst.Const value) {
        int slot = System.identityHashCode(value) & CON_CACHE_MASK;
        Con cached = CON_CACHE[slot];
        if (cached != null && cached.value == value) {
          return cached;
        }
        return cacheConstMissUnprofiled(value, slot);
      }

      private static Con ofProfiled(UplcAst.Const value) {
        int slot = System.identityHashCode(value) & CON_CACHE_MASK;
        Con cached = CON_CACHE[slot];
        if (cached != null && cached.value == value) {
          UplcProfile.conHit();
          return cached;
        }
        UplcProfile.conMiss();
        return cacheConstMissProfiled(value, slot);
      }

      private static Con ofInteger(UplcAst.Const.IntegerValue iv) {
        if (PROFILE) {
          return ofIntegerProfiled(iv, -1);
        }
        return ofIntegerUnprofiled(iv, -1);
      }

      private static Con ofIntegerUnprofiled(UplcAst.Const.IntegerValue iv, int slot) {
        java.math.BigInteger n = iv.rawValue();
        if (n.bitLength() <= 13) {
          int v = n.intValue();
          if (v >= INT_CACHE_MIN && v <= INT_CACHE_MAX) {
            Con c = INT_CACHE[v - INT_CACHE_MIN];
            if (c.value == iv && slot >= 0) {
              CON_CACHE[slot] = c;
            }
            return c;
          }
        }
        return new Con(iv);
      }

      private static Con ofIntegerProfiled(UplcAst.Const.IntegerValue iv, int slot) {
        java.math.BigInteger n = iv.rawValue();
        if (n.bitLength() <= 13) {
          int v = n.intValue();
          if (v >= INT_CACHE_MIN && v <= INT_CACHE_MAX) {
            Con c = INT_CACHE[v - INT_CACHE_MIN];
            if (c.value == iv && slot >= 0) {
              CON_CACHE[slot] = c;
            }
            UplcProfile.conIntCacheHit();
            return c;
          }
        }
        return new Con(iv);
      }

      static Con ofBuiltinResult(UplcAst.Const value) {
        if (PROFILE) {
          return ofBuiltinResultProfiled(value);
        }
        return ofBuiltinResultUnprofiled(value);
      }

      private static Con ofBuiltinResultUnprofiled(UplcAst.Const value) {
        if (value instanceof UplcAst.Const.BoolValue bv) {
          return bv.value() ? TRUE : FALSE;
        }
        if (value instanceof UplcAst.Const.IntegerValue iv) {
          return ofIntegerUnprofiled(iv, -1);
        }
        if (value instanceof UplcAst.Const.UnitValue) {
          return UNIT;
        }
        if (value instanceof UplcAst.Const.ByteStringValue bsv && bsv.bytes().length == 0) {
          return EMPTY_BS;
        }
        return new Con(value);
      }

      private static Con ofBuiltinResultProfiled(UplcAst.Const value) {
        int slot = System.identityHashCode(value) & CON_CACHE_MASK;
        Con cached = CON_CACHE[slot];
        if (cached != null && cached.value == value) {
          UplcProfile.conHit();
          return cached;
        }
        UplcProfile.conMiss();
        return ofBuiltinResultMissProfiled(value, slot);
      }

      private static Con ofBuiltinResultMissUnprofiled(UplcAst.Const value, int slot) {
        if (value instanceof UplcAst.Const.IntegerValue iv) {
          return ofIntegerUnprofiled(iv, slot);
        }
        if (value instanceof UplcAst.Const.BoolValue bv) {
          return bv.value() ? TRUE : FALSE;
        }
        if (value instanceof UplcAst.Const.UnitValue) {
          return UNIT;
        }
        if (value instanceof UplcAst.Const.ByteStringValue bsv && bsv.bytes().length == 0) {
          return EMPTY_BS;
        }
        if (isCacheableConst(value)) {
          Con created = new Con(value);
          CON_CACHE[slot] = created;
          return created;
        }
        return new Con(value);
      }

      private static Con ofBuiltinResultMissProfiled(UplcAst.Const value, int slot) {
        if (value instanceof UplcAst.Const.IntegerValue iv) {
          return ofIntegerProfiled(iv, slot);
        }
        if (value instanceof UplcAst.Const.BoolValue bv) {
          return bv.value() ? TRUE : FALSE;
        }
        if (value instanceof UplcAst.Const.UnitValue) {
          return UNIT;
        }
        if (value instanceof UplcAst.Const.ByteStringValue bsv && bsv.bytes().length == 0) {
          return EMPTY_BS;
        }
        if (isCacheableConst(value)) {
          Con created = new Con(value);
          CON_CACHE[slot] = created;
          return created;
        }
        return new Con(value);
      }

      private static Con cacheConstMissUnprofiled(UplcAst.Const value, int slot) {
        if (value instanceof UplcAst.Const.IntegerValue iv) {
          return ofIntegerUnprofiled(iv, slot);
        }
        if (value instanceof UplcAst.Const.BoolValue bv) {
          Con c = bv.value() ? TRUE : FALSE;
          if (c.value == value) {
            CON_CACHE[slot] = c;
          }
          return c;
        }
        if (value instanceof UplcAst.Const.UnitValue) {
          if (UNIT.value == value) {
            CON_CACHE[slot] = UNIT;
          }
          return UNIT;
        }
        if (value instanceof UplcAst.Const.ByteStringValue bsv && bsv.bytes().length == 0) {
          return EMPTY_BS;
        }
        if (isCacheableConst(value)) {
          Con created = new Con(value);
          CON_CACHE[slot] = created;
          return created;
        }
        return new Con(value);
      }

      private static Con cacheConstMissProfiled(UplcAst.Const value, int slot) {
        if (value instanceof UplcAst.Const.IntegerValue iv) {
          return ofIntegerProfiled(iv, slot);
        }
        if (value instanceof UplcAst.Const.BoolValue bv) {
          Con c = bv.value() ? TRUE : FALSE;
          if (c.value == value) {
            CON_CACHE[slot] = c;
          }
          return c;
        }
        if (value instanceof UplcAst.Const.UnitValue) {
          if (UNIT.value == value) {
            CON_CACHE[slot] = UNIT;
          }
          return UNIT;
        }
        if (value instanceof UplcAst.Const.ByteStringValue bsv && bsv.bytes().length == 0) {
          return EMPTY_BS;
        }
        if (isCacheableConst(value)) {
          Con created = new Con(value);
          CON_CACHE[slot] = created;
          return created;
        }
        return new Con(value);
      }

      static boolean isCacheableConst(UplcAst.Const value) {
        if (value instanceof UplcAst.Const.DataValue dv) {
          // A node keeps a whole shared sub-tree reachable: never cached (HC26/HC9).
          return !dv.isNode() && dv.cbor().length <= 4096;
        }
        if (value instanceof UplcAst.Const.ProtoList || value instanceof UplcAst.Const.ProtoPair) {
          return retainedWithin(value, CACHED_RETAINED_BUDGET) >= 0;
        }
        if (value instanceof UplcAst.Const.ByteStringValue bsv) {
          return bsv.bytes().length <= 256;
        }
        if (value instanceof UplcAst.Const.StringValue sv) {
          return sv.value().length() <= 256;
        }
        return false;
      }

      // HC26: CON_CACHE is static and outlives the evaluation (upstream's VCon dies with it), so a
      // list or pair enters it only when everything it keeps reachable is small. The visible size
      // of a list is not that: a dropList/tailList view keeps its whole root, and a short list or
      // a pair keeps its elements. The walk below charges the retained graph against a fixed
      // budget, so 4,096 slots pin at most ~32 MiB of lists and pairs (Data/bytes/text entries are
      // bounded separately above). It runs only on a cache miss and stops at the budget.

      /** Approximate bytes one cached list or pair may keep reachable. */
      private static final int CACHED_RETAINED_BUDGET = 8192;

      /** Approximate per-node (object header plus reference) charge of the retained walk. */
      private static final int RETAINED_NODE_BYTES = 16;

      /** The most elements a cached list's backing store may hold. */
      private static final int CACHED_LIST_MAX_ELEMENTS = 64;

      private static final Class<?> LIST_12 = List.of(0).getClass();
      private static final Class<?> LIST_N = List.of(0, 1, 2).getClass();
      private static final Class<?> ARRAYS_AS_LIST = java.util.Arrays.asList(0).getClass();

      /**
       * The budget left after charging what {@code c} keeps reachable, or a negative value once it
       * is exhausted or {@code c} holds something whose retained size is not known (a cons spine, a
       * JDK sub-list view, a deferred integer, an array or a Value).
       */
      private static int retainedWithin(UplcAst.Const c, int budget) {
        int left = budget - RETAINED_NODE_BYTES;
        if (left < 0) {
          return -1;
        }
        return switch (c) {
          case UplcAst.Const.DataValue dv -> dv.isNode() ? -1 : left - dv.cbor().length;
          case UplcAst.Const.ByteStringValue bs -> left - bs.bytes().length;
          case UplcAst.Const.StringValue sv -> left - 2 * sv.value().length();
          case UplcAst.Const.IntegerValue iv ->
              DeferredBigInteger.find(iv.rawValue()) != null
                  ? -1
                  : left - (iv.rawValue().bitLength() >>> 3);
          case UplcAst.Const.BoolValue b -> left;
          case UplcAst.Const.UnitValue u -> left;
          case UplcAst.Const.Bls12_381_G1_Element g -> left - g.compressed().length;
          case UplcAst.Const.Bls12_381_G2_Element g -> left - g.compressed().length;
          case UplcAst.Const.Bls12_381_MlResult m -> left - m.bytes().length;
          case UplcAst.Const.ProtoPair(var fst, var snd) -> {
            int afterFst = retainedWithin(fst, left);
            yield afterFst < 0 ? -1 : retainedWithin(snd, afterFst);
          }
          case UplcAst.Const.ProtoList pl -> retainedListWithin(pl.elements(), left);
          default -> -1;
        };
      }

      /** {@link #retainedWithin} for a list: its whole backing store, element by element. */
      private static int retainedListWithin(List<UplcAst.Const> elements, int budget) {
        List<UplcAst.Const> backing = elements;
        if (elements instanceof Builtins.DroppedHeadList view) {
          if (!view.spansRoot()) {
            return -1; // the view hides retained head elements
          }
          backing = view.root();
        }
        Class<?> k = backing.getClass();
        if (k != java.util.ArrayList.class && k != LIST_12 && k != LIST_N && k != ARRAYS_AS_LIST) {
          return -1; // a cons spine or a sub-list view: the retained span is not the visible one
        }
        int n = backing.size();
        if (n > CACHED_LIST_MAX_ELEMENTS) {
          return -1;
        }
        int left = budget - n * RETAINED_NODE_BYTES;
        for (int i = 0; i < n && left >= 0; i++) {
          left = retainedWithin(backing.get(i), left);
        }
        return left;
      }
    }

    /**
     * A suspended computation — used for both lambda closures and delay thunks. The {@code env} is
     * the lexical environment at the point of suspension. {@code fromDelay} is true when the value
     * was created by a {@code (delay ...)} term (should be wrapped in {@code (delay ...)} in the
     * output), false when created by a {@code (lam ...)} term (output as just the lambda).
     */
    record Delayed(UplcAst.Term body, CekEnvironment env, boolean fromDelay) implements CekValue {
      public Delayed(UplcAst.Term body, CekEnvironment env) {
        this(body, env, false);
      }
    }

    /**
     * A compiled closure (Level 2b): the {@link Delayed} counterpart suspending a compiled {@link
     * CompiledProgram.Node} body instead of a term. Only the compiled tier ({@link CompiledCek})
     * constructs and consumes it, applying and forcing it exactly as the term tiers treat {@link
     * Delayed}; the tiers never mix (a prefix template is per tier).
     */
    record NodeClosure(CompiledProgram.Node body, CekEnvironment env, boolean fromDelay)
        implements CekValue {}

    /**
     * A partially-applied builtin function. Arguments are collected until the arity is reached, at
     * which point the builtin is evaluated.
     */
    record BuiltinApp(UplcAst.BuiltinFunction builtin, List<CekValue> args, int forces)
        implements CekValue {
      public BuiltinApp {
        args = BuiltinArgs.of(args);
        if (PROFILE) {
          UplcProfile.builtinAppConstructed(builtin.ordinal(), args.size());
        }
      }

      public BuiltinApp(UplcAst.BuiltinFunction builtin, List<CekValue> args) {
        this(builtin, args, 0);
      }

      public BuiltinApp withArg(CekValue arg) {
        return new BuiltinApp(builtin, ((BuiltinArgs) args).append(arg), forces);
      }
    }

    /** A constructor value: a tag and its evaluated field values. */
    record ConstrApp(java.math.BigInteger tag, List<CekValue> args) implements CekValue {}
  }

  /**
   * Monomorphic immutable argument list for {@link CekValue.BuiltinApp} and saturated builtin
   * invocation. Keeping a single concrete {@link List} implementation across 0..6 arguments
   * prevents megamorphic {@code List.size()}/{@code List.get(int)} dispatch in the CEK loop and
   * {@link ConstArgsView}.
   */
  static final class BuiltinArgs extends AbstractList<CekValue> implements RandomAccess {
    static final BuiltinArgs EMPTY = new BuiltinArgs(0, null, null, null, null);

    private final int size;
    private final CekValue a0;
    private final CekValue a1;
    private final CekValue a2;
    private final CekValue[] more;

    private BuiltinArgs(int size, CekValue a0, CekValue a1, CekValue a2, CekValue[] more) {
      this.size = size;
      this.a0 = a0;
      this.a1 = a1;
      this.a2 = a2;
      this.more = more;
    }

    static BuiltinArgs of(List<CekValue> list) {
      if (list instanceof BuiltinArgs ba) {
        return ba;
      }
      return fromList(list);
    }

    private static BuiltinArgs fromList(List<CekValue> list) {
      int n = list.size();
      if (PROFILE) {
        UplcProfile.builtinArgsFromList(n);
      }
      return switch (n) {
        case 0 -> EMPTY;
        case 1 -> new BuiltinArgs(1, list.get(0), null, null, null);
        case 2 -> new BuiltinArgs(2, list.get(0), list.get(1), null, null);
        case 3 -> new BuiltinArgs(3, list.get(0), list.get(1), list.get(2), null);
        default -> {
          CekValue[] arr = list.toArray(new CekValue[n]);
          yield new BuiltinArgs(n, arr[0], arr[1], arr[2], arr);
        }
      };
    }

    BuiltinArgs append(CekValue arg) {
      if (PROFILE) {
        // case 3 allocates the first 4-slot array; default copies `size` slots into `size + 1`.
        UplcProfile.builtinArgsAppend(
            size, size >= 3 ? 1 : 0, size >= 3 ? size + 1 : 0, size > 3 ? size : 0);
      }
      return switch (size) {
        case 0 -> new BuiltinArgs(1, arg, null, null, null);
        case 1 -> new BuiltinArgs(2, a0, arg, null, null);
        case 2 -> new BuiltinArgs(3, a0, a1, arg, null);
        case 3 -> new BuiltinArgs(4, a0, a1, a2, new CekValue[] {a0, a1, a2, arg});
        default -> {
          CekValue[] next = java.util.Arrays.copyOf(more, size + 1);
          next[size] = arg;
          yield new BuiltinArgs(size + 1, a0, a1, a2, next);
        }
      };
    }

    @Override
    public CekValue get(int index) {
      if (index < 0 || index >= size) {
        throw new IndexOutOfBoundsException(index);
      }
      return switch (index) {
        case 0 -> a0;
        case 1 -> a1;
        case 2 -> a2;
        default -> more[index];
      };
    }

    @Override
    public int size() {
      return size;
    }
  }

  // ── CEK Environment ─────────────────────────────────────────────────────

  /**
   * An immutable linked-list environment for de Bruijn index lookup with a Myers (1983) single
   * skew-binary jump pointer (computed lazily — see the {@code jump} field). Plutus/Cardano use
   * <b>1-based</b> de Bruijn indices (the same convention as the flat wire format and the PluC
   * reference): index 1 is the head (innermost binder), index n is n-1 cons cells deep, and index 0
   * is a free variable (invalid). An empty environment is represented by {@code null}.
   */
  public static final class CekEnvironment {
    static final int CHUNK_SHIFT = 4;
    static final int CHUNK_SIZE = 1 << CHUNK_SHIFT;
    static final int CHUNK_MASK = CHUNK_SIZE - 1;
    private static final CekValue[][] EMPTY_CHUNKS = new CekValue[0][];

    private final CekValue head;
    private final CekEnvironment tail;

    /**
     * Persistent 16-element chunk directory covering depths {@code 1 .. (chunks.length << 4)}.
     * Shared across 15 of every 16 extensions (single reference copy, zero ancestor dereferences),
     * and extended out of line when {@code (depth & 15) == 0}. Enables O(1) two-load lookup for
     * every deep de Bruijn index instead of O(d/4) pointer chasing.
     */
    private final CekValue[][] chunks;

    private final int depth;

    public CekEnvironment(CekValue head, CekEnvironment tail) {
      this.head = head;
      this.tail = tail;
      if (tail == null) {
        this.depth = 1;
        this.chunks = EMPTY_CHUNKS;
      } else {
        int d = tail.depth + 1;
        this.depth = d;
        this.chunks = (d & CHUNK_MASK) == 0 ? appendChunk(head, tail) : tail.chunks;
      }
    }

    private static CekValue[][] appendChunk(CekValue head, CekEnvironment tail) {
      CekValue[] chunk = new CekValue[CHUNK_SIZE];
      chunk[CHUNK_SIZE - 1] = head;
      CekEnvironment cur = tail;
      for (int i = CHUNK_SIZE - 2; i >= 0; i--) {
        chunk[i] = cur.head;
        cur = cur.tail;
      }
      CekValue[][] prev = tail.chunks;
      int n = prev.length;
      CekValue[][] next = Arrays.copyOf(prev, n + 1);
      next[n] = chunk;
      return next;
    }

    private static void noteEnvConstructed(int depth) {
      if (PROFILE) {
        UplcProfile.envConstructed(depth);
      }
    }

    static CekEnvironment newEnvProfiled(CekValue head, CekEnvironment tail) {
      CekEnvironment env = new CekEnvironment(head, tail);
      noteEnvConstructed(env.depth);
      return env;
    }

    public CekValue head() {
      return head;
    }

    public CekEnvironment tail() {
      return tail;
    }

    /** Extend the environment with a new value bound at de Bruijn index 1. */
    public CekEnvironment extend(CekValue value) {
      if (PROFILE) {
        return newEnvProfiled(value, this);
      }
      return new CekEnvironment(value, this);
    }

    /**
     * Look up a value by its 1-based de Bruijn index. Index 1 is the innermost (head of the
     * environment); index 0 denotes a free variable. Returns {@code null} if the index is out of
     * bounds.
     */
    public CekValue lookup(int deBruijnIndex) {
      if (deBruijnIndex == 1) {
        if (PROFILE) {
          UplcProfile.lookupIndexed(1, 1, 0, 0);
        }
        return this.head;
      }
      if (deBruijnIndex == 2 && depth >= 2) {
        if (PROFILE) {
          UplcProfile.lookupIndexed(1, 2, 1, 0);
        }
        return tail.head;
      }
      if (deBruijnIndex == 3 && depth >= 3) {
        if (PROFILE) {
          UplcProfile.lookupIndexed(1, 3, 2, 0);
        }
        return tail.tail.head;
      }
      return lookupDeep(deBruijnIndex);
    }

    private CekValue lookupDeep(int deBruijnIndex) {
      int target = this.depth - deBruijnIndex + 1;
      if (deBruijnIndex <= 0 || target <= 0) {
        if (PROFILE) {
          UplcProfile.lookupIndexed(1, deBruijnIndex, -1, 0);
        }
        return null;
      }
      int idx = target - 1;
      int chunkIdx = idx >>> CHUNK_SHIFT;
      if (chunkIdx < chunks.length) {
        if (PROFILE) {
          UplcProfile.lookupIndexed(1, deBruijnIndex, 1, 1);
        }
        return chunks[chunkIdx][idx & CHUNK_MASK];
      }
      CekEnvironment cur = this.tail;
      int hops = 1;
      while (cur.depth != target) {
        cur = cur.tail;
        hops++;
      }
      if (PROFILE) {
        UplcProfile.lookupIndexed(1, deBruijnIndex, hops, 0);
      }
      return cur.head;
    }

    @Override
    public boolean equals(Object o) {
      if (this == o) return true;
      if (!(o instanceof CekEnvironment that)) return false;
      return depth == that.depth
          && java.util.Objects.equals(head, that.head)
          && java.util.Objects.equals(tail, that.tail);
    }

    @Override
    public int hashCode() {
      return java.util.Objects.hash(head, tail);
    }

    @Override
    public String toString() {
      return "CekEnvironment[head=" + head + ", tail=" + tail + "]";
    }

    /** The empty environment. */
    public static final CekEnvironment EMPTY = null;
  }

  // ── CEK Frames ──────────────────────────────────────────────────────────

  /** A stack frame representing a continuation. */
  public sealed interface CekFrame
      permits CekFrame.ApplyFun,
          CekFrame.ApplyArg,
          CekFrame.Force,
          CekFrame.ConstrArg,
          CekFrame.Case,
          CekFrame.AppValue {

    /**
     * Evaluating the function part of an application. Once the function value returns, we evaluate
     * the {@code arg} in the saved environment.
     */
    record ApplyFun(CekEnvironment env, UplcAst.Term arg) implements CekFrame {}

    /**
     * Evaluating the argument part of an application. Once the argument value returns, we apply the
     * {@code fun} to it.
     */
    record ApplyArg(CekEnvironment env, CekValue fun) implements CekFrame {}

    /**
     * Forcing a delayed computation. When the value returns, force it. Carries no data, so every
     * {@code Force} step reuses {@link #INSTANCE} instead of allocating.
     */
    record Force() implements CekFrame {
      static final Force INSTANCE = new Force();
    }

    /**
     * Collecting constructor arguments left-to-right. {@code collected} are already-evaluated field
     * values, {@code remaining} are the unevaluated field terms, head first.
     *
     * <p>PLT-5: both lists are single-owner and mutated in place along the frame chain (each frame
     * is popped before its successor is pushed, so no frame is ever revisited). {@code collected}
     * must be a privately-owned growable list (production passes a fresh {@code ArrayList}); {@code
     * remaining} is always a {@code RemainingTerms} cursor with O(1) head removal.
     */
    record ConstrArg(
        CekEnvironment env,
        java.math.BigInteger tag,
        List<CekValue> collected,
        RemainingTerms remaining)
        implements CekFrame {}

    /**
     * Evaluating the scrutinee of a case expression. Once the scrutinee evaluates to a constructor,
     * we dispatch to the matching branch.
     */
    record Case(CekEnvironment env, List<UplcAst.Term.Branch> branches) implements CekFrame {}

    /**
     * Apply a pre-evaluated argument to a function. Used by case dispatch to apply constructor
     * fields to the selected branch without re-evaluating them.
     */
    record AppValue(CekValue arg) implements CekFrame {}
  }

  /**
   * The unevaluated tail of a {@code Constr}'s field list as an indexed head-cursor: O(1) head
   * removal with no per-node allocation, unlike a {@code LinkedList}. Single-owner along the {@link
   * CekFrame.ConstrArg} frame chain (each frame is popped before its successor is pushed, so no
   * frame is ever revisited).
   */
  static final class RemainingTerms {
    private final List<UplcAst.Term> items;
    private final int size;
    private int head;

    RemainingTerms(List<UplcAst.Term> fields, int start) {
      this.items = (fields instanceof java.util.RandomAccess) ? fields : new ArrayList<>(fields);
      this.size = this.items.size();
      this.head = start;
    }

    boolean isEmpty() {
      return head >= size;
    }

    UplcAst.Term peek() {
      return items.get(head);
    }

    UplcAst.Term poll() {
      return items.get(head++);
    }
  }

  // ── CEK State ───────────────────────────────────────────────────────────

  /** The state of the CEK machine. */
  public sealed interface CekState
      permits CekState.Computing, CekState.Returning, CekState.Error, CekState.Halted {

    /** The machine is evaluating a term in an environment. */
    record Computing(UplcAst.Term term, CekEnvironment env) implements CekState {}

    /** The machine has a computed value and is about to pop the stack. */
    record Returning(CekValue value) implements CekState {}

    /** Evaluation halted with an error. */
    record Error(String message) implements CekState {}

    /** Evaluation completed successfully with a result. */
    record Halted(CekValue result) implements CekState {}
  }

  // ── Result with budget ──────────────────────────────────────────────────

  /**
   * The result of evaluating a term with cost tracking. Bundles the computed CEK value together
   * with the accumulated execution budget.
   */
  public record EvalResult(CekValue value, ExBudget budget) {}

  /**
   * What an evaluation runs under besides its cost model: the plutus release whose rules apply, the
   * protocol version that release reads its tables at, and the Plutus Core version the program
   * declares. They are upstream's inputs to the machine parameters: plutus 1.71.0.0 ({@code
   * 261766ad}) builds those as {@code toMachineParameters pv plcVersion}, whose builtin caser is
   * {@code defaultCaserBuiltinFor pv plcVersion} ({@code PlutusLedgerApi/Common/Eval.hs:133-148});
   * plutus 1.68.0.0 ({@code 0768946c}) as {@code toMachineParameters pv} ({@code Eval.hs:127-134}).
   *
   * <p>They reach the machine's one protocol-dependent decision, {@code case} on a builtin constant
   * ({@link #handleReturn}). Whether it is available at all is still keyed on the cost model's
   * semantics variant, which agrees with the protocol version for every deployed cost model ({@link
   * #caseOnConstantsAvailable}). What they add is the {@code Data} arm that 1.71 installs at
   * protocol version 12 for a Plutus Core 1.2.0 program ({@link #caseOnDataAvailable}); under every
   * other combination they change no result.
   *
   * @param rules the plutus release whose rules apply
   * @param protocolMajor the protocol version {@code rules} reads its tables at, as {@link
   *     PlutusRules#protocolVersion} maps the ledger's; one the release has no row for is refused
   * @param programVersion the Plutus Core version the program declares
   */
  public record MachineParameters(
      PlutusRules rules, int protocolMajor, UplcAst.Version programVersion) {

    public MachineParameters {
      java.util.Objects.requireNonNull(rules, "rules");
      java.util.Objects.requireNonNull(programVersion, "programVersion");
      if (rules.protocolVersion(protocolMajor) != protocolMajor) {
        throw new IllegalArgumentException(
            rules
                + " has no rules at protocol version "
                + protocolMajor
                + "; it reads its tables at "
                + rules.protocolVersion(protocolMajor));
      }
    }
  }

  // ── Evaluation ──────────────────────────────────────────────────────────

  /**
   * Evaluate a UPLC term to a CEK value.
   *
   * <p>It runs the CEK machine loop until the evaluation halts (either successfully with a value,
   * or with an error).
   *
   * <p><b>No budget — trusted input only.</b> With no cost model there is no execution bound, so a
   * non-terminating term (UPLC is Turing-complete) loops forever. Never call this on an
   * attacker-controlled script; phase-2 validation MUST use {@link #evaluateWithinBudget} (which
   * bounds execution by the declared ExUnits; deep Data walkers hop to a depth-safe stack). (U-8.)
   *
   * @param term the UPLC term to evaluate
   * @return the CEK value result
   * @throws CekException if the term cannot be evaluated (error, type mismatch, etc.)
   */
  public static CekValue evaluate(UplcAst.Term term) {
    return evaluate(term, CekEnvironment.EMPTY, null);
  }

  /**
   * Evaluate a UPLC term with an initial environment. The term is expected to be in de Bruijn form.
   */
  public static CekValue evaluate(UplcAst.Term term, CekEnvironment initialEnv) {
    return evaluate(term, initialEnv, null);
  }

  /**
   * Evaluate a UPLC term with cost tracking, returning both the result value and the accumulated
   * execution budget.
   *
   * <p><b>Counting mode — trusted input only.</b> This <em>measures</em> the spend with no ceiling,
   * so it does NOT bound execution: a non-terminating term loops forever. It is for conformance /
   * differential / diagnostics on trusted terms. Untrusted/phase-2 scripts MUST go through {@link
   * #evaluateWithinBudget} (a hard ExUnits ceiling; deep Data walkers depth-safe). (U-8.)
   *
   * @param term the UPLC term to evaluate
   * @return an {@link EvalResult} containing the value and budget
   * @throws CekException on evaluation error
   */
  public static EvalResult evaluateWithBudget(UplcAst.Term term) {
    return evaluateWithBudget(term, new CostModel());
  }

  /**
   * As {@link #evaluateWithBudget(UplcAst.Term)}, but with a caller-supplied {@link CostModel} so
   * the caller can inspect it afterwards — e.g. its per-category tally under {@code
   * -Dcardano.bean.cek.tally=true}, for diffing a budget drift against the canonical evaluator. The
   * model must be fresh (zero budget, counting mode).
   */
  public static EvalResult evaluateWithBudget(UplcAst.Term term, CostModel cost) {
    // Runs inline on the caller's thread: the CEK loop is iterative, and the recursive Data
    // walkers hop to a DeepStack worker only when their nesting crosses DeepStack.DEEP_HOP_DEPTH
    // (see BuiltinCbor/DataNodes), so a default platform stack suffices for every shallow script
    // while deep Data still computes under MAX_DATA_DEPTH on the 128 MiB stack. The measured
    // budget is unchanged.
    final UplcProfile.Collector prof = PROFILE ? UplcProfile.current() : null;
    if (prof != null) {
      prof.evalStarted++;
    }
    try {
      cost.chargeStartup(); // one-time CEK machine startup cost
      CekValue val = evaluate(term, CekEnvironment.EMPTY, cost);
      if (prof != null) {
        prof.evalSucceeded++;
      }
      return new EvalResult(val, cost.total());
    } catch (CostModel.BudgetExhausted e) {
      if (prof != null) {
        prof.evalFailed++;
        prof.evalFailedBudget++;
      }
      throw e;
    } catch (RuntimeException e) {
      if (prof != null) {
        prof.evalFailed++;
        prof.evalFailedOther++;
      }
      throw e;
    }
  }

  /**
   * Evaluate a UPLC term in <em>restricting</em> mode: within a fixed execution budget (the
   * redeemer's declared {@code exUnits}). If the spend exceeds the limit on either dimension,
   * evaluation aborts with {@link CostModel.BudgetExhausted} — exactly as the node fails a phase-2
   * script that overruns its declared budget. On success the returned budget is the actual (≤
   * limit) spend.
   *
   * @param term the UPLC term to evaluate (in de Bruijn form)
   * @param limit the execution-budget ceiling (declared {@code exUnits})
   * @return an {@link EvalResult} with the value and the actual spend
   * @throws CostModel.BudgetExhausted if the spend exceeds {@code limit}
   * @throws CekException on evaluation error
   */
  public static EvalResult evaluateWithinBudget(UplcAst.Term term, ExBudget limit) {
    // Default cost model: variant-E in restricting mode bounded by `limit`.
    return evaluateWithinBudget(term, new CostModel(limit));
  }

  /**
   * As {@link #evaluateWithinBudget(UplcAst.Term, ExBudget)}, but against a caller-supplied {@link
   * CostModel} — the A4 consensus-correct path, so phase-2 can charge against the chain's
   * <em>deployed</em>, per-protocol-version cost model rather than the static variant-E default.
   *
   * <p>{@code cost} MUST be a fresh restricting-mode model (zero budget, with the redeemer's
   * declared {@code exUnits} as its ceiling). The ceiling still aborts with {@link
   * CostModel.BudgetExhausted} on overrun — the only difference from the two-arg form is
   * <em>which</em> cost numbers are charged.
   *
   * @param term the UPLC term to evaluate (in de Bruijn form)
   * @param cost a fresh restricting-mode cost model carrying the declared {@code exUnits} ceiling
   * @return an {@link EvalResult} with the value and the actual spend
   * @throws CostModel.BudgetExhausted if the spend exceeds the model's ceiling
   * @throws CekException on evaluation error
   */
  public static EvalResult evaluateWithinBudget(UplcAst.Term term, CostModel cost) {
    return runWithinBudget(term, cost, null);
  }

  /**
   * As {@link #evaluateWithinBudget(UplcAst.Term, CostModel)}, under explicit machine {@code
   * parameters}: the plutus release, the protocol version it reads its tables at and the program's
   * Plutus Core version — the phase-2 path, which knows all three. The results are those of the
   * two-argument form, except that {@code case} on a {@code Data} constant succeeds where plutus
   * 1.71 allows it (see {@link MachineParameters}).
   *
   * @param term the UPLC term to evaluate (in de Bruijn form)
   * @param cost a fresh restricting-mode cost model carrying the declared {@code exUnits} ceiling
   * @param parameters the release, protocol version and Plutus Core version of the evaluation
   * @return an {@link EvalResult} with the value and the actual spend
   * @throws CostModel.BudgetExhausted if the spend exceeds the model's ceiling
   * @throws CekException on evaluation error
   */
  public static EvalResult evaluateWithinBudget(
      UplcAst.Term term, CostModel cost, MachineParameters parameters) {
    return runWithinBudget(term, cost, java.util.Objects.requireNonNull(parameters, "parameters"));
  }

  /** The restricting-mode evaluation; {@code parameters} is {@code null} when none was given. */
  private static EvalResult runWithinBudget(
      UplcAst.Term term, CostModel cost, MachineParameters parameters) {
    // Run inline on the caller's thread: the CEK loop is iterative (heap continuation stack), and
    // every recursive Data walker used by the builtins (serialiseData/equalsData/dataSize/... over
    // an attacker-influenced Data tree, where a ~16 KiB redeemer can encode a ~8 000-deep Data)
    // hops to a 128 MiB DeepStack worker only when its nesting crosses DeepStack.DEEP_HOP_DEPTH,
    // well below any platform stack's frame budget. Shallow scripts therefore pay no thread
    // handoff, realistic-deep Data still computes like cardano-node (no wedge), and
    // MAX_DATA_DEPTH remains the explicit fail-closed backstop on either stack.
    // (lode/research/fuzzing/uplc-attack-surface.md U-2.)
    final UplcProfile.Collector prof = PROFILE ? UplcProfile.current() : null;
    if (prof != null) {
      prof.evalStarted++;
    }
    try {
      cost.chargeStartup(); // one-time CEK startup cost (may already exceed a tiny limit)
      CekValue val = evaluate(term, CekEnvironment.EMPTY, cost, parameters);
      if (prof != null) {
        prof.evalSucceeded++;
      }
      return new EvalResult(val, cost.total());
    } catch (CostModel.BudgetExhausted e) {
      if (prof != null) {
        prof.evalFailed++;
        prof.evalFailedBudget++;
      }
      throw e;
    } catch (RuntimeException e) {
      if (prof != null) {
        prof.evalFailed++;
        prof.evalFailedOther++;
      }
      throw e;
    }
  }

  /**
   * Evaluate a UPLC term with an initial environment and optional cost tracking.
   *
   * @param term the UPLC term to evaluate
   * @param initialEnv the initial CEK environment (may be {@link CekEnvironment#EMPTY})
   * @param costModel optional cost model for tracking execution units; pass {@code null} to skip
   *     cost tracking
   * @return the CEK value result
   * @throws CekException on error
   */
  static CekValue evaluate(UplcAst.Term term, CekEnvironment initialEnv, CostModel costModel) {
    return evaluate(term, initialEnv, costModel, null);
  }

  /** As above, under the machine {@code parameters} ({@code null} when none were given). */
  private static CekValue evaluate(
      UplcAst.Term term,
      CekEnvironment initialEnv,
      CostModel costModel,
      MachineParameters parameters) {
    return runFast(term, initialEnv, costModel, parameters);
  }

  private static final byte FK_CASE = 1;
  private static final byte FK_CONSTR_ARG = 2;
  private static final byte FK_APPLY_FUN = 3;
  private static final byte FK_FORCE = 4;
  private static final byte FK_BUILTIN2_ARG = 5;
  private static final byte FK_LET = 6;
  private static final byte FK_APP_VALUE = 7;
  private static final byte FK_APPLY_ARG = 8;

  /**
   * Resolve a leaf argument term to its value in {@code env}: variable lookup (throwing {@link
   * CekErrors#unboundVariable} when unbound), delay/lambda suspension, constant interning, or the
   * shared initial builtin. The caller charges the leaf step before delegating, so a variable
   * charge precedes its lookup exactly as the inlined baseline.
   */
  private static CekValue lookupVar(UplcAst.Term.Variable v, CekEnvironment env) {
    int ix = v.name().deBruijnIndex();
    if (env != null) {
      if (ix == 1) {
        return env.head;
      }
      if (ix == 2 && env.depth >= 2) {
        return env.tail.head;
      }
      if (ix == 3 && env.depth >= 3) {
        return env.tail.tail.head;
      }
      if (ix == 4 && env.depth >= 4) {
        return env.tail.tail.tail.head;
      }
      return lookupVarDeep(ix, env);
    }
    throw CekErrors.unboundVariable(ix);
  }

  private static CekValue lookupVarDeep(int ix, CekEnvironment env) {
    int target = env.depth - ix + 1;
    if (ix <= 0 || target <= 0) {
      throw CekErrors.unboundVariable(ix);
    }
    int idx = target - 1;
    int chunkIdx = idx >>> CekEnvironment.CHUNK_SHIFT;
    CekValue[][] chunks = env.chunks;
    if (chunkIdx < chunks.length) {
      return chunks[chunkIdx][idx & CekEnvironment.CHUNK_MASK];
    }
    CekEnvironment cur = env.tail.tail.tail.tail;
    int rem = ix - 5;
    while (rem > 0) {
      cur = cur.tail;
      rem--;
    }
    return cur.head;
  }

  /**
   * Cold profiled twin of {@link #lookupVar}: the same 1-based index semantics with lookup
   * counters. Never on the hot path: the profiled driver calls this directly.
   */
  private static CekValue lookupVarProfiled(UplcAst.Term.Variable v, CekEnvironment env) {
    int ix = v.name().deBruijnIndex();
    if (ix == 1 && env != null) {
      if (PROFILE) {
        UplcProfile.lookupIndexed(0, 1, 0, 0);
      }
      return env.head;
    }
    if (ix == 2 && env != null && env.depth >= 2) {
      if (PROFILE) {
        UplcProfile.lookupIndexed(0, 2, 1, 0);
      }
      return env.tail.head;
    }
    if (ix == 3 && env != null && env.depth >= 3) {
      if (PROFILE) {
        UplcProfile.lookupIndexed(0, 3, 2, 0);
      }
      return env.tail.tail.head;
    }
    return lookupVarDeepProfiled(ix, env);
  }

  /**
   * Cold profiled twin of {@link #lookupVar}: the same jump traversal and invalid-index exception
   * semantics with lookup counters. Never on the hot path.
   */
  private static CekValue lookupVarDeepProfiled(int ix, CekEnvironment env) {
    int target;
    if (env == null || ix <= 1 || (target = env.depth - ix + 1) <= 0) {
      if (PROFILE) {
        UplcProfile.lookupIndexed(0, ix, -1, 0);
      }
      throw CekErrors.unboundVariable(ix);
    }
    int idx = target - 1;
    int chunkIdx = idx >>> CekEnvironment.CHUNK_SHIFT;
    if (chunkIdx < env.chunks.length) {
      if (PROFILE) {
        UplcProfile.lookupIndexed(0, ix, 1, 1);
      }
      return env.chunks[chunkIdx][idx & CekEnvironment.CHUNK_MASK];
    }
    CekEnvironment cur = env.tail;
    int hops = 1;
    while (cur.depth != target) {
      cur = cur.tail;
      hops++;
    }
    if (PROFILE) {
      UplcProfile.lookupIndexed(0, ix, hops, 0);
    }
    return cur.head;
  }

  private static CekValue initialBuiltin(int index) {
    CekValue v = index >= 0 && index < INITIAL_BY_INDEX.length ? INITIAL_BY_INDEX[index] : null;
    if (v != null) {
      return v;
    }
    return INITIAL_BUILTINS[UplcAst.BuiltinFunction.byIndex(index).ordinal()];
  }

  private static CekValue resolveLeaf(UplcAst.Term arg, CekEnvironment env) {
    if (arg instanceof UplcAst.Term.Variable v) {
      return lookupVar(v, env);
    }
    if (arg instanceof UplcAst.Term.Constant c) {
      return CekValue.Con.ofUnprofiled(c.value());
    }
    return resolveNonVarLeaf(arg, env);
  }

  /**
   * Cold profiled twin of {@link #resolveLeaf}: the same leaf resolution selecting {@link
   * #lookupVarProfiled} so windowed runs keep their lookup attribution. Never on the hot path.
   */
  private static CekValue resolveLeafProfiled(UplcAst.Term arg, CekEnvironment env) {
    if (arg instanceof UplcAst.Term.Variable v) {
      return lookupVarProfiled(v, env);
    }
    if (arg instanceof UplcAst.Term.Constant c) {
      return CekValue.Con.of(c.value());
    }
    return resolveNonVarLeaf(arg, env);
  }

  private static CekValue resolveNonVarLeaf(UplcAst.Term arg, CekEnvironment env) {
    if (arg instanceof UplcAst.Term.Lambda) {
      return new CekValue.Delayed(arg, env, false);
    }
    if (arg instanceof UplcAst.Term.Delay d) {
      return new CekValue.Delayed(d.term(), env, true);
    }
    return resolveBuiltinLeaf(arg);
  }

  private static CekValue resolveBuiltinLeaf(UplcAst.Term arg) {
    if (arg instanceof UplcAst.Term.Builtin b) {
      return initialBuiltin(b.index());
    }
    UplcAst.Term.Force f = (UplcAst.Term.Force) arg;
    if (f.term() instanceof UplcAst.Term.Builtin b) {
      return forcedBuiltin(b.index(), false);
    }
    UplcAst.Term.Force f2 = (UplcAst.Term.Force) f.term();
    return forcedBuiltin(((UplcAst.Term.Builtin) f2.term()).index(), true);
  }

  /**
   * Immediate leaf step kinds: the ten single-step kinds ({@code 0..9}, see {@link
   * CostModel#STEP_VAR} through {@code STEP_ERROR}) plus the two fused force-builtin leaves —
   * {@code Force(Builtin)} (10) and {@code Force(Force(Builtin))} (11) — whose composite costs live
   * in the 12-slot fused step tables. Returns -1 when the term must evaluate through the normal
   * continuation.
   */
  private static int leafStepKind(UplcAst.Term term) {
    if (term instanceof UplcAst.Term.Variable) return CostModel.STEP_VAR;
    if (term instanceof UplcAst.Term.Constant) return CostModel.STEP_CONSTANT;
    if (term instanceof UplcAst.Term.Apply) return -1;
    if (term instanceof UplcAst.Term.Delay) return CostModel.STEP_DELAY;
    if (term instanceof UplcAst.Term.Lambda) return CostModel.STEP_LAMBDA;
    if (term instanceof UplcAst.Term.Builtin) return CostModel.STEP_BUILTIN;
    if (term instanceof UplcAst.Term.Force f) {
      if (f.term() instanceof UplcAst.Term.Builtin) return 10;
      if (f.term() instanceof UplcAst.Term.Force f2 && f2.term() instanceof UplcAst.Term.Builtin)
        return 11;
    }
    return -1;
  }

  /**
   * Dense term-kind tag for the hot driver's dispatch, ordered by step frequency (variable and
   * apply dominate CEK steps). {@code runCore} switches on this {@code int} (a plain {@code
   * tableswitch}) instead of pattern-matching the sealed {@link UplcAst.Term} hierarchy: a sealed
   * type {@code switch} compiles to a {@code SwitchBootstraps.typeSwitch} invokedynamic — a {@code
   * MethodHandle} dispatch on every step — which JFR shows at ~3% of eval CPU. The tag order must
   * stay in lock-step with the arms of that switch: 0 variable, 1 apply, 2 lambda, 3 constant, 4
   * force, 5 delay, 6 builtin, 7 constr, 8 case, 9 error (the sealed hierarchy has exactly these
   * ten permits, so the fall-through is {@code Error}).
   */
  private static int termKindFast(UplcAst.Term term) {
    if (term instanceof UplcAst.Term.Variable) return 0;
    if (term instanceof UplcAst.Term.Apply) return 1;
    if (term instanceof UplcAst.Term.Lambda) return 2;
    if (term instanceof UplcAst.Term.Constant) return 3;
    if (term instanceof UplcAst.Term.Force) return 4;
    if (term instanceof UplcAst.Term.Delay) return 5;
    if (term instanceof UplcAst.Term.Builtin) return 6;
    if (term instanceof UplcAst.Term.Constr) return 7;
    if (term instanceof UplcAst.Term.Case) return 8;
    return 9;
  }

  /**
   * The {@link EvalScratch} whose continuation arrays the hot driver is currently growing on this
   * thread, or {@code null} outside a scratch-backed evaluation. Growth adoption (below) lets the
   * grown capacity persist in the scratch — without it every evaluation regrows the stack from its
   * 1 024-frame start, copying all three arrays per doubling, per evaluation.
   */
  private static final ThreadLocal<EvalScratch> CURRENT_SCRATCH = new ThreadLocal<>();

  private static void adoptGrownFk(byte[] oldArr, byte[] grown) {
    EvalScratch s = CURRENT_SCRATCH.get();
    if (s != null && s.fk == oldArr) {
      s.fk = grown;
    }
  }

  private static void adoptGrownO(Object[] oldArr, Object[] grown) {
    EvalScratch s = CURRENT_SCRATCH.get();
    if (s != null) {
      if (s.fa == oldArr) {
        s.fa = grown;
      } else if (s.fb == oldArr) {
        s.fb = grown;
      }
    }
  }

  private static byte[] growK(byte[] fk) {
    byte[] grown = java.util.Arrays.copyOf(fk, fk.length << 1);
    adoptGrownFk(fk, grown);
    return grown;
  }

  /** Cold profiled twin of {@link #growK(byte[])}: same growth with the stack-growth counter. */
  private static byte[] growKProfiled(byte[] fk) {
    if (PROFILE) {
      UplcProfile.stackGrew(fk.length);
    }
    return java.util.Arrays.copyOf(fk, fk.length << 1);
  }

  private static Object[] growO(Object[] a) {
    Object[] grown = java.util.Arrays.copyOf(a, a.length << 1);
    adoptGrownO(a, grown);
    return grown;
  }

  /** Cold profiled twin of {@link #growO(Object[])}: same growth with the stack-growth counter. */
  private static Object[] growOProfiled(Object[] a) {
    if (PROFILE) {
      UplcProfile.stackGrew(a.length);
    }
    return java.util.Arrays.copyOf(a, a.length << 1);
  }

  private static byte[] growK(byte[] fk, int minCap) {
    int nextCap = fk.length;
    while (nextCap < minCap) {
      nextCap <<= 1;
    }
    byte[] grown = java.util.Arrays.copyOf(fk, nextCap);
    adoptGrownFk(fk, grown);
    return grown;
  }

  /**
   * Cold profiled twin of {@link #growK(byte[], int)}: same growth with the stack-growth counter.
   */
  private static byte[] growKProfiled(byte[] fk, int minCap) {
    int nextCap = fk.length;
    while (nextCap < minCap) {
      nextCap <<= 1;
    }
    if (PROFILE) {
      UplcProfile.stackGrew(fk.length);
    }
    return java.util.Arrays.copyOf(fk, nextCap);
  }

  private static Object[] growO(Object[] a, int minCap) {
    int nextCap = a.length;
    while (nextCap < minCap) {
      nextCap <<= 1;
    }
    Object[] grown = java.util.Arrays.copyOf(a, nextCap);
    adoptGrownO(a, grown);
    return grown;
  }

  /**
   * Cold profiled twin of {@link #growO(Object[], int)}: same growth with the stack-growth counter.
   */
  private static Object[] growOProfiled(Object[] a, int minCap) {
    int nextCap = a.length;
    while (nextCap < minCap) {
      nextCap <<= 1;
    }
    if (PROFILE) {
      UplcProfile.stackGrew(a.length);
    }
    return java.util.Arrays.copyOf(a, nextCap);
  }

  /** Validated {@code case}-on-constant target: the selected branch plus its field values. */
  private record ConstCaseTarget(UplcAst.Term.Branch branch, List<CekValue> fields) {}

  /**
   * Validate a {@code case}-on-constant scrutinee out of line (Slice 5.1): availability, the
   * constant's reflected constructor, the branch-count bound and the tag range. The caller pushes
   * the field frames and jumps to the returned branch.
   */
  private static ConstCaseTarget resolveConstCase(
      UplcAst.Const c,
      List<UplcAst.Term.Branch> branches,
      CostModel costModel,
      MachineParameters parameters) {
    if (!caseOnConstantsAvailable(costModel)) {
      throw CekErrors.caseConstUnsupported();
    }
    CekErrors.ConstCase cc = reflectConstForCase(c, caseOnDataAvailable(parameters));
    if (cc == null) {
      throw CekErrors.caseScrutinee(c.getClass().getSimpleName());
    }
    if (cc.maxCtors() >= 0 && branches.size() > cc.maxCtors()) {
      throw CekErrors.caseBranchCount(branches.size(), cc.maxCtors());
    }
    if (cc.tag().signum() < 0
        || cc.tag().compareTo(java.math.BigInteger.valueOf(branches.size())) >= 0) {
      throw CekErrors.caseTagOutOfRange(cc.tag(), branches.size());
    }
    return new ConstCaseTarget(branches.get(cc.tag().intValueExact()), cc.fields());
  }

  /**
   * Stack-peeking probe for direct 2-arg builtin fusion in {@code case Apply} (Slice 5.2): when the
   * head just resolved to an unsaturated 2-arg {@code BuiltinApp} and the continuation top holds
   * the pending second argument, classify it without resolving or charging it (the caller charges
   * and resolves). Returns the leaf step kind of the pending argument, -1 to evaluate it through
   * the normal continuation, or -2 when the fusion does not apply at all.
   */
  private static int fusedApplyBuiltin2(
      boolean trace, CekValue.BuiltinApp app, int sp, byte[] fk, Object[] fb) {
    // Sequential guards (same verdict as the old conjunction, short-circuit preserved).
    if (trace) {
      return -2;
    }
    if (sp <= 0 || fk[sp - 1] != FK_APPLY_FUN) {
      return -2;
    }
    UplcAst.BuiltinFunction b = app.builtin();
    if (b.arity() != 2) {
      return -2;
    }
    if (app.forces() != requiredForceCount(b)) {
      return -2;
    }
    if (app.args() != BuiltinArgs.EMPTY) {
      return -2;
    }
    if (isSpecialBuiltin(b)) {
      return -2;
    }
    if (!(fb[sp - 1] instanceof UplcAst.Term t2)) {
      return -2;
    }
    int lk2 = leafStepKind(t2);
    return lk2 >= 0 ? lk2 : -1;
  }

  /**
   * Cold profiled twin of {@link #fusedApplyBuiltin2}: the same verdicts with the fusion-rejection
   * histogram. Never on the hot path: the profiled driver calls this directly.
   */
  private static int fusedApplyBuiltin2Profiled(
      boolean trace, CekValue.BuiltinApp app, int sp, byte[] fk, Object[] fb) {
    // Sequential guards (same verdict as the old conjunction, short-circuit preserved): each
    // records the first rejecting condition for the Phase 1 fusion-rejection histogram.
    if (trace) {
      if (PROFILE) {
        UplcProfile.fusionReject(UplcProfile.REJECT_SLOW_OR_TRACE);
      }
      return -2;
    }
    if (sp <= 0 || fk[sp - 1] != FK_APPLY_FUN) {
      if (PROFILE) {
        UplcProfile.fusionReject(UplcProfile.REJECT_FRAME);
      }
      return -2;
    }
    UplcAst.BuiltinFunction b = app.builtin();
    if (b.arity() != 2) {
      if (PROFILE) {
        UplcProfile.fusionReject(UplcProfile.REJECT_ARITY);
      }
      return -2;
    }
    if (app.forces() != requiredForceCount(b)) {
      if (PROFILE) {
        UplcProfile.fusionReject(UplcProfile.REJECT_FORCES);
      }
      return -2;
    }
    if (app.args() != BuiltinArgs.EMPTY) {
      if (PROFILE) {
        UplcProfile.fusionReject(UplcProfile.REJECT_PREFIX);
      }
      return -2;
    }
    if (isSpecialBuiltin(b)) {
      if (PROFILE) {
        UplcProfile.fusionReject(UplcProfile.REJECT_SPECIAL);
      }
      return -2;
    }
    if (!(fb[sp - 1] instanceof UplcAst.Term t2)) {
      if (PROFILE) {
        UplcProfile.fusionReject(UplcProfile.REJECT_LEAF_KIND);
      }
      return -2;
    }
    int lk2 = leafStepKind(t2);
    return lk2 >= 0 ? lk2 : -1;
  }

  private static UplcAst.Term.Branch findConstrBranch(
      List<UplcAst.Term.Branch> branches, java.math.BigInteger tag) {
    UplcAst.Term.Branch branch = null;
    if (tag.bitLength() <= 63) {
      long target = tag.longValue();
      if (branches instanceof UplcFlatDecoder.PositionalBranches) {
        if (target >= 0 && target < branches.size()) {
          branch = branches.get((int) target);
        }
      } else {
        for (int i = 0, n = branches.size(); i < n; i++) {
          UplcAst.Term.Branch b = branches.get(i);
          if (b.constrTag() == target) {
            branch = b;
            break;
          }
        }
      }
    }
    if (branch == null) {
      throw CekErrors.caseNoBranch(tag);
    }
    return branch;
  }

  /**
   * Throw a budget-exhaustion failure for the fused loop's running totals. Out of line so the
   * sixteen saturating charge sites in {@code runCore} stay small (this is cold-path-only: it runs
   * solely when a charge already failed, never on the hot path, so factoring it changes no step
   * timing). Always throws; the spent budget and ceiling match the inline construction exactly.
   */
  private static void throwBudgetExhausted(long cpu, long mem, ExBudget ceiling) {
    throw new CostModel.BudgetExhausted(new ExBudget(cpu, mem), ceiling);
  }

  /**
   * Upper bound for every total and limit on the fused fast path. With all step costs at most
   * {@code Long.MAX_VALUE >> 6} (see {@link #isFastEligible}), no single fast-path addition can
   * wrap past {@code Long.MAX_VALUE}, so a signed excess over the limit is the only exhaustion mode
   * — exactly what {@code CostModel.charge} computes.
   */
  private static final long MAX_FAST_BUDGET = Long.MAX_VALUE - (Long.MAX_VALUE >> 4);

  private static final long[] ZERO_STEPS = new long[12];

  /**
   * Whether the fused fast path may run under {@code costModel}. The fast path is eligible only
   * when every total, limit and step cost is small enough that plain {@code long} addition can
   * neither wrap nor bypass the ceiling; anything else runs the exact slow path. Cold (once per
   * evaluation).
   */
  private static boolean isFastEligible(CostModel costModel) {
    if (costModel == null || costModel.fusedTallying()) {
      return false;
    }
    long fCpu = costModel.fusedCpu();
    long fMem = costModel.fusedMem();
    ExBudget fCeil = costModel.fusedCeiling();
    long limC = fCeil != null ? Math.min(fCeil.cpu(), MAX_FAST_BUDGET) : MAX_FAST_BUDGET;
    long limM = fCeil != null ? Math.min(fCeil.memory(), MAX_FAST_BUDGET) : MAX_FAST_BUDGET;
    if ((fCpu | fMem | limC | limM) < 0 || fCpu > limC || fMem > limM) {
      return false;
    }
    long bound = Long.MAX_VALUE >> 6;
    long[] stepCpu = costModel.fusedStepCpu();
    long[] stepMem = costModel.fusedStepMem();
    for (int i = 0; i < stepCpu.length; i++) {
      long c = stepCpu[i];
      long m = stepMem[i];
      if (c < 0 || c > bound || m < 0 || m > bound) {
        return false;
      }
    }
    return true;
  }

  /**
   * Cold path for a fused fast-path charge that exceeded its limit. In restricting mode the overrun
   * throws exactly as {@code CostModel.charge} would; in counting mode the totals are flushed and
   * the evaluation continues on the exact slow path. Always throws or returns true, so the caller
   * assigns the result to {@code fSlow}.
   */
  private static boolean handleStepLimit(CostModel costModel, long fCpu, long fMem) {
    costModel.fusedFlush(fCpu, fMem);
    ExBudget fCeil = costModel.fusedCeiling();
    if (fCeil != null && (fCpu > fCeil.cpu() || fMem > fCeil.memory())) {
      throwBudgetExhausted(fCpu, fMem, fCeil);
    }
    return true;
  }

  /**
   * Cold path for every fused leaf charge in {@code runCore} (Apply-Lambda, Apply-Head,
   * Lambda-{@code FK_APPLY_FUN}, {@code FK_APPLY_FUN}, {@code Constr} leaf fields, {@code
   * FK_CONSTR_ARG} leaf drain, {@code Case} leaf scrutinee). The hot path charges uniformly from
   * the 12-slot fused step tables ({@code fStepCpu[lk]} / {@code fStepMem[lk]} for {@code 0 <= lk
   * <= 11}) with no per-kind branches; only this cold overrun path distinguishes the two fused
   * force-builtin leaves. Slots {@code 0..9} charge exactly one step, so the overrun throws (or
   * flushes) exactly as {@code CostModel.charge} would. Slots 10 ({@code Force(Builtin)}) and 11
   * ({@code Force(Force(Builtin))}) cost {@code STEP_FORCE + STEP_BUILTIN} and {@code 2 *
   * STEP_FORCE + STEP_BUILTIN}; the overrun replays that exact partial step sequence via {@link
   * #handleHeadLimit} (with {@code hk = lk - 8}), so the spend and the failure verdict agree
   * step-for-step with the exact slow path.
   *
   * <p>The caller sets {@code fModelLive} around this call when {@code lk >= 10} (branch-free via
   * {@code fModelLive = lk >= 10; ...; fModelLive = false;} on the already-cold overrun path): on
   * the restricting throw path the model already holds the partial post-charge spend, and the
   * exit-path flush must not clobber it with the stale full locals. When this helper returns
   * normally (counting mode) the caller clears the flag, so the exit flush proceeds as usual.
   */
  private static boolean handleLeafLimit(
      CostModel costModel, long fCpu, long fMem, int lk, long[] fStepCpu, long[] fStepMem) {
    if (lk < 10) {
      return handleStepLimit(costModel, fCpu, fMem);
    }
    long c0 = fCpu - fStepCpu[lk];
    long m0 = fMem - fStepMem[lk];
    return handleHeadLimit(costModel, c0, m0, fCpu, fMem, lk - 8);
  }

  private static boolean slowTermStep(
      CostModel costModel, boolean track, boolean fSlow, int kind, long fCpu, long fMem) {
    if (!fSlow) {
      return handleStepLimit(costModel, fCpu, fMem);
    }
    if (track) {
      costModel.addTermCost(kind);
    }
    return true;
  }

  /**
   * Cold path for the {@code Error} term in {@code runCore}. Charges the (empty) error step through
   * the model exactly as the inline arm did, then throws. Always throws. The caller sets {@code
   * fModelLive} first so the exit-path flush preserves the model's post-charge spend, exactly as
   * the inline arm's assignment did.
   */
  private static void errorTermStep(
      CostModel costModel, boolean track, boolean fSlow, long fCpu, long fMem) {
    if (track) {
      if (!fSlow) {
        costModel.fusedFlush(fCpu, fMem);
      }
      costModel.addTermCost(CostModel.STEP_ERROR);
    }
    throw CekErrors.errorTerm();
  }

  /**
   * Whether locally accumulated fused totals that just came back from the model (after a saturated
   * builtin or choice charge ran through its fields) exceed the fast-path limit. A negative total
   * can only come from the model — fused additions of non-negative step costs never wrap (see
   * {@link #isFastEligible}) — so it forces the exact slow path like any other overrun.
   */
  private static boolean exceedsFastLimit(long fCpu, long fMem, long fLimC, long fLimM) {
    return (fCpu | fMem) < 0 || fCpu > fLimC || fMem > fLimM;
  }

  /**
   * Push a {@code Constr} field-evaluation frame for the cold (non-empty) {@code Constr} branch in
   * {@code runCore}. The caller ensures capacity; returns the first field term.
   */
  private static UplcAst.Term pushConstrArg(
      byte[] fk,
      Object[] fa,
      CekEnvironment env,
      java.math.BigInteger tag,
      List<UplcAst.Term> fields,
      int sp) {
    var remaining = new RemainingTerms(fields, 1);
    fk[sp] = FK_CONSTR_ARG;
    fa[sp] = new CekFrame.ConstrArg(env, tag, new ArrayList<>(fields.size()), remaining);
    return fields.getFirst();
  }

  /**
   * Push {@code nFields} scrutinee field values as {@code FK_APP_VALUE} frames in reverse order in
   * {@code runCore}'s {@code FK_CASE} arm. The caller ensures capacity; returns the updated stack
   * pointer.
   */
  private static int pushCaseFields(
      byte[] fk, Object[] fa, int sp, List<CekValue> fields, int nFields) {
    for (int i = nFields - 1; i >= 0; i--) {
      fk[sp] = FK_APP_VALUE;
      fa[sp] = fields.get(i);
      sp++;
    }
    return sp;
  }

  /**
   * Advance one {@code FK_CONSTR_ARG} frame in {@code runCore}: collect {@code curVal} and either
   * finish or continue. Returns the finished constructor value, or {@code null} when fields remain
   * — then the next field term and environment are stored into {@code next}.
   */
  private static CekValue constrArgStep(CekFrame.ConstrArg ca, CekValue curVal, Object[] next) {
    List<CekValue> collected = ca.collected();
    collected.add(curVal);
    RemainingTerms remaining = ca.remaining();
    if (remaining.isEmpty()) {
      return new CekValue.ConstrApp(ca.tag(), collected);
    }
    next[0] = remaining.poll();
    next[1] = ca.env();
    return null;
  }

  /**
   * Resolve an {@code FK_CASE} scrutinee in {@code runCore} to the selected branch plus its field
   * values, reusing {@link ConstCaseTarget} for both the constructor and the constant shapes.
   */
  private static UplcAst.Term resolveCaseTarget(
      CekValue curVal,
      List<UplcAst.Term.Branch> branches,
      CostModel costModel,
      MachineParameters parameters,
      Object[] next) {
    if (curVal instanceof CekValue.ConstrApp constrApp) {
      UplcAst.Term.Branch branch = findConstrBranch(branches, constrApp.tag());
      next[0] = constrApp.args();
      return branch.body();
    }
    if (curVal instanceof CekValue.Con con) {
      ConstCaseTarget cc = resolveConstCase(con.value(), branches, costModel, parameters);
      next[0] = cc.fields();
      return cc.branch().body();
    }
    throw CekErrors.caseScrutinee(curVal.getClass().getSimpleName());
  }

  /**
   * Force a partially-applied builtin in an {@code FK_FORCE} frame in {@code runCore}: the P-FORCE
   * validation plus the forced value, exactly as the inline arm computed.
   */
  private static CekValue forceBuiltinApp(CekValue.BuiltinApp app) {
    int ord = app.builtin().ordinal();
    int f = app.forces();
    if (f < REQUIRED_FORCES[ord] && app.args() == BuiltinArgs.EMPTY) {
      return f == 0 ? FORCED_1_BUILTINS[ord] : FORCED_2_BUILTINS[ord];
    }
    throw forceBuiltinError(app);
  }

  private static CekException forceBuiltinError(CekValue.BuiltinApp app) {
    var b = app.builtin();
    return CekErrors.cannotForceBuiltin(
        b.name(), requiredForceCount(b), app.forces(), app.args().size());
  }

  /**
   * Apply-error for the shapes an {@code FK_APPLY_ARG}/{@code FK_APP_VALUE} frame never meets on a
   * well-formed term evaluation (a closure or a non-applicable value). Always throws; the caller
   * rethrows.
   */
  private static RuntimeException applyError(CekValue fun) {
    if (fun instanceof CekValue.NodeClosure nodeClosure) {
      // Unreachable in the term tiers (only the compiled tier builds NodeClosures):
      // fail closed with the same errors a misapplied closure reports.
      if (nodeClosure.fromDelay()) {
        throw CekErrors.cannotApplyDelayed();
      }
      throw CekErrors.cannotApplyType("NodeClosure");
    }
    throw CekErrors.cannotApplyType(fun.getClass().getSimpleName());
  }

  /**
   * Force-error for the shapes an {@code FK_FORCE} frame never meets on a well-formed term
   * evaluation (a closure or a non-forcible value). Always throws; the caller rethrows.
   */
  private static RuntimeException forceError(CekValue curVal) {
    if (curVal instanceof CekValue.NodeClosure nodeClosure) {
      if (!nodeClosure.fromDelay()) {
        return CekErrors.cannotForceLambda();
      }
      return CekErrors.cannotForceType("NodeClosure");
    }
    return CekErrors.cannotForceType(curVal.getClass().getSimpleName());
  }

  /** Force a {@code (delay …)} thunk in an {@code FK_FORCE} frame: validate and return its body. */
  private static UplcAst.Term forceDelayedBody(CekValue.Delayed delayed) {
    if (!delayed.fromDelay()) {
      throw CekErrors.cannotForceLambda();
    }
    return delayed.body();
  }

  /**
   * Apply a lambda closure to an argument in {@code runCore} (the {@code Apply} head and {@code
   * FK_APPLY_FUN} leaf-fusion sites). Returns the closure body to evaluate, storing the extended
   * environment into {@code next}, or {@code null} when {@code fun} is not an applicable closure.
   */
  private static UplcAst.Term applyDelayed(CekValue fun, CekValue arg, Object[] next) {
    if (fun instanceof CekValue.Delayed delayed
        && !delayed.fromDelay()
        && delayed.body() instanceof UplcAst.Term.Lambda lamBody) {
      next[0] = new CekEnvironment(arg, delayed.env());
      return lamBody.body();
    }
    return null;
  }

  /**
   * Apply a closure in an {@code FK_APPLY_ARG} frame in {@code runCore}: the {@link #applyFunToArg}
   * closure checks with the same errors, storing the extended environment into {@code next}.
   */
  private static UplcAst.Term applyDelayedBody(
      CekValue.Delayed delayed, CekValue arg, Object[] next) {
    if (!delayed.fromDelay() && delayed.body() instanceof UplcAst.Term.Lambda lamBody) {
      next[0] = new CekEnvironment(arg, delayed.env());
      return lamBody.body();
    }
    throw applyDelayedError(delayed);
  }

  private static UplcAst.Term applyDelayedProfiled(CekValue fun, CekValue arg, Object[] next) {
    if (fun instanceof CekValue.Delayed delayed
        && !delayed.fromDelay()
        && delayed.body() instanceof UplcAst.Term.Lambda lamBody) {
      next[0] = CekEnvironment.newEnvProfiled(arg, delayed.env());
      return lamBody.body();
    }
    return null;
  }

  private static UplcAst.Term applyDelayedBodyProfiled(
      CekValue.Delayed delayed, CekValue arg, Object[] next) {
    if (!delayed.fromDelay() && delayed.body() instanceof UplcAst.Term.Lambda lamBody) {
      next[0] = CekEnvironment.newEnvProfiled(arg, delayed.env());
      return lamBody.body();
    }
    throw applyDelayedError(delayed);
  }

  private static RuntimeException applyDelayedError(CekValue.Delayed delayed) {
    if (delayed.fromDelay()) {
      return CekErrors.cannotApplyDelayed();
    }
    return CekErrors.cannotApplyType(delayed.body().getClass().getSimpleName());
  }

  private static RuntimeException applyBuiltinForcesError(UplcAst.BuiltinFunction b, int f) {
    return CekErrors.applyBuiltinForces(b.name(), requiredForceCount(b), f);
  }

  private static int applyHeadKind(UplcAst.Term fn) {
    if (fn instanceof UplcAst.Term.Variable) return 0;
    if (fn instanceof UplcAst.Term.Builtin) return 1;
    if (fn instanceof UplcAst.Term.Force f1) {
      UplcAst.Term b1 = f1.term();
      if (b1 instanceof UplcAst.Term.Builtin) return 2;
      if (b1 instanceof UplcAst.Term.Force f2 && f2.term() instanceof UplcAst.Term.Builtin)
        return 3;
    }
    return -1;
  }

  private static long headCost(int hk, long v, long b, long f) {
    return hk == 0 ? v : b + (hk - 1) * f;
  }

  private static void throwHeadExhausted(CostModel costModel, long c0, long m0, int hk) {
    costModel.fusedFlush(c0, m0);
    switch (hk) {
      case 0 -> costModel.addTermCost(CostModel.STEP_VAR);
      case 1 -> costModel.addTermCost(CostModel.STEP_BUILTIN);
      case 2 -> {
        costModel.addTermCost(CostModel.STEP_FORCE);
        costModel.addTermCost(CostModel.STEP_BUILTIN);
      }
      default -> {
        costModel.addTermCost(CostModel.STEP_FORCE);
        costModel.addTermCost(CostModel.STEP_FORCE);
        costModel.addTermCost(CostModel.STEP_BUILTIN);
      }
    }
  }

  /**
   * Cold path for an Apply-head charge that exceeded its limit in {@code runCore}. In restricting
   * mode the overrun throws exactly as {@code CostModel.charge} would; in counting mode the totals
   * are flushed and the evaluation continues on the exact slow path. Always throws or returns true,
   * so the caller assigns the result to {@code fSlow}.
   */
  private static boolean handleHeadLimit(
      CostModel costModel, long c0, long m0, long fCpu, long fMem, int hk) {
    ExBudget fCeil = costModel.fusedCeiling();
    if (fCeil != null && (fCpu > fCeil.cpu() || fMem > fCeil.memory())) {
      throwHeadExhausted(costModel, c0, m0, hk);
    }
    costModel.fusedFlush(fCpu, fMem);
    return true;
  }

  private static CekValue forcedBuiltin(int bIndex, boolean doubleForce) {
    CekValue[] table = doubleForce ? FORCED_2_BY_INDEX : FORCED_1_BY_INDEX;
    CekValue v = bIndex >= 0 && bIndex < table.length ? table[bIndex] : null;
    if (v != null) {
      return v;
    }
    return forcedBuiltinSlow(bIndex, doubleForce);
  }

  /**
   * Shape test for the outlined immediate-force arms in {@code runCore}: {@code Force(Delay)},
   * {@code Force(Builtin)} and {@code Force(Force(Builtin))}. Pure dispatch with no charging, so
   * the hot {@code Force(Variable)} arm and the generic fallback stay inline while the three rare
   * arms live in {@link #evalForceImmediate} with zero per-step handoff cost on the hot path.
   */
  private static boolean isImmediateForce(UplcAst.Term inner) {
    if (inner instanceof UplcAst.Term.Delay) {
      return true;
    }
    if (inner instanceof UplcAst.Term.Builtin) {
      return true;
    }
    return inner instanceof UplcAst.Term.Force f2 && f2.term() instanceof UplcAst.Term.Builtin;
  }

  /**
   * The three rare immediate-force arms of {@code runCore}'s {@code Force} case, out of line. The
   * caller has already pushed (and pops) the {@code FK_FORCE} frame, flushed the fused totals and
   * holds {@code fModelLive} across the call, exactly like {@link #applyUnsaturatedBuiltin}: the
   * leaf charge adds onto the model's totals, an overrun replays the exact slow-path step sequence
   * ({@link #handleStepLimit} for the single steps, {@link #handleHeadLimit} with {@code hk = 2}
   * for the composite), and the caller reloads afterwards. {@code next[0]} carries the outcome — a
   * {@link UplcAst.Term} to keep computing (the environment is unchanged) or a {@link CekValue} to
   * return — so budgets and machine states agree step-for-step with the inline arms. Cold: entered
   * only for non-variable immediate forces, never on the hot path.
   */
  private static boolean evalForceImmediate(
      UplcAst.Term inner,
      CostModel costModel,
      Object[] next,
      long[] fStepCpu,
      long[] fStepMem,
      long fLimC,
      long fLimM,
      boolean track) {
    if (inner instanceof UplcAst.Term.Delay d) {
      long fCpu = track ? costModel.fusedCpu() + fStepCpu[CostModel.STEP_DELAY] : 0L;
      long fMem = track ? costModel.fusedMem() + fStepMem[CostModel.STEP_DELAY] : 0L;
      boolean slow;
      if (track && (fCpu > fLimC || fMem > fLimM)) {
        slow = handleStepLimit(costModel, fCpu, fMem);
      } else {
        if (track) {
          costModel.fusedFlush(fCpu, fMem);
        }
        slow = false;
      }
      next[0] = d.term();
      next[1] = null;
      return slow;
    }
    if (inner instanceof UplcAst.Term.Builtin b) {
      long fCpu = track ? costModel.fusedCpu() + fStepCpu[CostModel.STEP_BUILTIN] : 0L;
      long fMem = track ? costModel.fusedMem() + fStepMem[CostModel.STEP_BUILTIN] : 0L;
      boolean slow;
      if (track && (fCpu > fLimC || fMem > fLimM)) {
        slow = handleStepLimit(costModel, fCpu, fMem);
      } else {
        if (track) {
          costModel.fusedFlush(fCpu, fMem);
        }
        slow = false;
      }
      next[0] = forcedBuiltin(b.index(), false);
      next[1] = null;
      return slow;
    }
    UplcAst.Term.Force f2 = (UplcAst.Term.Force) inner;
    UplcAst.Term.Builtin b2 = (UplcAst.Term.Builtin) f2.term();
    long c0 = track ? costModel.fusedCpu() : 0L;
    long m0 = track ? costModel.fusedMem() : 0L;
    long fCpu = c0 + fStepCpu[CostModel.STEP_FORCE] + fStepCpu[CostModel.STEP_BUILTIN];
    long fMem = m0 + fStepMem[CostModel.STEP_FORCE] + fStepMem[CostModel.STEP_BUILTIN];
    boolean slow;
    if (track && (fCpu > fLimC || fMem > fLimM)) {
      slow = handleHeadLimit(costModel, c0, m0, fCpu, fMem, 2);
    } else {
      if (track) {
        costModel.fusedFlush(fCpu, fMem);
      }
      slow = false;
    }
    next[0] = forcedBuiltin(b2.index(), true);
    next[1] = null;
    return slow;
  }

  /**
   * Cold profiled twin of {@link #evalForceImmediate}: the same three arms with the force-shape
   * counters. Never on the hot path: the profiled driver calls this directly.
   */
  private static boolean evalForceImmediateProfiled(
      UplcAst.Term inner,
      CostModel costModel,
      Object[] next,
      long[] fStepCpu,
      long[] fStepMem,
      long fLimC,
      long fLimM,
      boolean track) {
    if (inner instanceof UplcAst.Term.Delay d) {
      long fCpu = track ? costModel.fusedCpu() + fStepCpu[CostModel.STEP_DELAY] : 0L;
      long fMem = track ? costModel.fusedMem() + fStepMem[CostModel.STEP_DELAY] : 0L;
      boolean slow;
      if (track && (fCpu > fLimC || fMem > fLimM)) {
        slow = handleStepLimit(costModel, fCpu, fMem);
      } else {
        if (track) {
          costModel.fusedFlush(fCpu, fMem);
        }
        slow = false;
      }
      if (PROFILE) {
        UplcProfile.Collector prof = UplcProfile.current();
        if (prof != null) {
          prof.forceLiteralDelay++;
        }
      }
      next[0] = d.term();
      next[1] = null;
      return slow;
    }
    if (inner instanceof UplcAst.Term.Builtin b) {
      long fCpu = track ? costModel.fusedCpu() + fStepCpu[CostModel.STEP_BUILTIN] : 0L;
      long fMem = track ? costModel.fusedMem() + fStepMem[CostModel.STEP_BUILTIN] : 0L;
      boolean slow;
      if (track && (fCpu > fLimC || fMem > fLimM)) {
        slow = handleStepLimit(costModel, fCpu, fMem);
      } else {
        if (track) {
          costModel.fusedFlush(fCpu, fMem);
        }
        slow = false;
      }
      if (PROFILE) {
        UplcProfile.Collector prof = UplcProfile.current();
        if (prof != null) {
          prof.forceBuiltin++;
        }
      }
      next[0] = forcedBuiltin(b.index(), false);
      next[1] = null;
      return slow;
    }
    UplcAst.Term.Force f2 = (UplcAst.Term.Force) inner;
    UplcAst.Term.Builtin b2 = (UplcAst.Term.Builtin) f2.term();
    long c0 = track ? costModel.fusedCpu() : 0L;
    long m0 = track ? costModel.fusedMem() : 0L;
    long fCpu = c0 + fStepCpu[CostModel.STEP_FORCE] + fStepCpu[CostModel.STEP_BUILTIN];
    long fMem = m0 + fStepMem[CostModel.STEP_FORCE] + fStepMem[CostModel.STEP_BUILTIN];
    boolean slow;
    if (track && (fCpu > fLimC || fMem > fLimM)) {
      slow = handleHeadLimit(costModel, c0, m0, fCpu, fMem, 2);
    } else {
      if (track) {
        costModel.fusedFlush(fCpu, fMem);
      }
      slow = false;
    }
    if (PROFILE) {
      UplcProfile.Collector prof = UplcProfile.current();
      if (prof != null) {
        prof.forceDoubleBuiltin++;
      }
    }
    next[0] = forcedBuiltin(b2.index(), true);
    next[1] = null;
    return slow;
  }

  private static CekValue forcedBuiltinSlow(int bIndex, boolean doubleForce) {
    var b = UplcAst.BuiltinFunction.byIndex(bIndex);
    int req = requiredForceCount(b);
    if (req < 1) {
      throw CekErrors.cannotForceBuiltin(b.name(), req, 0, 0);
    }
    if (doubleForce && req < 2) {
      throw CekErrors.cannotForceBuiltin(b.name(), req, 1, 0);
    }
    return doubleForce ? FORCED_2_BUILTINS[b.ordinal()] : FORCED_1_BUILTINS[b.ordinal()];
  }

  private static CekValue resolveBuiltinHead(UplcAst.Term fn, int hk) {
    if (hk == 1) {
      return initialBuiltin(((UplcAst.Term.Builtin) fn).index());
    }
    UplcAst.Term t = ((UplcAst.Term.Force) fn).term();
    boolean two = hk != 2;
    if (two) {
      t = ((UplcAst.Term.Force) t).term();
    }
    return forcedBuiltin(((UplcAst.Term.Builtin) t).index(), two);
  }

  private static boolean saturatesOn(CekValue.BuiltinApp app) {
    var b = app.builtin();
    return app.forces() == requiredForceCount(b) && app.args().size() + 1 == b.arity();
  }

  /**
   * Unboxed, zero-state/frame-allocation CEK machine driver loop. Keeps the current machine state
   * in local registers ({@code computing}, {@code curTerm}, {@code curEnv}, {@code curVal}) and the
   * continuation stack in flat parallel arrays ({@code fk}, {@code fa}, {@code fb}), eliminating
   * per-step {@link CekState} and {@link CekFrame} record allocations while preserving 100%
   * step-for-step behavioral and budget parity with {@link #step}.
   */
  private static final class EvalScratch {
    byte[] fk = new byte[1024];
    Object[] fa = new Object[1024];
    Object[] fb = new Object[1024];
    final long[] bs = new long[11];
    final SaturatedArgs satArgs = new SaturatedArgs();
    final Object[] contNext = new Object[2];
    boolean inUse;

    void grow() {
      int next = fk.length << 1;
      fk = Arrays.copyOf(fk, next);
      fa = Arrays.copyOf(fa, next);
      fb = Arrays.copyOf(fb, next);
    }

    void ensureCapacity(int need) {
      int cap = fk.length;
      while (cap < need) {
        cap <<= 1;
      }
      fk = Arrays.copyOf(fk, cap);
      fa = Arrays.copyOf(fa, cap);
      fb = Arrays.copyOf(fb, cap);
    }
  }

  private static final int BS_BASE_CPU = 0;
  private static final int BS_BASE_MEM = 1;
  private static final int BS_STEP_CPU = 2;
  private static final int BS_STEP_MEM = 3;
  private static final int BS_LIM_C = 4;
  private static final int BS_LIM_M = 5;
  private static final int BS_BUDGET = 6;
  private static final int BS_MODEL_LIVE = 7;
  private static final int BS_OUT_REM = 8;
  private static final int BS_CPU_SHIFT = 9;
  private static final int BS_MEM_SHIFT = 10;

  /**
   * Whether {@code costModel} qualifies for the compact single-register uniform-step driver ({@link
   * #runUniformFast}): fast-eligible, non-profiled, non-tracing, and all nine reducible step kinds
   * ({@code STEP_VAR..STEP_CASE}) share one positive {@code (stepCpu, stepMem)} pair (as every
   * deployed Cardano V1/V2/V3/V4 cost model does). Exact 0-slippage semantics: every step
   * decrements {@code stepsRem}, and any step reaching the limit flushes exact pre-step totals and
   * hands off to {@link #runCore} so verdicts and budgets match bit-for-bit.
   */
  private static boolean isUniformFastEligible(CostModel costModel) {
    if (PROFILE || TRACE || !isFastEligible(costModel)) {
      return false;
    }
    long[] sc = costModel.fusedStepCpu();
    long[] sm = costModel.fusedStepMem();
    long c0 = sc[0];
    long m0 = sm[0];
    if (c0 <= 0L || m0 <= 0L) {
      return false;
    }
    for (int i = 1; i <= CostModel.STEP_CASE; i++) {
      if (sc[i] != c0 || sm[i] != m0) {
        return false;
      }
    }
    return true;
  }

  private static long initUniformBudget(CostModel costModel, long[] bs) {
    long baseCpu = costModel.fusedCpu();
    long baseMem = costModel.fusedMem();
    long stepCpu = costModel.fusedStepCpu()[0];
    long stepMem = costModel.fusedStepMem()[0];
    ExBudget fCeil = costModel.fusedCeiling();
    long limC = fCeil != null ? Math.min(fCeil.cpu(), MAX_FAST_BUDGET) : MAX_FAST_BUDGET;
    long limM = fCeil != null ? Math.min(fCeil.memory(), MAX_FAST_BUDGET) : MAX_FAST_BUDGET;
    int cpuShift = 64 - Long.numberOfLeadingZeros(stepCpu - 1L);
    int memShift = 64 - Long.numberOfLeadingZeros(stepMem - 1L);
    long rem = Math.min((limC - baseCpu) >>> cpuShift, (limM - baseMem) >>> memShift);
    bs[BS_BASE_CPU] = baseCpu;
    bs[BS_BASE_MEM] = baseMem;
    bs[BS_STEP_CPU] = stepCpu;
    bs[BS_STEP_MEM] = stepMem;
    bs[BS_LIM_C] = limC;
    bs[BS_LIM_M] = limM;
    bs[BS_BUDGET] = rem;
    bs[BS_MODEL_LIVE] = 0L;
    bs[BS_CPU_SHIFT] = cpuShift;
    bs[BS_MEM_SHIFT] = memShift;
    return rem;
  }

  private static void flushUniformSteps(CostModel costModel, long[] bs, long stepsRem) {
    long done = bs[BS_BUDGET] - stepsRem;
    long cpu = bs[BS_BASE_CPU] + done * bs[BS_STEP_CPU];
    long mem = bs[BS_BASE_MEM] + done * bs[BS_STEP_MEM];
    costModel.fusedFlush(cpu, mem);
    bs[BS_BASE_CPU] = cpu;
    bs[BS_BASE_MEM] = mem;
    bs[BS_BUDGET] = stepsRem;
  }

  private static long reloadUniformBudget(CostModel costModel, long[] bs) {
    long cpu = costModel.fusedCpu();
    long mem = costModel.fusedMem();
    long limC = bs[BS_LIM_C];
    long limM = bs[BS_LIM_M];
    if ((cpu | mem) < 0L || cpu > limC || mem > limM) {
      return -1L;
    }
    long rem =
        Math.min((limC - cpu) >>> (int) bs[BS_CPU_SHIFT], (limM - mem) >>> (int) bs[BS_MEM_SHIFT]);
    bs[BS_BASE_CPU] = cpu;
    bs[BS_BASE_MEM] = mem;
    bs[BS_BUDGET] = rem;
    bs[BS_MODEL_LIVE] = 0L;
    return rem;
  }

  private static CekValue fallbackComputeUniform(
      UplcAst.Term curTerm,
      CekEnvironment curEnv,
      byte[] fk,
      Object[] fa,
      Object[] fb,
      int sp,
      CostModel costModel,
      MachineParameters parameters,
      boolean haltForceCheck,
      long[] bs,
      long stepsRem) {
    if (bs[BS_MODEL_LIVE] == 0L) {
      flushUniformSteps(costModel, bs, stepsRem);
      bs[BS_MODEL_LIVE] = 1L;
    }
    return runCore(
        true,
        curTerm,
        curEnv,
        null,
        fk,
        fa,
        fb,
        sp,
        costModel,
        parameters,
        haltForceCheck,
        !isFastEligible(costModel));
  }

  private static CekValue fallbackReturnUniform(
      CekEnvironment curEnv,
      CekValue curVal,
      byte[] fk,
      Object[] fa,
      Object[] fb,
      int sp,
      CostModel costModel,
      MachineParameters parameters,
      boolean haltForceCheck,
      long[] bs,
      long stepsRem,
      boolean forceSlow) {
    if (bs[BS_MODEL_LIVE] == 0L) {
      flushUniformSteps(costModel, bs, stepsRem);
      bs[BS_MODEL_LIVE] = 1L;
    }
    return runCore(
        false,
        null,
        curEnv,
        curVal,
        fk,
        fa,
        fb,
        sp,
        costModel,
        parameters,
        haltForceCheck,
        forceSlow || !isFastEligible(costModel));
  }

  /**
   * Out-of-line builtin application handler for {@link #runUniformFast}: handles saturated
   * invocation, fused choice builtins, 2-arg builtin fusion, and partial application without
   * bloating the hot loop's bytecode or live register set. Returns the updated stack pointer; the
   * caller reads {@code contNext[0]} (either a {@link UplcAst.Term} to compute with {@code
   * contNext[1]} as environment, or a {@link CekValue} to return).
   */
  private static int evalBuiltinApplyUniform(
      CekValue.BuiltinApp app,
      CekValue arg,
      byte kind,
      int top,
      byte[] fk,
      Object[] fa,
      Object[] fb,
      CostModel costModel,
      SaturatedArgs satArgs,
      Object[] contNext,
      long[] bs,
      long stepsRem) {
    UplcAst.BuiltinFunction builtin = app.builtin();
    BuiltinArgs args = (BuiltinArgs) app.args();
    int f = app.forces();
    if (f != requiredForceCount(builtin)) {
      throw applyBuiltinForcesError(builtin, f);
    }
    flushUniformSteps(costModel, bs, stepsRem);
    bs[BS_MODEL_LIVE] = 1L;
    if (args.size() + 1 == builtin.arity()) {
      contNext[0] =
          evalSaturated(
              builtin, args, null, arg, costModel, satArgs, true, bs[BS_BASE_CPU], bs[BS_BASE_MEM]);
      contNext[1] = null;
      return top;
    }
    return applyUnsaturatedBuiltin(
        false,
        true,
        kind,
        app,
        builtin,
        args,
        f,
        arg,
        top,
        fk,
        fa,
        fb,
        costModel,
        satArgs,
        contNext,
        costModel.fusedStepCpu(),
        costModel.fusedStepMem(),
        bs[BS_LIM_C],
        bs[BS_LIM_M]);
  }

  /**
   * Out-of-line {@code Constr} computation for {@link #runUniformFast} so the hot loop stays well
   * under C2's {@code DesiredMethodLimit}. Returns the updated stack pointer; sets {@code
   * contNext[0]} to either a finished {@link CekValue} or the first non-leaf field {@link
   * UplcAst.Term}. Stores the remaining step count in {@code bs[BS_BUDGET]} only via return value
   * encoded as {@code bs[BS_STEP_CPU]}? No — caller passes current {@code stepsRem} and reloads
   * from {@code bs[BS_MODEL_LIVE]}? Simpler: returns {@code -1} when budget is too low (caller
   * falls back cleanly on {@code constr} without charging anything yet).
   */
  private static int computeConstrUniform(
      UplcAst.Term.Constr constr,
      CekEnvironment curEnv,
      byte[] fk,
      Object[] fa,
      int sp,
      Object[] contNext,
      long[] bs,
      long stepsRem) {
    List<UplcAst.Term> fields = constr.fields();
    if (fields.isEmpty()) {
      contNext[0] = new CekValue.ConstrApp(constr.tag(), List.of());
      bs[BS_OUT_REM] = stepsRem;
      return sp;
    }
    int n = fields.size();
    int lk0 = leafStepKind(fields.getFirst());
    if (lk0 >= 0) {
      ArrayList<CekValue> collected = new ArrayList<>(n);
      int i = 0;
      int lk;
      long rem = stepsRem;
      while (i < n && (lk = leafStepKind(fields.get(i))) >= 0) {
        int cost = lk < 10 ? 1 : (lk == 10 ? 2 : 3);
        if (rem < cost) {
          fk[sp] = FK_CONSTR_ARG;
          fa[sp] =
              new CekFrame.ConstrArg(
                  curEnv, constr.tag(), collected, new RemainingTerms(fields, i + 1));
          contNext[0] = fields.get(i);
          bs[BS_OUT_REM] = rem;
          return -(sp + 2);
        }
        rem -= cost;
        collected.add(resolveLeaf(fields.get(i), curEnv));
        i++;
      }
      bs[BS_OUT_REM] = rem;
      if (i == n) {
        contNext[0] = new CekValue.ConstrApp(constr.tag(), collected);
        return sp;
      }
      fk[sp] = FK_CONSTR_ARG;
      fa[sp] =
          new CekFrame.ConstrArg(
              curEnv, constr.tag(), collected, new RemainingTerms(fields, i + 1));
      contNext[0] = fields.get(i);
      return sp + 1;
    }
    contNext[0] = pushConstrArg(fk, fa, curEnv, constr.tag(), fields, sp);
    bs[BS_OUT_REM] = stepsRem;
    return sp + 1;
  }

  /**
   * Resolve a non-variable immediate argument ({@code Constant}, {@code Lambda}, or {@code Delay})
   * to its value, or {@code null} when {@code arg} must be evaluated through the continuation.
   * Factored out of {@link #runUniformFast} so the hot loop stays under C2's DesiredMethodLimit and
   * C2 inlines this tiny helper at every call site.
   */
  private static CekValue resolveNonVarImmediate(UplcAst.Term arg, CekEnvironment env) {
    if (arg instanceof UplcAst.Term.Apply) {
      return null;
    }
    if (arg instanceof UplcAst.Term.Constant ac) {
      return CekValue.Con.ofUnprofiled(ac.value());
    }
    if (arg instanceof UplcAst.Term.Lambda) {
      return new CekValue.Delayed(arg, env, false);
    }
    if (arg instanceof UplcAst.Term.Delay ad) {
      return new CekValue.Delayed(ad.term(), env, true);
    }
    return null;
  }

  /**
   * Compact, C2-inlining-clean uniform-step CEK driver (~2,200 bytecodes, under C2's
   * DesiredMethodLimit). Uses catch-instead-of-finally so javac does not duplicate cleanup across
   * exits, single-register {@code stepsRem} accounting, separate Compute/Return loops, unified
   * builtin dispatch, and out-of-line cold helpers.
   */
  private static CekValue runUniformFast(
      UplcAst.Term curTerm,
      CekEnvironment curEnv,
      EvalScratch es,
      CostModel costModel,
      MachineParameters parameters,
      boolean haltForceCheck) {
    byte[] fk = es.fk;
    Object[] fa = es.fa;
    Object[] fb = es.fb;
    long[] bs = es.bs;
    SaturatedArgs satArgs = es.satArgs;
    Object[] contNext = es.contNext;
    int sp = 0;
    CekValue curVal = null;
    long stepsRem = initUniformBudget(costModel, bs);
    boolean fallbackIsReturn = false;
    boolean fallbackForceSlow = false;
    try {
      driver:
      for (; ; ) {
        // ── COMPUTE ──────────────────────────────────────────────────────
        if (curTerm instanceof UplcAst.Term.Apply app) {
          if (stepsRem < 1L) {
            break driver;
          }
          stepsRem--;
          UplcAst.Term fn = app.function();
          UplcAst.Term arg = app.argument();
          while (fn instanceof UplcAst.Term.Apply nextApp) {
            if (sp == fk.length) {
              es.grow();
              fk = es.fk;
              fa = es.fa;
              fb = es.fb;
            }
            fk[sp] = FK_APPLY_FUN;
            fa[sp] = curEnv;
            fb[sp] = arg;
            sp++;
            if (stepsRem < 1L) {
              curTerm = fn;
              break driver;
            }
            stepsRem--;
            fn = nextApp.function();
            arg = nextApp.argument();
          }
          if (fn instanceof UplcAst.Term.Lambda lam) {
            if (stepsRem < 2L) {
              if (sp == fk.length) {
                es.grow();
                fk = es.fk;
                fa = es.fa;
                fb = es.fb;
              }
              fk[sp] = FK_APPLY_FUN;
              fa[sp] = curEnv;
              fb[sp] = arg;
              sp++;
              curTerm = fn;
              break driver;
            }
            if (arg instanceof UplcAst.Term.Variable av) {
              stepsRem -= 2L;
              curEnv = new CekEnvironment(lookupVar(av, curEnv), curEnv);
              curTerm = lam.body();
              continue driver;
            }
            CekValue imm = resolveNonVarImmediate(arg, curEnv);
            if (imm != null) {
              stepsRem -= 2L;
              curEnv = new CekEnvironment(imm, curEnv);
              curTerm = lam.body();
              continue driver;
            }
            stepsRem--;
            if (sp == fk.length) {
              es.grow();
              fk = es.fk;
              fa = es.fa;
              fb = es.fb;
            }
            fk[sp] = FK_LET;
            fa[sp] = curEnv;
            fb[sp] = lam.body();
            sp++;
            curTerm = arg;
            continue driver;
          }
          CekValue headFun = null;
          if (fn instanceof UplcAst.Term.Variable fv && stepsRem >= 1L) {
            stepsRem--;
            headFun = lookupVar(fv, curEnv);
          } else if (fn instanceof UplcAst.Term.Builtin b && stepsRem >= 1L) {
            stepsRem--;
            headFun = initialBuiltin(b.index());
          } else if (fn instanceof UplcAst.Term.Force f) {
            UplcAst.Term fi = f.term();
            if (fi instanceof UplcAst.Term.Builtin b && stepsRem >= 2L) {
              stepsRem -= 2L;
              headFun = forcedBuiltin(b.index(), false);
            } else if (fi instanceof UplcAst.Term.Force f2
                && f2.term() instanceof UplcAst.Term.Builtin b2
                && stepsRem >= 3L) {
              stepsRem -= 3L;
              headFun = forcedBuiltin(b2.index(), true);
            }
          }
          if (headFun != null) {
            CekValue argVal;
            if (arg instanceof UplcAst.Term.Variable av && stepsRem >= 1L) {
              stepsRem--;
              argVal = lookupVar(av, curEnv);
            } else if (stepsRem >= 1L && (argVal = resolveNonVarImmediate(arg, curEnv)) != null) {
              stepsRem--;
            } else {
              if (sp == fk.length) {
                es.grow();
                fk = es.fk;
                fa = es.fa;
                fb = es.fb;
              }
              fk[sp] = FK_APPLY_ARG;
              fa[sp] = headFun;
              fb[sp] = null;
              sp++;
              curTerm = arg;
              continue driver;
            }
            if (headFun instanceof CekValue.Delayed d
                && !d.fromDelay()
                && d.body() instanceof UplcAst.Term.Lambda lb) {
              curEnv = new CekEnvironment(argVal, d.env());
              curTerm = lb.body();
              continue driver;
            }
            if (sp == fk.length) {
              es.grow();
              fk = es.fk;
              fa = es.fa;
              fb = es.fb;
            }
            fk[sp] = FK_APPLY_ARG;
            fa[sp] = headFun;
            fb[sp] = null;
            sp++;
            curVal = argVal;
          } else {
            if (sp == fk.length) {
              es.grow();
              fk = es.fk;
              fa = es.fa;
              fb = es.fb;
            }
            fk[sp] = FK_APPLY_FUN;
            fa[sp] = curEnv;
            fb[sp] = arg;
            sp++;
            curTerm = fn;
            continue driver;
          }
        } else if (curTerm instanceof UplcAst.Term.Variable v) {
          if (stepsRem < 1L) {
            break driver;
          }
          stepsRem--;
          curVal = lookupVar(v, curEnv);
        } else if (curTerm instanceof UplcAst.Term.Lambda lam) {
          if (stepsRem < 1L) {
            break driver;
          }
          stepsRem--;
          while (sp > 0 && fk[sp - 1] == FK_APPLY_FUN) {
            int top = sp - 1;
            CekEnvironment argEnv = (CekEnvironment) fa[top];
            UplcAst.Term argTerm = (UplcAst.Term) fb[top];
            CekValue argVal;
            if (argTerm instanceof UplcAst.Term.Variable av) {
              if (stepsRem < 1L) {
                curVal = new CekValue.Delayed(lam, curEnv, false);
                fallbackIsReturn = true;
                break driver;
              }
              stepsRem--;
              argVal = lookupVar(av, argEnv);
            } else if (stepsRem >= 1L
                && (argVal = resolveNonVarImmediate(argTerm, argEnv)) != null) {
              stepsRem--;
            } else if (stepsRem < 1L && resolveNonVarImmediate(argTerm, argEnv) != null) {
              curVal = new CekValue.Delayed(lam, curEnv, false);
              fallbackIsReturn = true;
              break driver;
            } else {
              fk[top] = FK_LET;
              fa[top] = curEnv;
              fb[top] = lam.body();
              curTerm = argTerm;
              curEnv = argEnv;
              continue driver;
            }
            fa[top] = null;
            fb[top] = null;
            sp = top;
            curEnv = new CekEnvironment(argVal, curEnv);
            curTerm = lam.body();
            if (curTerm instanceof UplcAst.Term.Lambda nextLam
                && sp > 0
                && fk[sp - 1] == FK_APPLY_FUN) {
              if (stepsRem < 1L) {
                break driver;
              }
              stepsRem--;
              lam = nextLam;
              continue;
            }
            continue driver;
          }
          if (sp > 0 && fk[sp - 1] == FK_APP_VALUE) {
            int top = sp - 1;
            CekValue a = (CekValue) fa[top];
            fa[top] = null;
            sp = top;
            curEnv = new CekEnvironment(a, curEnv);
            curTerm = lam.body();
            while (curTerm instanceof UplcAst.Term.Lambda nextLam
                && sp > 0
                && fk[sp - 1] == FK_APP_VALUE) {
              if (stepsRem < 1L) {
                break driver;
              }
              stepsRem--;
              int t = sp - 1;
              CekValue a2 = (CekValue) fa[t];
              fa[t] = null;
              sp = t;
              curEnv = new CekEnvironment(a2, curEnv);
              curTerm = nextLam.body();
            }
            continue driver;
          }
          curVal = new CekValue.Delayed(lam, curEnv, false);
        } else if (curTerm instanceof UplcAst.Term.Force f) {
          if (stepsRem < 1L) {
            break driver;
          }
          stepsRem--;
          UplcAst.Term inner = f.term();
          if (inner instanceof UplcAst.Term.Variable fv && stepsRem >= 1L) {
            stepsRem--;
            CekValue val = lookupVar(fv, curEnv);
            if (val instanceof CekValue.Delayed d && d.fromDelay()) {
              curTerm = d.body();
              curEnv = d.env();
              continue driver;
            }
            if (sp == fk.length) {
              es.grow();
              fk = es.fk;
              fa = es.fa;
              fb = es.fb;
            }
            fk[sp++] = FK_FORCE;
            curVal = val;
          } else if (inner instanceof UplcAst.Term.Delay d && stepsRem >= 1L) {
            stepsRem--;
            curTerm = d.term();
            continue driver;
          } else if (inner instanceof UplcAst.Term.Builtin b && stepsRem >= 1L) {
            stepsRem--;
            curVal = forcedBuiltin(b.index(), false);
          } else if (inner instanceof UplcAst.Term.Force f2
              && f2.term() instanceof UplcAst.Term.Builtin b2
              && stepsRem >= 2L) {
            stepsRem -= 2L;
            curVal = forcedBuiltin(b2.index(), true);
          } else {
            if (sp == fk.length) {
              es.grow();
              fk = es.fk;
              fa = es.fa;
              fb = es.fb;
            }
            fk[sp++] = FK_FORCE;
            curTerm = inner;
            continue driver;
          }
        } else if (curTerm instanceof UplcAst.Term.Constant c) {
          if (stepsRem < 1L) {
            break driver;
          }
          stepsRem--;
          curVal = CekValue.Con.ofUnprofiled(c.value());
        } else if (curTerm instanceof UplcAst.Term.Delay d) {
          if (stepsRem < 1L) {
            break driver;
          }
          stepsRem--;
          if (sp > 0 && fk[sp - 1] == FK_FORCE) {
            sp--;
            curTerm = d.term();
            continue driver;
          }
          curVal = new CekValue.Delayed(d.term(), curEnv, true);
        } else if (curTerm instanceof UplcAst.Term.Builtin b) {
          if (stepsRem < 1L) {
            break driver;
          }
          stepsRem--;
          curVal = initialBuiltin(b.index());
        } else if (curTerm instanceof UplcAst.Term.Case c) {
          if (stepsRem < 1L) {
            break driver;
          }
          stepsRem--;
          if (sp == fk.length) {
            es.grow();
            fk = es.fk;
            fa = es.fa;
            fb = es.fb;
          }
          fk[sp] = FK_CASE;
          fa[sp] = curEnv;
          fb[sp] = c.branches();
          sp++;
          UplcAst.Term scrut = c.scrutinee();
          if (scrut instanceof UplcAst.Term.Variable sv && stepsRem >= 1L) {
            stepsRem--;
            curVal = lookupVar(sv, curEnv);
          } else {
            curTerm = scrut;
            continue driver;
          }
        } else if (curTerm instanceof UplcAst.Term.Constr constr) {
          if (stepsRem < 1L) {
            break driver;
          }
          stepsRem--;
          if (sp == fk.length) {
            es.grow();
            fk = es.fk;
            fa = es.fa;
            fb = es.fb;
          }
          int resSp = computeConstrUniform(constr, curEnv, fk, fa, sp, contNext, bs, stepsRem);
          stepsRem = bs[BS_OUT_REM];
          if (resSp < 0) {
            sp = -resSp - 1;
            curTerm = (UplcAst.Term) contNext[0];
            break driver;
          }
          sp = resSp;
          if (contNext[0] instanceof UplcAst.Term nextField) {
            curTerm = nextField;
            continue driver;
          }
          curVal = (CekValue) contNext[0];
        } else {
          flushUniformSteps(costModel, bs, stepsRem);
          bs[BS_MODEL_LIVE] = 1L;
          errorTermStep(costModel, true, false, bs[BS_BASE_CPU], bs[BS_BASE_MEM]);
        }

        // ── RETURN ───────────────────────────────────────────────────────
        for (; ; ) {
          if (sp == 0) {
            flushUniformSteps(costModel, bs, stepsRem);
            if (haltForceCheck) {
              CekErrors.checkHalt(curVal);
            }
            return curVal;
          }
          int top = sp - 1;
          byte kind = fk[top];
          CekValue applyFun;
          CekValue applyArg;
          byte applyKind;
          if (kind == FK_APPLY_FUN) {
            CekEnvironment env = (CekEnvironment) fa[top];
            UplcAst.Term arg = (UplcAst.Term) fb[top];
            if (arg instanceof UplcAst.Term.Variable av && stepsRem >= 1L) {
              stepsRem--;
              applyArg = lookupVar(av, env);
            } else if (stepsRem >= 1L && (applyArg = resolveNonVarImmediate(arg, env)) != null) {
              stepsRem--;
            } else {
              fk[top] = FK_APPLY_ARG;
              fa[top] = curVal;
              fb[top] = null;
              curTerm = arg;
              curEnv = env;
              continue driver;
            }
            fa[top] = null;
            fb[top] = null;
            sp = top;
            applyFun = curVal;
            applyKind = FK_APPLY_ARG;
          } else if (kind == FK_APPLY_ARG) {
            applyFun = (CekValue) fa[top];
            fa[top] = null;
            sp = top;
            applyArg = curVal;
            applyKind = FK_APPLY_ARG;
          } else if (kind == FK_LET) {
            CekEnvironment env = (CekEnvironment) fa[top];
            UplcAst.Term lamBody = (UplcAst.Term) fb[top];
            fa[top] = null;
            fb[top] = null;
            sp = top;
            curEnv = new CekEnvironment(curVal, env);
            curTerm = lamBody;
            continue driver;
          } else if (kind == FK_FORCE) {
            sp = top;
            if (curVal instanceof CekValue.Delayed delayed) {
              curTerm = forceDelayedBody(delayed);
              curEnv = delayed.env();
              continue driver;
            }
            if (curVal instanceof CekValue.BuiltinApp app) {
              curVal = forceBuiltinApp(app);
              continue;
            }
            throw forceError(curVal);
          } else if (kind == FK_BUILTIN2_ARG) {
            CekValue.BuiltinApp app = (CekValue.BuiltinApp) fa[top];
            CekValue arg0 = (CekValue) fb[top];
            fa[top] = null;
            fb[top] = null;
            sp = top;
            flushUniformSteps(costModel, bs, stepsRem);
            bs[BS_MODEL_LIVE] = 1L;
            curVal =
                evalSaturated(
                    app.builtin(),
                    null,
                    arg0,
                    curVal,
                    costModel,
                    satArgs,
                    true,
                    bs[BS_BASE_CPU],
                    bs[BS_BASE_MEM]);
            stepsRem = reloadUniformBudget(costModel, bs);
            if (stepsRem < 0L) {
              fallbackIsReturn = true;
              fallbackForceSlow = true;
              break driver;
            }
            continue;
          } else if (kind == FK_APP_VALUE) {
            applyArg = (CekValue) fa[top];
            fa[top] = null;
            sp = top;
            applyFun = curVal;
            applyKind = FK_APP_VALUE;
          } else if (kind == FK_CASE) {
            CekEnvironment env = (CekEnvironment) fa[top];
            @SuppressWarnings("unchecked")
            List<UplcAst.Term.Branch> branches = (List<UplcAst.Term.Branch>) fb[top];
            fa[top] = null;
            fb[top] = null;
            sp = top;
            curTerm = resolveCaseTarget(curVal, branches, costModel, parameters, contNext);
            @SuppressWarnings("unchecked")
            List<CekValue> fields = (List<CekValue>) contNext[0];
            int nFields = fields.size();
            CekEnvironment branchEnv = env;
            int fieldIdx = 0;
            while (fieldIdx < nFields
                && curTerm instanceof UplcAst.Term.Lambda lam
                && stepsRem >= 1L) {
              stepsRem--;
              branchEnv = new CekEnvironment(fields.get(fieldIdx++), branchEnv);
              curTerm = lam.body();
            }
            curEnv = branchEnv;
            if (fieldIdx < nFields) {
              int need = sp + (nFields - fieldIdx);
              if (need > fk.length) {
                es.ensureCapacity(need);
                fk = es.fk;
                fa = es.fa;
                fb = es.fb;
              }
              for (int i = nFields - 1; i >= fieldIdx; i--) {
                fk[sp] = FK_APP_VALUE;
                fa[sp] = fields.get(i);
                sp++;
              }
            }
            continue driver;
          } else if (kind == FK_CONSTR_ARG) {
            CekFrame.ConstrArg ca = (CekFrame.ConstrArg) fa[top];
            CekValue finished = constrArgStep(ca, curVal, contNext);
            if (finished != null) {
              fa[top] = null;
              sp = top;
              curVal = finished;
            } else {
              curTerm = (UplcAst.Term) contNext[0];
              curEnv = (CekEnvironment) contNext[1];
              continue driver;
            }
            continue;
          } else {
            throw new IllegalStateException("Unexpected frame kind: " + kind);
          }

          // Shared apply path for FK_APPLY_FUN (leaf), FK_APPLY_ARG, and FK_APP_VALUE
          if (applyFun instanceof CekValue.Delayed d
              && !d.fromDelay()
              && d.body() instanceof UplcAst.Term.Lambda lb) {
            curEnv = new CekEnvironment(applyArg, d.env());
            curTerm = lb.body();
            continue driver;
          }
          if (applyFun instanceof CekValue.BuiltinApp app) {
            sp =
                evalBuiltinApplyUniform(
                    app, applyArg, applyKind, top, fk, fa, fb, costModel, satArgs, contNext, bs,
                    stepsRem);
            stepsRem = reloadUniformBudget(costModel, bs);
            if (stepsRem < 0L) {
              if (contNext[0] instanceof UplcAst.Term nt) {
                curTerm = nt;
                curEnv = (CekEnvironment) contNext[1];
              } else {
                curVal = (CekValue) contNext[0];
                fallbackIsReturn = true;
                fallbackForceSlow = true;
              }
              break driver;
            }
            if (contNext[0] instanceof UplcAst.Term nextTerm) {
              curTerm = nextTerm;
              curEnv = (CekEnvironment) contNext[1];
              continue driver;
            }
            curVal = (CekValue) contNext[0];
            continue;
          }
          throw (applyFun instanceof CekValue.Delayed d2)
              ? applyDelayedError(d2)
              : applyError(applyFun);
        }
      }
      if (fallbackIsReturn) {
        return fallbackReturnUniform(
            curEnv,
            curVal,
            fk,
            fa,
            fb,
            sp,
            costModel,
            parameters,
            haltForceCheck,
            bs,
            stepsRem,
            fallbackForceSlow);
      }
      return fallbackComputeUniform(
          curTerm, curEnv, fk, fa, fb, sp, costModel, parameters, haltForceCheck, bs, stepsRem);
    } catch (Throwable t) {
      if (bs[BS_MODEL_LIVE] == 0L) {
        flushUniformSteps(costModel, bs, stepsRem);
      }
      throw t;
    }
  }

  private static final ThreadLocal<EvalScratch> EVAL_SCRATCH =
      ThreadLocal.withInitial(EvalScratch::new);

  private static CekValue runFast(
      UplcAst.Term initialTerm,
      CekEnvironment initialEnv,
      CostModel costModel,
      MachineParameters parameters) {
    EvalScratch es = EVAL_SCRATCH.get();
    if (!es.inUse) {
      es.inUse = true;
      if (PROFILE) {
        UplcProfile.Collector prof = UplcProfile.current();
        if (prof != null) {
          prof.scratchReused++;
        }
      }
      if (isUniformFastEligible(costModel)) {
        try {
          return runUniformFast(initialTerm, initialEnv, es, costModel, parameters, true);
        } finally {
          es.inUse = false;
        }
      }
      CURRENT_SCRATCH.set(es);
      try {
        return runCore(
            true,
            initialTerm,
            initialEnv,
            null,
            es.fk,
            es.fa,
            es.fb,
            0,
            costModel,
            parameters,
            true,
            !isFastEligible(costModel));
      } finally {
        if (CURRENT_SCRATCH.get() == es) {
          CURRENT_SCRATCH.remove();
        }
        es.inUse = false;
      }
    }
    if (PROFILE) {
      UplcProfile.Collector prof = UplcProfile.current();
      if (prof != null) {
        prof.scratchReentrant++;
      }
    }
    return runCore(
        true,
        initialTerm,
        initialEnv,
        null,
        new byte[256],
        new Object[256],
        new Object[256],
        0,
        costModel,
        parameters,
        true,
        !isFastEligible(costModel));
  }

  /**
   * Evaluate the closed validator {@code V} of an applied script in the empty environment,
   * recording its charges into {@code cost}'s prefix log: the Level 2a prefix trace. Starts exactly
   * where the baseline starts on {@code Apply^k(V, args)} (same term, same environment, same model
   * and parameters) but returns as soon as the continuation empties — the argument frames are never
   * pushed — and skips the top-level halt arity check, which belongs to the full application the
   * caller resumes (see {@link #evaluateApplied}). A mis-forced builtin in {@code V} therefore
   * builds a template rather than failing the build: the exact apply-time error surfaces on resume.
   */
  public static CekValue evaluatePrefix(
      UplcAst.Term validator, CostModel cost, MachineParameters parameters) {
    EvalScratch es = EVAL_SCRATCH.get();
    if (!es.inUse) {
      es.inUse = true;
      if (PROFILE) {
        UplcProfile.Collector prof = UplcProfile.current();
        if (prof != null) {
          prof.scratchReused++;
        }
      }
      CURRENT_SCRATCH.set(es);
      try {
        return runCore(
            true,
            validator,
            CekEnvironment.EMPTY,
            null,
            es.fk,
            es.fa,
            es.fb,
            0,
            cost,
            parameters,
            false,
            !isFastEligible(cost));
      } finally {
        if (CURRENT_SCRATCH.get() == es) {
          CURRENT_SCRATCH.remove();
        }
        es.inUse = false;
      }
    }
    return runCore(
        true,
        validator,
        CekEnvironment.EMPTY,
        null,
        new byte[256],
        new Object[256],
        new Object[256],
        0,
        cost,
        parameters,
        false,
        !isFastEligible(cost));
  }

  /**
   * Resume an evaluation from a pre-evaluated function value: the Level 2a prefix resume. The
   * machine starts <em>returning</em> {@code fun} with {@code k} pre-pushed argument frames (no
   * startup charge — the caller charged the prefix — and the normal halt check at the end).
   * Argument terms are the applied script's own (constants in phase-2), evaluated in a null
   * environment exactly as the baseline evaluates them after tracing {@code V}: constants ignore
   * the environment, and any other term behaves as it would under a null frame environment.
   */
  public static CekValue evaluateApplied(
      CekValue fun, UplcAst.Term[] args, CostModel cost, MachineParameters parameters) {
    int k = args.length;
    int cap = Math.max(64, k);
    byte[] fk = new byte[cap];
    Object[] fa = new Object[cap];
    Object[] fb = new Object[cap];
    for (int i = 0; i < k; i++) {
      fk[i] = FK_APPLY_FUN;
      fa[i] = null;
      fb[i] = args[k - 1 - i];
    }
    EvalScratch es = EVAL_SCRATCH.get();
    if (!es.inUse) {
      es.inUse = true;
      try {
        return runCore(
            false, null, null, fun, fk, fa, fb, k, cost, parameters, true, !isFastEligible(cost));
      } finally {
        es.inUse = false;
      }
    }
    return runCore(
        false, null, null, fun, fk, fa, fb, k, cost, parameters, true, !isFastEligible(cost));
  }

  /**
   * Profiled twin of {@link #runCore}: the same step-for-step loop with every UplcProfile hook and
   * profiling-sensitive call routing intact. Entered only through the {@code PROFILE} dispatch at
   * the top of {@link #runCore} (both with and without an installed collector); never on the hot
   * path.
   */
  private static CekValue runCoreProfiled(
      boolean computing,
      UplcAst.Term curTerm,
      CekEnvironment curEnv,
      CekValue curVal,
      byte[] fk,
      Object[] fa,
      Object[] fb,
      int sp,
      CostModel costModel,
      MachineParameters parameters,
      boolean haltForceCheck,
      boolean fSlow) {
    // One reusable scratch view for every saturated builtin call in this evaluation (see
    // evalSaturated): a single small allocation per evaluation instead of two per call.
    SaturatedArgs scratch = new SaturatedArgs();
    if (PROFILE) {
      UplcProfile.saturatedArgsConstructed();
    }
    // Scratch pair for the out-of-line continuation steps below (constrArgStep, applyDelayed,
    // applyDelayedBody): the next term and environment when they continue evaluating.
    Object[] contNext = new Object[2];

    // Fused step-charge state (see CostModel's fused API): the running CPU/memory totals live in
    // locals — register-allocated, no per-step field traffic — and are flushed back to the model
    // by the finally below on every exit path (success, BudgetExhausted, CekException alike). The
    // per-step arithmetic replicates CostModel.charge exactly, so budgets are bit-identical.
    boolean track = costModel != null;
    long[] fStepCpu = track ? costModel.fusedStepCpu() : ZERO_STEPS;
    long[] fStepMem = track ? costModel.fusedStepMem() : ZERO_STEPS;
    // Per-kind step costs in scalar locals (register-allocated): every deployed model charges
    // every step kind uniformly, but the values are read from the model once here rather than
    // assuming that, so a non-uniform model stays exact.
    long scVar = fStepCpu[CostModel.STEP_VAR];
    long smVar = fStepMem[CostModel.STEP_VAR];
    long scLam = fStepCpu[CostModel.STEP_LAMBDA];
    long smLam = fStepMem[CostModel.STEP_LAMBDA];
    long scApply = fStepCpu[CostModel.STEP_APPLY];
    long smApply = fStepMem[CostModel.STEP_APPLY];
    long scForce = fStepCpu[CostModel.STEP_FORCE];
    long smForce = fStepMem[CostModel.STEP_FORCE];
    long fCpu = track ? costModel.fusedCpu() : 0L;
    long fMem = track ? costModel.fusedMem() : 0L;
    ExBudget fCeil = track ? costModel.fusedCeiling() : null;
    boolean fRestr = fCeil != null;
    long fLimC = fRestr ? Math.min(fCeil.cpu(), MAX_FAST_BUDGET) : MAX_FAST_BUDGET;
    long fLimM = fRestr ? Math.min(fCeil.memory(), MAX_FAST_BUDGET) : MAX_FAST_BUDGET;
    boolean fModelLive = false;
    try {
      while (true) {
        if (PROFILE) {
          UplcProfile.stackDepth(sp);
        }
        if (computing) {
          switch (curTerm) {
            case UplcAst.Term.Variable v -> {
              if (PROFILE) {
                UplcProfile.termDispatch(UplcProfile.TERM_VAR);
              }
              fCpu += scVar;
              fMem += smVar;
              if (fSlow || fCpu > fLimC || fMem > fLimM) {
                fSlow = slowTermStep(costModel, track, fSlow, CostModel.STEP_VAR, fCpu, fMem);
              }
              curVal = lookupVarProfiled(v, curEnv);
              computing = false;
            }

            case UplcAst.Term.Apply app -> {
              if (PROFILE) {
                UplcProfile.termDispatch(UplcProfile.TERM_APPLY);
              }
              fCpu += scApply;
              fMem += smApply;
              if (fSlow || fCpu > fLimC || fMem > fLimM) {
                fSlow = slowTermStep(costModel, track, fSlow, CostModel.STEP_APPLY, fCpu, fMem);
              }
              UplcAst.Term fn = app.function();
              UplcAst.Term arg = app.argument();
              // Slice 5.2: unroll the left spine Apply(Apply(...)) in place. Each outer
              // argument is pushed as FK_APPLY_FUN with its own STEP_APPLY charge, so the
              // loop body below sees the innermost Apply(f, a1) directly.
              while (!fSlow && fn instanceof UplcAst.Term.Apply nextApp) {
                if (PROFILE) {
                  UplcProfile.Collector prof = UplcProfile.current();
                  if (prof != null) {
                    prof.applySpineUnrolled++;
                  }
                }
                if (sp == fk.length) {
                  fk = growKProfiled(fk);
                  fa = growOProfiled(fa);
                  fb = growOProfiled(fb);
                }
                fk[sp] = FK_APPLY_FUN;
                fa[sp] = curEnv;
                fb[sp] = arg;
                sp++;
                if (PROFILE) {
                  UplcProfile.stackDepth(sp);
                }
                fCpu += scApply;
                fMem += smApply;
                if (fCpu > fLimC || fMem > fLimM) {
                  fSlow = handleStepLimit(costModel, fCpu, fMem);
                }
                fn = nextApp.function();
                arg = nextApp.argument();
              }
              int hk;
              byte pushK;
              Object pushA;
              Object pushB;
              if (!fSlow && (hk = applyHeadKind(fn)) >= 0) {
                if (PROFILE) {
                  UplcProfile.Collector prof = UplcProfile.current();
                  if (prof != null) {
                    switch (hk) {
                      case 0 -> prof.applyHeadVar++;
                      case 1 -> prof.applyHeadBuiltin++;
                      case 2 -> prof.applyHeadForceBuiltin++;
                      default -> prof.applyHeadDoubleForceBuiltin++;
                    }
                  }
                }
                long c0 = fCpu;
                long m0 = fMem;
                fCpu += headCost(hk, scVar, fStepCpu[CostModel.STEP_BUILTIN], scForce);
                fMem += headCost(hk, smVar, fStepMem[CostModel.STEP_BUILTIN], smForce);
                if (fCpu > fLimC || fMem > fLimM) {
                  fModelLive = true;
                  fSlow = handleHeadLimit(costModel, c0, m0, fCpu, fMem, hk);
                  fModelLive = false;
                }
                CekValue fun =
                    hk == 0
                        ? lookupVarProfiled((UplcAst.Term.Variable) fn, curEnv)
                        : resolveBuiltinHead(fn, hk);
                int lk = !fSlow ? leafStepKind(arg) : -1;
                if (lk >= 0) {
                  fCpu += fStepCpu[lk];
                  fMem += fStepMem[lk];
                  if (fCpu > fLimC || fMem > fLimM) {
                    fModelLive = lk >= 10;
                    fSlow = handleLeafLimit(costModel, fCpu, fMem, lk, fStepCpu, fStepMem);
                    fModelLive = false;
                  }
                  CekValue argVal = resolveLeafProfiled(arg, curEnv);
                  UplcAst.Term applied = applyDelayedProfiled(fun, argVal, contNext);
                  if (applied != null) {
                    curEnv = (CekEnvironment) contNext[0];
                    curTerm = applied;
                    break;
                  }
                  if (fun instanceof CekValue.BuiltinApp app1 && saturatesOn(app1)) {
                    fModelLive = true;
                    curVal =
                        evalSaturatedDispatched(
                            app1.builtin(),
                            (BuiltinArgs) app1.args(),
                            null,
                            argVal,
                            costModel,
                            scratch,
                            fSlow,
                            fCpu,
                            fMem);
                    if (!fSlow) {
                      fCpu = costModel.fusedCpu();
                      fMem = costModel.fusedMem();
                      fModelLive = false;
                      fSlow = exceedsFastLimit(fCpu, fMem, fLimC, fLimM);
                    }
                    computing = false;
                    break;
                  }
                  // Slice 5.2: argVal is resolved before the 2nd argument is inspected
                  // or charged. blk2 >= 0 fuses a leaf 2nd argument in place; -1 rewires
                  // the pending frame to FK_BUILTIN2_ARG; -2 falls through below.
                  if (!fSlow && fun instanceof CekValue.BuiltinApp bApp) {
                    int blk2 = fusedApplyBuiltin2Profiled(TRACE, bApp, sp, fk, fb);
                    if (PROFILE) {
                      UplcProfile.Collector prof = UplcProfile.current();
                      if (prof != null) {
                        if (blk2 >= 0) {
                          prof.builtin2DirectLeaf++;
                        } else if (blk2 == -1) {
                          prof.builtin2NonleafFrame++;
                        }
                      }
                    }
                    if (blk2 >= 0) {
                      fCpu += fStepCpu[blk2];
                      fMem += fStepMem[blk2];
                      if (fCpu > fLimC || fMem > fLimM) {
                        fModelLive = blk2 >= 10;
                        fSlow = handleLeafLimit(costModel, fCpu, fMem, blk2, fStepCpu, fStepMem);
                        fModelLive = false;
                      }
                      CekValue arg2 =
                          resolveLeafProfiled(
                              (UplcAst.Term) fb[sp - 1], (CekEnvironment) fa[sp - 1]);
                      fa[sp - 1] = null;
                      fb[sp - 1] = null;
                      sp--;
                      fModelLive = true;
                      curVal =
                          evalSaturatedDispatched(
                              bApp.builtin(),
                              null,
                              argVal,
                              arg2,
                              costModel,
                              scratch,
                              fSlow,
                              fCpu,
                              fMem);
                      if (!fSlow) {
                        fCpu = costModel.fusedCpu();
                        fMem = costModel.fusedMem();
                        fModelLive = false;
                        fSlow = exceedsFastLimit(fCpu, fMem, fLimC, fLimM);
                      }
                      computing = false;
                      break;
                    } else if (blk2 == -1) {
                      int top = sp - 1;
                      CekEnvironment env2 = (CekEnvironment) fa[top];
                      UplcAst.Term term2 = (UplcAst.Term) fb[top];
                      fk[top] = FK_BUILTIN2_ARG;
                      fa[top] = bApp;
                      fb[top] = argVal;
                      curTerm = term2;
                      curEnv = env2;
                      break;
                    }
                  }
                  curVal = argVal;
                  computing = false;
                } else {
                  curTerm = arg;
                }
                pushK = FK_APPLY_ARG;
                pushA = fun;
                pushB = null;
              } else {
                pushK = FK_APPLY_FUN;
                pushA = curEnv;
                pushB = arg;
                curTerm = fn;
              }
              if (sp == fk.length) {
                fk = growKProfiled(fk);
                fa = growOProfiled(fa);
                fb = growOProfiled(fb);
              }
              fk[sp] = pushK;
              fa[sp] = pushA;
              fb[sp] = pushB;
              sp++;
              if (PROFILE) {
                UplcProfile.stackDepth(sp);
              }
            }

            case UplcAst.Term.Force f -> {
              if (PROFILE) {
                UplcProfile.termDispatch(UplcProfile.TERM_FORCE);
              }
              fCpu += scForce;
              fMem += smForce;
              if (fSlow || fCpu > fLimC || fMem > fLimM) {
                fSlow = slowTermStep(costModel, track, fSlow, CostModel.STEP_FORCE, fCpu, fMem);
              }
              if (sp == fk.length) {
                fk = growKProfiled(fk);
                fa = growOProfiled(fa);
                fb = growOProfiled(fb);
              }
              fk[sp] = FK_FORCE;
              sp++;
              if (!fSlow && f.term() instanceof UplcAst.Term.Variable vTerm) {
                fCpu += scVar;
                fMem += smVar;
                if (fCpu > fLimC || fMem > fLimM) {
                  fSlow = handleStepLimit(costModel, fCpu, fMem);
                }
                CekValue val = lookupVarProfiled(vTerm, curEnv);
                if (val instanceof CekValue.Delayed d && d.fromDelay()) {
                  if (PROFILE) {
                    UplcProfile.Collector prof = UplcProfile.current();
                    if (prof != null) {
                      prof.forceVariableDelay++;
                    }
                  }
                  sp--;
                  curTerm = d.body();
                  curEnv = d.env();
                } else {
                  curVal = val;
                  computing = false;
                }
              } else if (!fSlow && isImmediateForce(f.term())) {
                sp--;
                if (track) {
                  costModel.fusedFlush(fCpu, fMem);
                }
                fModelLive = true;
                fSlow =
                    evalForceImmediateProfiled(
                        f.term(), costModel, contNext, fStepCpu, fStepMem, fLimC, fLimM, track);
                if (!fSlow) {
                  fCpu = costModel.fusedCpu();
                  fMem = costModel.fusedMem();
                  fSlow = exceedsFastLimit(fCpu, fMem, fLimC, fLimM);
                }
                fModelLive = false;
                if (contNext[0] instanceof UplcAst.Term nextTerm) {
                  curTerm = nextTerm;
                } else {
                  curVal = (CekValue) contNext[0];
                  computing = false;
                }
              } else {
                curTerm = f.term();
              }
            }

            case UplcAst.Term.Lambda lam -> {
              if (PROFILE) {
                UplcProfile.termDispatch(UplcProfile.TERM_LAMBDA);
              }
              fCpu += scLam;
              fMem += smLam;
              if (fSlow || fCpu > fLimC || fMem > fLimM) {
                fSlow = slowTermStep(costModel, track, fSlow, CostModel.STEP_LAMBDA, fCpu, fMem);
              }
              while (!fSlow && sp > 0 && fk[sp - 1] == FK_APPLY_FUN) {
                int top = sp - 1;
                CekEnvironment argEnv = (CekEnvironment) fa[top];
                UplcAst.Term argTerm = (UplcAst.Term) fb[top];
                int lk = leafStepKind(argTerm);
                if (lk >= 0) {
                  if (PROFILE) {
                    UplcProfile.Collector prof = UplcProfile.current();
                    if (prof != null) {
                      prof.lambdaApplyFunLeaf++;
                    }
                  }
                  fCpu += fStepCpu[lk];
                  fMem += fStepMem[lk];
                  if (fCpu > fLimC || fMem > fLimM) {
                    fModelLive = lk >= 10;
                    fSlow = handleLeafLimit(costModel, fCpu, fMem, lk, fStepCpu, fStepMem);
                    fModelLive = false;
                  }
                  CekValue argVal = resolveLeafProfiled(argTerm, argEnv);
                  fa[top] = null;
                  fb[top] = null;
                  sp = top;
                  curEnv = CekEnvironment.newEnvProfiled(argVal, curEnv);
                  curTerm = lam.body();
                  if (!fSlow
                      && curTerm instanceof UplcAst.Term.Lambda nextLam
                      && sp > 0
                      && fk[sp - 1] == FK_APPLY_FUN) {
                    fCpu += scLam;
                    fMem += smLam;
                    if (fCpu > fLimC || fMem > fLimM) {
                      fSlow = handleStepLimit(costModel, fCpu, fMem);
                    }
                    lam = nextLam;
                    continue;
                  }
                } else {
                  if (PROFILE) {
                    UplcProfile.Collector prof = UplcProfile.current();
                    if (prof != null) {
                      prof.lambdaApplyFunNonleaf++;
                    }
                  }
                  fk[top] = FK_LET;
                  fa[top] = curEnv;
                  fb[top] = lam.body();
                  curTerm = argTerm;
                  curEnv = argEnv;
                }
                break;
              }
              if (curTerm != lam) {
                break;
              }
              if (!fSlow && sp > 0 && fk[sp - 1] == FK_APP_VALUE) {
                int top = sp - 1;
                CekValue argVal = (CekValue) fa[top];
                fa[top] = null;
                sp = top;
                if (PROFILE) {
                  UplcProfile.Collector prof = UplcProfile.current();
                  if (prof != null) {
                    prof.lambdaAppValue++;
                  }
                }
                curEnv = CekEnvironment.newEnvProfiled(argVal, curEnv);
                curTerm = lam.body();
                while (!fSlow
                    && curTerm instanceof UplcAst.Term.Lambda nextLam
                    && sp > 0
                    && fk[sp - 1] == FK_APP_VALUE) {
                  if (PROFILE) {
                    UplcProfile.Collector prof = UplcProfile.current();
                    if (prof != null) {
                      prof.lambdaAppValue++;
                    }
                  }
                  fCpu += scLam;
                  fMem += smLam;
                  if (fCpu > fLimC || fMem > fLimM) {
                    fSlow = handleStepLimit(costModel, fCpu, fMem);
                  }
                  int t = sp - 1;
                  CekValue a = (CekValue) fa[t];
                  fa[t] = null;
                  sp = t;
                  curEnv = CekEnvironment.newEnvProfiled(a, curEnv);
                  curTerm = nextLam.body();
                }
                break;
              }
              curVal = new CekValue.Delayed(curTerm, curEnv, false);
              computing = false;
            }

            case UplcAst.Term.Constant c -> {
              if (PROFILE) {
                UplcProfile.termDispatch(UplcProfile.TERM_CONSTANT);
              }
              fCpu += fStepCpu[CostModel.STEP_CONSTANT];
              fMem += fStepMem[CostModel.STEP_CONSTANT];
              if (fSlow || fCpu > fLimC || fMem > fLimM) {
                fSlow = slowTermStep(costModel, track, fSlow, CostModel.STEP_CONSTANT, fCpu, fMem);
              }
              curVal = CekValue.Con.of(c.value());
              computing = false;
            }

            case UplcAst.Term.Builtin b -> {
              if (PROFILE) {
                UplcProfile.termDispatch(UplcProfile.TERM_BUILTIN);
              }
              fCpu += fStepCpu[CostModel.STEP_BUILTIN];
              fMem += fStepMem[CostModel.STEP_BUILTIN];
              if (fSlow || fCpu > fLimC || fMem > fLimM) {
                fSlow = slowTermStep(costModel, track, fSlow, CostModel.STEP_BUILTIN, fCpu, fMem);
              }
              curVal = initialBuiltin(b.index());
              computing = false;
            }

            case UplcAst.Term.Delay d -> {
              if (PROFILE) {
                UplcProfile.termDispatch(UplcProfile.TERM_DELAY);
              }
              fCpu += fStepCpu[CostModel.STEP_DELAY];
              fMem += fStepMem[CostModel.STEP_DELAY];
              if (fSlow || fCpu > fLimC || fMem > fLimM) {
                fSlow = slowTermStep(costModel, track, fSlow, CostModel.STEP_DELAY, fCpu, fMem);
              }
              if (!fSlow && sp > 0 && fk[sp - 1] == FK_FORCE) {
                sp--;
                curTerm = d.term();
                break;
              }
              curVal = new CekValue.Delayed(d.term(), curEnv, true);
              computing = false;
            }

            case UplcAst.Term.Constr constr -> {
              if (PROFILE) {
                UplcProfile.termDispatch(UplcProfile.TERM_CONSTR);
              }
              fCpu += fStepCpu[CostModel.STEP_CONSTR];
              fMem += fStepMem[CostModel.STEP_CONSTR];
              if (fSlow || fCpu > fLimC || fMem > fLimM) {
                fSlow = slowTermStep(costModel, track, fSlow, CostModel.STEP_CONSTR, fCpu, fMem);
              }
              List<UplcAst.Term> fields = constr.fields();
              if (fields.isEmpty()) {
                curVal = new CekValue.ConstrApp(constr.tag(), List.of());
                computing = false;
              } else if (!fSlow && leafStepKind(fields.getFirst()) >= 0) {
                int n = fields.size();
                ArrayList<CekValue> collected = new ArrayList<>(n);
                int i = 0;
                int lk;
                while (!fSlow && i < n && (lk = leafStepKind(fields.get(i))) >= 0) {
                  fCpu += fStepCpu[lk];
                  fMem += fStepMem[lk];
                  if (fCpu > fLimC || fMem > fLimM) {
                    fModelLive = lk >= 10;
                    fSlow = handleLeafLimit(costModel, fCpu, fMem, lk, fStepCpu, fStepMem);
                    fModelLive = false;
                  }
                  CekValue v = resolveLeafProfiled(fields.get(i), curEnv);
                  collected.add(v);
                  i++;
                }
                if (i == n) {
                  curVal = new CekValue.ConstrApp(constr.tag(), collected);
                  computing = false;
                  break;
                }
                if (sp == fk.length) {
                  fk = growKProfiled(fk);
                  fa = growOProfiled(fa);
                  fb = growOProfiled(fb);
                }
                fk[sp] = FK_CONSTR_ARG;
                fa[sp] =
                    new CekFrame.ConstrArg(
                        curEnv, constr.tag(), collected, new RemainingTerms(fields, i + 1));
                curTerm = fields.get(i);
                sp++;
                if (PROFILE) {
                  UplcProfile.stackDepth(sp);
                }
              } else {
                if (sp == fk.length) {
                  fk = growKProfiled(fk);
                  fa = growOProfiled(fa);
                  fb = growOProfiled(fb);
                }
                curTerm = pushConstrArg(fk, fa, curEnv, constr.tag(), fields, sp);
                sp++;
                if (PROFILE) {
                  UplcProfile.stackDepth(sp);
                }
              }
            }

            case UplcAst.Term.Case c -> {
              if (PROFILE) {
                UplcProfile.termDispatch(UplcProfile.TERM_CASE);
              }
              fCpu += fStepCpu[CostModel.STEP_CASE];
              fMem += fStepMem[CostModel.STEP_CASE];
              if (fSlow || fCpu > fLimC || fMem > fLimM) {
                fSlow = slowTermStep(costModel, track, fSlow, CostModel.STEP_CASE, fCpu, fMem);
              }
              int lk = !fSlow ? leafStepKind(c.scrutinee()) : -1;
              if (lk >= 0) {
                fCpu += fStepCpu[lk];
                fMem += fStepMem[lk];
                if (fCpu > fLimC || fMem > fLimM) {
                  fModelLive = lk >= 10;
                  fSlow = handleLeafLimit(costModel, fCpu, fMem, lk, fStepCpu, fStepMem);
                  fModelLive = false;
                }
                CekValue scrutVal = resolveLeafProfiled(c.scrutinee(), curEnv);
                curTerm =
                    resolveCaseTarget(scrutVal, c.branches(), costModel, parameters, contNext);
                @SuppressWarnings("unchecked")
                List<CekValue> fields = (List<CekValue>) contNext[0];
                int nFields = fields.size();
                int fieldIdx = 0;
                while (!fSlow && fieldIdx < nFields && curTerm instanceof UplcAst.Term.Lambda lam) {
                  fCpu += scLam;
                  fMem += smLam;
                  if (fCpu > fLimC || fMem > fLimM) {
                    fSlow = handleStepLimit(costModel, fCpu, fMem);
                  }
                  curEnv = CekEnvironment.newEnvProfiled(fields.get(fieldIdx++), curEnv);
                  curTerm = lam.body();
                }
                if (fieldIdx < nFields) {
                  if (sp + (nFields - fieldIdx) > fk.length) {
                    fk = growKProfiled(fk, sp + (nFields - fieldIdx));
                    fa = growOProfiled(fa, sp + (nFields - fieldIdx));
                    fb = growOProfiled(fb, sp + (nFields - fieldIdx));
                  }
                  for (int i = nFields - 1; i >= fieldIdx; i--) {
                    fk[sp] = FK_APP_VALUE;
                    fa[sp] = fields.get(i);
                    sp++;
                  }
                  if (PROFILE) {
                    UplcProfile.stackDepth(sp);
                  }
                }
                break;
              }
              if (sp == fk.length) {
                fk = growKProfiled(fk);
                fa = growOProfiled(fa);
                fb = growOProfiled(fb);
              }
              fk[sp] = FK_CASE;
              fa[sp] = curEnv;
              fb[sp] = c.branches();
              sp++;
              if (PROFILE) {
                UplcProfile.stackDepth(sp);
              }
              curTerm = c.scrutinee();
            }

            case UplcAst.Term.Error e -> {
              if (PROFILE) {
                UplcProfile.termDispatch(UplcProfile.TERM_ERROR);
              }
              fModelLive = true;
              errorTermStep(costModel, track, fSlow, fCpu, fMem);
            }
          }
        }
        while (!computing) {
          if (sp == 0) {
            if (haltForceCheck) {
              CekErrors.checkHalt(curVal);
            }
            return curVal;
          }
          int top = sp - 1;
          byte kind = fk[top];
          if (PROFILE) {
            UplcProfile.frameDispatch(kind);
          }
          switch (kind) {
            case FK_APPLY_FUN -> {
              CekEnvironment env = (CekEnvironment) fa[top];
              UplcAst.Term arg = (UplcAst.Term) fb[top];
              // Leaf fusion: a variable, delay, constant, lambda, builtin or
              // force-builtin argument resolves without pushing a fresh evaluation — charge its
              // step uniformly from the 12-slot fused table and continue straight into
              // FK_APPLY_ARG. The argument's lexical environment is the frame's (fa[top]), not
              // curEnv, which is the environment the function value finished in.
              int fusedKind = !fSlow ? leafStepKind(arg) : -1;
              CekValue fusedArg = null;
              if (fusedKind >= 0) {
                fCpu += fStepCpu[fusedKind];
                fMem += fStepMem[fusedKind];
                if (fCpu > fLimC || fMem > fLimM) {
                  fModelLive = fusedKind >= 10;
                  fSlow = handleLeafLimit(costModel, fCpu, fMem, fusedKind, fStepCpu, fStepMem);
                  fModelLive = false;
                }
                fusedArg = resolveLeafProfiled(arg, env);
              }
              if (fusedArg != null) {
                UplcAst.Term applied = applyDelayedProfiled(curVal, fusedArg, contNext);
                if (applied != null) {
                  fa[top] = null;
                  fb[top] = null;
                  sp = top;
                  curEnv = (CekEnvironment) contNext[0];
                  curTerm = applied;
                  computing = true;
                  break;
                }
                if (curVal instanceof CekValue.BuiltinApp app1 && saturatesOn(app1)) {
                  fa[top] = null;
                  fb[top] = null;
                  sp = top;
                  fModelLive = true;
                  curVal =
                      evalSaturatedDispatched(
                          app1.builtin(),
                          (BuiltinArgs) app1.args(),
                          null,
                          fusedArg,
                          costModel,
                          scratch,
                          fSlow,
                          fCpu,
                          fMem);
                  if (!fSlow) {
                    fCpu = costModel.fusedCpu();
                    fMem = costModel.fusedMem();
                    fModelLive = false;
                    fSlow = exceedsFastLimit(fCpu, fMem, fLimC, fLimM);
                  }
                  computing = false;
                  break;
                }
                fk[top] = FK_APPLY_ARG;
                fa[top] = curVal;
                fb[top] = null;
                curVal = fusedArg;
                computing = false;
              } else {
                fk[top] = FK_APPLY_ARG;
                fa[top] = curVal;
                fb[top] = null;
                curTerm = arg;
                curEnv = env;
                computing = true;
              }
            }

            case FK_FORCE -> {
              sp = top;
              if (curVal instanceof CekValue.Delayed delayed) {
                curTerm = forceDelayedBody(delayed);
                curEnv = delayed.env();
                computing = true;
              } else if (curVal instanceof CekValue.BuiltinApp app) {
                curVal = forceBuiltinApp(app);
              } else {
                // Unreachable in the term tiers (only the compiled tier builds NodeClosures):
                // fail closed like a mis-forced closure.
                throw forceError(curVal);
              }
            }

            case FK_BUILTIN2_ARG -> {
              // The frame is pushed under !fSlow, but fSlow can flip while the second
              // argument evaluates, so the flush/reload below needs `!fSlow` like
              // FK_APPLY_ARG (on the slow path the model is the source of truth).
              CekValue.BuiltinApp app = (CekValue.BuiltinApp) fa[top];
              CekValue arg0 = (CekValue) fb[top];
              fa[top] = null;
              fb[top] = null;
              sp = top;
              fModelLive = true;
              curVal =
                  evalSaturatedDispatched(
                      app.builtin(), null, arg0, curVal, costModel, scratch, fSlow, fCpu, fMem);
              if (!fSlow) {
                fCpu = costModel.fusedCpu();
                fMem = costModel.fusedMem();
                fModelLive = false;
                fSlow = exceedsFastLimit(fCpu, fMem, fLimC, fLimM);
              }
            }

            case FK_LET -> {
              CekEnvironment env = (CekEnvironment) fa[top];
              UplcAst.Term lamBody = (UplcAst.Term) fb[top];
              fa[top] = null;
              fb[top] = null;
              sp = top;
              curEnv = CekEnvironment.newEnvProfiled(curVal, env);
              curTerm = lamBody;
              computing = true;
            }

            case FK_APPLY_ARG, FK_APP_VALUE -> {
              CekValue fun;
              CekValue arg;
              if (kind == FK_APPLY_ARG) {
                fun = (CekValue) fa[top];
                arg = curVal;
              } else {
                fun = curVal;
                arg = (CekValue) fa[top];
              }
              fa[top] = null;
              sp = top;
              if (fun instanceof CekValue.Delayed delayed) {
                curTerm = applyDelayedBodyProfiled(delayed, arg, contNext);
                curEnv = (CekEnvironment) contNext[0];
                computing = true;
              } else if (fun instanceof CekValue.BuiltinApp app) {
                var builtin = app.builtin();
                var args = (BuiltinArgs) app.args();
                var f = app.forces();
                if (f != requiredForceCount(builtin)) {
                  throw applyBuiltinForcesError(builtin, f);
                }
                if (args.size() + 1 == builtin.arity()) {
                  // The builtin charge runs through the model's fields: flush the fused totals
                  // first, reload them after, so the running budget never diverges. On the slow
                  // path the model is already the sole source of truth, so no flush is needed.
                  // On exception fModelLive stays true, so the exit-path flush preserves the
                  // model's post-charge spend instead of clobbering it with stale locals.
                  fModelLive = true;
                  curVal =
                      evalSaturatedDispatched(
                          builtin, args, null, arg, costModel, scratch, fSlow, fCpu, fMem);
                  if (!fSlow) {
                    fCpu = costModel.fusedCpu();
                    fMem = costModel.fusedMem();
                    fModelLive = false;
                    fSlow = exceedsFastLimit(fCpu, fMem, fLimC, fLimM);
                  }
                } else {
                  if (!fSlow && track) {
                    costModel.fusedFlush(fCpu, fMem);
                  }
                  fModelLive = true;
                  sp =
                      applyUnsaturatedBuiltinProfiled(
                          fSlow, track, kind, app, builtin, args, f, arg, top, fk, fa, fb,
                          costModel, scratch, contNext, fStepCpu, fStepMem, fLimC, fLimM);
                  if (!fSlow) {
                    fCpu = costModel.fusedCpu();
                    fMem = costModel.fusedMem();
                    fSlow = exceedsFastLimit(fCpu, fMem, fLimC, fLimM);
                  }
                  fModelLive = false;
                  if (contNext[0] instanceof UplcAst.Term nextTerm) {
                    curTerm = nextTerm;
                    curEnv = (CekEnvironment) contNext[1];
                    computing = true;
                  } else {
                    curVal = (CekValue) contNext[0];
                    computing = false;
                  }
                }
              } else {
                throw applyError(fun);
              }
            }

            case FK_CASE -> {
              CekEnvironment env = (CekEnvironment) fa[top];
              @SuppressWarnings("unchecked")
              List<UplcAst.Term.Branch> branches = (List<UplcAst.Term.Branch>) fb[top];
              fa[top] = null;
              fb[top] = null;
              sp = top;
              curTerm = resolveCaseTarget(curVal, branches, costModel, parameters, contNext);
              @SuppressWarnings("unchecked")
              List<CekValue> fields = (List<CekValue>) contNext[0];
              int nFields = fields.size();
              CekEnvironment branchEnv = env;
              int fieldIdx = 0;
              while (!fSlow && fieldIdx < nFields && curTerm instanceof UplcAst.Term.Lambda lam) {
                fCpu += scLam;
                fMem += smLam;
                if (fCpu > fLimC || fMem > fLimM) {
                  fSlow = handleStepLimit(costModel, fCpu, fMem);
                }
                branchEnv = CekEnvironment.newEnvProfiled(fields.get(fieldIdx++), branchEnv);
                curTerm = lam.body();
              }
              curEnv = branchEnv;
              if (fieldIdx < nFields) {
                if (sp + (nFields - fieldIdx) > fk.length) {
                  fk = growKProfiled(fk, sp + (nFields - fieldIdx));
                  fa = growOProfiled(fa, sp + (nFields - fieldIdx));
                  fb = growOProfiled(fb, sp + (nFields - fieldIdx));
                }
                for (int i = nFields - 1; i >= fieldIdx; i--) {
                  fk[sp] = FK_APP_VALUE;
                  fa[sp] = fields.get(i);
                  sp++;
                }
                if (PROFILE) {
                  UplcProfile.stackDepth(sp);
                }
              }
              computing = true;
            }

            case FK_CONSTR_ARG -> {
              CekFrame.ConstrArg ca = (CekFrame.ConstrArg) fa[top];
              List<CekValue> collected = ca.collected();
              collected.add(curVal);
              RemainingTerms remaining = ca.remaining();
              if (!fSlow) {
                int lk;
                while (!fSlow
                    && !remaining.isEmpty()
                    && (lk = leafStepKind(remaining.peek())) >= 0) {
                  fCpu += fStepCpu[lk];
                  fMem += fStepMem[lk];
                  if (fCpu > fLimC || fMem > fLimM) {
                    fModelLive = lk >= 10;
                    fSlow = handleLeafLimit(costModel, fCpu, fMem, lk, fStepCpu, fStepMem);
                    fModelLive = false;
                  }
                  collected.add(resolveLeafProfiled(remaining.poll(), ca.env()));
                }
              }
              if (remaining.isEmpty()) {
                fa[top] = null;
                sp = top;
                curVal = new CekValue.ConstrApp(ca.tag(), collected);
              } else {
                curTerm = remaining.poll();
                curEnv = ca.env();
                computing = true;
              }
            }
            default -> throw new IllegalStateException("Unexpected frame kind: " + kind);
          }
        }
      }
    } finally {
      // Flush the locally accumulated totals on every exit path (success, BudgetExhausted,
      // CekException alike): the model always reports the exact spend, exactly as if every step
      // had been charged through CostModel.charge. On the slow path the model is already the sole
      // source of truth, so there is nothing to flush. When a saturated builtin
      // charge ran through the model's fields (fModelLive), the model already holds
      // the post-charge spend and the stale locals must not overwrite it.
      if (!fSlow && !fModelLive) {
        costModel.fusedFlush(fCpu, fMem);
      }
    }
  }

  /**
   * The shared unboxed driver behind {@link #runFast}, {@link #evaluatePrefix} and {@link
   * #evaluateApplied}: the same step-for-step loop over the same flat frame arrays, entered either
   * computing a term or returning a value. {@code haltForceCheck} selects the top-level halt arity
   * check (full applications only, never a bare prefix trace).
   */
  private static CekValue runCore(
      boolean computing,
      UplcAst.Term curTerm,
      CekEnvironment curEnv,
      CekValue curVal,
      byte[] fk,
      Object[] fa,
      Object[] fb,
      int sp,
      CostModel costModel,
      MachineParameters parameters,
      boolean haltForceCheck,
      boolean fSlow) {
    if (PROFILE) {
      return runCoreProfiled(
          computing,
          curTerm,
          curEnv,
          curVal,
          fk,
          fa,
          fb,
          sp,
          costModel,
          parameters,
          haltForceCheck,
          fSlow);
    }
    // One reusable scratch view for every saturated builtin call in this evaluation (see
    // evalSaturated): a single small allocation per evaluation instead of two per call.
    SaturatedArgs scratch = new SaturatedArgs();
    // Scratch pair for the out-of-line continuation steps below (constrArgStep, applyDelayed,
    // applyDelayedBody): the next term and environment when they continue evaluating.
    Object[] contNext = new Object[2];
    // Shared saturated-builtin invocation: the five direct saturated sites below set these
    // pending operands, pop their frames, and fall through to the single shared block at the
    // top of the returning loop. Null-prefix semantics for direct 2-arg calls are preserved
    // by passing a null prefix, exactly as the inline sites did.
    UplcAst.BuiltinFunction pendingBuiltin = null;
    BuiltinArgs pendingPrefix = null;
    CekValue pendingArg0 = null;
    CekValue pendingLast = null;

    // Fused step-charge state (see CostModel's fused API): the running CPU/memory totals live in
    // locals — register-allocated, no per-step field traffic — and are flushed back to the model
    // by the finally below on every exit path (success, BudgetExhausted, CekException alike). The
    // per-step arithmetic replicates CostModel.charge exactly, so budgets are bit-identical.
    boolean track = costModel != null;
    long[] fStepCpu = track ? costModel.fusedStepCpu() : ZERO_STEPS;
    long[] fStepMem = track ? costModel.fusedStepMem() : ZERO_STEPS;
    // Per-kind step costs in scalar locals (register-allocated): every deployed model charges
    // every step kind uniformly, but the values are read from the model once here rather than
    // assuming that, so a non-uniform model stays exact.
    long scVar = fStepCpu[CostModel.STEP_VAR];
    long smVar = fStepMem[CostModel.STEP_VAR];
    long scLam = fStepCpu[CostModel.STEP_LAMBDA];
    long smLam = fStepMem[CostModel.STEP_LAMBDA];
    long scApply = fStepCpu[CostModel.STEP_APPLY];
    long smApply = fStepMem[CostModel.STEP_APPLY];
    long scForce = fStepCpu[CostModel.STEP_FORCE];
    long smForce = fStepMem[CostModel.STEP_FORCE];
    long fCpu = track ? costModel.fusedCpu() : 0L;
    long fMem = track ? costModel.fusedMem() : 0L;
    ExBudget fCeil = track ? costModel.fusedCeiling() : null;
    boolean fRestr = fCeil != null;
    long fLimC = fRestr ? Math.min(fCeil.cpu(), MAX_FAST_BUDGET) : MAX_FAST_BUDGET;
    long fLimM = fRestr ? Math.min(fCeil.memory(), MAX_FAST_BUDGET) : MAX_FAST_BUDGET;
    boolean fModelLive = false;
    try {
      while (true) {
        if (computing) {
          switch (termKindFast(curTerm)) {
            case 0 -> {
              UplcAst.Term.Variable v = (UplcAst.Term.Variable) curTerm;
              fCpu += scVar;
              fMem += smVar;
              if (fSlow || fCpu > fLimC || fMem > fLimM) {
                fSlow = slowTermStep(costModel, track, fSlow, CostModel.STEP_VAR, fCpu, fMem);
              }
              curVal = lookupVar(v, curEnv);
              computing = false;
            }

            case 1 -> {
              UplcAst.Term.Apply app = (UplcAst.Term.Apply) curTerm;
              fCpu += scApply;
              fMem += smApply;
              if (fSlow || fCpu > fLimC || fMem > fLimM) {
                fSlow = slowTermStep(costModel, track, fSlow, CostModel.STEP_APPLY, fCpu, fMem);
              }
              UplcAst.Term fn = app.function();
              UplcAst.Term arg = app.argument();
              // Slice 5.2: unroll the left spine Apply(Apply(...)) in place. Each outer
              // argument is pushed as FK_APPLY_FUN with its own STEP_APPLY charge, so the
              // loop body below sees the innermost Apply(f, a1) directly.
              while (!fSlow && fn instanceof UplcAst.Term.Apply nextApp) {
                if (sp == fk.length) {
                  fk = growK(fk);
                  fa = growO(fa);
                  fb = growO(fb);
                }
                fk[sp] = FK_APPLY_FUN;
                fa[sp] = curEnv;
                fb[sp] = arg;
                sp++;
                fCpu += scApply;
                fMem += smApply;
                if (fCpu > fLimC || fMem > fLimM) {
                  fSlow = handleStepLimit(costModel, fCpu, fMem);
                }
                fn = nextApp.function();
                arg = nextApp.argument();
              }
              int hk;
              byte pushK;
              Object pushA;
              Object pushB;
              if (!fSlow && (hk = applyHeadKind(fn)) >= 0) {
                long c0 = fCpu;
                long m0 = fMem;
                fCpu += headCost(hk, scVar, fStepCpu[CostModel.STEP_BUILTIN], scForce);
                fMem += headCost(hk, smVar, fStepMem[CostModel.STEP_BUILTIN], smForce);
                if (fCpu > fLimC || fMem > fLimM) {
                  fModelLive = true;
                  fSlow = handleHeadLimit(costModel, c0, m0, fCpu, fMem, hk);
                  fModelLive = false;
                }
                CekValue fun =
                    hk == 0
                        ? lookupVar((UplcAst.Term.Variable) fn, curEnv)
                        : resolveBuiltinHead(fn, hk);
                int lk = !fSlow ? leafStepKind(arg) : -1;
                if (lk >= 0) {
                  fCpu += fStepCpu[lk];
                  fMem += fStepMem[lk];
                  if (fCpu > fLimC || fMem > fLimM) {
                    fModelLive = lk >= 10;
                    fSlow = handleLeafLimit(costModel, fCpu, fMem, lk, fStepCpu, fStepMem);
                    fModelLive = false;
                  }
                  CekValue argVal = resolveLeaf(arg, curEnv);
                  UplcAst.Term applied = applyDelayed(fun, argVal, contNext);
                  if (applied != null) {
                    curEnv = (CekEnvironment) contNext[0];
                    curTerm = applied;
                    break;
                  }
                  if (fun instanceof CekValue.BuiltinApp app1 && saturatesOn(app1)) {
                    pendingBuiltin = app1.builtin();
                    pendingPrefix = (BuiltinArgs) app1.args();
                    pendingArg0 = null;
                    pendingLast = argVal;
                    computing = false;
                    break;
                  }
                  // Slice 5.2: argVal is resolved before the 2nd argument is inspected
                  // or charged. blk2 >= 0 fuses a leaf 2nd argument in place; -1 rewires
                  // the pending frame to FK_BUILTIN2_ARG; -2 falls through below.
                  if (!fSlow && fun instanceof CekValue.BuiltinApp bApp) {
                    int blk2 = fusedApplyBuiltin2(TRACE, bApp, sp, fk, fb);
                    if (blk2 >= 0) {
                      fCpu += fStepCpu[blk2];
                      fMem += fStepMem[blk2];
                      if (fCpu > fLimC || fMem > fLimM) {
                        fModelLive = blk2 >= 10;
                        fSlow = handleLeafLimit(costModel, fCpu, fMem, blk2, fStepCpu, fStepMem);
                        fModelLive = false;
                      }
                      CekValue arg2 =
                          resolveLeaf((UplcAst.Term) fb[sp - 1], (CekEnvironment) fa[sp - 1]);
                      fa[sp - 1] = null;
                      fb[sp - 1] = null;
                      sp--;
                      pendingBuiltin = bApp.builtin();
                      pendingPrefix = null;
                      pendingArg0 = argVal;
                      pendingLast = arg2;
                      computing = false;
                      break;
                    } else if (blk2 == -1) {
                      int top = sp - 1;
                      CekEnvironment env2 = (CekEnvironment) fa[top];
                      UplcAst.Term term2 = (UplcAst.Term) fb[top];
                      fk[top] = FK_BUILTIN2_ARG;
                      fa[top] = bApp;
                      fb[top] = argVal;
                      curTerm = term2;
                      curEnv = env2;
                      break;
                    }
                  }
                  curVal = argVal;
                  computing = false;
                } else {
                  curTerm = arg;
                }
                pushK = FK_APPLY_ARG;
                pushA = fun;
                pushB = null;
              } else {
                pushK = FK_APPLY_FUN;
                pushA = curEnv;
                pushB = arg;
                curTerm = fn;
              }
              if (sp == fk.length) {
                fk = growK(fk);
                fa = growO(fa);
                fb = growO(fb);
              }
              fk[sp] = pushK;
              fa[sp] = pushA;
              fb[sp] = pushB;
              sp++;
            }

            case 4 -> {
              UplcAst.Term.Force f = (UplcAst.Term.Force) curTerm;
              fCpu += scForce;
              fMem += smForce;
              if (fSlow || fCpu > fLimC || fMem > fLimM) {
                fSlow = slowTermStep(costModel, track, fSlow, CostModel.STEP_FORCE, fCpu, fMem);
              }
              if (sp == fk.length) {
                fk = growK(fk);
                fa = growO(fa);
                fb = growO(fb);
              }
              fk[sp] = FK_FORCE;
              sp++;
              if (!fSlow && f.term() instanceof UplcAst.Term.Variable vTerm) {
                fCpu += scVar;
                fMem += smVar;
                if (fCpu > fLimC || fMem > fLimM) {
                  fSlow = handleStepLimit(costModel, fCpu, fMem);
                }
                CekValue val = lookupVar(vTerm, curEnv);
                if (val instanceof CekValue.Delayed d && d.fromDelay()) {
                  sp--;
                  curTerm = d.body();
                  curEnv = d.env();
                } else {
                  curVal = val;
                  computing = false;
                }
              } else if (!fSlow && isImmediateForce(f.term())) {
                // Rare immediate-force shapes (Delay, Builtin, Force(Builtin)): out of line
                // so the hot Force(Variable) arm stays small for C2's inline budget. The
                // FK_FORCE frame is popped here; the helper charges onto the flushed model
                // totals and reports back through contNext (a Term to keep computing with
                // the unchanged environment, or a CekValue to return).
                sp--;
                if (track) {
                  costModel.fusedFlush(fCpu, fMem);
                }
                fModelLive = true;
                fSlow =
                    evalForceImmediate(
                        f.term(), costModel, contNext, fStepCpu, fStepMem, fLimC, fLimM, track);
                if (!fSlow) {
                  fCpu = costModel.fusedCpu();
                  fMem = costModel.fusedMem();
                  fSlow = exceedsFastLimit(fCpu, fMem, fLimC, fLimM);
                }
                fModelLive = false;
                if (contNext[0] instanceof UplcAst.Term nextTerm) {
                  curTerm = nextTerm;
                } else {
                  curVal = (CekValue) contNext[0];
                  computing = false;
                }
              } else {
                curTerm = f.term();
              }
            }

            case 2 -> {
              UplcAst.Term.Lambda lam = (UplcAst.Term.Lambda) curTerm;
              fCpu += scLam;
              fMem += smLam;
              if (fSlow || fCpu > fLimC || fMem > fLimM) {
                fSlow = slowTermStep(costModel, track, fSlow, CostModel.STEP_LAMBDA, fCpu, fMem);
              }
              while (!fSlow && sp > 0 && fk[sp - 1] == FK_APPLY_FUN) {
                int top = sp - 1;
                CekEnvironment argEnv = (CekEnvironment) fa[top];
                UplcAst.Term argTerm = (UplcAst.Term) fb[top];
                int lk = leafStepKind(argTerm);
                if (lk >= 0) {
                  fCpu += fStepCpu[lk];
                  fMem += fStepMem[lk];
                  if (fCpu > fLimC || fMem > fLimM) {
                    fModelLive = lk >= 10;
                    fSlow = handleLeafLimit(costModel, fCpu, fMem, lk, fStepCpu, fStepMem);
                    fModelLive = false;
                  }
                  CekValue argVal = resolveLeaf(argTerm, argEnv);
                  fa[top] = null;
                  fb[top] = null;
                  sp = top;
                  curEnv = new CekEnvironment(argVal, curEnv);
                  curTerm = lam.body();
                  if (!fSlow
                      && curTerm instanceof UplcAst.Term.Lambda nextLam
                      && sp > 0
                      && fk[sp - 1] == FK_APPLY_FUN) {
                    fCpu += scLam;
                    fMem += smLam;
                    if (fCpu > fLimC || fMem > fLimM) {
                      fSlow = handleStepLimit(costModel, fCpu, fMem);
                    }
                    lam = nextLam;
                    continue;
                  }
                } else {
                  fk[top] = FK_LET;
                  fa[top] = curEnv;
                  fb[top] = lam.body();
                  curTerm = argTerm;
                  curEnv = argEnv;
                }
                break;
              }
              if (curTerm != lam) {
                break;
              }
              if (!fSlow && sp > 0 && fk[sp - 1] == FK_APP_VALUE) {
                int top = sp - 1;
                CekValue argVal = (CekValue) fa[top];
                fa[top] = null;
                sp = top;
                curEnv = new CekEnvironment(argVal, curEnv);
                curTerm = lam.body();
                while (!fSlow
                    && curTerm instanceof UplcAst.Term.Lambda nextLam
                    && sp > 0
                    && fk[sp - 1] == FK_APP_VALUE) {
                  fCpu += scLam;
                  fMem += smLam;
                  if (fCpu > fLimC || fMem > fLimM) {
                    fSlow = handleStepLimit(costModel, fCpu, fMem);
                  }
                  int t = sp - 1;
                  CekValue a = (CekValue) fa[t];
                  fa[t] = null;
                  sp = t;
                  curEnv = new CekEnvironment(a, curEnv);
                  curTerm = nextLam.body();
                }
                break;
              }
              curVal = new CekValue.Delayed(curTerm, curEnv, false);
              computing = false;
            }

            case 3 -> {
              UplcAst.Term.Constant c = (UplcAst.Term.Constant) curTerm;
              fCpu += fStepCpu[CostModel.STEP_CONSTANT];
              fMem += fStepMem[CostModel.STEP_CONSTANT];
              if (fSlow || fCpu > fLimC || fMem > fLimM) {
                fSlow = slowTermStep(costModel, track, fSlow, CostModel.STEP_CONSTANT, fCpu, fMem);
              }
              curVal = CekValue.Con.of(c.value());
              computing = false;
            }

            case 6 -> {
              UplcAst.Term.Builtin b = (UplcAst.Term.Builtin) curTerm;
              fCpu += fStepCpu[CostModel.STEP_BUILTIN];
              fMem += fStepMem[CostModel.STEP_BUILTIN];
              if (fSlow || fCpu > fLimC || fMem > fLimM) {
                fSlow = slowTermStep(costModel, track, fSlow, CostModel.STEP_BUILTIN, fCpu, fMem);
              }
              curVal = initialBuiltin(b.index());
              computing = false;
            }

            case 5 -> {
              UplcAst.Term.Delay d = (UplcAst.Term.Delay) curTerm;
              fCpu += fStepCpu[CostModel.STEP_DELAY];
              fMem += fStepMem[CostModel.STEP_DELAY];
              if (fSlow || fCpu > fLimC || fMem > fLimM) {
                fSlow = slowTermStep(costModel, track, fSlow, CostModel.STEP_DELAY, fCpu, fMem);
              }
              if (!fSlow && sp > 0 && fk[sp - 1] == FK_FORCE) {
                sp--;
                curTerm = d.term();
                break;
              }
              curVal = new CekValue.Delayed(d.term(), curEnv, true);
              computing = false;
            }

            case 7 -> {
              UplcAst.Term.Constr constr = (UplcAst.Term.Constr) curTerm;
              fCpu += fStepCpu[CostModel.STEP_CONSTR];
              fMem += fStepMem[CostModel.STEP_CONSTR];
              if (fSlow || fCpu > fLimC || fMem > fLimM) {
                fSlow = slowTermStep(costModel, track, fSlow, CostModel.STEP_CONSTR, fCpu, fMem);
              }
              List<UplcAst.Term> fields = constr.fields();
              if (fields.isEmpty()) {
                curVal = new CekValue.ConstrApp(constr.tag(), List.of());
                computing = false;
              } else if (!fSlow && leafStepKind(fields.getFirst()) >= 0) {
                int n = fields.size();
                ArrayList<CekValue> collected = new ArrayList<>(n);
                int i = 0;
                int lk;
                while (!fSlow && i < n && (lk = leafStepKind(fields.get(i))) >= 0) {
                  fCpu += fStepCpu[lk];
                  fMem += fStepMem[lk];
                  if (fCpu > fLimC || fMem > fLimM) {
                    fModelLive = lk >= 10;
                    fSlow = handleLeafLimit(costModel, fCpu, fMem, lk, fStepCpu, fStepMem);
                    fModelLive = false;
                  }
                  CekValue v = resolveLeaf(fields.get(i), curEnv);
                  collected.add(v);
                  i++;
                }
                if (i == n) {
                  curVal = new CekValue.ConstrApp(constr.tag(), collected);
                  computing = false;
                  break;
                }
                if (sp == fk.length) {
                  fk = growK(fk);
                  fa = growO(fa);
                  fb = growO(fb);
                }
                fk[sp] = FK_CONSTR_ARG;
                fa[sp] =
                    new CekFrame.ConstrArg(
                        curEnv, constr.tag(), collected, new RemainingTerms(fields, i + 1));
                curTerm = fields.get(i);
                sp++;
              } else {
                if (sp == fk.length) {
                  fk = growK(fk);
                  fa = growO(fa);
                  fb = growO(fb);
                }
                curTerm = pushConstrArg(fk, fa, curEnv, constr.tag(), fields, sp);
                sp++;
              }
            }

            case 8 -> {
              UplcAst.Term.Case c = (UplcAst.Term.Case) curTerm;
              fCpu += fStepCpu[CostModel.STEP_CASE];
              fMem += fStepMem[CostModel.STEP_CASE];
              if (fSlow || fCpu > fLimC || fMem > fLimM) {
                fSlow = slowTermStep(costModel, track, fSlow, CostModel.STEP_CASE, fCpu, fMem);
              }
              int lk = !fSlow ? leafStepKind(c.scrutinee()) : -1;
              if (lk >= 0) {
                fCpu += fStepCpu[lk];
                fMem += fStepMem[lk];
                if (fCpu > fLimC || fMem > fLimM) {
                  fModelLive = lk >= 10;
                  fSlow = handleLeafLimit(costModel, fCpu, fMem, lk, fStepCpu, fStepMem);
                  fModelLive = false;
                }
                curVal = resolveLeaf(c.scrutinee(), curEnv);
              }
              if (sp == fk.length) {
                fk = growK(fk);
                fa = growO(fa);
                fb = growO(fb);
              }
              fk[sp] = FK_CASE;
              fa[sp] = curEnv;
              fb[sp] = c.branches();
              sp++;
              if (lk >= 0) {
                computing = false;
              } else {
                curTerm = c.scrutinee();
              }
            }

            case 9 -> {
              fModelLive = true;
              errorTermStep(costModel, track, fSlow, fCpu, fMem);
            }
          }
        }
        while (!computing) {
          if (pendingBuiltin != null) {
            // The builtin charge runs through the model's fields: the totals were already
            // flushed by the (unsaturated) caller path or are stale-fast totals that the call
            // overwrites. On exception fModelLive stays true, so the exit-path flush preserves
            // the model's post-charge spend instead of clobbering it with stale locals.
            fModelLive = true;
            curVal =
                evalSaturated(
                    pendingBuiltin,
                    pendingPrefix,
                    pendingArg0,
                    pendingLast,
                    costModel,
                    scratch,
                    fSlow,
                    fCpu,
                    fMem);
            if (!fSlow) {
              fCpu = costModel.fusedCpu();
              fMem = costModel.fusedMem();
              fModelLive = false;
              fSlow = exceedsFastLimit(fCpu, fMem, fLimC, fLimM);
            }
            pendingBuiltin = null;
            pendingPrefix = null;
            pendingArg0 = null;
            pendingLast = null;
          }
          if (sp == 0) {
            if (haltForceCheck) {
              CekErrors.checkHalt(curVal);
            }
            return curVal;
          }
          int top = sp - 1;
          byte kind = fk[top];
          switch (kind) {
            case FK_APPLY_FUN -> {
              CekEnvironment env = (CekEnvironment) fa[top];
              UplcAst.Term arg = (UplcAst.Term) fb[top];
              // Leaf fusion: a variable, delay, constant, lambda, builtin or
              // force-builtin argument resolves without pushing a fresh evaluation — charge its
              // step uniformly from the 12-slot fused table and continue straight into
              // FK_APPLY_ARG. The argument's lexical environment is the frame's (fa[top]), not
              // curEnv, which is the environment the function value finished in.
              int fusedKind = !fSlow ? leafStepKind(arg) : -1;
              CekValue fusedArg = null;
              if (fusedKind >= 0) {
                fCpu += fStepCpu[fusedKind];
                fMem += fStepMem[fusedKind];
                if (fCpu > fLimC || fMem > fLimM) {
                  fModelLive = fusedKind >= 10;
                  fSlow = handleLeafLimit(costModel, fCpu, fMem, fusedKind, fStepCpu, fStepMem);
                  fModelLive = false;
                }
                fusedArg = resolveLeaf(arg, env);
              }
              if (fusedArg != null) {
                UplcAst.Term applied = applyDelayed(curVal, fusedArg, contNext);
                if (applied != null) {
                  fa[top] = null;
                  fb[top] = null;
                  sp = top;
                  curEnv = (CekEnvironment) contNext[0];
                  curTerm = applied;
                  computing = true;
                  break;
                }
                if (curVal instanceof CekValue.BuiltinApp app1 && saturatesOn(app1)) {
                  fa[top] = null;
                  fb[top] = null;
                  sp = top;
                  pendingBuiltin = app1.builtin();
                  pendingPrefix = (BuiltinArgs) app1.args();
                  pendingArg0 = null;
                  pendingLast = fusedArg;
                  computing = false;
                  break;
                }
                fk[top] = FK_APPLY_ARG;
                fa[top] = curVal;
                fb[top] = null;
                curVal = fusedArg;
                computing = false;
              } else {
                fk[top] = FK_APPLY_ARG;
                fa[top] = curVal;
                fb[top] = null;
                curTerm = arg;
                curEnv = env;
                computing = true;
              }
            }

            case FK_FORCE -> {
              sp = top;
              if (curVal instanceof CekValue.Delayed delayed) {
                curTerm = forceDelayedBody(delayed);
                curEnv = delayed.env();
                computing = true;
              } else if (curVal instanceof CekValue.BuiltinApp app) {
                curVal = forceBuiltinApp(app);
              } else {
                // Unreachable in the term tiers (only the compiled tier builds NodeClosures):
                // fail closed like a mis-forced closure.
                throw forceError(curVal);
              }
            }

            case FK_BUILTIN2_ARG -> {
              // The frame is pushed under !fSlow, but fSlow can flip while the second
              // argument evaluates, so the flush/reload below needs `!fSlow` like
              // FK_APPLY_ARG (on the slow path the model is the source of truth).
              CekValue.BuiltinApp app = (CekValue.BuiltinApp) fa[top];
              CekValue arg0 = (CekValue) fb[top];
              fa[top] = null;
              fb[top] = null;
              sp = top;
              pendingBuiltin = app.builtin();
              pendingPrefix = null;
              pendingArg0 = arg0;
              pendingLast = curVal;
            }

            case FK_LET -> {
              CekEnvironment env = (CekEnvironment) fa[top];
              UplcAst.Term lamBody = (UplcAst.Term) fb[top];
              fa[top] = null;
              fb[top] = null;
              sp = top;
              curEnv = new CekEnvironment(curVal, env);
              curTerm = lamBody;
              computing = true;
            }

            case FK_APPLY_ARG, FK_APP_VALUE -> {
              CekValue fun;
              CekValue arg;
              if (kind == FK_APPLY_ARG) {
                fun = (CekValue) fa[top];
                arg = curVal;
              } else {
                fun = curVal;
                arg = (CekValue) fa[top];
              }
              fa[top] = null;
              sp = top;
              if (fun instanceof CekValue.Delayed delayed) {
                curTerm = applyDelayedBody(delayed, arg, contNext);
                curEnv = (CekEnvironment) contNext[0];
                computing = true;
              } else if (fun instanceof CekValue.BuiltinApp app) {
                var builtin = app.builtin();
                var args = (BuiltinArgs) app.args();
                var f = app.forces();
                if (f != requiredForceCount(builtin)) {
                  throw applyBuiltinForcesError(builtin, f);
                }
                if (args.size() + 1 == builtin.arity()) {
                  // Saturated: defer to the shared block at the top of the returning loop,
                  // which performs the same model-ownership handoff and reload.
                  pendingBuiltin = builtin;
                  pendingPrefix = args;
                  pendingArg0 = null;
                  pendingLast = arg;
                } else {
                  if (!fSlow && track) {
                    costModel.fusedFlush(fCpu, fMem);
                  }
                  fModelLive = true;
                  sp =
                      applyUnsaturatedBuiltin(
                          fSlow, track, kind, app, builtin, args, f, arg, top, fk, fa, fb,
                          costModel, scratch, contNext, fStepCpu, fStepMem, fLimC, fLimM);
                  if (!fSlow) {
                    fCpu = costModel.fusedCpu();
                    fMem = costModel.fusedMem();
                    fSlow = exceedsFastLimit(fCpu, fMem, fLimC, fLimM);
                  }
                  fModelLive = false;
                  if (contNext[0] instanceof UplcAst.Term nextTerm) {
                    curTerm = nextTerm;
                    curEnv = (CekEnvironment) contNext[1];
                    computing = true;
                  } else {
                    curVal = (CekValue) contNext[0];
                    computing = false;
                  }
                }
              } else {
                throw applyError(fun);
              }
            }

            case FK_CASE -> {
              CekEnvironment env = (CekEnvironment) fa[top];
              @SuppressWarnings("unchecked")
              List<UplcAst.Term.Branch> branches = (List<UplcAst.Term.Branch>) fb[top];
              fa[top] = null;
              fb[top] = null;
              sp = top;
              curTerm = resolveCaseTarget(curVal, branches, costModel, parameters, contNext);
              @SuppressWarnings("unchecked")
              List<CekValue> fields = (List<CekValue>) contNext[0];
              int nFields = fields.size();
              CekEnvironment branchEnv = env;
              int fieldIdx = 0;
              while (!fSlow && fieldIdx < nFields && curTerm instanceof UplcAst.Term.Lambda lam) {
                fCpu += scLam;
                fMem += smLam;
                if (fCpu > fLimC || fMem > fLimM) {
                  fSlow = handleStepLimit(costModel, fCpu, fMem);
                }
                branchEnv = new CekEnvironment(fields.get(fieldIdx++), branchEnv);
                curTerm = lam.body();
              }
              curEnv = branchEnv;
              if (fieldIdx < nFields) {
                if (sp + (nFields - fieldIdx) > fk.length) {
                  fk = growK(fk, sp + (nFields - fieldIdx));
                  fa = growO(fa, sp + (nFields - fieldIdx));
                  fb = growO(fb, sp + (nFields - fieldIdx));
                }
                for (int i = nFields - 1; i >= fieldIdx; i--) {
                  fk[sp] = FK_APP_VALUE;
                  fa[sp] = fields.get(i);
                  sp++;
                }
              }
              computing = true;
            }

            case FK_CONSTR_ARG -> {
              CekFrame.ConstrArg ca = (CekFrame.ConstrArg) fa[top];
              CekValue finished = constrArgStep(ca, curVal, contNext);
              if (finished != null) {
                fa[top] = null;
                sp = top;
                curVal = finished;
              } else {
                curTerm = (UplcAst.Term) contNext[0];
                curEnv = (CekEnvironment) contNext[1];
                computing = true;
              }
            }
            default -> throw new IllegalStateException("Unexpected frame kind: " + kind);
          }
        }
      }
    } finally {
      // Flush the locally accumulated totals on every exit path (success, BudgetExhausted,
      // CekException alike): the model always reports the exact spend, exactly as if every step
      // had been charged through CostModel.charge. On the slow path the model is already the sole
      // source of truth, so there is nothing to flush. When a saturated builtin
      // charge ran through the model's fields (fModelLive), the model already holds
      // the post-charge spend and the stale locals must not overwrite it.
      if (!fSlow && !fModelLive) {
        costModel.fusedFlush(fCpu, fMem);
      }
    }
  }

  /**
   * Drive the CEK machine from {@code state} (with {@code stack} as the initial continuation) until
   * it halts, returning the final value. This is the single driver loop, entered once per
   * evaluation by {@link #evaluate} with an empty stack — there is exactly one stepper, no
   * duplicated drift-prone evaluator, and (since AR2-06 removed the {@code forceToConst} re-entry)
   * no native recursion: every continuation lives on the heap-allocated {@code stack}.
   */
  private static CekValue run(
      CekState state, List<CekFrame> stack, CostModel costModel, MachineParameters parameters) {
    while (true) {
      state = step(state, stack, costModel, parameters);
      if (state instanceof CekState.Halted(var result)) {
        // Fail-closed backstop. Since P-FORCE this is unreachable: handleReturn's Force case
        // refuses a force unless the builtin still expects one, and applyFunToArg refuses an
        // argument unless every force has been supplied, so no ill-formed BuiltinApp can be
        // constructed in the first place. It used to be the ONLY arity check, which is exactly why
        // a mis-forced builtin that never became the top-level result went unnoticed. Kept as an
        // assertion of that invariant, not as the enforcement point.
        if (result instanceof CekValue.BuiltinApp(var b, var args, var f)) {
          int req = requiredForceCount(b);
          if (f > req || (!args.isEmpty() && f < req)) {
            throw new CekException(
                "Builtin "
                    + b.name()
                    + " requires "
                    + req
                    + " force(s) but got "
                    + f
                    + " with "
                    + args.size()
                    + " arg(s)");
          }
        }
        return result;
      }
      if (state instanceof CekState.Error(var message)) {
        throw new CekException(message);
      }
    }
  }

  /**
   * Charge one machine step of the statically known {@code kind} (see {@link #stepKind}): a single
   * table lookup with no per-step term dispatch. Each interpreter arm passes its own kind, so the
   * charge is resolved at the arm, not by re-examining the term.
   */
  private static void chargeStep(CostModel costModel, int kind, UplcAst.Term term) {
    if (costModel != null) {
      costModel.addTermCost(kind, term);
    }
  }

  /**
   * Perform a single CEK transition: interpret the current {@code state} against the continuation
   * {@code stack}. The only place UPLC terms are interpreted.
   */
  /**
   * Package-visible for the differential oracle test ({@code ReferenceCekMachineTest}), which
   * drives this stepper directly and cross-checks it against {@link #evaluate} / {@link
   * #evaluateWithBudget} / {@link #evaluateWithinBudget}.
   */
  static CekState step(
      CekState state, List<CekFrame> stack, CostModel costModel, MachineParameters parameters) {
    return switch (state) {
      case CekState.Computing(UplcAst.Term t, CekEnvironment env) -> {
        yield switch (t) {
          case UplcAst.Term.Variable(var name) -> {
            chargeStep(costModel, CostModel.STEP_VAR, t);
            CekValue val = env != null ? env.lookup(name.deBruijnIndex()) : null;
            if (val == null) {
              yield new CekState.Error(
                  "Unbound variable at de Bruijn index " + name.deBruijnIndex());
            }
            yield new CekState.Returning(val);
          }

          case UplcAst.Term.Lambda(var name, var body) -> {
            chargeStep(costModel, CostModel.STEP_LAMBDA, t);
            yield new CekState.Returning(new CekValue.Delayed(t, env));
          }

          case UplcAst.Term.Apply(var fn, var arg) -> {
            chargeStep(costModel, CostModel.STEP_APPLY, t);
            stack.add(new CekFrame.ApplyFun(env, arg));
            yield new CekState.Computing(fn, env);
          }

          case UplcAst.Term.Constant(var constVal) -> {
            chargeStep(costModel, CostModel.STEP_CONSTANT, t);
            yield new CekState.Returning(new CekValue.Con(constVal));
          }

          case UplcAst.Term.Builtin(int index) -> {
            chargeStep(costModel, CostModel.STEP_BUILTIN, t);
            var builtin = UplcAst.BuiltinFunction.byIndex(index);
            yield new CekState.Returning(INITIAL_BUILTINS[builtin.ordinal()]);
          }

          case UplcAst.Term.Delay(var body) -> {
            chargeStep(costModel, CostModel.STEP_DELAY, t);
            yield new CekState.Returning(new CekValue.Delayed(body, env, true));
          }

          case UplcAst.Term.Force(var body) -> {
            chargeStep(costModel, CostModel.STEP_FORCE, t);
            stack.add(CekFrame.Force.INSTANCE);
            yield new CekState.Computing(body, env);
          }

          case UplcAst.Term.Error() -> {
            chargeStep(costModel, CostModel.STEP_ERROR, t);
            yield new CekState.Error("Encountered error term");
          }

          case UplcAst.Term.Constr(java.math.BigInteger tag, var fields) -> {
            chargeStep(costModel, CostModel.STEP_CONSTR, t);
            if (fields.isEmpty()) {
              yield new CekState.Returning(new CekValue.ConstrApp(tag, List.of()));
            }
            // PLT-5: one O(n) snapshot with O(1) head removal; every later step below is
            // O(1) amortized, so an n-field Constr costs O(n) list work, not O(n^2).
            var first = fields.getFirst();
            var remaining = new RemainingTerms(fields, 1);
            stack.add(new CekFrame.ConstrArg(env, tag, new ArrayList<>(fields.size()), remaining));
            yield new CekState.Computing(first, env);
          }
          case UplcAst.Term.Case(var scrutinee, var branches) -> {
            chargeStep(costModel, CostModel.STEP_CASE, t);
            stack.add(new CekFrame.Case(env, branches));
            yield new CekState.Computing(scrutinee, env);
          }
        };
      }

      case CekState.Returning(CekValue value) -> {
        if (stack.isEmpty()) {
          yield new CekState.Halted(value);
        }
        var frame = stack.removeLast();
        yield handleReturn(value, frame, stack, costModel, parameters);
      }

      case CekState.Halted _, CekState.Error _ -> state;
    };
  }

  /** Handle a value being returned against the top-of-stack frame, with no machine parameters. */
  static CekState handleReturn(
      CekValue value, CekFrame frame, List<CekFrame> stack, CostModel costModel) {
    return handleReturn(value, frame, stack, costModel, null);
  }

  /**
   * Handle a value being returned against the top-of-stack frame, under the machine {@code
   * parameters} ({@code null} when none were given). They reach the {@code case} on a builtin
   * constant below, the decision upstream's caser makes from them ({@link MachineParameters},
   * {@link #caseOnDataAvailable}).
   */
  static CekState handleReturn(
      CekValue value,
      CekFrame frame,
      List<CekFrame> stack,
      CostModel costModel,
      MachineParameters parameters) {
    return switch (frame) {
      case CekFrame.ApplyFun(CekEnvironment env, UplcAst.Term arg) -> {
        stack.add(new CekFrame.ApplyArg(env, value));
        yield new CekState.Computing(arg, env);
      }

      case CekFrame.ApplyArg(CekEnvironment env, CekValue fun) -> {
        yield applyFunToArg(fun, value, env, stack, costModel);
      }

      case CekFrame.Force() -> {
        yield switch (value) {
          case CekValue.Delayed(UplcAst.Term body, CekEnvironment closureEnv, boolean fromDelay) ->
              fromDelay
                  ? new CekState.Computing(body, closureEnv)
                  : new CekState.Error(
                      "Cannot force a lambda — only delayed computations can be forced");
          case CekValue.BuiltinApp(var b, var a, var f) -> {
            // P-FORCE. A builtin may be forced only while it still *expects* a type argument.
            // Upstream's `forceEvaluate` matches the runtime against `BuiltinExpectForce` and
            // otherwise throws BuiltinTermArgumentExpectedMachineError *there and then*
            // (IntersectMBO/plutus@252301cbb76fab8b764f26338e9c0682275b05a4,
            // untyped-plutus-core/src/UntypedPlutusCore/Evaluation/Machine/Cek/Internal.hs
            // `forceEvaluate`). Every DefaultFun's type scheme puts all its foralls before its term
            // arguments, so "still expects a force" is exactly `forces < requiredForceCount` with
            // no argument collected yet.
            //
            // bean used to just increment the counter here and let the halt-time check in run()
            // catch the mismatch. That check only ever sees the *top-level* value, so a mis-forced
            // builtin that is DISCARDED — bound to an unused lambda parameter, dropped in an
            // ifThenElse branch — was never checked at all and the script succeeded where every
            // other node fails it: is_valid=true against the network's false, from a ~20-byte
            // script anyone can post.
            int req = requiredForceCount(b);
            if (f >= req || !a.isEmpty()) {
              yield new CekState.Error(
                  "Builtin "
                      + b.name()
                      + " expects no further force ("
                      + req
                      + " required, "
                      + f
                      + " applied, "
                      + a.size()
                      + " arg(s) collected)");
            }
            yield new CekState.Returning(new CekValue.BuiltinApp(b, a, f + 1));
          }
          default ->
              new CekState.Error("Cannot force value of type: " + value.getClass().getSimpleName());
        };
      }

      case CekFrame.ConstrArg(
              CekEnvironment env,
              java.math.BigInteger tag,
              List<CekValue> collected,
              RemainingTerms remaining) -> {
        // PLT-5: append in place on the single-owner list (production always passes a private
        // ArrayList); copy only for a foreign immutable list, which stays correct but not linear.
        List<CekValue> newCollected =
            collected instanceof ArrayList<CekValue> owned ? owned : new ArrayList<>(collected);
        newCollected.add(value);
        if (remaining.isEmpty()) {
          yield new CekState.Returning(new CekValue.ConstrApp(tag, newCollected));
        }
        // O(1) head removal on the RemainingTerms cursor.
        var next = remaining.poll();
        stack.add(new CekFrame.ConstrArg(env, tag, newCollected, remaining));
        yield new CekState.Computing(next, env);
      }

      case CekFrame.Case(CekEnvironment env, List<UplcAst.Term.Branch> branches) -> {
        yield switch (value) {
          case CekValue.ConstrApp(java.math.BigInteger tag, List<CekValue> args) -> {
            // Find branch by constrTag (a BigInteger-exact match), not by list index. A branch tag
            // is a long, so a scrutinee tag that fits one compares as primitives with zero
            // allocation; a wider tag matches no branch (exactly what the BigInteger comparison
            // said) — first matching branch, or null.
            UplcAst.Term.Branch branch = null;
            if (tag.bitLength() <= 63) {
              long target = tag.longValue();
              if (branches instanceof UplcFlatDecoder.PositionalBranches) {
                if (target >= 0 && target < branches.size()) {
                  branch = branches.get((int) target);
                }
              } else {
                for (int i = 0, n = branches.size(); i < n; i++) {
                  UplcAst.Term.Branch b = branches.get(i);
                  if (b.constrTag() == target) {
                    branch = b;
                    break;
                  }
                }
              }
            }
            if (branch == null) {
              yield new CekState.Error("Case: no branch for constr tag " + tag);
            }
            // Push APP_VALUE frames in reverse order so they're applied left-to-right
            for (int i = args.size() - 1; i >= 0; i--) {
              stack.add(new CekFrame.AppValue(args.get(i)));
            }
            yield new CekState.Computing(branch.body(), env);
          }
          case CekValue.Con(var c) -> {
            // case-on-constants (UPLC 1.1.0): reflect a builtin constant as a
            // constructor (tag + fields) and dispatch like a Constr.
            //
            // P-CASECONST: gated at vanRossem (PV11), NOT by the UPLC version. Upstream reaches a
            // non-constr scrutinee through an implicit caser —
            //   VCon val -> case unCaserBuiltin ?cekCaserBuiltin val cs of
            //                 HeadError err -> throwErrorDischarged (OperationalError …) e
            // (Cek/Internal.hs @252301c) — and every ledger language installs that caser by
            // protocol version, identically (PlutusLedgerApi.V{1,2,3}.EvaluationContext):
            //   \pv -> if pv < vanRossemPV then unavailableCaserBuiltin (getMajorProtocolVersion
            // pv)
            //                              else CaserBuiltin caseBuiltin
            // so below PV11 casing ANY builtin constant is an evaluation failure, even though V3
            // may declare UPLC 1.1.0 from Chang (PV9). A Data scrutinee is case-able only where
            // plutus 1.71 installs the full caser (caseOnDataAvailable).
            if (!caseOnConstantsAvailable(costModel)) {
              yield new CekState.Error(
                  "'case' on values of built-in types is not supported in protocol version "
                      + "< 11 (vanRossem)");
            }
            CekErrors.ConstCase cc = reflectConstForCase(c, caseOnDataAvailable(parameters));
            if (cc == null) {
              yield new CekState.Error(
                  "Case scrutinee must be a constructor, got: " + value.getClass().getSimpleName());
            }
            if (cc.maxCtors() >= 0 && branches.size() > cc.maxCtors()) {
              yield new CekState.Error(
                  "Case: "
                      + branches.size()
                      + " branches for a "
                      + cc.maxCtors()
                      + "-constructor type");
            }
            if (cc.tag().signum() < 0
                || cc.tag().compareTo(java.math.BigInteger.valueOf(branches.size())) >= 0) {
              yield new CekState.Error(
                  "Case: constructor tag "
                      + cc.tag()
                      + " out of range for "
                      + branches.size()
                      + " branches");
            }
            UplcAst.Term.Branch branch = branches.get(cc.tag().intValueExact());
            for (int i = cc.fields().size() - 1; i >= 0; i--) {
              stack.add(new CekFrame.AppValue(cc.fields().get(i)));
            }
            yield new CekState.Computing(branch.body(), env);
          }
          default ->
              new CekState.Error(
                  "Case scrutinee must be a constructor, got: " + value.getClass().getSimpleName());
        };
      }

      case CekFrame.AppValue(CekValue arg) -> {
        yield applyFunToArg(value, arg, CekEnvironment.EMPTY, stack, costModel);
      }
    };
  }

  /**
   * Apply a function value to an argument value. If the function is a lambda closure (a {@link
   * CekValue.Delayed} with {@code fromDelay == false}), perform beta-reduction. If it's a {@link
   * CekValue.BuiltinApp}, collect the argument and evaluate when saturated. Anything else — a
   * constant, a constructor value, or a {@code (delay …)} thunk — is a non-functional application
   * and errors, matching upstream {@code applyEvaluate}'s catch-all {@code
   * NonFunctionalApplicationMachineError}.
   */
  static CekState applyFunToArg(
      CekValue fun,
      CekValue arg,
      CekEnvironment callEnv,
      List<CekFrame> stack,
      CostModel costModel) {
    return switch (fun) {
      // A `Delayed` is bean's representation of BOTH a lambda closure (fromDelay == false, body is
      // the Lambda term — see step()'s Term.Lambda case) and a `(delay …)` thunk (fromDelay ==
      // true). Only the former is a function.
      case CekValue.Delayed(UplcAst.Term body, CekEnvironment closureEnv, boolean fromDelay) -> {
        if (fromDelay) {
          // AR2-06: applying a delayed computation is an ERROR upstream, whatever its body.
          // IntersectMBO/plutus@252301cbb76fab8b764f26338e9c0682275b05a4,
          // untyped-plutus-core/src/UntypedPlutusCore/Evaluation/Machine/Cek/Internal.hs:991-1008 —
          // `applyEvaluate` has clauses for VLamAbs and VBuiltin only, and everything else falls to
          //     applyEvaluate !_ val _ =
          //       throwErrorDischarged (StructuralError NonFunctionalApplicationMachineError) val
          // which covers VDelay. bean instead beta-reduced `[(delay (lam x x)) (con integer 1)]`
          // and force-evaluated any other delayed body before applying it, so a script upstream
          // fails succeeded here — invalid-script-accepted at every protocol version, and a
          // `delay`-wrapping route around the -06 chooseData fix.
          yield new CekState.Error(
              "Cannot apply a delayed computation to an argument (not a function)");
        }
        yield switch (body) {
          case UplcAst.Term.Lambda(var name, var lambdaBody) -> {
            var newEnv =
                (closureEnv != null
                    ? closureEnv.extend(arg)
                    : new CekEnvironment(arg, CekEnvironment.EMPTY));
            yield new CekState.Computing(lambdaBody, newEnv);
          }
          // Unreachable: a non-delay Delayed is only ever built from a Lambda term. Fail closed
          // rather than silently evaluating-then-applying, which is what upstream rejects above.
          default ->
              new CekState.Error("Cannot apply value of type: " + body.getClass().getSimpleName());
        };
      }

      case CekValue.BuiltinApp app -> {
        // P-FORCE. A builtin may take a term argument only once every type argument it expects has
        // been supplied. Upstream's `applyEvaluate` matches the runtime against
        // `BuiltinExpectArgument` and otherwise throws UnexpectedBuiltinTermArgumentMachineError
        // *at this apply* (Cek/Internal.hs `applyEvaluate`). Collecting the argument and only
        // noticing at saturation — or, for a never-saturated builtin, at halt — let a mis-forced
        // builtin be discarded unchecked and the script succeed. Checked before `withArg` so the
        // error is raised where upstream raises it, whatever happens to the value afterwards.
        var builtin = app.builtin();
        var args = app.args();
        var f = app.forces();
        int reqForces = requiredForceCount(builtin);
        if (f != reqForces) {
          yield new CekState.Error(
              "Builtin "
                  + builtin.name()
                  + " requires "
                  + reqForces
                  + " force(s) before its arguments but got "
                  + f);
        }
        if (args.size() + 1 != builtin.arity()) {
          // Still unsaturated (or over-applied, which the machine carries as before): collect the
          // argument onto the existing value without allocating a throwaway intermediate.
          yield new CekState.Returning(app.withArg(arg));
        }
        // Saturated: evaluate directly from the collected prefix plus the final argument,
        // without materialising the final argument list (see evalSaturated).
        try {
          CekValue r =
              evalSaturated(builtin, (BuiltinArgs) args, arg, costModel, new SaturatedArgs());
          if (TRACE) {
            traceBuiltin(builtin, (BuiltinArgs) args, arg, r);
          }
          yield new CekState.Returning(r);
        } catch (CostModel.BudgetExhausted e) {
          // A builtin's cost is charged inside evalBuiltin (before it allocates — U-5), so the
          // overrun surfaces here. Budget exhaustion is NOT a builtin failure: re-throw so it
          // propagates out of the CEK loop as BudgetExhausted (its documented contract), exactly
          // as a per-step overrun in addTermCost does — never masked as a generic "Builtin
          // failed".
          throw e;
        } catch (PrefixTemplate.LogCapExceeded e) {
          // A recording abort, not a script verdict (HC35): rethrowBuiltin passes it through so the
          // recording caller falls back; masking it as a builtin failure here would break that
          // contract on this stepper.
          throw e;
        } catch (CekException e) {
          // Already mapped by evalSaturated's builtin-failure mapping: carry the message as-is
          // instead of wrapping it a second time.
          yield new CekState.Error(e.getMessage());
        } catch (UnsupportedOperationException e) {
          yield new CekState.Error("Builtin not implemented: " + builtin.name());
        } catch (RuntimeException e) {
          yield new CekState.Error("Builtin " + builtin.name() + " failed: " + e.getMessage());
        }
      }

      default ->
          new CekState.Error("Cannot apply value of type: " + fun.getClass().getSimpleName());
    };
  }

  /** Diagnostic flag: when {@code -Dcardano.bean.cek.trace=true}, log each saturated builtin. */
  private static final boolean TRACE = Boolean.getBoolean("cardano.bean.cek.trace");

  /**
   * Wave 9 Phase 1 instrumentation gate: when {@code -Dcardano.bean.uplc.profile=true}, evaluation
   * runs on the {@code runCoreProfiled} twin, whose {@code UplcProfile} hooks record into the
   * thread-confined window collector. Production {@code runCore} carries no profiling branches at
   * all: the JIT eliminates dead branches at runtime, but their bytecodes still count against the
   * C2 inline budgets, so the graphs are separated at entry instead.
   */
  private static final boolean PROFILE = UplcProfile.ENABLED;

  /**
   * When tracing is enabled, log a saturated builtin application and its result to stderr — the
   * tail of this trace (before an {@code Encountered error term}) localises an eval divergence
   * against the canonical evaluator (which succeeds on the same script+context). No-op otherwise.
   */
  private static void traceBuiltin(
      UplcAst.BuiltinFunction b, BuiltinArgs prefix, CekValue last, CekValue result) {
    if (!TRACE) {
      return;
    }
    StringBuilder sb = new StringBuilder(b.name()).append('(');
    int total = prefix.size() + 1;
    for (int i = 0; i < total; i++) {
      if (i > 0) {
        sb.append(", ");
      }
      sb.append(valueSummary(satArg(prefix, last, i)));
    }
    sb.append(") = ").append(valueSummary(result));
    LOG.log(System.Logger.Level.WARNING, "[cek] " + sb);
  }

  private static String valueSummary(CekValue v) {
    if (v instanceof CekValue.Con(var c)) {
      return switch (c) {
        case UplcAst.Const.BoolValue(var b) -> "Bool " + b;
        case UplcAst.Const.IntegerValue(var n) -> "Int " + n;
        case UplcAst.Const.ByteStringValue(var bs) -> "Bytes[" + bs.length + "] " + hexPrefix(bs);
        case UplcAst.Const.DataValue dv ->
            dv.isNode()
                ? "Data[node " + dv.kind() + "]"
                : "Data[" + dv.cbor().length + "] " + hexPrefix(dv.cbor());
        case UplcAst.Const.StringValue(var s) -> "String \"" + s + "\"";
        default -> c.getClass().getSimpleName();
      };
    }
    return v.getClass().getSimpleName();
  }

  private static String hexPrefix(byte[] b) {
    int n = Math.min(b.length, 24);
    String s = java.util.HexFormat.of().formatHex(b, 0, n);
    return b.length > n ? s + ".." : s;
  }

  /**
   * Evaluate a saturated builtin application without allocating the final argument list: the
   * already-collected {@code prefix} (arity&nbsp;&minus;&nbsp;1 arguments) plus the just-returned
   * {@code last} argument are validated and exposed through the caller-provided {@code scratch}
   * view, so neither a {@link BuiltinArgs} append nor an argument-list copy is allocated on the hot
   * path. Behaviour — validation failures, cost charges, denotations, budgets — is identical to
   * evaluating the materialised argument list.
   */
  /**
   * Reusable view over one saturated builtin application's constants. The machine fills it from the
   * collected prefix plus the final argument on every saturated call and hands it to the cost model
   * and the denotation, which only read it for the duration of the call: no per-call allocation, no
   * retained state. A single instance is reused for a whole evaluation (which never re-enters a
   * builtin denotation); the stepper path uses a fresh instance per call.
   */
  static final class SaturatedArgs extends AbstractList<UplcAst.Const> implements RandomAccess {
    private UplcAst.Const[] slots = new UplcAst.Const[8];
    private int n;

    /**
     * Fill with the constants of {@code prefix} plus {@code last}, validating each is a {@code Con}
     * first. The failure matches the old per-element unwrap exactly (first non-constant argument
     * wins, same message).
     */
    private static CekException nonConstArg(CekValue v) {
      return new CekException(
          "Builtin argument must be a constant, got " + v.getClass().getSimpleName());
    }

    void setChecked(BuiltinArgs prefix, CekValue last, int total) {
      if (total > slots.length) {
        slots = new UplcAst.Const[total];
      }
      for (int i = 0, m = prefix.size(); i < m; i++) {
        CekValue v = prefix.get(i);
        if (!(v instanceof CekValue.Con c)) {
          throw nonConstArg(v);
        }
        slots[i] = c.value();
      }
      if (!(last instanceof CekValue.Con c)) {
        throw nonConstArg(last);
      }
      slots[total - 1] = c.value();
      n = total;
    }

    private static UplcAst.Const unwrapConst(CekValue v) {
      if (v instanceof CekValue.Con c) {
        return c.value();
      }
      throw nonConstArg(v);
    }

    void setChecked2(CekValue a0, CekValue a1) {
      slots[0] = unwrapConst(a0);
      slots[1] = unwrapConst(a1);
      n = 2;
    }

    /**
     * Fill with a single already-unwrapped constant for the direct unary builtin path. The caller
     * established the argument is a {@code Con}; no per-element validation remains.
     */
    void setChecked1(UplcAst.Const arg) {
      slots[0] = arg;
      n = 1;
    }

    @Override
    public UplcAst.Const get(int index) {
      if (index < 0 || index >= n) {
        throw new IndexOutOfBoundsException(index);
      }
      return slots[index];
    }

    @Override
    public int size() {
      return n;
    }
  }

  /** The {@code index}-th saturated argument: an element of {@code prefix}, or {@code last}. */
  private static CekValue satArg(BuiltinArgs prefix, CekValue last, int index) {
    return index < prefix.size() ? prefix.get(index) : last;
  }

  /**
   * Dispatching compatibility entry for the reference/step tier (see {@link
   * CekErrors#callSaturated}): windowed runs delegate to the cold {@link #evalSaturatedProfiled}
   * twin so profiling keeps its attribution; production {@link #runCore} calls the nine-argument
   * production body directly.
   */
  static CekValue evalSaturated(
      UplcAst.BuiltinFunction builtin,
      BuiltinArgs prefix,
      CekValue last,
      CostModel costModel,
      SaturatedArgs scratch) {
    final UplcProfile.Collector prof = PROFILE ? UplcProfile.current() : null;
    if (prof != null) {
      return evalSaturatedProfiled(
          builtin, prefix, null, last, costModel, scratch, true, 0L, 0L, prof);
    }
    return evalSaturated(builtin, prefix, null, last, costModel, scratch, true, 0L, 0L);
  }

  /**
   * The eight single-argument accessors with a direct unary execution path (Slice 2a: the pair/list
   * accessors; Slice 2b: the Data accessors). None is special, none has integer or bytestring
   * bounds, none is variant-sensitive, and all take exactly one force or none — so the only
   * per-call inputs are the builtin identity and the single constant.
   */
  private static boolean isUnaryFastBuiltin(UplcAst.BuiltinFunction builtin) {
    return switch (builtin) {
      case HEAD_LIST,
          TAIL_LIST,
          NULL_LIST,
          FST_PAIR,
          SND_PAIR,
          UN_CONSTR_DATA,
          UN_MAP_DATA,
          UN_B_DATA,
          UN_LIST_DATA,
          UN_I_DATA,
          I_DATA,
          B_DATA ->
          true;
      default -> false;
    };
  }

  /**
   * Shared single-constant denotation for the direct unary path: the same helpers the generic
   * {@link Builtins#evaluateBuiltin} dispatches to, without the giant switch, the argument-count
   * check and the list getters. Unreachable for any other builtin (the caller selects).
   */
  private static UplcAst.Const evalUnaryDenotation(
      UplcAst.BuiltinFunction builtin, UplcAst.Const arg) {
    return switch (builtin) {
      case HEAD_LIST -> Builtins.headListOf(arg);
      case TAIL_LIST -> Builtins.tailListOf(arg);
      case NULL_LIST -> Builtins.nullListOf(arg);
      case FST_PAIR -> Builtins.fstPairOf(arg);
      case SND_PAIR -> Builtins.sndPairOf(arg);
      case UN_CONSTR_DATA -> BuiltinData.unConstrDataOf(arg);
      case UN_MAP_DATA -> BuiltinData.unMapDataOf(arg);
      case UN_B_DATA -> BuiltinData.unBDataOf(arg);
      case UN_LIST_DATA -> BuiltinData.unListDataOf(arg);
      case UN_I_DATA -> BuiltinData.unIDataOf(arg);
      case I_DATA -> BuiltinData.iDataOf(arg);
      case B_DATA -> BuiltinData.bDataOf(arg);
      default -> throw new IllegalStateException("not a direct unary builtin: " + builtin);
    };
  }

  /**
   * Direct execution path for the hottest 2-argument integer and bytestring builtins when both
   * arguments are small constants and tallying/recording is off: charges exact builtin cost from
   * precomputed argument sizes before executing, bypassing {@link SaturatedArgs} and the generic
   * {@link Builtins#evaluateBuiltin} switch. Returns {@code null} to fall back to the generic path
   * for big integers (>62 bits), huge bytestrings (>65,536 bytes), non-matching types, or other
   * builtins.
   */
  private static CekValue evalSaturatedBinaryFast(
      UplcAst.BuiltinFunction builtin,
      CekValue v0,
      CekValue v1,
      CostModel costModel,
      boolean fSlow,
      long fCpu,
      long fMem) {
    if (!(v0 instanceof CekValue.Con c0) || !(v1 instanceof CekValue.Con c1)) {
      return null;
    }
    UplcAst.Const a0 = c0.value();
    UplcAst.Const a1 = c1.value();
    switch (builtin) {
      case ADD_INTEGER,
          SUBTRACT_INTEGER,
          EQUALS_INTEGER,
          LESS_THAN_INTEGER,
          LESS_THAN_EQUALS_INTEGER -> {
        if (!(a0 instanceof UplcAst.Const.IntegerValue iv0)
            || !(a1 instanceof UplcAst.Const.IntegerValue iv1)) {
          return null;
        }
        java.math.BigInteger bi0 = iv0.rawValue();
        java.math.BigInteger bi1 = iv1.rawValue();
        if (bi0.bitLength() > 62 || bi1.bitLength() > 62) {
          return null;
        }
        if (!fSlow) {
          costModel.fusedFlush(fCpu, fMem);
        }
        try {
          costModel.addBuiltinCostSized2(builtin, 1L, 1L);
        } catch (RuntimeException e) {
          throw rethrowBuiltin(builtin, e);
        }
        long x = bi0.longValue();
        long y = bi1.longValue();
        return switch (builtin) {
          case ADD_INTEGER ->
              CekValue.Con.ofBuiltinResultUnprofiled(UplcAst.Const.IntegerValue.of(x + y));
          case SUBTRACT_INTEGER ->
              CekValue.Con.ofBuiltinResultUnprofiled(UplcAst.Const.IntegerValue.of(x - y));
          case EQUALS_INTEGER -> x == y ? CekValue.Con.TRUE : CekValue.Con.FALSE;
          case LESS_THAN_INTEGER -> x < y ? CekValue.Con.TRUE : CekValue.Con.FALSE;
          default -> x <= y ? CekValue.Con.TRUE : CekValue.Con.FALSE;
        };
      }
      case EQUALS_BYTESTRING -> {
        if (BuiltinCostModel.RCA_BSDUMP
            || !(a0 instanceof UplcAst.Const.ByteStringValue bs0)
            || !(a1 instanceof UplcAst.Const.ByteStringValue bs1)) {
          return null;
        }
        byte[] b0 = bs0.bytes();
        byte[] b1 = bs1.bytes();
        if (b0.length > Builtins.MAX_BOUND_BYTE_STRING
            || b1.length > Builtins.MAX_BOUND_BYTE_STRING) {
          return null;
        }
        if (!fSlow) {
          costModel.fusedFlush(fCpu, fMem);
        }
        try {
          costModel.addBuiltinCostSized2(
              builtin, ExMemory.byteStringWords(b0.length), ExMemory.byteStringWords(b1.length));
        } catch (RuntimeException e) {
          throw rethrowBuiltin(builtin, e);
        }
        return Arrays.equals(b0, b1) ? CekValue.Con.TRUE : CekValue.Con.FALSE;
      }
      default -> {
        return null;
      }
    }
  }

  /**
   * Direct execution of one saturated unary builtin call: charge the single constant through the
   * active cost model, run the shared single-constant denotation, wrap the result. The hot body
   * stays minimal (no profiling timers or counters) so HotSpot C2 inlines it into {@link
   * #evalSaturated}; the profiled route calls the cold {@link #evalSaturatedUnaryProfiled}
   * directly, whose phase accounting (validation/charge/denotation/wrap) and sampled durations
   * match the generic path exactly.
   */
  private static CekValue evalSaturatedUnary(
      UplcAst.BuiltinFunction builtin,
      UplcAst.Const arg,
      CostModel costModel,
      SaturatedArgs scratch,
      boolean fSlow,
      long fCpu,
      long fMem) {
    if (!fSlow) {
      costModel.fusedFlush(fCpu, fMem);
    }
    try {
      scratch.setChecked1(arg);
      costModel.addBuiltinCost(builtin, scratch);
      return CekValue.Con.ofBuiltinResult(evalUnaryDenotation(builtin, arg));
    } catch (RuntimeException e) {
      throw rethrowBuiltin(builtin, e);
    }
  }

  /**
   * Cold profiled twin of {@link #evalSaturatedUnary}: the same charge → validate/execute → wrap
   * order and the same failure mapping, with per-(builtin, route) call/route/sampling decisions,
   * sampled durations and failure attribution. Never on the hot path.
   */
  private static CekValue evalSaturatedUnaryProfiled(
      UplcAst.BuiltinFunction builtin,
      UplcAst.Const arg,
      CostModel costModel,
      SaturatedArgs scratch,
      boolean fSlow,
      long fCpu,
      long fMem,
      UplcProfile.Collector prof,
      int ord,
      boolean sampled) {
    // Failure-classification phase for the catch below: 0 arg-prep, 1 charge, 2 denotation,
    // 3 result wrapping — the same numbering the generic path reports.
    int phase = 0;
    if (!fSlow) {
      costModel.fusedFlush(fCpu, fMem);
    }
    try {
      // The single-constant scratch view carries the argument to the cost model with the same
      // sizes the generic path's size-1 view would (a size-1 list holding this constant).
      // Timed with the same sampling decision as charge, denotation and result wrapping.
      long tPrep = sampled ? System.nanoTime() : 0L;
      try {
        scratch.setChecked1(arg);
      } finally {
        if (sampled) {
          prof.builtinArgPrepNs[ord] += System.nanoTime() - tPrep;
          prof.builtinArgPrepSamples[ord]++;
        }
      }
      if (prof != null) {
        prof.builtinChargeStarted[ord]++;
      }
      phase = 1;
      long tCharge = sampled ? System.nanoTime() : 0L;
      try {
        costModel.addBuiltinCost(builtin, scratch);
      } finally {
        if (sampled) {
          prof.builtinChargeNs[ord] += System.nanoTime() - tCharge;
          prof.builtinChargeSamples[ord]++;
        }
      }
      if (prof != null) {
        prof.builtinChargeSucceeded[ord]++;
        prof.builtinDenotationStarted[ord]++;
      }
      phase = 2;
      long tDenotation = sampled ? System.nanoTime() : 0L;
      UplcAst.Const result;
      try {
        result = evalUnaryDenotation(builtin, arg);
      } finally {
        if (sampled) {
          prof.builtinDenotationNs[ord] += System.nanoTime() - tDenotation;
          prof.builtinDenotationSamples[ord]++;
        }
      }
      if (prof != null) {
        prof.builtinDenotationSucceeded[ord]++;
      }
      phase = 3;
      long tWrap = sampled ? System.nanoTime() : 0L;
      try {
        return CekValue.Con.ofBuiltinResult(result);
      } finally {
        if (sampled) {
          prof.builtinWrapNs[ord] += System.nanoTime() - tWrap;
          prof.builtinWrapSamples[ord]++;
        }
      }
    } catch (RuntimeException e) {
      if (prof != null) {
        switch (phase) {
          case 0 -> prof.builtinFailedValidation[ord]++;
          case 1 -> prof.builtinFailedCharge[ord]++;
          case 2 -> prof.builtinFailedDenotation[ord]++;
          default -> prof.builtinFailedWrap[ord]++;
        }
      }
      throw rethrowBuiltin(builtin, e);
    }
  }

  /**
   * Dispatching entry for the profiled graphs: windowed runs delegate to the cold {@link
   * #evalSaturatedProfiled} twin, window-less runs take the production body. Used by {@link
   * #runCoreProfiled} and {@link #applyUnsaturatedBuiltinProfiled}; production code calls {@link
   * #evalSaturated} directly.
   */
  private static CekValue evalSaturatedDispatched(
      UplcAst.BuiltinFunction builtin,
      BuiltinArgs prefix,
      CekValue arg0,
      CekValue last,
      CostModel costModel,
      SaturatedArgs scratch,
      boolean fSlow,
      long fCpu,
      long fMem) {
    final UplcProfile.Collector prof = PROFILE ? UplcProfile.current() : null;
    if (prof != null) {
      return evalSaturatedProfiled(
          builtin, prefix, arg0, last, costModel, scratch, fSlow, fCpu, fMem, prof);
    }
    return evalSaturated(builtin, prefix, arg0, last, costModel, scratch, fSlow, fCpu, fMem);
  }

  /**
   * Saturated-builtin entry point for the fused fast path in {@code runCore}. Holds the
   * fused-totals flush and the builtin-failure mapping out of line so {@code runCore} inlines only
   * a small static call ({@link #invokeSaturated}, {@link #invokeSaturated2}) and C2 compiles this
   * body as a standalone method instead of inlining its exception regions into the driver loop.
   */
  static CekValue evalSaturated(
      UplcAst.BuiltinFunction builtin,
      BuiltinArgs prefix,
      CekValue arg0,
      CekValue last,
      CostModel costModel,
      SaturatedArgs scratch,
      boolean fSlow,
      long fCpu,
      long fMem) {
    // Slice 2 direct unary fast path (2a: pair/list accessors; 2b: Data accessors): an
    // arity-1 builtin with an empty prefix saturates on the single argument in `last`, so no
    // partial BuiltinApp/BuiltinArgs allocation exists to remove — the candidate overhead is
    // the special-builtin switch, the scratch view setup, the giant denotation switch and the
    // list getters. This path validates the single constant, charges it through the active
    // cost model and calls the shared single-constant helpers instead — same order (reject
    // non-Con, charge, validate/execute, wrap), same failures, same budgets. Non-constant
    // arguments fall through to the generic path, which raises the identical error; every
    // other builtin and every null-model (counting) call stays on the generic path. A null
    // profile selects the minimal hot body of evalSaturatedUnary, which C2 inlines here.
    if (prefix != null
        && arg0 == null
        && prefix.size() == 0
        && builtin.arity() == 1
        && isUnaryFastBuiltin(builtin)
        && costModel != null
        && last instanceof CekValue.Con c) {
      return evalSaturatedUnary(builtin, c.value(), costModel, scratch, fSlow, fCpu, fMem);
    }
    if (builtin.arity() == 2 && costModel != null && !costModel.fusedTallying()) {
      CekValue v0 = prefix == null ? arg0 : (prefix.size() == 1 ? prefix.get(0) : null);
      if (v0 != null) {
        CekValue fastBin = evalSaturatedBinaryFast(builtin, v0, last, costModel, fSlow, fCpu, fMem);
        if (fastBin != null) {
          return fastBin;
        }
      }
    }
    if (!fSlow && costModel != null) {
      costModel.fusedFlush(fCpu, fMem);
    }
    try {
      // The "special" builtins below may return non-constant values (a branch,
      // a function, the second argument), so they bypass the generic
      // const-argument path that charges builtin cost. Each is constant_cost in
      // the cost model, so its cost is independent of argument sizes and is safe to
      // charge here from an EMPTY argument-size vector.
      //
      // PLUTUS-5 — make that constant_cost assumption explicit and fail LOUDLY. A
      // non-constant cost function evaluated on an empty size vector indexes sizes[i]
      // out of range, which would otherwise surface as an opaque
      // ArrayIndexOutOfBoundsException deep in the cost model. If a future model
      // change (or a new entry added to isSpecialBuiltin) makes a special builtin
      // size-dependent, convert that into a clear invariant violation here instead.
      // The try/catch is free on the happy path (constant_cost never throws), so the
      // hot path stays cheap.
      //
      // A null prefix is the fused 2-arg path (see invokeSaturated2): both arguments
      // arrive directly and the prefix copy is skipped. The special-builtin switch is
      // skipped too: both 2-arg fusion probes (fusedApplyBuiltin2, fusedBuiltin2) reject
      // special builtins, so this path never meets one — exactly as the old
      // invokeSaturated2 body, which went straight to the generic const-argument path.
      if (prefix != null) {
        int total = prefix.size() + 1;
        if (costModel != null && isSpecialBuiltin(builtin)) {
          // PLUTUS-5 — the constant_cost assumption is explicit and fails LOUDLY (see the
          // block comment above): a size-dependent cost function surfaces as an invariant
          // violation here instead of an opaque out-of-range index deep in the cost model.
          try {
            costModel.addBuiltinCost(builtin, List.of());
          } catch (IndexOutOfBoundsException e) {
            throw new IllegalStateException(
                "special builtin "
                    + builtin
                    + " has a size-dependent cost function but is charged with an empty size"
                    + " vector; the constant_cost invariant for the special-builtin set"
                    + " (isSpecialBuiltin) is violated — route it through the generic"
                    + " const-argument cost path instead",
                e);
          }
        }
        switch (builtin) {
          // ifThenElse: select branch (returns Delayed, caller forces it)
          case IF_THEN_ELSE -> {
            if (total != 3) throw new CekException("ifThenElse expects 3 args");
            boolean cond =
                switch (satArg(prefix, last, 0)) {
                  case CekValue.Con(UplcAst.Const.BoolValue(var b)) -> b;
                  default -> throw new CekException("ifThenElse condition must be BoolValue");
                };
            return cond ? satArg(prefix, last, 1) : satArg(prefix, last, 2);
          }
          // chooseUnit: the second argument is returned as-is (may be non-constant)
          case CHOOSE_UNIT -> {
            if (total != 2) throw new CekException("chooseUnit expects 2 args");
            UplcAst.Const u = forceToConst(satArg(prefix, last, 0));
            if (!(u instanceof UplcAst.Const.UnitValue))
              throw new CekException("chooseUnit first arg must be unit");
            return satArg(prefix, last, 1);
          }
          // trace: Text -> a -> a (Builtins.hs:1623). The first argument is unlifted as a string;
          // the second is returned as-is (may be non-constant). The message goes to the model's
          // trace log when one is collected (HC31, CostModel#collectTraces: upstream Verbose); by
          // default nothing is recorded (Quiet, the mode that decides validity).
          case TRACE -> {
            if (total != 2) throw new CekException("trace expects 2 args");
            UplcAst.Const msg = forceToConst(satArg(prefix, last, 0));
            if (!(msg instanceof UplcAst.Const.StringValue text))
              throw new CekException("trace first arg must be string");
            if (costModel != null) {
              costModel.emitTrace(text.value()); // HC31: after the charge, as upstream emits
            }
            return satArg(prefix, last, 1);
          }
          // chooseList: may have non-constant arguments
          case CHOOSE_LIST -> {
            if (total != 3) throw new CekException("chooseList expects 3 args");
            var list = forceToConst(satArg(prefix, last, 0));
            if (!(list instanceof UplcAst.Const.ProtoList))
              throw new CekException("chooseList first arg must be list");
            var pList = (UplcAst.Const.ProtoList) list;
            if (pList.elements().isEmpty()) return satArg(prefix, last, 1); // nil case
            return satArg(prefix, last, 2); // cons case
          }
          // chooseData: may have non-constant arguments (case functions)
          case CHOOSE_DATA -> {
            if (total != 6) throw new CekException("chooseData expects 6 args");
            var data = forceToConst(satArg(prefix, last, 0));
            // Upstream (IntersectMBO/plutus@252301cbb76fab8b764f26338e9c0682275b05a4,
            // plutus-core/plutus-core/src/PlutusCore/Default/Builtins.hs:1724-1734) types this
            // builtin
            // as `chooseDataDenotation :: Data -> a -> a -> a -> a -> a -> a` — the first argument
            // is
            // unlifted AS Data. A constant that is not of the `data` universe fails unlifting,
            // which
            // is
            // a BuiltinResult error, i.e. evaluation failure. Every sibling choice builtin already
            // enforces this (CHOOSE_UNIT above, CHOOSE_LIST below); chooseData must too, rather
            // than
            // silently defaulting to the Constr branch (BEAN-AR-20260818-06).
            if (!(data instanceof UplcAst.Const.DataValue dv))
              throw new CekException("chooseData first arg must be Data");
            // Classify by the *Plutus* Data shape, not the raw CBOR major type. The earlier inline
            // classifier routed ALL major-type-6 values (including bignums 0xC2/0xC3 = CBOR tag
            // 2/3)
            // to the Constr branch — but a bignum is a Plutus Integer, so `unConstrData` on it
            // failed
            // "not a constructor (tag 2)". `Builtins.classifyData` reads the CBOR tag and maps tag
            // 2/3
            // → integer, the Constr tags (121-127 / 1280-1400 / 102) → constr. Its return value IS
            // the
            // branch index: 1=Constr, 2=Map, 3=List, 4=Integer, 5=ByteString — so the args layout
            // [data, fConstr, fMap, fList, fInteger, fByteString] = args[0..5] maps directly (this
            // is
            // exactly how the shadowed Builtins.chooseData routes). See
            // lode/research/plutus/choosedata-bignum-misclassify.md. classifyData itself now throws
            // (rather than defaulting) on a CBOR shape that isn't one of the five real Data
            // constructors — see BuiltinCbor.classifyData.
            return satArg(prefix, last, DataNodes.classify(dv));
          }
          default -> {
            // not special — fall through to the generic const-argument path below
          }
        }
        // Validate and expose the constants through the reusable scratch view in a single pass:
        // no per-argument ArrayList, no per-constant copy, no per-call view allocation. The failure
        // matches the old per-element unwrap exactly (first non-constant argument wins).
        scratch.setChecked(prefix, last, total);
      } else {
        scratch.setChecked2(arg0, last);
      }
      List<UplcAst.Const> constArgs = scratch;
      // U-5: charge the builtin's cost BEFORE executing it. The cost is a function of the (already
      // forced) input arg sizes, so it is known here; charging first means a builtin whose result
      // would exceed the budget throws BudgetExhausted before materializing that (potentially
      // large)
      // result on the heap — closing the allocate-then-charge gap and matching the reference
      // machine's
      // charge-then-execute order. (lode/research/fuzzing/uplc-attack-surface.md U-5.) The total
      // spend
      // for a successful evaluation is unchanged.
      //
      // Known failure-class divergence (HC32, kept): this charge, and the special builtins'
      // constant charge above, precede argument unlifting. Upstream unlifts first and charges
      // mempty when unlifting fails (Builtin/Meaning.hs toMonoF, plutus d42f3e6897:234-248), so
      // with a nearly spent budget and an ill-typed argument bean reports BudgetExhausted where
      // upstream reports the unlifting error. Both are a phase-2 failure; a success is charged
      // identically. See CostModel's class note (HC30) for the same class of difference.
      if (costModel != null) {
        costModel.addBuiltinCost(builtin, constArgs);
      }
      // Thread the active model's builtin-semantics variant into the denotation: variant-sensitive
      // builtins (currently consByteString — wrap mod 256 under PlutusV1/V2 vs strict under
      // PlutusV3)
      // must use the variant the chain evaluated under. A null cost model (the bare conformance/
      // counting path) defaults to the strict variant E, exactly as the variant-less entry does.
      CostModelFromFlat.CostModelTemplate variant =
          costModel != null
              ? costModel.semanticsVariant()
              : CostModelFromFlat.CostModelTemplate.VARIANT_E;
      UplcAst.Const result = Builtins.evaluateBuiltin(builtin, constArgs, variant);
      return CekValue.Con.ofBuiltinResult(result);
    } catch (RuntimeException e) {
      throw rethrowBuiltin(builtin, e);
    }
  }

  /**
   * Cold profiled twin of {@link #evalSaturated}: the same saturated-builtin semantics with
   * per-(builtin, route) call/route/sampling decisions, sampled durations and failure attribution.
   * Never on the hot path: {@link #evalSaturated} delegates here only when a profile window is
   * installed.
   */
  private static CekValue evalSaturatedProfiled(
      UplcAst.BuiltinFunction builtin,
      BuiltinArgs prefix,
      CekValue arg0,
      CekValue last,
      CostModel costModel,
      SaturatedArgs scratch,
      boolean fSlow,
      long fCpu,
      long fMem,
      UplcProfile.Collector prof) {
    final int ord = builtin.ordinal();
    final int route =
        prefix == null
            ? UplcProfile.ROUTE_DIRECT2
            : UplcProfile.routeForPrefixTotal(prefix.size() + 1);
    prof.builtinCalls[ord]++;
    prof.builtinRoute[ord][route]++;
    final boolean sampled = prof.nextSampled(ord, route);
    // Slice 2 direct unary fast path (2a: pair/list accessors; 2b: Data accessors): the same
    // gate as the hot path, but the profiled call records preparation/charge/denotation/wrap
    // attribution through evalSaturatedUnaryProfiled.
    if (prefix != null
        && arg0 == null
        && prefix.size() == 0
        && builtin.arity() == 1
        && isUnaryFastBuiltin(builtin)
        && costModel != null
        && last instanceof CekValue.Con c) {
      return evalSaturatedUnaryProfiled(
          builtin, c.value(), costModel, scratch, fSlow, fCpu, fMem, prof, ord, sampled);
    }
    // Failure-classification phase for the catch below: 0 validation, 1 charge, 2 denotation.
    int phase = 0;
    if (!fSlow && costModel != null) {
      costModel.fusedFlush(fCpu, fMem);
    }
    try {
      // The "special" builtins below may return non-constant values (a branch,
      // a function, the second argument), so they bypass the generic
      // const-argument path that charges builtin cost. Each is constant_cost in
      // the cost model, so its cost is independent of argument sizes and is safe to
      // charge here from an EMPTY argument-size vector.
      //
      // PLUTUS-5 — make that constant_cost assumption explicit and fail LOUDLY. A
      // non-constant cost function evaluated on an empty size vector indexes sizes[i]
      // out of range, which would otherwise surface as an opaque
      // ArrayIndexOutOfBoundsException deep in the cost model. If a future model
      // change (or a new entry added to isSpecialBuiltin) makes a special builtin
      // size-dependent, convert that into a clear invariant violation here instead.
      // The try/catch is free on the happy path (constant_cost never throws), so the
      // hot path stays cheap.
      //
      // A null prefix is the fused 2-arg path (see invokeSaturated2): both arguments
      // arrive directly and the prefix copy is skipped. The special-builtin switch is
      // skipped too: both 2-arg fusion probes (fusedApplyBuiltin2, fusedBuiltin2) reject
      // special builtins, so this path never meets one — exactly as the old
      // invokeSaturated2 body, which went straight to the generic const-argument path.
      if (prefix != null) {
        int total = prefix.size() + 1;
        if (costModel != null && isSpecialBuiltin(builtin)) {
          prof.builtinChargeStarted[ord]++;
          // A charge failure (e.g. a budget exhausted by the constant cost) must classify
          // as failedCharge, not failedValidation. Set the phase before charging, and record
          // the sampled duration even when the charge throws.
          phase = 1;
          long tCharge0 = sampled ? System.nanoTime() : 0L;
          try {
            costModel.addBuiltinCost(builtin, List.of());
          } catch (IndexOutOfBoundsException e) {
            throw new IllegalStateException(
                "special builtin "
                    + builtin
                    + " has a size-dependent cost function but is charged with an empty size"
                    + " vector; the constant_cost invariant for the special-builtin set"
                    + " (isSpecialBuiltin) is violated — route it through the generic"
                    + " const-argument cost path instead",
                e);
          } finally {
            if (sampled) {
              prof.builtinChargeNs[ord] += System.nanoTime() - tCharge0;
              prof.builtinChargeSamples[ord]++;
            }
          }
          prof.builtinChargeSucceeded[ord]++;
          // Special-builtin branch selection is O(1) control flow, not a denotation call:
          // charge counts cover specials; selection failures classify as denotation-side.
          phase = 2;
        }
        switch (builtin) {
          // ifThenElse: select branch (returns Delayed, caller forces it)
          case IF_THEN_ELSE -> {
            if (total != 3) throw new CekException("ifThenElse expects 3 args");
            boolean cond =
                switch (satArg(prefix, last, 0)) {
                  case CekValue.Con(UplcAst.Const.BoolValue(var b)) -> b;
                  default -> throw new CekException("ifThenElse condition must be BoolValue");
                };
            return cond ? satArg(prefix, last, 1) : satArg(prefix, last, 2);
          }
          // chooseUnit: the second argument is returned as-is (may be non-constant)
          case CHOOSE_UNIT -> {
            if (total != 2) throw new CekException("chooseUnit expects 2 args");
            UplcAst.Const u = forceToConst(satArg(prefix, last, 0));
            if (!(u instanceof UplcAst.Const.UnitValue))
              throw new CekException("chooseUnit first arg must be unit");
            return satArg(prefix, last, 1);
          }
          // trace: Text -> a -> a (Builtins.hs:1623). The first argument is unlifted as a string;
          // the second is returned as-is (may be non-constant). The message goes to the model's
          // trace log when one is collected (HC31, CostModel#collectTraces: upstream Verbose); by
          // default nothing is recorded (Quiet, the mode that decides validity).
          case TRACE -> {
            if (total != 2) throw new CekException("trace expects 2 args");
            UplcAst.Const msg = forceToConst(satArg(prefix, last, 0));
            if (!(msg instanceof UplcAst.Const.StringValue text))
              throw new CekException("trace first arg must be string");
            if (costModel != null) {
              costModel.emitTrace(text.value()); // HC31: after the charge, as upstream emits
            }
            return satArg(prefix, last, 1);
          }
          // chooseList: may have non-constant arguments
          case CHOOSE_LIST -> {
            if (total != 3) throw new CekException("chooseList expects 3 args");
            var list = forceToConst(satArg(prefix, last, 0));
            if (!(list instanceof UplcAst.Const.ProtoList))
              throw new CekException("chooseList first arg must be list");
            var pList = (UplcAst.Const.ProtoList) list;
            if (pList.elements().isEmpty()) return satArg(prefix, last, 1); // nil case
            return satArg(prefix, last, 2); // cons case
          }
          // chooseData: may have non-constant arguments (case functions)
          case CHOOSE_DATA -> {
            if (total != 6) throw new CekException("chooseData expects 6 args");
            var data = forceToConst(satArg(prefix, last, 0));
            // Upstream types this as `chooseDataDenotation :: Data -> a -> ...` — the first
            // argument is unlifted AS Data; a non-Data constant is an evaluation failure
            // (BEAN-AR-20260818-06). Classify by the *Plutus* Data shape via
            // Builtins.classifyData (see lode/research/plutus/choosedata-bignum-misclassify.md).
            if (!(data instanceof UplcAst.Const.DataValue dv))
              throw new CekException("chooseData first arg must be Data");
            return satArg(prefix, last, DataNodes.classify(dv));
          }
          default -> {
            // not special — fall through to the generic const-argument path below
          }
        }
        // Validate and expose the constants through the reusable scratch view in a single pass:
        // no per-argument ArrayList, no per-constant copy, no per-call view allocation. The failure
        // matches the old per-element unwrap exactly (first non-constant argument wins).
        // Argument preparation is timed with the same sampling decision as charge, denotation
        // and result wrapping; its failures stay validation failures.
        long tPrep = sampled ? System.nanoTime() : 0L;
        try {
          scratch.setChecked(prefix, last, total);
        } finally {
          if (sampled) {
            prof.builtinArgPrepNs[ord] += System.nanoTime() - tPrep;
            prof.builtinArgPrepSamples[ord]++;
          }
        }
      } else {
        long tPrep = sampled ? System.nanoTime() : 0L;
        try {
          scratch.setChecked2(arg0, last);
        } finally {
          if (sampled) {
            prof.builtinArgPrepNs[ord] += System.nanoTime() - tPrep;
            prof.builtinArgPrepSamples[ord]++;
          }
        }
      }
      List<UplcAst.Const> constArgs = scratch;
      // U-5: charge the builtin's cost BEFORE executing it (see
      // lode/research/fuzzing/uplc-attack-surface.md). The total spend for a successful evaluation
      // is unchanged.
      prof.builtinChargeStarted[ord]++;
      phase = 1;
      long tCharge1 = sampled ? System.nanoTime() : 0L;
      try {
        if (costModel != null) {
          costModel.addBuiltinCost(builtin, constArgs);
        }
      } finally {
        if (sampled) {
          prof.builtinChargeNs[ord] += System.nanoTime() - tCharge1;
          prof.builtinChargeSamples[ord]++;
        }
      }
      prof.builtinChargeSucceeded[ord]++;
      prof.builtinDenotationStarted[ord]++;
      // Thread the active model's builtin-semantics variant into the denotation (currently
      // consByteString wrap mod 256 under PlutusV1/V2 vs strict under PlutusV3). A null cost
      // model defaults to the strict variant E, exactly as the variant-less entry does.
      CostModelFromFlat.CostModelTemplate variant =
          costModel != null
              ? costModel.semanticsVariant()
              : CostModelFromFlat.CostModelTemplate.VARIANT_E;
      phase = 2;
      long tDenotation = sampled ? System.nanoTime() : 0L;
      UplcAst.Const result;
      try {
        result = Builtins.evaluateBuiltin(builtin, constArgs, variant);
      } finally {
        if (sampled) {
          prof.builtinDenotationNs[ord] += System.nanoTime() - tDenotation;
          prof.builtinDenotationSamples[ord]++;
        }
      }
      prof.builtinDenotationSucceeded[ord]++;
      // Interning the result into a Con is result wrapping, not denotation. Its failures
      // (practically unreachable) classify as failedWrap, separately timed.
      phase = 3;
      long tWrap = sampled ? System.nanoTime() : 0L;
      try {
        return CekValue.Con.ofBuiltinResult(result);
      } finally {
        if (sampled) {
          prof.builtinWrapNs[ord] += System.nanoTime() - tWrap;
          prof.builtinWrapSamples[ord]++;
        }
      }
    } catch (RuntimeException e) {
      switch (phase) {
        case 0 -> prof.builtinFailedValidation[ord]++;
        case 1 -> prof.builtinFailedCharge[ord]++;
        case 2 -> prof.builtinFailedDenotation[ord]++;
        default -> prof.builtinFailedWrap[ord]++;
      }
      throw rethrowBuiltin(builtin, e);
    }
  }

  private static RuntimeException rethrowBuiltin(
      UplcAst.BuiltinFunction builtin, RuntimeException e) {
    if (e instanceof PrefixTemplate.LogCapExceeded) {
      throw e;
    }
    if (e instanceof CostModel.BudgetExhausted) {
      throw e;
    }
    if (e instanceof UnsupportedOperationException) {
      throw CekErrors.builtinNotImplemented(builtin.name());
    }
    throw CekErrors.builtinFailed(builtin.name(), e.getMessage());
  }

  /**
   * Stack-peeking probe for fusion 2 (IF_THEN_ELSE / CHOOSE_LIST / CHOOSE_DATA) in {@code
   * FK_APPLY_ARG}: when the first argument is already the deciding constant and the continuation
   * holds the pending leaf branch arguments, report the branch count out of line (this keeps {@code
   * runCore} small; the JIT inlines it back on the hot path). Returns 0 for no fuse, otherwise the
   * number of branch arguments (2 for IF_THEN_ELSE and CHOOSE_LIST, 5 for CHOOSE_DATA). Branch
   * selection runs after the leaf and builtin charges in {@link #chargeFusedChoiceBuiltin}, so even
   * a throwing scrutinee observes the full charge.
   */
  private static int fusedChoice(
      boolean fSlow,
      byte kind,
      UplcAst.BuiltinFunction builtin,
      BuiltinArgs args,
      CekValue arg,
      int top,
      byte[] fk,
      Object[] fb) {
    // Sequential guards (same verdict as the old conjunction, short-circuit preserved).
    if (fSlow || TRACE) {
      return 0;
    }
    if (kind != FK_APPLY_ARG) {
      return 0;
    }
    if (!args.isEmpty()) {
      return 0;
    }
    if (!(arg instanceof CekValue.Con cArg)) {
      return 0;
    }
    int n;
    UplcAst.Const c = cArg.value();
    if (builtin == UplcAst.BuiltinFunction.IF_THEN_ELSE && c instanceof UplcAst.Const.BoolValue) {
      n = 2;
    } else if (builtin == UplcAst.BuiltinFunction.CHOOSE_LIST
        && c instanceof UplcAst.Const.ProtoList) {
      n = 2;
    } else if (builtin == UplcAst.BuiltinFunction.CHOOSE_DATA
        && c instanceof UplcAst.Const.DataValue) {
      n = 5;
    } else {
      return 0;
    }
    if (top < n) {
      return 0;
    }
    for (int i = 1; i <= n; i++) {
      if (fk[top - i] != FK_APPLY_FUN) {
        return 0;
      }
      // fk[top - i] == FK_APPLY_FUN guarantees fb[top - i] is a Term (every push site
      // stores the pending argument term there), so no instanceof check is needed.
      // Choice branches stay on the ten single-step leaves (lk < 10): Force(Builtin)
      // shapes fuse on their own leaf paths instead.
      int blk = leafStepKind((UplcAst.Term) fb[top - i]);
      if (blk < 0 || blk >= 10) {
        return 0;
      }
    }
    return n;
  }

  /**
   * Cold profiled twin of {@link #fusedChoice}: the same verdicts with the fusion-rejection
   * histogram. Never on the hot path: the profiled unsaturated-builtin route calls this directly.
   */
  private static int fusedChoiceProfiled(
      boolean fSlow,
      byte kind,
      UplcAst.BuiltinFunction builtin,
      BuiltinArgs args,
      CekValue arg,
      int top,
      byte[] fk,
      Object[] fb) {
    // Sequential guards (same verdict as the old conjunction, short-circuit preserved).
    if (fSlow || TRACE) {
      if (PROFILE) {
        UplcProfile.fusionReject(UplcProfile.REJECT_SLOW_OR_TRACE);
      }
      return 0;
    }
    if (kind != FK_APPLY_ARG) {
      if (PROFILE) {
        UplcProfile.fusionReject(UplcProfile.REJECT_FRAME);
      }
      return 0;
    }
    if (!args.isEmpty()) {
      if (PROFILE) {
        UplcProfile.fusionReject(UplcProfile.REJECT_PREFIX);
      }
      return 0;
    }
    if (!(arg instanceof CekValue.Con cArg)) {
      if (PROFILE) {
        UplcProfile.fusionReject(UplcProfile.REJECT_LEAF_KIND);
      }
      return 0;
    }
    int n;
    UplcAst.Const c = cArg.value();
    if (builtin == UplcAst.BuiltinFunction.IF_THEN_ELSE && c instanceof UplcAst.Const.BoolValue) {
      n = 2;
    } else if (builtin == UplcAst.BuiltinFunction.CHOOSE_LIST
        && c instanceof UplcAst.Const.ProtoList) {
      n = 2;
    } else if (builtin == UplcAst.BuiltinFunction.CHOOSE_DATA
        && c instanceof UplcAst.Const.DataValue) {
      n = 5;
    } else {
      if (PROFILE) {
        UplcProfile.fusionReject(UplcProfile.REJECT_SPECIAL);
      }
      return 0;
    }
    if (top < n) {
      if (PROFILE) {
        UplcProfile.fusionReject(UplcProfile.REJECT_STACK_SHORT);
      }
      return 0;
    }
    for (int i = 1; i <= n; i++) {
      if (fk[top - i] != FK_APPLY_FUN) {
        if (PROFILE) {
          UplcProfile.fusionReject(UplcProfile.REJECT_FRAME);
        }
        return 0;
      }
      int blk = leafStepKind((UplcAst.Term) fb[top - i]);
      if (blk < 0 || blk >= 10) {
        if (PROFILE) {
          UplcProfile.fusionReject(UplcProfile.REJECT_LEAF_KIND);
        }
        return 0;
      }
    }
    return n;
  }

  /**
   * Stack-peeking probe for fusion 3 (2-arg builtins) in {@code FK_APPLY_ARG}: when the first
   * argument is collected and the continuation holds the pending second argument, classify it out
   * of line (keeping {@code runCore} small). Returns the leaf step kind of the pending argument, or
   * -1 to evaluate it through the normal continuation, or -2 when the fusion does not apply at all.
   */
  private static int fusedBuiltin2(
      boolean fSlow,
      byte kind,
      UplcAst.BuiltinFunction builtin,
      BuiltinArgs args,
      int top,
      byte[] fk,
      Object[] fb) {
    // Sequential guards (same verdict as the old conjunction, short-circuit preserved).
    if (fSlow || TRACE) {
      return -2;
    }
    if (kind != FK_APPLY_ARG) {
      return -2;
    }
    if (builtin.arity() != 2) {
      return -2;
    }
    if (!args.isEmpty()) {
      return -2;
    }
    if (isSpecialBuiltin(builtin)) {
      return -2;
    }
    if (top < 1 || fk[top - 1] != FK_APPLY_FUN) {
      return -2;
    }
    // fk[top - 1] == FK_APPLY_FUN guarantees fb[top - 1] is a Term (every push site
    // stores the pending argument term there), so no instanceof check is needed.
    int lk = leafStepKind((UplcAst.Term) fb[top - 1]);
    return lk >= 0 ? lk : -1;
  }

  /**
   * Cold profiled twin of {@link #fusedBuiltin2}: the same verdicts with the fusion-rejection
   * histogram. Never on the hot path: the profiled unsaturated-builtin route calls this directly.
   */
  private static int fusedBuiltin2Profiled(
      boolean fSlow,
      byte kind,
      UplcAst.BuiltinFunction builtin,
      BuiltinArgs args,
      int top,
      byte[] fk,
      Object[] fb) {
    // Sequential guards (same verdict as the old conjunction, short-circuit preserved).
    if (fSlow || TRACE) {
      if (PROFILE) {
        UplcProfile.fusionReject(UplcProfile.REJECT_SLOW_OR_TRACE);
      }
      return -2;
    }
    if (kind != FK_APPLY_ARG) {
      if (PROFILE) {
        UplcProfile.fusionReject(UplcProfile.REJECT_FRAME);
      }
      return -2;
    }
    if (builtin.arity() != 2) {
      if (PROFILE) {
        UplcProfile.fusionReject(UplcProfile.REJECT_ARITY);
      }
      return -2;
    }
    if (!args.isEmpty()) {
      if (PROFILE) {
        UplcProfile.fusionReject(UplcProfile.REJECT_PREFIX);
      }
      return -2;
    }
    if (isSpecialBuiltin(builtin)) {
      if (PROFILE) {
        UplcProfile.fusionReject(UplcProfile.REJECT_SPECIAL);
      }
      return -2;
    }
    if (top < 1 || fk[top - 1] != FK_APPLY_FUN) {
      if (PROFILE) {
        UplcProfile.fusionReject(UplcProfile.REJECT_STACK_SHORT);
      }
      return -2;
    }
    int lk = leafStepKind((UplcAst.Term) fb[top - 1]);
    return lk >= 0 ? lk : -1;
  }

  /**
   * Charge a fused choice builtin (IF_THEN_ELSE / CHOOSE_LIST / CHOOSE_DATA) in {@code
   * FK_APPLY_ARG} and resolve the winning branch in place: either the next term plus its
   * environment in {@code contNext[0]}/{@code contNext[1]} (computing) or the resolved value in
   * {@code contNext[0]} (returning). Returns the updated stack pointer.
   */
  private static int chargeFusedChoiceBuiltin(
      CostModel costModel,
      UplcAst.BuiltinFunction builtin,
      CekValue arg,
      int top,
      Object[] fa,
      Object[] fb,
      int n,
      boolean track,
      Object[] contNext,
      byte[] fk,
      int sp) {
    // Windowed runs delegate to the cold twin below so this hot method carries zero
    // try/finally profiling bloat. Without a window (or with profiling compiled out) the
    // branch folds away and evaluation proceeds exactly as before.
    final UplcProfile.Collector prof = PROFILE ? UplcProfile.current() : null;
    if (prof != null) {
      return chargeFusedChoiceBuiltinProfiled(
          costModel, builtin, arg, top, fa, fb, n, track, contNext, fk, sp, prof);
    }
    try {
      for (int i = 1; i <= n; i++) {
        UplcAst.Term t = (UplcAst.Term) fb[top - i];
        CekEnvironment e = (CekEnvironment) fa[top - i];
        if (track) {
          costModel.addTermCost(leafStepKind(t));
        }
        if (t instanceof UplcAst.Term.Variable v) {
          int ix = v.name().deBruijnIndex();
          if (e == null || e.lookup(ix) == null) {
            throw CekErrors.unboundVariable(ix);
          }
        } else if (t instanceof UplcAst.Term.Builtin b) {
          UplcAst.BuiltinFunction.byIndex(b.index());
        }
      }
    } catch (RuntimeException e) {
      // Branch-leaf validation runs before any builtin charge: a failure here (unbound branch
      // variable, unknown builtin, exhausted term budget) is a validation failure. Rethrown
      // unchanged.
      throw e;
    }
    UplcAst.Term winTerm;
    CekEnvironment winEnv;
    try {
      if (track) {
        try {
          costModel.addBuiltinCost(builtin, List.of());
        } catch (IndexOutOfBoundsException e) {
          throw new IllegalStateException(
              "special builtin "
                  + builtin
                  + " has a size-dependent cost function but is charged with an empty size vector;"
                  + " the constant_cost invariant for the special-builtin set (isSpecialBuiltin) is"
                  + " violated — route it through the generic const-argument cost path instead",
              e);
        }
      }
      UplcAst.Const c = ((CekValue.Con) arg).value();
      int winIdx =
          switch (builtin) {
            case IF_THEN_ELSE -> ((UplcAst.Const.BoolValue) c).value() ? 1 : 2;
            case CHOOSE_LIST -> ((UplcAst.Const.ProtoList) c).elements().isEmpty() ? 1 : 2;
            case CHOOSE_DATA -> DataNodes.classify((UplcAst.Const.DataValue) c);
            default -> throw new IllegalStateException("Unexpected choice builtin: " + builtin);
          };
      winTerm = (UplcAst.Term) fb[top - winIdx];
      winEnv = (CekEnvironment) fa[top - winIdx];
      for (int i = 1; i <= n; i++) {
        fa[top - i] = null;
        fb[top - i] = null;
      }
    } catch (PrefixTemplate.LogCapExceeded | CostModel.BudgetExhausted e) {
      throw e;
    } catch (UnsupportedOperationException e) {
      throw CekErrors.builtinNotImplemented(builtin.name());
    } catch (RuntimeException e) {
      throw CekErrors.builtinFailed(builtin.name(), e.getMessage());
    }
    sp = top - n;
    if (winTerm instanceof UplcAst.Term.Delay d && sp > 0 && fk[sp - 1] == FK_FORCE) {
      contNext[0] = d.term();
      contNext[1] = winEnv;
      return sp - 1;
    }
    if (winTerm instanceof UplcAst.Term.Lambda lam && sp > 0 && fk[sp - 1] == FK_APPLY_FUN) {
      CekEnvironment aEnv = (CekEnvironment) fa[sp - 1];
      UplcAst.Term aTerm = (UplcAst.Term) fb[sp - 1];
      fk[sp - 1] = FK_LET;
      fa[sp - 1] = winEnv;
      fb[sp - 1] = lam.body();
      contNext[0] = aTerm;
      contNext[1] = aEnv;
      return sp;
    }
    CekValue winVal = resolveLeaf(winTerm, winEnv);
    if (sp > 0
        && fk[sp - 1] == FK_FORCE
        && winVal instanceof CekValue.Delayed dd
        && dd.fromDelay()) {
      contNext[0] = dd.body();
      contNext[1] = dd.env();
      return sp - 1;
    }
    contNext[0] = winVal;
    contNext[1] = null;
    return sp;
  }

  /**
   * Cold profiled twin of {@link #chargeFusedChoiceBuiltin}: the same fused-choice validation,
   * charging and branch selection with per-(builtin, route) call/route/sampling decisions, sampled
   * durations and failure attribution. Never on the hot path: the hot method delegates here only
   * when profiling is compiled in.
   */
  private static int chargeFusedChoiceBuiltinProfiled(
      CostModel costModel,
      UplcAst.BuiltinFunction builtin,
      CekValue arg,
      int top,
      Object[] fa,
      Object[] fb,
      int n,
      boolean track,
      Object[] contNext,
      byte[] fk,
      int sp,
      UplcProfile.Collector prof) {
    final int ord = builtin.ordinal();
    prof.builtinCalls[ord]++;
    prof.builtinRoute[ord][UplcProfile.ROUTE_FUSED_CHOICE]++;
    final boolean sampled = prof.nextSampled(ord, UplcProfile.ROUTE_FUSED_CHOICE);
    int phase = 0;
    try {
      for (int i = 1; i <= n; i++) {
        UplcAst.Term t = (UplcAst.Term) fb[top - i];
        CekEnvironment e = (CekEnvironment) fa[top - i];
        if (track) {
          costModel.addTermCost(leafStepKind(t));
        }
        if (t instanceof UplcAst.Term.Variable v) {
          int ix = v.name().deBruijnIndex();
          if (e == null || e.lookup(ix) == null) {
            throw CekErrors.unboundVariable(ix);
          }
        } else if (t instanceof UplcAst.Term.Builtin b) {
          UplcAst.BuiltinFunction.byIndex(b.index());
        }
      }
    } catch (RuntimeException e) {
      // Branch-leaf validation runs before any builtin charge: a failure here (unbound branch
      // variable, unknown builtin, exhausted term budget) is a validation failure. Rethrown
      // unchanged — only the counter is new.
      prof.builtinFailedValidation[ord]++;
      throw e;
    }
    UplcAst.Term winTerm;
    CekEnvironment winEnv;
    try {
      if (track) {
        // chargeStarted immediately before the actual builtin charge, after branch-leaf
        // validation: no charge has happened yet if validation threw.
        prof.builtinChargeStarted[ord]++;
        phase = 1;
        long tCharge0 = sampled ? System.nanoTime() : 0L;
        try {
          costModel.addBuiltinCost(builtin, List.of());
        } catch (IndexOutOfBoundsException e) {
          throw new IllegalStateException(
              "special builtin "
                  + builtin
                  + " has a size-dependent cost function but is charged with an empty size vector;"
                  + " the constant_cost invariant for the special-builtin set (isSpecialBuiltin) is"
                  + " violated — route it through the generic const-argument cost path instead",
              e);
        } finally {
          if (sampled) {
            prof.builtinChargeNs[ord] += System.nanoTime() - tCharge0;
            prof.builtinChargeSamples[ord]++;
          }
        }
        prof.builtinChargeSucceeded[ord]++;
      }
      phase = 2;
      prof.builtinDenotationStarted[ord]++;
      long tDenotation = sampled ? System.nanoTime() : 0L;
      try {
        UplcAst.Const c = ((CekValue.Con) arg).value();
        int winIdx =
            switch (builtin) {
              case IF_THEN_ELSE -> ((UplcAst.Const.BoolValue) c).value() ? 1 : 2;
              case CHOOSE_LIST -> ((UplcAst.Const.ProtoList) c).elements().isEmpty() ? 1 : 2;
              case CHOOSE_DATA -> DataNodes.classify((UplcAst.Const.DataValue) c);
              default -> throw new IllegalStateException("Unexpected choice builtin: " + builtin);
            };
        winTerm = (UplcAst.Term) fb[top - winIdx];
        winEnv = (CekEnvironment) fa[top - winIdx];
        for (int i = 1; i <= n; i++) {
          fa[top - i] = null;
          fb[top - i] = null;
        }
      } finally {
        if (sampled) {
          prof.builtinDenotationNs[ord] += System.nanoTime() - tDenotation;
          prof.builtinDenotationSamples[ord]++;
        }
      }
    } catch (PrefixTemplate.LogCapExceeded | CostModel.BudgetExhausted e) {
      if (phase == 1) {
        prof.builtinFailedCharge[ord]++;
      } else {
        prof.builtinFailedDenotation[ord]++;
      }
      throw e;
    } catch (UnsupportedOperationException e) {
      // Classify by phase while preserving the mapping: a charge-time failure (e.g. a cost
      // model with no entry for this builtin, or a budget exhausted by the constant cost)
      // records failedCharge; only genuine selection failures record failedDenotation.
      switch (phase) {
        case 0 -> prof.builtinFailedValidation[ord]++;
        case 1 -> prof.builtinFailedCharge[ord]++;
        case 2 -> prof.builtinFailedDenotation[ord]++;
        default -> prof.builtinFailedWrap[ord]++;
      }
      throw CekErrors.builtinNotImplemented(builtin.name());
    } catch (RuntimeException e) {
      // Same phase classification, preserving the generic failure mapping.
      switch (phase) {
        case 0 -> prof.builtinFailedValidation[ord]++;
        case 1 -> prof.builtinFailedCharge[ord]++;
        case 2 -> prof.builtinFailedDenotation[ord]++;
        default -> prof.builtinFailedWrap[ord]++;
      }
      throw CekErrors.builtinFailed(builtin.name(), e.getMessage());
    }
    prof.builtinDenotationSucceeded[ord]++;
    sp = top - n;
    if (winTerm instanceof UplcAst.Term.Delay d && sp > 0 && fk[sp - 1] == FK_FORCE) {
      contNext[0] = d.term();
      contNext[1] = winEnv;
      return sp - 1;
    }
    if (winTerm instanceof UplcAst.Term.Lambda lam && sp > 0 && fk[sp - 1] == FK_APPLY_FUN) {
      CekEnvironment aEnv = (CekEnvironment) fa[sp - 1];
      UplcAst.Term aTerm = (UplcAst.Term) fb[sp - 1];
      fk[sp - 1] = FK_LET;
      fa[sp - 1] = winEnv;
      fb[sp - 1] = lam.body();
      contNext[0] = aTerm;
      contNext[1] = aEnv;
      return sp;
    }
    CekValue winVal = resolveLeaf(winTerm, winEnv);
    if (sp > 0
        && fk[sp - 1] == FK_FORCE
        && winVal instanceof CekValue.Delayed dd
        && dd.fromDelay()) {
      contNext[0] = dd.body();
      contNext[1] = dd.env();
      return sp - 1;
    }
    contNext[0] = winVal;
    contNext[1] = null;
    return sp;
  }

  /**
   * Unsaturated-builtin slow path for {@code FK_APPLY_ARG}/{@code FK_APP_VALUE} in {@code runCore}:
   * the stack-peeking fusions and the partial-application accumulation, out of line so the {@code
   * while (!computing)} loop fits the C2 {@code DesiredMethodLimit}. The caller flushes the fused
   * totals into the model and marks it live before entry, and reloads them after return, so this
   * method reads its step budget from the model and reports its continuation through {@code
   * contNext}: either the next term plus its environment (computing) or the resolved value in
   * {@code contNext[0]} (returning). Returns the updated stack pointer. {@code choice != 0} selects
   * the fused choice branch (the 1-based winning branch among the n pending leaf branches); {@code
   * blk >= 0} is the leaf step kind of the pending second argument, -1 evaluates it through the
   * normal continuation, -2 means neither fusion applies.
   */
  private static int applyUnsaturatedBuiltin(
      boolean fSlow,
      boolean track,
      byte kind,
      CekValue.BuiltinApp app,
      UplcAst.BuiltinFunction builtin,
      BuiltinArgs args,
      int f,
      CekValue arg,
      int top,
      byte[] fk,
      Object[] fa,
      Object[] fb,
      CostModel costModel,
      SaturatedArgs scratch,
      Object[] contNext,
      long[] fStepCpu,
      long[] fStepMem,
      long fLimC,
      long fLimM) {
    int choice = fusedChoice(fSlow, kind, builtin, args, arg, top, fk, fb);
    int blk = -2;
    if (choice == 0) {
      blk = fusedBuiltin2(fSlow, kind, builtin, args, top, fk, fb);
    }
    CekEnvironment fArgEnv = null;
    UplcAst.Term fArgTerm = null;
    if (blk != -2) {
      fArgEnv = (CekEnvironment) fa[top - 1];
      fArgTerm = (UplcAst.Term) fb[top - 1];
    }
    if (choice != 0) {
      return chargeFusedChoiceBuiltin(
          costModel, builtin, arg, top, fa, fb, choice, track, contNext, fk, top);
    } else if (blk >= 0) {
      // Stack-peeking 2-arg builtin leaf fusion: the fused totals were flushed on entry, so the
      // leaf step adds onto the model's totals exactly as the inlined locals did. The 12-slot
      // table covers the fused force-builtin leaves (blk 10/11) uniformly; an overrun replays the
      // exact partial step sequence via handleLeafLimit. The caller holds fModelLive across this
      // call, so the exit-path flush cannot clobber the partial post-charge spend on the
      // restricting throw path.
      long fCpu = track ? costModel.fusedCpu() + fStepCpu[blk] : 0L;
      long fMem = track ? costModel.fusedMem() + fStepMem[blk] : 0L;
      boolean slow;
      if (track && (fCpu > fLimC || fMem > fLimM)) {
        slow = handleLeafLimit(costModel, fCpu, fMem, blk, fStepCpu, fStepMem);
      } else {
        if (track) {
          costModel.fusedFlush(fCpu, fMem);
        }
        slow = false;
      }
      CekValue arg2 = resolveLeaf(fArgTerm, fArgEnv);
      fa[top - 1] = null;
      fb[top - 1] = null;
      contNext[0] = evalSaturated(builtin, null, arg, arg2, costModel, scratch, slow, fCpu, fMem);
      contNext[1] = null;
      return top - 1;
    } else if (blk == -1) {
      fk[top - 1] = FK_BUILTIN2_ARG;
      fa[top - 1] = app;
      fb[top - 1] = arg;
      contNext[0] = fArgTerm;
      contNext[1] = fArgEnv;
      return top;
    } else {
      contNext[0] = new CekValue.BuiltinApp(builtin, args.append(arg), f);
      contNext[1] = null;
      return top;
    }
  }

  /**
   * Cold profiled twin of {@link #applyUnsaturatedBuiltin}: the same fusions and accumulation with
   * the fusion-route counters. Never on the hot path: the profiled driver calls this directly.
   */
  private static int applyUnsaturatedBuiltinProfiled(
      boolean fSlow,
      boolean track,
      byte kind,
      CekValue.BuiltinApp app,
      UplcAst.BuiltinFunction builtin,
      BuiltinArgs args,
      int f,
      CekValue arg,
      int top,
      byte[] fk,
      Object[] fa,
      Object[] fb,
      CostModel costModel,
      SaturatedArgs scratch,
      Object[] contNext,
      long[] fStepCpu,
      long[] fStepMem,
      long fLimC,
      long fLimM) {
    int choice = fusedChoiceProfiled(fSlow, kind, builtin, args, arg, top, fk, fb);
    int blk = -2;
    if (choice == 0) {
      blk = fusedBuiltin2Profiled(fSlow, kind, builtin, args, top, fk, fb);
    }
    CekEnvironment fArgEnv = null;
    UplcAst.Term fArgTerm = null;
    if (blk != -2) {
      fArgEnv = (CekEnvironment) fa[top - 1];
      fArgTerm = (UplcAst.Term) fb[top - 1];
    }
    if (PROFILE) {
      UplcProfile.Collector prof = UplcProfile.current();
      if (prof != null) {
        if (choice != 0) {
          prof.choiceFused++;
        } else if (blk >= 0) {
          prof.builtin2ContinuationLeaf++;
        } else if (blk == -1) {
          prof.builtin2NonleafFrame++;
        }
      }
    }
    if (choice != 0) {
      return chargeFusedChoiceBuiltin(
          costModel, builtin, arg, top, fa, fb, choice, track, contNext, fk, top);
    } else if (blk >= 0) {
      long fCpu = track ? costModel.fusedCpu() + fStepCpu[blk] : 0L;
      long fMem = track ? costModel.fusedMem() + fStepMem[blk] : 0L;
      boolean slow;
      if (track && (fCpu > fLimC || fMem > fLimM)) {
        slow = handleLeafLimit(costModel, fCpu, fMem, blk, fStepCpu, fStepMem);
      } else {
        if (track) {
          costModel.fusedFlush(fCpu, fMem);
        }
        slow = false;
      }
      CekValue arg2 = resolveLeafProfiled(fArgTerm, fArgEnv);
      fa[top - 1] = null;
      fb[top - 1] = null;
      contNext[0] =
          evalSaturatedDispatched(builtin, null, arg, arg2, costModel, scratch, slow, fCpu, fMem);
      contNext[1] = null;
      return top - 1;
    } else if (blk == -1) {
      fk[top - 1] = FK_BUILTIN2_ARG;
      fa[top - 1] = app;
      fb[top - 1] = arg;
      contNext[0] = fArgTerm;
      contNext[1] = fArgEnv;
      return top;
    } else {
      contNext[0] = new CekValue.BuiltinApp(builtin, args.append(arg), f);
      contNext[1] = null;
      return top;
    }
  }

  /**
   * Whether {@code case} on a <em>builtin constant</em> is available — upstream's {@code
   * ?cekCaserBuiltin} being {@code CaserBuiltin caseBuiltin} rather than {@code
   * unavailableCaserBuiltin} (P-CASECONST).
   *
   * <p>Upstream keys it on the protocol version; bean keys it on the builtin-semantics variant, and
   * upstream's two PV thresholds coincide exactly. {@code PlutusLedgerApi.V{1,2}.EvaluationContext}
   * takes variant D at {@code pv >= vanRossemPV} (A below Chang, B between) and {@code V3} takes
   * variant E at {@code pv >= vanRossemPV} (C below) — while the caser is installed at precisely
   * {@code pv >= vanRossemPV} for all three languages (plutus 1.71 adds F and G above it, with the
   * caser still installed). So "caser available" ⟺ "variant is D, E, F or G" for every model folded
   * from a deployed vector at its protocol version. The phase-2 path now also hands the machine the
   * protocol version ({@link MachineParameters}); the decision stays on the variant so that an
   * evaluation without a deployed model (the variant-E default) keeps its verdict.
   *
   * <p>A {@code null} cost model is the bare conformance / diagnostics path and defaults to variant
   * E, exactly as {@link #evalBuiltin}'s variant-sensitive denotations do.
   */
  private static boolean caseOnConstantsAvailable(CostModel costModel) {
    return CekErrors.caseOnConstantsAvailable(costModel);
  }

  /**
   * Whether {@code case} on a {@code Data} constant is available: upstream's caser being the full
   * {@code caseBuiltin} rather than {@code caseBuiltinNoData}. plutus 1.71.0.0 ({@code 261766ad})
   * {@code PlutusLedgerApi/Common/Eval.hs:144-148}:
   *
   * <pre>
   * defaultCaserBuiltinFor pv plcVersion
   *   | pv &lt; vanRossemPV = unavailableCaserBuiltin $ getMajorProtocolVersion pv
   *   | pv &lt; dijkstraPV || plcVersion &lt; plcVersion120 = CaserBuiltin caseBuiltinNoData
   *   | otherwise = CaserBuiltin caseBuiltin
   * </pre>
   *
   * so only under that release, at protocol version 12 or later, for a program that declares Plutus
   * Core 1.2.0 or later. plutus 1.68.0.0 ({@code 0768946c}) has no Data arm in any row, and an
   * evaluation without {@code parameters} (the bare conformance / diagnostics path, and every
   * caller before the release reached the machine) keeps the caser without one.
   */
  private static boolean caseOnDataAvailable(MachineParameters parameters) {
    return CekErrors.caseOnDataAvailable(parameters);
  }

  /** Shared case-on-constants reflection: delegates to {@link CekErrors}. */
  private static CekErrors.ConstCase reflectConstForCase(UplcAst.Const c, boolean dataAvailable) {
    return CekErrors.reflectConstForCase(c, dataAvailable);
  }

  /**
   * Builtins that may return non-constant values and so are evaluated by a dedicated branch in
   * {@link #evalBuiltin} (bypassing the generic const-argument cost path). All are {@code
   * constant_cost} in the model.
   */
  /**
   * Whether a builtin takes its arguments unevaluated (control builtins whose denotations receive
   * {@code CekValue}s, not constants). Indexed by {@link UplcAst.BuiltinFunction#ordinal}: one
   * array load instead of a switch on the saturated-builtin hot path.
   */
  private static final boolean[] SPECIAL_BUILTINS = buildSpecialBuiltins();

  private static boolean[] buildSpecialBuiltins() {
    var arr = new boolean[UplcAst.BuiltinFunction.values().length];
    arr[UplcAst.BuiltinFunction.IF_THEN_ELSE.ordinal()] = true;
    arr[UplcAst.BuiltinFunction.CHOOSE_UNIT.ordinal()] = true;
    arr[UplcAst.BuiltinFunction.TRACE.ordinal()] = true;
    arr[UplcAst.BuiltinFunction.CHOOSE_LIST.ordinal()] = true;
    arr[UplcAst.BuiltinFunction.CHOOSE_DATA.ordinal()] = true;
    return arr;
  }

  private static boolean isSpecialBuiltin(UplcAst.BuiltinFunction b) {
    return SPECIAL_BUILTINS[b.ordinal()];
  }

  /**
   * The precomputed step kind of a term node — the canonical entity numbering the machine charges
   * by: Variable=0, Lambda=1, Apply=2, Constant=3, Builtin=4, Delay=5, Force=6, Constr=7, Case=8,
   * Error=9 (which charges nothing). The interpreter arms pass their static kind to {@link
   * CostModel#addTermCost(int)} so a step costs one table lookup with no per-step term dispatch;
   * this mapping is the shared definition the step arms, the tally categories ({@link
   * CostModel.CekMachineCosts#TallyStrings}) and the step-cost tables agree on.
   */
  public static int stepKind(UplcAst.Term term) {
    return switch (term) {
      case UplcAst.Term.Variable ignored -> 0;
      case UplcAst.Term.Lambda ignored -> 1;
      case UplcAst.Term.Apply ignored -> 2;
      case UplcAst.Term.Constant ignored -> 3;
      case UplcAst.Term.Builtin ignored -> 4;
      case UplcAst.Term.Delay ignored -> 5;
      case UplcAst.Term.Force ignored -> 6;
      case UplcAst.Term.Constr ignored -> 7;
      case UplcAst.Term.Case ignored -> 8;
      case UplcAst.Term.Error ignored -> 9;
    };
  }

  /** Number of force operations required before a builtin can accept arguments. */
  /**
   * Precomputed force counts indexed by {@link UplcAst.BuiltinFunction#ordinal()}: an O(1) array
   * load instead of a switch on every builtin step. Built once from {@link
   * #requiredForceCountSwitch} so the compiler still checks the mapping is exhaustive over every
   * builtin.
   */
  private static final byte[] REQUIRED_FORCES = buildRequiredForces();

  private static byte[] buildRequiredForces() {
    UplcAst.BuiltinFunction[] fns = UplcAst.BuiltinFunction.values();
    byte[] table = new byte[fns.length];
    for (UplcAst.BuiltinFunction fn : fns) {
      table[fn.ordinal()] = (byte) requiredForceCountSwitch(fn);
    }
    return table;
  }

  /**
   * Prebuilt zero-force, zero-argument builtin applications indexed by {@link
   * UplcAst.BuiltinFunction#ordinal()}, so a {@code Builtin} step returns a shared instance with
   * zero allocation. Safe to share: {@link CekValue.BuiltinApp#withArg} and the force path build
   * new instances instead of mutating.
   */
  private static final CekValue.BuiltinApp[] INITIAL_BUILTINS = buildInitialBuiltins(0);

  private static final CekValue.BuiltinApp[] FORCED_1_BUILTINS = buildInitialBuiltins(1);
  private static final CekValue.BuiltinApp[] FORCED_2_BUILTINS = buildInitialBuiltins(2);

  /**
   * The shared zero-force, zero-argument application of {@code fn} (see {@link #INITIAL_BUILTINS}).
   * Package-private for the compiled tier, which otherwise allocated a fresh identical {@code
   * BuiltinApp} on every {@code OP_BUILTIN} step. Sharing is safe: applications are immutable and
   * {@code withArg}/force build new instances instead of mutating.
   */
  static CekValue.BuiltinApp initialBuiltinApp(UplcAst.BuiltinFunction fn) {
    return INITIAL_BUILTINS[fn.ordinal()];
  }

  /**
   * The shared {@code forces}-forced, zero-argument application of {@code fn} for {@code forces} 0,
   * 1 or 2, or {@code null} outside that range (no builtin requires more, and callers fall back to
   * constructing the value). Package-private for the compiled tier's forced-builtin steps.
   */
  static CekValue.BuiltinApp forcedBuiltinApp(UplcAst.BuiltinFunction fn, int forces) {
    return switch (forces) {
      case 0 -> INITIAL_BUILTINS[fn.ordinal()];
      case 1 -> FORCED_1_BUILTINS[fn.ordinal()];
      case 2 -> FORCED_2_BUILTINS[fn.ordinal()];
      default -> null;
    };
  }

  private static CekValue.BuiltinApp[] buildInitialBuiltins(int forces) {
    UplcAst.BuiltinFunction[] fns = UplcAst.BuiltinFunction.values();
    CekValue.BuiltinApp[] table = new CekValue.BuiltinApp[fns.length];
    for (UplcAst.BuiltinFunction fn : fns) {
      table[fn.ordinal()] = new CekValue.BuiltinApp(fn, BuiltinArgs.EMPTY, forces);
    }
    return table;
  }

  private static final CekValue[] INITIAL_BY_INDEX = buildByIndexTable(0);

  private static final CekValue[] FORCED_1_BY_INDEX = buildByIndexTable(1);

  private static final CekValue[] FORCED_2_BY_INDEX = buildByIndexTable(2);

  private static CekValue[] buildByIndexTable(int forces) {
    CekValue[] table = new CekValue[256];
    for (int i = 0; i < table.length; i++) {
      UplcAst.BuiltinFunction b;
      try {
        b = UplcAst.BuiltinFunction.byIndex(i);
      } catch (IllegalArgumentException e) {
        continue;
      }
      if (forces == 1 && requiredForceCount(b) < 1) {
        continue;
      }
      if (forces == 2 && requiredForceCount(b) < 2) {
        continue;
      }
      table[i] =
          forces == 0
              ? INITIAL_BUILTINS[b.ordinal()]
              : forces == 1 ? FORCED_1_BUILTINS[b.ordinal()] : FORCED_2_BUILTINS[b.ordinal()];
    }
    return table;
  }

  static int requiredForceCount(UplcAst.BuiltinFunction b) {
    return REQUIRED_FORCES[b.ordinal()];
  }

  private static int requiredForceCountSwitch(UplcAst.BuiltinFunction b) {
    return switch (b) {
      case CHOOSE_LIST, FST_PAIR, SND_PAIR -> 2;
      case IF_THEN_ELSE,
          CHOOSE_UNIT,
          CHOOSE_DATA,
          MK_CONS,
          HEAD_LIST,
          TAIL_LIST,
          NULL_LIST,
          TRACE,
          DROP_LIST,
          LENGTH_OF_ARRAY,
          LIST_TO_ARRAY,
          INDEX_ARRAY ->
          1;
      default -> 0;
    };
  }

  /**
   * Unlift a CEK value to its underlying constant, or {@code null} if it is not one.
   *
   * <p>AR2-06 ({@code forceToConst} half). This is bean's {@code asConstant}, and upstream's has
   * exactly two clauses (IntersectMBO/plutus@252301cbb76fab8b764f26338e9c0682275b05a4, {@code
   * untyped-plutus-core/src/UntypedPlutusCore/Evaluation/Machine/Cek/Internal.hs:711-713}):
   *
   * <pre>
   *   instance HasConstant (CekValue uni fun ann) where
   *     asConstant (VCon val) = pure val
   *     asConstant _ = throwError notAConstant
   * </pre>
   *
   * <p>bean had two more: a {@code Delayed} whose body was a bare {@code Constant} was silently
   * unwrapped, and any other {@code Delayed} was force-evaluated by re-entering {@link #run} with a
   * {@link CekFrame.Force} frame pre-pushed. Both accept a {@code VDelay} where upstream throws
   * {@code notAConstant}, so a script that errors on every other node succeeded here — bean could
   * rule a transaction valid where the network does not, at every protocol version. A thunk reaches
   * a constant slot only by being {@code force}d first, which the {@link CekFrame.Force} case of
   * {@link #handleReturn} already does.
   *
   * <p>Only five {@code DefaultFun}s take an argument that is <em>not</em> unlifted — the branch
   * positions of {@code ifThenElse}, {@code chooseUnit}, {@code trace}, {@code chooseList} and
   * {@code chooseData} (Builtins.hs:1605, 1613, 1623, 1656, 1725) — and {@link #evalBuiltin}
   * handles all five ahead of the generic constant-argument loop, so nothing legitimate is refused.
   *
   * <p>Removing the re-entry also removed the machine's only native recursion: the driver is now
   * iterative over a heap-allocated frame stack, so the U-6 nested-thunk stack-exhaustion surface
   * (and the explicit depth cap that bounded it) is closed by construction rather than by a limit.
   */
  private static UplcAst.Const forceToConst(CekValue v) {
    return switch (v) {
      case CekValue.Con(var c) -> c;
      default -> null;
    };
  }

  // ── Exception ───────────────────────────────────────────────────────────

  /** Thrown when CEK evaluation encounters an unrecoverable error. */
  public static final class CekException extends RuntimeException {
    CekException(String message) {
      super(message);
    }
  }

  /**
   * Evaluate a term and throw a {@link CekException} on error, for callers that prefer exceptions
   * over checking the state.
   */
  public static CekValue evaluateOrThrow(UplcAst.Term term) {
    return evaluate(term, CekEnvironment.EMPTY);
  }
}
