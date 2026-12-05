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

import java.util.List;
import java.util.Objects;

/**
 * UPLC (Untyped Plutus Core) AST — the intermediate language Plutus scripts compile to. Modeled as
 * idiomatic Java 25: sealed interfaces for sum types, records for product types, exhaustive
 * pattern-matching switch.
 *
 * <p>The AST mirrors PluC's {@code uplc_ast.h} but structured the Java way: evaluator closures are
 * represented as a term plus its environment, not separate AST node types. Builtin functions carry
 * their arity and cost-function index directly.
 *
 * <p>Terms are immutable. Substitution produces new terms rather than mutating in place. Variable
 * indices are 1-based de Bruijn, in the flat wire format and in the AST alike ({@code 0} is used
 * only as the synthetic {@code Lambda} binder placeholder).
 *
 * @see <a href="https://github.com/IntersectMBO/plutus">Plutus Core spec</a>
 */
public final class UplcAst {

  private UplcAst() {}

  // ---- Program ----------------------------------------------------------------

  /** A UPLC program: {@code (program version term)}. */
  public record Program(Version version, Term term) {}

  /** Semantic version: {@code major.minor.patch}. */
  public record Version(int major, int minor, int patch) {
    public static final Version V1_0_0 = new Version(1, 0, 0);
    public static final Version V1_1_0 = new Version(1, 1, 0);

    /**
     * Plutus Core 1.2.0: plutus 1.71.0.0 ({@code 261766ad}) {@code PlutusCore/Version.hs:71-81}
     * ({@code plcVersion120 = Version 1 2 0}, the {@code latestVersion}, in {@code knownVersions}).
     * Its flat format is 1.1.0's; which ledger language may declare it at which protocol version is
     * {@link PlcVersionAvailability}'s.
     */
    public static final Version V1_2_0 = new Version(1, 2, 0);
  }

  // ---- Term (sealed hierarchy) ------------------------------------------------

  /** A UPLC term. Immutable. */
  public sealed interface Term
      permits Term.Variable,
          Term.Lambda,
          Term.Apply,
          Term.Constant,
          Term.Builtin,
          Term.Delay,
          Term.Force,
          Term.Error,
          Term.Constr,
          Term.Case {

    /**
     * A named or de-Bruijn variable reference. A de Bruijn index is 1-based (1 = closest binder);
     * {@code 0} never occurs on a variable.
     */
    record Variable(Name name) implements Term {
      /**
       * One shared instance per common de Bruijn index: variables are value types, and the flat
       * decoder builds thousands of them, so indices {@code 1 .. 1023} share one record each.
       * Larger (and non-positive) indices fall back to a fresh record — a cache bound, never an
       * acceptance bound.
       */
      private static final Variable[] DE_BRUIJN_VARS = buildDeBruijnVars();

      private static Variable[] buildDeBruijnVars() {
        Variable[] arr = new Variable[1024];
        for (int i = 1; i < arr.length; i++) {
          arr[i] = new Variable(Name.deBruijn(i));
        }
        return arr;
      }

      /**
       * The shared instance for de Bruijn {@code index} when cached, otherwise a fresh record —
       * equal (by record equality) to {@code new Variable(Name.deBruijn(index))} either way.
       */
      public static Variable ofDeBruijn(int index) {
        if (index > 0 && index < DE_BRUIJN_VARS.length) {
          return DE_BRUIJN_VARS[index];
        }
        return new Variable(Name.deBruijn(index));
      }
    }

    /** Lambda abstraction: {@code (lam name body)}. */
    record Lambda(Name name, Term body) implements Term {}

    /** Function application: {@code [fun arg]}. */
    record Apply(Term function, Term argument) implements Term {}

    /** A literal constant value. */
    record Constant(Const value) implements Term {}

    /** A reference to a builtin function by index. */
    record Builtin(int index) implements Term {
      /**
       * One shared instance per builtin: builtins are value types, so every decoded reference to
       * the same function can share one record. Indexed by declaration ordinal, populated from the
       * wire tag ({@link BuiltinFunction#index}) so the cache is correct however the enum is
       * ordered.
       */
      private static final Builtin[] BY_ORDINAL = buildByOrdinal();

      private static Builtin[] buildByOrdinal() {
        BuiltinFunction[] fns = BuiltinFunction.values();
        Builtin[] arr = new Builtin[fns.length];
        for (BuiltinFunction fn : fns) {
          arr[fn.ordinal()] = new Builtin(fn.index());
        }
        return arr;
      }

      /**
       * The shared instance for {@code fn}, avoiding one allocation per decoded builtin node. Equal
       * (by record equality) to {@code new Builtin(fn.index())}.
       */
      public static Builtin of(BuiltinFunction fn) {
        Objects.requireNonNull(fn, "fn");
        return BY_ORDINAL[fn.ordinal()];
      }
    }

    /** Suspends (delays) a computation: {@code (delay term)}. */
    record Delay(Term term) implements Term {}

    /** Forces a suspended computation: {@code (force term)}. */
    record Force(Term term) implements Term {}

    /** An error term (computation that aborts). */
    record Error() implements Term {
      /** Shared instance — error carries no data, so every use can share one. */
      public static final Error INSTANCE = new Error();
    }

    /** Data constructor: tag and fields. */
    record Constr(java.math.BigInteger tag, java.util.List<Term> fields) implements Term {}

    /** A branch in a {@link Case} expression: pattern-match on constructor tag. */
    record Branch(long constrTag, java.util.List<Name> bindings, Term body) {}

    /** Pattern-matching: evaluate scrutinee, dispatch to matching branch. */
    record Case(Term scrutinee, java.util.List<Branch> branches) implements Term {}
  }

