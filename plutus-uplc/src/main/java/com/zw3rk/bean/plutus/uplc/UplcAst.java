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
import java.util.List;

/**
 * UPLC (Untyped Plutus Core) AST — the intermediate language Plutus scripts
 * compile to. Modeled as idiomatic Java 25: sealed interfaces for sum types,
 * records for product types, exhaustive pattern-matching switch.
 *
 * <p>The AST mirrors PluC's {@code uplc_ast.h} but structured the Java way:
 * closures are {@link Closure} (term + environment), not separate node types.
 * Builtin functions carry their arity and cost-function index directly.
 *
 * <p>Terms are immutable. Substitution produces new terms rather than mutating
 * in place. The de Bruijn index {@code 0} means the closest binder.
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

    /** A named or de-Bruijn variable reference. Index 0 = closest binder. */
    record Variable(Name name) implements Term {}

    /** Lambda abstraction: {@code (lam name body)}. */
    record Lambda(Name name, Term body) implements Term {}

    /** Function application: {@code [fun arg]}. */
    record Apply(Term function, Term argument) implements Term {}

    /** A literal constant value. */
    record Constant(Const value) implements Term {}

    /** A reference to a builtin function by index. */
    record Builtin(int index, java.util.List<Type> forceTypes) implements Term {
      public Builtin(int index) {
        this(index, java.util.List.of());
      }
    }

    /** Suspends (delays) a computation: {@code (delay term)}. */
    record Delay(Term term) implements Term {}

    /** Forces a suspended computation: {@code (force term)}. */
    record Force(Term term) implements Term {}

    /** An error term (computation that aborts). */
    record Error() implements Term {}

    /** Data constructor: tag and fields. */
    record Constr(java.math.BigInteger tag, java.util.List<Term> fields) implements Term {}

    /** A branch in a {@link Case} expression: pattern-match on constructor tag. */
    record Branch(long constrTag, java.util.List<Name> bindings, Term body) {}

    /** Pattern-matching: evaluate scrutinee, dispatch to matching branch. */
    record Case(Term scrutinee, java.util.List<Branch> branches) implements Term {}
  }

  // ---- Name -------------------------------------------------------------------

  /**
   * A variable name. Either textual (for pretty-printing) or de Bruijn.
   * Textual names carry the string; de Bruijn indices are stored in the
   * {@link Variable} term itself (the index is the Name, not a field).
   */
  public record Name(String text, int deBruijnIndex) {
    public static final Name WILDCARD = new Name("_", 0);

    public static Name text(String text) {
      return new Name(text, -1);
    }

    public static Name deBruijn(int index) {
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

    record IntegerValue(java.math.BigInteger value) implements Const {}
    record ByteStringValue(byte[] bytes) implements Const {
      public ByteStringValue {
        bytes = bytes.clone();
      }
    }
    record StringValue(String value) implements Const {}
    record UnitValue() implements Const {}
    record BoolValue(boolean value) implements Const {}
    record DataValue(byte[] cbor) implements Const {
      public DataValue {
        cbor = cbor.clone();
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
    record ProtoList(List<Const> elements) implements Const {}

    /** A built-in {@code Array a} (CIP-138, {@code DefaultUniProtoArray}) — a
     *  distinct type from {@link ProtoList} with constant-time indexing. */
    record ProtoArray(List<Const> elements) implements Const {}

    record ProtoPair(Const fst, Const snd) implements Const {}

    /**
     * A built-in multi-asset {@code Value} (CIP-153, {@code DefaultUniValue}).
     *
     * <p>Canonical nested map {@code policyId -> tokenName -> quantity}, keyed by
     * the <b>lowercase hex</b> of each bytestring (hex lexicographic order equals
     * byte lexicographic order, so a {@link java.util.SortedMap} keeps the
     * CIP-153 canonical ordering for free). Invariants — enforced where values
     * are built: strictly-ascending unique keys at both levels, no empty inner
     * maps, no zero quantities. The maps are made deeply immutable here.
     */
    record ValueValue(
        java.util.SortedMap<String, java.util.SortedMap<String, java.math.BigInteger>> assets)
        implements Const {
      public ValueValue {
        var copy =
            new java.util.TreeMap<String, java.util.SortedMap<String, java.math.BigInteger>>();
        for (var e : assets.entrySet()) {
          copy.put(e.getKey(),
              java.util.Collections.unmodifiableSortedMap(new java.util.TreeMap<>(e.getValue())));
        }
        assets = java.util.Collections.unmodifiableSortedMap(copy);
      }
    }
  }

  // ---- Type (for builtin force types) -----------------------------------------

  /** A UPLC type tag for builtin force-type annotations. */
  public enum Type {
    INTEGER, BYTESTRING, STRING, UNIT, BOOL,
    PAIR, LIST, DATA
  }

  // ---- Builtins ---------------------------------------------------------------

  /**
   * The set of builtin functions. Each has an index, arity, and cost function.
   * Indices must match the UPLC spec exactly — they are on the wire.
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

    // --- Cryptography / hashing ---
    SHA2_256(16, 1),
    SHA3_256(17, 1),
    BLAKE2B_256(18, 1),
    VERIFY_ED25519_SIGNATURE(19, 3),
    VERIFY_ECDSA_SECP256K1_SIGNATURE(20, 3),   // M5.1
    VERIFY_SCHNORR_SECP256K1_SIGNATURE(21, 3),  // M5.1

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
    SERIALISE_DATA(48, 1),

    // --- Misc ---
    MK_PAIR_DATA(49, 2),
    MK_NIL_DATA(50, 1),
    MK_NIL_PAIR_DATA(51, 1),

    // --- BLS12-381 (V2+) ---
    BLS12_381_G1_ADD(52, 2),
    BLS12_381_G1_NEG(53, 1),
    BLS12_381_G1_SCALAR_MUL(54, 2),
    BLS12_381_G1_EQUAL(55, 2),
    BLS12_381_G1_HASH_TO_GROUP(56, 2),
    BLS12_381_G1_COMPRESS(57, 1),
    BLS12_381_G1_UNCOMPRESS(58, 1),
    BLS12_381_G2_ADD(59, 2),
    BLS12_381_G2_NEG(60, 1),
    BLS12_381_G2_SCALAR_MUL(61, 2),
    BLS12_381_G2_EQUAL(62, 2),
    BLS12_381_G2_HASH_TO_GROUP(63, 2),
    BLS12_381_G2_COMPRESS(64, 1),
    BLS12_381_G2_UNCOMPRESS(65, 1),
    BLS12_381_MILLER_LOOP(66, 2),
    BLS12_381_MUL_ML_RESULT(67, 2),
    BLS12_381_FINAL_VERIFY(68, 2),

    // --- ByteString to Integer conversions (V3+) ---
    BYTE_STRING_TO_INTEGER(69, 2),
    INTEGER_TO_BYTE_STRING(70, 3),

    // --- Keccak256 (V3+) ---
    KECCAK_256(71, 1),

    // --- Blake2b-224 (V3+) ---
    BLAKE2B_224(72, 1),

    // --- BLS12-381 aggregate (V3+) ---
    BLS12_381_G1_ADD_AGGREGATE(73, 1),
    BLS12_381_G2_ADD_AGGREGATE(74, 1),
    BLS12_381_G1_VERIFY_AGGREGATE(75, 2),
    BLS12_381_G2_VERIFY_AGGREGATE(76, 2),
    BLS12_381_GG_VERIFY_AGGREGATE(77, 3),

    // --- Bitwise logical (V3+) ---
    AND_BYTE_STRING(78, 3),
    OR_BYTE_STRING(79, 3),
    XOR_BYTE_STRING(80, 3),
    COMPLEMENT_BYTE_STRING(81, 1),
    READ_BIT(82, 2),
    WRITE_BITS(83, 3),
    REPLICATE_BYTE(84, 2),
    SHIFT_BYTE_STRING(85, 2),
    ROTATE_BYTE_STRING(86, 2),
    COUNT_SET_BITS(87, 1),
    FIND_FIRST_SET_BIT(88, 1),

    // --- Integer (V3+) ---
    EXP_MOD_INTEGER(89, 3),
    RIPEMD_160(90, 1),
    LESS_THAN_BYTESTRING(91, 2),
    LESS_THAN_EQUALS_BYTESTRING(92, 2),
    DROP_LIST(93, 2),

    // --- V3 Array builtins ---
    LENGTH_OF_ARRAY(94, 1),
    LIST_TO_ARRAY(95, 1),
    INDEX_ARRAY(96, 2),

    // --- BLS12-381 multi-scalar multiplication (CIP-133, VanRossum/PV11) ---
    BLS12_381_G1_MULTI_SCALAR_MUL(97, 2),
    BLS12_381_G2_MULTI_SCALAR_MUL(98, 2),

    // --- Multi-asset Value / MaryEraValue (CIP-153, VanRossum/PV11) ---
    INSERT_COIN(99, 4),
    LOOKUP_COIN(100, 3),
    UNION_VALUE(101, 2),
    VALUE_CONTAINS(102, 2),
    VALUE_DATA(103, 1),
    UN_VALUE_DATA(104, 1),
    SCALE_VALUE(105, 2);

    private final int index;
    private final int arity;

    BuiltinFunction(int index, int arity) {
      this.index = index;
      this.arity = arity;
    }

    public int index() { return index; }
    public int arity() { return arity; }
    public int forceCount() { return 0; } // Most builtins are not forced

    private static final BuiltinFunction[] BY_INDEX = values();

    public static BuiltinFunction byIndex(int index) {
      if (index < 0 || index >= BY_INDEX.length) {
        throw new IllegalArgumentException("unknown builtin index " + index);
      }
      return BY_INDEX[index];
    }
  }
}