  // ---- Name -------------------------------------------------------------------

  /**
   * A variable name. Either textual (for pretty-printing) or de Bruijn. Textual names carry the
   * string; de Bruijn indices are stored in the {@link Term.Variable} term itself (the index is the
   * Name, not a field).
   */
  public record Name(String text, int deBruijnIndex) {
    public static final Name WILDCARD = new Name("_", 0);

    /**
     * One shared instance per common de Bruijn index ({@code 0 .. 1023}): the flat decoder builds a
     * {@code Name} on every variable and lambda node, so the hot indices share one record each.
     * Larger indices fall back to a fresh record — a cache bound, never an acceptance bound.
     *
     * <p>The cached entries carry a {@code null} text exactly like {@link #deBruijn(int)} always
     * has, so {@link #isDeBruijn}, record equality and the textual printer are unchanged.
     */
    private static final Name[] DE_BRUIJN_CACHE = buildDeBruijnCache();

    private static Name[] buildDeBruijnCache() {
      Name[] arr = new Name[1024];
      for (int i = 0; i < arr.length; i++) {
        arr[i] = new Name(null, i);
      }
      return arr;
    }

    public static Name text(String text) {
      return new Name(text, -1);
    }

    public static Name deBruijn(int index) {
      if (index >= 0 && index < DE_BRUIJN_CACHE.length) {
        return DE_BRUIJN_CACHE[index];
      }
      return new Name(null, index);
    }

    public boolean isDeBruijn() {
      return text == null;
    }
  }

  // ---- Constants --------------------------------------------------------------

  /** A UPLC constant value. Immutable. */
  public sealed interface Const
      permits Const.IntegerValue,
          Const.ByteStringValue,
          Const.StringValue,
          Const.UnitValue,
          Const.BoolValue,
          Const.DataValue,
          Const.Bls12_381_G1_Element,
          Const.Bls12_381_G2_Element,
          Const.Bls12_381_MlResult,
          Const.ProtoList,
          Const.ProtoArray,
          Const.ProtoPair,
          Const.ValueValue {

    record IntegerValue(java.math.BigInteger value) implements Const {
      private static final int CACHE_MIN = -1024;
      private static final int CACHE_MAX = 4096;
      private static final IntegerValue[] CACHE = buildCache();

      private static IntegerValue[] buildCache() {
        IntegerValue[] arr = new IntegerValue[CACHE_MAX - CACHE_MIN + 1];
        for (int i = CACHE_MIN; i <= CACHE_MAX; i++) {
          arr[i - CACHE_MIN] = new IntegerValue(java.math.BigInteger.valueOf(i));
        }
        return arr;
      }

      @Override
      public java.math.BigInteger value() {
        return DeferredBigInteger.materialize(value);
      }

      java.math.BigInteger rawValue() {
        return value;
      }

      @Override
      public boolean equals(Object obj) {
        return this == obj
            || (obj instanceof IntegerValue other
                && DeferredBigInteger.equals(this.value, other.value));
      }

      @Override
      public int hashCode() {
        return value().hashCode();
      }

      @Override
      public String toString() {
        return "IntegerValue[value=" + value() + "]";
      }

      public static IntegerValue of(java.math.BigInteger value) {
        if (value.bitLength() <= 13) {
          int v = value.intValue();
          if (v >= CACHE_MIN && v <= CACHE_MAX) {
            return CACHE[v - CACHE_MIN];
          }
        }
        return new IntegerValue(value);
      }

      public static IntegerValue of(long value) {
        if (value >= CACHE_MIN && value <= CACHE_MAX) {
          return CACHE[(int) value - CACHE_MIN];
        }
        return new IntegerValue(java.math.BigInteger.valueOf(value));
      }
    }

    record ByteStringValue(byte[] bytes) implements Const {
      private static byte[] adoptedFast;

      public static final ByteStringValue EMPTY = new ByteStringValue(new byte[0]);

      public ByteStringValue {
        Objects.requireNonNull(bytes, "bytes");
        if (adoptedFast == bytes) {
          adoptedFast = null;
        } else {
          bytes = bytes.clone();
        }
      }

      static ByteStringValue fromOwnedBytes(byte[] owned) {
        Objects.requireNonNull(owned, "owned");
        if (owned.length == 0) {
          return EMPTY;
        }
        adoptedFast = owned;
        return new ByteStringValue(owned);
      }
    }

    record StringValue(String value) implements Const {}

    record UnitValue() implements Const {
      public static final UnitValue INSTANCE = new UnitValue();
    }

    record BoolValue(boolean value) implements Const {
      /** Shared {@code False} instance — booleans are values, so every use can share one. */
      public static final BoolValue FALSE = new BoolValue(false);

      /** Shared {@code True} instance — booleans are values, so every use can share one. */
      public static final BoolValue TRUE = new BoolValue(true);

      /** The shared instance for {@code value}, avoiding one allocation per boolean result. */
      public static BoolValue of(boolean value) {
        return value ? TRUE : FALSE;
      }
    }

    /**
     * A Plutus {@code Data} value, in one of two representations.
     *
     * <ul>
     *   <li><b>Bytes</b> — its CBOR encoding. Every value that crosses the ledger boundary (datums,
     *       redeemers, the script context, a {@code con data} constant) enters this way through
     *       {@link #DataValue(byte[])}; the leaf builtins {@code iData}/{@code bData} and the
     *       destructors' children produce it too.
     *   <li><b>Node</b> (HC9) — a {@code Constr}, {@code Map} or {@code List} built by {@code
     *       constrData}/{@code mapData}/{@code listData}, holding the very argument list it was
     *       built from. Like upstream's {@code Data} tree it shares its sub-terms, so building one
     *       is O(1) whatever the children's size; it is read structurally by {@link DataNodes}.
     * </ul>
     *
     * <p>{@link #cbor()} is the byte seam out: for a node it encodes the value in one pass into one
     * buffer (not memoized), exactly as the builder used to when it encoded eagerly. Evaluation
     * never calls it on a node except on a small one ({@link
     * DataNodes#COMPARE_BY_ENCODING_MAX_BYTES}): {@code serialiseData} writes a node's canonical
     * encoding straight from the tree after its size charge, and {@code unValueData} reads the tree
     * (F1). A diagnostic that calls it on a large shared node pays for the whole expansion.
     *
     * <p>Not a record: equality is identity (a record compared its array by reference), which is
     * all any caller relied on; {@code Data} equality is {@link DataNodes#equal}.
     */
    final class DataValue implements Const {
      /** {@link #kind()}: the value is its CBOR bytes. */
      static final byte BYTES = 0;

      /** {@link #kind()}: a {@code Constr} node. */
      static final byte CONSTR = 1;

      /** {@link #kind()}: a {@code Map} node. */
      static final byte MAP = 2;

      /** {@link #kind()}: a {@code List} node. */
      static final byte LIST = 3;

      private final byte kind;

      /** The encoding of a {@link #BYTES} value; {@code null} for a node. */
      private final byte[] bytes;

      /** A {@code Constr} node's index; {@code null} otherwise. */
      private final java.math.BigInteger tag;

      /**
       * A node's children: the fields ({@code [Data]}), the pairs ({@code [(Data, Data)]}) or the
       * elements ({@code [Data]}) it was built from.
       */
      private final ProtoList children;

      // Memos of a node, published racily but safely (volatile; idempotent values).
      private volatile long encodedLength = -1;
      private volatile long size = -1;
      private volatile long nodeCount = -1;
      private volatile ProtoPair constrPair;

      /**
       * A {@code Data} value from its CBOR encoding — the seam where a value enters (ledger datums,
       * redeemers, the script context; parsed constants). The bytes are copied, and a byte string
       * with redundant chunking is rewritten once into its canonical chunking (P1, {@link
       * DataChunkNormalizer}): the value, its measures and every charge are unchanged, but no later
       * operation re-walks thousands of chunks of an empty string.
       *
       * <p>{@code cbor} MUST already have passed the {@code Data} validators (the ledger's {@code
       * PlutusDataGrammar} for transaction data and the script context it builds from it): the
       * rewrite is verdict-preserving only on accepted input and can turn a refused encoding into
       * an accepted one (L5, see {@link DataChunkNormalizer}).
       */
      public DataValue(byte[] cbor) {
        this(DataChunkNormalizer.normalize(Objects.requireNonNull(cbor, "cbor").clone()), true);
      }

      /** Adopt {@code owned} as the encoding, without a copy or a rewrite. */
      private DataValue(byte[] owned, boolean adopt) {
        this.bytes = owned;
        this.kind = BYTES;
        this.tag = null;
        this.children = null;
      }

      private DataValue(byte kind, java.math.BigInteger tag, ProtoList children) {
        this.kind = kind;
        this.bytes = null;
        this.tag = tag;
        this.children = children;
      }

      /**
       * Wrap an already-unshared {@code byte[]} (e.g. freshly allocated by {@code
       * Arrays.copyOfRange}) without copying it again: a slice of a value that already entered
       * through a seam, or an encoding a builtin just produced. A {@code null} argument is
       * rejected.
       */
      static DataValue fromOwnedBytes(byte[] owned) {
        return new DataValue(Objects.requireNonNull(owned, "owned"), true);
      }

      /**
       * As {@link #fromOwnedBytes}, for an encoding entering at a seam (a flat-decoded {@code con
       * data} constant): its redundantly chunked byte strings are rewritten once (P1). The caller
       * MUST have validated {@code owned} first ({@code PlutusDataValidator.validateFlatConstant}):
       * the rewrite is verdict-preserving only on accepted input (L5, see {@link
       * DataChunkNormalizer}).
       */
      static DataValue fromOwnedEncoded(byte[] owned) {
        return new DataValue(
            DataChunkNormalizer.normalize(Objects.requireNonNull(owned, "owned")), true);
      }

      /** A {@code Constr} node over validated {@code [Data]} fields. */
      static DataValue constrNode(java.math.BigInteger tag, ProtoList fields) {
        return new DataValue(CONSTR, Objects.requireNonNull(tag, "tag"), fields);
      }

      /** A {@code Map} node over validated {@code [(Data, Data)]} pairs. */
      static DataValue mapNode(ProtoList pairs) {
        return new DataValue(MAP, null, pairs);
      }

      /** A {@code List} node over validated {@code [Data]} elements. */
      static DataValue listNode(ProtoList elements) {
        return new DataValue(LIST, null, elements);
      }

      /**
       * The value's CBOR encoding — the byte seam. For a node it is encoded on each call, in one
       * pass and not memoized (see the class comment). The returned array of a byte-backed value is
       * the value's own: callers must not modify it.
       */
      public byte[] cbor() {
        if (bytes != null) {
          return bytes;
        }
        // Encoded afresh on each call, never memoized (F1): a memo per level kept every
        // intermediate expansion of a shared tree reachable.
        return BuiltinCbor.encodeNode(this);
      }

      /** {@link #BYTES}, {@link #CONSTR}, {@link #MAP} or {@link #LIST}. */
      byte kind() {
        return kind;
      }

      /** Whether this is a node (built by a container builtin) rather than bytes. */
      boolean isNode() {
        return bytes == null;
      }

      /** A {@code Constr} node's index. */
      java.math.BigInteger tag() {
        return tag;
      }

      /** A node's children (see the field). */
      ProtoList children() {
        return children;
      }

      /** A {@code Constr} node's {@code unConstrData} result, built once. */
      ProtoPair constrPair() {
        ProtoPair p = constrPair;
        if (p == null) {
          p = new ProtoPair(IntegerValue.of(tag), children);
          constrPair = p;
        }
        return p;
      }

      long encodedLengthMemo() {
        return encodedLength;
      }

      void setEncodedLengthMemo(long len) {
        encodedLength = len;
      }

      long sizeMemo() {
        return size;
      }

      void setSizeMemo(long s) {
        size = s;
      }

      long nodeCountMemo() {
        return nodeCount;
      }

      void setNodeCountMemo(long n) {
        nodeCount = n;
      }

      @Override
      public boolean equals(Object o) {
        return this == o || (bytes != null && o instanceof DataValue d && d.bytes == bytes);
      }

      @Override
      public int hashCode() {
        return bytes != null ? System.identityHashCode(bytes) : System.identityHashCode(this);
      }

      @Override
      public String toString() {
        return bytes != null
            ? "DataValue[cbor=" + bytes + "]"
            : "DataValue[node " + kind + ", " + children.elements().size() + " children]";
      }
    }

    record Bls12_381_G1_Element(byte[] compressed) implements Const {
      public Bls12_381_G1_Element {
        compressed = compressed.clone();
      }
    }

    record Bls12_381_G2_Element(byte[] compressed) implements Const {
      public Bls12_381_G2_Element {
        compressed = compressed.clone();
      }
    }

    record Bls12_381_MlResult(byte[] bytes) implements Const {
      public Bls12_381_MlResult {
        bytes = bytes.clone();
      }
    }

    /**
     * A built-in {@code list a}. {@code elementType} is the element type {@code a}: the type is
     * part of the list, so that an empty list is typed too. {@code mkCons} checks its head against
     * it, as upstream checks the head's type tag against the list's.
     *
     * <p>Every list a script can reach carries it: a list constant takes it from the script (the
     * flat decoder and the textual parser), a builtin's result from the builtin's type ({@code
     * mkNilData}, {@code unListData}, …) or from its argument ({@code mkCons}, {@code tailList},
     * {@code dropList}), and the tail a {@code case} hands its branch from the list it splits.
     * {@code null} is left for a list built in Java with the one-argument constructor, which no
     * script sees (a Data encoder's argument, a test's input): such a list has no known type and is
     * not checked.
     */
    record ProtoList(Type elementType, List<Const> elements) implements Const {
      /** A list without an element type: for Java code that never hands the list to a script. */
      public ProtoList(List<Const> elements) {
        this(null, elements);
      }
    }

    /**
     * A built-in {@code Array a} (CIP-138, {@code DefaultUniProtoArray}) — a distinct type from
     * {@link ProtoList} with constant-time indexing.
     *
     * <p>{@code elementType} is the element type {@code a}, as for a {@link ProtoList}: the type is
     * part of the array, so that an empty array is typed too, and {@code mkCons} compares it with
     * the element type of a list of arrays as upstream compares the two type tags. An array
     * constant takes it from the script (the flat decoder and the textual parser), {@code
     * listToArray} from its list. {@code null} is left for an array built in Java with the
     * one-argument constructor, which no script sees; its type is then read off its first element.
     */
    record ProtoArray(Type elementType, List<Const> elements) implements Const {
      /** An array without an element type: for Java code that never hands the array to a script. */
      public ProtoArray(List<Const> elements) {
        this(null, elements);
      }
    }

    record ProtoPair(Const fst, Const snd) implements Const {}

    /**
     * A built-in multi-asset {@code Value} (CIP-153, {@code DefaultUniValue}).
     *
     * <p>Canonical nested map {@code policyId -> tokenName -> quantity}, keyed by the <b>lowercase
     * hex</b> of each bytestring (hex lexicographic order equals byte lexicographic order, so a
     * {@link java.util.SortedMap} keeps the CIP-153 canonical ordering for free). Invariants —
     * enforced where values are built: strictly-ascending unique keys at both levels, no empty
     * inner maps, no zero quantities. The maps are made deeply immutable here.
     */
    record ValueValue(
        java.util.SortedMap<String, java.util.SortedMap<String, java.math.BigInteger>> assets)
        implements Const {
      public ValueValue {
        if (assets instanceof FrozenAssets frozen) {
          // Already frozen with cached metrics — keep directly.
          assets = frozen;
        } else if (assets instanceof PreFrozen pre) {
          // wrapOwned's handover: a fully-owned outer map whose inner maps are already frozen —
          // freeze the outer shell without cloning any entry again.
          long totalSize = 0;
          long maxInner = 0;
          for (var inner : pre.values()) {
            int size = inner.size();
            totalSize += size;
            maxInner = Math.max(maxInner, size);
          }
          assets = new FrozenAssets(pre, totalSize, maxInner);
        } else {
          var copy =
              new java.util.TreeMap<String, java.util.SortedMap<String, java.math.BigInteger>>();
          long totalSize = 0;
          long maxInner = 0;
          for (var e : assets.entrySet()) {
            var frozen =
                java.util.Collections.unmodifiableSortedMap(new java.util.TreeMap<>(e.getValue()));
            copy.put(e.getKey(), frozen);
            totalSize += frozen.size();
            maxInner = Math.max(maxInner, frozen.size());
          }
          assets = new FrozenAssets(copy, totalSize, maxInner);
        }
      }

      /**
       * An immutable outer map with cached {@code ValueTotalSize}/{@code ValueMaxDepth} inputs: the
       * total number of (policy, token) entries and the largest inner-map size. Every {@link
       * ValueValue} instance wraps one, so the cost measures read the cached fields with zero
       * iteration.
       */
      static final class FrozenAssets
          extends java.util.AbstractMap<String, java.util.SortedMap<String, java.math.BigInteger>>
          implements java.util.SortedMap<
              String, java.util.SortedMap<String, java.math.BigInteger>> {
        private final java.util.SortedMap<String, java.util.SortedMap<String, java.math.BigInteger>>
            delegate;
        final long totalSize;
        final long maxInner;

        FrozenAssets(
            java.util.SortedMap<String, java.util.SortedMap<String, java.math.BigInteger>> raw,
            long totalSize,
            long maxInner) {
          this.delegate = java.util.Collections.unmodifiableSortedMap(raw);
          this.totalSize = totalSize;
          this.maxInner = maxInner;
        }

        @Override
        public int size() {
          return delegate.size();
        }

        @Override
        public boolean isEmpty() {
          return delegate.isEmpty();
        }

        @Override
        public boolean containsKey(Object k) {
          return delegate.containsKey(k);
        }

        @Override
        public java.util.SortedMap<String, java.math.BigInteger> get(Object k) {
          return delegate.get(k);
        }

        @Override
        public java.util.Comparator<? super String> comparator() {
          return delegate.comparator();
        }

        @Override
        public String firstKey() {
          return delegate.firstKey();
        }

        @Override
        public String lastKey() {
          return delegate.lastKey();
        }

        @Override
        public java.util.Set<String> keySet() {
          return delegate.keySet();
        }

        @Override
        public java.util.Collection<java.util.SortedMap<String, java.math.BigInteger>> values() {
          return delegate.values();
        }

        @Override
        public java.util.Set<Entry<String, java.util.SortedMap<String, java.math.BigInteger>>>
            entrySet() {
          return delegate.entrySet();
        }

        @Override
        public java.util.SortedMap<String, java.util.SortedMap<String, java.math.BigInteger>>
            subMap(String from, String to) {
          return delegate.subMap(from, to);
        }

        @Override
        public java.util.SortedMap<String, java.util.SortedMap<String, java.math.BigInteger>>
            headMap(String to) {
          return delegate.headMap(to);
        }

        @Override
        public java.util.SortedMap<String, java.util.SortedMap<String, java.math.BigInteger>>
            tailMap(String from) {
          return delegate.tailMap(from);
        }
      }

      /**
       * Marker for a fully-owned outer map handed to {@link #wrapOwned}: only that factory can mint
       * one, so the compact constructor's no-copy branch is unreachable with caller-owned input and
       * the public constructor keeps its full defensive deep copy for everything else. (A trusted
       * private {@code (SortedMap, boolean)} constructor cannot skip the copy — an auxiliary record
       * constructor must delegate to the canonical one, which would copy again — so the trust
       * signal travels on the argument type instead.)
       */
      private static final class PreFrozen
          extends java.util.TreeMap<String, java.util.SortedMap<String, java.math.BigInteger>> {
        PreFrozen() {
          super();
        }

        PreFrozen(
            java.util.SortedMap<String, java.util.SortedMap<String, java.math.BigInteger>> owned) {
          super(owned);
        }
      }

      /**
       * A fresh, fully-owned outer map ready for the caller to populate and hand to {@link
       * #wrapOwned} — already a {@code PreFrozen}, so the handover skips the outer copy.
       */
      static java.util.TreeMap<String, java.util.SortedMap<String, java.math.BigInteger>>
          newOwnedOuter() {
        return new PreFrozen();
      }

      /**
       * A fully-owned copy of {@code source}, ready for the caller to mutate and hand to {@link
       * #wrapOwned} — already a {@code PreFrozen}, so the handover skips the second outer copy.
       */
      static java.util.TreeMap<String, java.util.SortedMap<String, java.math.BigInteger>>
          newOwnedOuter(
              java.util.SortedMap<String, java.util.SortedMap<String, java.math.BigInteger>>
                  source) {
        return new PreFrozen(source);
      }

      /**
       * Wrap a fully-owned outer map — built fresh by the caller, with inner maps the caller gives
       * up — freezing each inner map in place (shared, already-frozen inners are only re-wrapped)
       * and the outer shell without cloning the entries again. The result is exactly as immutable
       * as the public constructor's, and shares structure with the source maps, so the caller must
       * not retain them.
       */
      static ValueValue wrapOwned(
          java.util.TreeMap<String, java.util.SortedMap<String, java.math.BigInteger>> ownedOuter) {
        long totalSize = 0;
        long maxInner = 0;
        for (var e : ownedOuter.entrySet()) {
          // Freeze only still-mutable inner maps: an already-frozen (shared) inner passes
          // through untouched instead of gaining a second unmodifiable wrapper.
          if (e.getValue() instanceof java.util.TreeMap<String, java.math.BigInteger> tm) {
            e.setValue(java.util.Collections.unmodifiableSortedMap(tm));
          }
          int size = e.getValue().size();
          totalSize += size;
          maxInner = Math.max(maxInner, size);
        }
        PreFrozen pre = ownedOuter instanceof PreFrozen p ? p : new PreFrozen(ownedOuter);
        return new ValueValue(new FrozenAssets(pre, totalSize, maxInner));
      }
    }
  }

  // ---- Type (of a built-in constant) ------------------------------------------

  /**
   * The type of a built-in constant: a type of upstream's default universe that has values ({@code
   * DefaultUni}, {@code plutus-core/plutus-core/src/PlutusCore/Default/Universe.hs}).
   *
   * <p>Two types are the same type exactly when they are {@link Object#equals equal}. The applied
   * types are records, which compare their arguments, so {@code list (pair integer integer)} is not
   * {@code list (pair data data)}: the structural equality of upstream's {@code geq} ({@code
   * Universe.hs:207-273} at plutus 1.67.0.0), which {@code mkCons} checks its head with.
   */
  public sealed interface Type permits Type.Ground, Type.ListOf, Type.ArrayOf, Type.PairOf {

    Type INTEGER = Ground.INTEGER;
    Type BYTESTRING = Ground.BYTESTRING;
    Type STRING = Ground.STRING;
    Type UNIT = Ground.UNIT;
    Type BOOL = Ground.BOOL;
    Type DATA = Ground.DATA;
    Type BLS12_381_G1_ELEMENT = Ground.BLS12_381_G1_ELEMENT;
    Type BLS12_381_G2_ELEMENT = Ground.BLS12_381_G2_ELEMENT;
    Type BLS12_381_ML_RESULT = Ground.BLS12_381_ML_RESULT;
    Type VALUE = Ground.VALUE;

    /** A type without arguments; the name is the one the textual syntax uses. */
    enum Ground implements Type {
      INTEGER("integer"),
      BYTESTRING("bytestring"),
      STRING("string"),
      UNIT("unit"),
      BOOL("bool"),
      DATA("data"),
      BLS12_381_G1_ELEMENT("bls12_381_G1_element"),
      BLS12_381_G2_ELEMENT("bls12_381_G2_element"),
      BLS12_381_ML_RESULT("bls12_381_mlresult"),
      VALUE("value");

      private final String text;

      Ground(String text) {
        this.text = text;
      }

      @Override
      public String toString() {
        return text;
      }
    }

    /** {@code list a}. */
    record ListOf(Type element) implements Type {
      @Override
      public String toString() {
        return print(this);
      }
    }

    /** {@code array a}. */
    record ArrayOf(Type element) implements Type {
      @Override
      public String toString() {
        return print(this);
      }
    }

    /** {@code pair a b}. */
    record PairOf(Type first, Type second) implements Type {
      @Override
      public String toString() {
        return print(this);
      }
    }

    /**
     * How many levels of a type are printed; what nests deeper is printed as {@code …}. A script
     * chooses how deep the types of its constants nest, and a type is printed into the message of a
     * failed evaluation: printed whole, the script would choose what that message costs.
     */
    int PRINTED_DEPTH = 6;

    /** The type in the textual syntax, e.g. {@code (list (pair data data))}. */
    static String print(Type type) {
      var out = new StringBuilder();
      print(type, PRINTED_DEPTH, out);
      return out.toString();
    }

    private static void print(Type type, int depth, StringBuilder out) {
      if (depth == 0) {
        out.append('…');
        return;
      }
      switch (type) {
        case Ground ground -> out.append(ground.text);
        case ListOf(var element) -> {
          out.append("(list ");
          print(element, depth - 1, out);
          out.append(')');
        }
        case ArrayOf(var element) -> {
          out.append("(array ");
          print(element, depth - 1, out);
          out.append(')');
        }
        case PairOf(var first, var second) -> {
          out.append("(pair ");
          print(first, depth - 1, out);
          out.append(' ');
          print(second, depth - 1, out);
          out.append(')');
        }
      }
    }
  }

  // ---- Builtins ---------------------------------------------------------------

  /**
   * The set of builtin functions. The first ctor argument is the <b>flat encoding tag</b> — it is
   * on the wire and <b>must equal the canonical Plutus {@code DefaultFun} {@code Flat} tag
   * exactly</b> (a fixed 7-bit field, {@code builtinTagWidth = 7}). The tags below are the upstream
   * {@code IntersectMBO/plutus} {@code PlutusCore.Default.Builtins} {@code instance Flat
   * DefaultFun} assignments (verified against the canonical {@code uplc} decoder); the map is
   * append-only and never reordered, so it is stable across Plutus versions. Constants are declared
   * in tag order.
   *
   * <p>{@code byIndex(tag)} resolves a tag to its builtin via the {@code index} field (not
   * declaration ordinal), so adding/removing constants cannot silently shift the wire mapping. The
   * five {@code *_AGGREGATE} builtins are <b>not</b> canonical {@code DefaultFun} members (no
   * upstream Flat tag); they are given out-of-band sentinel tags (≥200) so they can never collide
   * with a real on-chain tag while remaining addressable by name for the textual parser.
   *
   * <p>The second ctor argument is the builtin's arity (number of term args).
   */
  public enum BuiltinFunction {
    // --- Integers ---
    ADD_INTEGER(0, 2),
    SUBTRACT_INTEGER(1, 2),
    MULTIPLY_INTEGER(2, 2),
    DIVIDE_INTEGER(3, 2),
    QUOTIENT_INTEGER(4, 2),
    REMAINDER_INTEGER(5, 2),
    MOD_INTEGER(6, 2),
    EQUALS_INTEGER(7, 2),
    LESS_THAN_INTEGER(8, 2),
    LESS_THAN_EQUALS_INTEGER(9, 2),

    // --- Bytestrings ---
    APPEND_BYTESTRING(10, 2),
    CONS_BYTESTRING(11, 2),
    SLICE_BYTESTRING(12, 3),
    LENGTH_OF_BYTESTRING(13, 1),
    INDEX_BYTESTRING(14, 2),
    EQUALS_BYTESTRING(15, 2),
    LESS_THAN_BYTESTRING(16, 2),
    LESS_THAN_EQUALS_BYTESTRING(17, 2),

    // --- Cryptography / hashing ---
    SHA2_256(18, 1),
    SHA3_256(19, 1),
    BLAKE2B_256(20, 1),
    VERIFY_ED25519_SIGNATURE(21, 3),

    // --- Strings ---
    APPEND_STRING(22, 2),
    EQUALS_STRING(23, 2),
    ENCODE_UTF8(24, 1),
    DECODE_UTF8(25, 1),

    // --- Bool ---
    IF_THEN_ELSE(26, 3),

    // --- Unit ---
    CHOOSE_UNIT(27, 2),

    // --- Tracing ---
    TRACE(28, 2),

    // --- Pairs ---
    FST_PAIR(29, 1),
    SND_PAIR(30, 1),

    // --- Lists ---
    CHOOSE_LIST(31, 3),
    MK_CONS(32, 2),
    HEAD_LIST(33, 1),
    TAIL_LIST(34, 1),
    NULL_LIST(35, 1),

    // --- Data ---
    CHOOSE_DATA(36, 6),
    CONSTR_DATA(37, 2),
    MAP_DATA(38, 1),
    LIST_DATA(39, 1),
    I_DATA(40, 1),
    B_DATA(41, 1),
    UN_CONSTR_DATA(42, 1),
    UN_MAP_DATA(43, 1),
    UN_LIST_DATA(44, 1),
    UN_I_DATA(45, 1),
    UN_B_DATA(46, 1),
    EQUALS_DATA(47, 2),

    // --- Misc constructors ---
    MK_PAIR_DATA(48, 2),
    MK_NIL_DATA(49, 1),
    MK_NIL_PAIR_DATA(50, 1),
    SERIALISE_DATA(51, 1),

    // --- secp256k1 (M5.1) ---
    VERIFY_ECDSA_SECP256K1_SIGNATURE(52, 3),
    VERIFY_SCHNORR_SECP256K1_SIGNATURE(53, 3),

    // --- BLS12-381 (V2+) ---
    BLS12_381_G1_ADD(54, 2),
    BLS12_381_G1_NEG(55, 1),
    BLS12_381_G1_SCALAR_MUL(56, 2),
    BLS12_381_G1_EQUAL(57, 2),
    BLS12_381_G1_COMPRESS(58, 1),
    BLS12_381_G1_UNCOMPRESS(59, 1),
    BLS12_381_G1_HASH_TO_GROUP(60, 2),
    BLS12_381_G2_ADD(61, 2),
    BLS12_381_G2_NEG(62, 1),
    BLS12_381_G2_SCALAR_MUL(63, 2),
    BLS12_381_G2_EQUAL(64, 2),
    BLS12_381_G2_COMPRESS(65, 1),
    BLS12_381_G2_UNCOMPRESS(66, 1),
    BLS12_381_G2_HASH_TO_GROUP(67, 2),
    BLS12_381_MILLER_LOOP(68, 2),
    BLS12_381_MUL_ML_RESULT(69, 2),
    BLS12_381_FINAL_VERIFY(70, 2),

    // --- Keccak256 / Blake2b-224 (V3+) ---
    KECCAK_256(71, 1),
    BLAKE2B_224(72, 1),

    // --- ByteString <-> Integer conversions (V3+) ---
    INTEGER_TO_BYTE_STRING(73, 3),
    BYTE_STRING_TO_INTEGER(74, 2),

    // --- Bitwise logical (V3+) ---
    AND_BYTE_STRING(75, 3),
    OR_BYTE_STRING(76, 3),
    XOR_BYTE_STRING(77, 3),
    COMPLEMENT_BYTE_STRING(78, 1),
    READ_BIT(79, 2),
    WRITE_BITS(80, 3),
    REPLICATE_BYTE(81, 2),
    SHIFT_BYTE_STRING(82, 2),
    ROTATE_BYTE_STRING(83, 2),
    COUNT_SET_BITS(84, 1),
    FIND_FIRST_SET_BIT(85, 1),

    // --- Ripemd160 / ExpMod (V3+) ---
    RIPEMD_160(86, 1),
    EXP_MOD_INTEGER(87, 3),

    // --- List / Array builtins (VanRossum/PV11) ---
    DROP_LIST(88, 2),
    LENGTH_OF_ARRAY(89, 1),
    LIST_TO_ARRAY(90, 1),
    INDEX_ARRAY(91, 2),

    // --- BLS12-381 multi-scalar multiplication (CIP-133, VanRossum/PV11) ---
    BLS12_381_G1_MULTI_SCALAR_MUL(92, 2),
    BLS12_381_G2_MULTI_SCALAR_MUL(93, 2),

    // --- Multi-asset Value / MaryEraValue (CIP-153, VanRossum/PV11) ---
    INSERT_COIN(94, 4),
    LOOKUP_COIN(95, 3),
    UNION_VALUE(96, 2),
    VALUE_CONTAINS(97, 2),
    VALUE_DATA(98, 1),
    UN_VALUE_DATA(99, 1),
    SCALE_VALUE(100, 2),

    // --- Batch 7 (Dijkstra/PV12, plutus 1.73): value filters and indexed array reads ---
    MULTI_INDEX_ARRAY(101, 2),
    POLICIES(102, 1),
    ASSET_COUNT(103, 1),
    KEEP_POLICIES(104, 2),
    DROP_POLICIES(105, 2),

    // --- Non-canonical BLS aggregate helpers (no upstream Flat tag) ---
    // Sentinel tags ≥200: addressable by name, never decodable from a real
    // on-chain script (canonical tags only run 0..105).
    BLS12_381_G1_ADD_AGGREGATE(200, 1),
    BLS12_381_G2_ADD_AGGREGATE(201, 1),
    BLS12_381_G1_VERIFY_AGGREGATE(202, 2),
    BLS12_381_G2_VERIFY_AGGREGATE(203, 2),
    BLS12_381_GG_VERIFY_AGGREGATE(204, 3);

    private final int index;
    private final int arity;

    BuiltinFunction(int index, int arity) {
      this.index = index;
      this.arity = arity;
    }

    public int index() {
      return index;
    }

    public int arity() {
      return arity;
    }

    // Resolve by the wire tag (the `index` field), NOT by declaration ordinal,
    // so the flat mapping is decoupled from enum order and tolerates gaps (e.g.
    // the sentinel-tagged *_AGGREGATE builtins leave 101..199 empty).
    private static final BuiltinFunction[] BY_INDEX = buildByIndex();

    /**
     * Flat tags at/above this are non-canonical sentinels (the {@code *_AGGREGATE} helpers) — NOT
     * real {@code DefaultFun} members. They must never resolve from a wire/on-chain builtin index:
     * cardano-node rejects an unknown/unavailable builtin tag at script decode, so resolving one
     * here would let a flat script run an uncosted (ZERO-budget) builtin the network rejects — a
     * DoS + a consensus divergence (lode/research/fuzzing/uplc-attack-surface.md U-3). They stay
     * addressable by NAME (the textual parser uses the name map, not {@code byIndex}).
     */
    static final int FIRST_NON_CANONICAL_INDEX = 200;

    private static BuiltinFunction[] buildByIndex() {
      int max = 0;
      for (BuiltinFunction b : values()) {
        if (b.index < FIRST_NON_CANONICAL_INDEX) {
          max = Math.max(max, b.index);
        }
      }
      BuiltinFunction[] arr = new BuiltinFunction[max + 1];
      for (BuiltinFunction b : values()) {
        if (b.index < FIRST_NON_CANONICAL_INDEX) {
          arr[b.index] = b;
        }
      }
      return arr;
    }

    /** Resolve a wire/on-chain builtin tag; rejects unknown and non-canonical (sentinel) tags. */
    public static BuiltinFunction byIndex(int index) {
      if (index < 0 || index >= BY_INDEX.length || BY_INDEX[index] == null) {
        throw new IllegalArgumentException("unknown builtin index " + index);
      }
      return BY_INDEX[index];
    }
  }
}
