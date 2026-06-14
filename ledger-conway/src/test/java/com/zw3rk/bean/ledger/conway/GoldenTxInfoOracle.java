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
package com.zw3rk.bean.ledger.conway;

import com.zw3rk.bean.cbor.CborReader;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;
import java.math.BigInteger;
import java.util.HexFormat;

/**
 * The type-directed value comparator behind the offline ScriptContext oracle ({@link
 * TranslationGoldenTest}, #27). bean emits a {@code TxInfo} field as Plutus {@code Data} (CBOR);
 * the cardano-ledger golden emits the same field as the <b>cborg-Generic</b> encoding of the
 * Haskell Plutus {@code TxInfo} type. These are two encodings of the <em>same logical value</em>
 * but differ structurally in three ways, which a {@link Ty type schema} per field resolves:
 *
 * <ul>
 *   <li><b>Newtype wrapping</b> — a Haskell newtype ({@code TxId}, {@code PubKeyHash}, {@code
 *       Lovelace}, …) is bare on the Plutus-{@code Data} side ({@code toData} passes through) but
 *       cborg-wraps it {@code [0, inner]}. {@link TNewtype} makes that invisible at the value
 *       level.
 *   <li><b>Constructor-index remap</b> — a tagged union's index differs between Plutus {@code
 *       makeIsDataIndexed} (bean) and Haskell's derived {@code Generic} order (golden); e.g. {@code
 *       Maybe} is {@code Just}=0/{@code Nothing}=1 on the Plutus side but {@code Nothing}=0/{@code
 *       Just}=1 in cborg. {@link TUnion}/{@link Variant} carries both indices and normalises.
 *   <li><b>Tuples</b> — a Haskell tuple {@code (a,b)} is {@code Constr 0 [a,b]} on the Plutus side
 *       but a bare cborg array {@code [a,b]} (no index). {@link TTuple} handles both.
 * </ul>
 *
 * <p>Each decoder lowers a value to a canonical {@link String}; the oracle compares the strings, so
 * a mismatch reads as a concrete value diff. {@link #beanCanon} reads bean's Plutus {@code Data};
 * {@link #goldenCanon} reads the golden's cborg-Generic form. A field is verified byte-exact iff
 * the two canonical strings are equal across all 100 golden transactions.
 */
final class GoldenTxInfoOracle {

  private GoldenTxInfoOracle() {}

  // ---- the type schema --------------------------------------------------------

  /** A type descriptor: tells each decoder how to interpret its (differently-encoded) bytes. */
  sealed interface Ty
      permits TInt, TBytes, TBool, TData, TList, TMap, TTuple, TMaybe, TNewtype, TRecord, TUnion {}

  /** A bare integer ({@code I} / cborg int). */
  record TInt() implements Ty {}

  /**
   * A {@code Bool} — Plutus {@code Constr 0/1 []}; cborg a major-7 boolean (the {@code Interval}
   * closure).
   */
  record TBool() implements Ty {}

  /** A bare byte string ({@code B} / cborg bytes), not newtype-wrapped. */
  record TBytes() implements Ty {}

  /** Arbitrary Plutus {@code Data} (a datum/redeemer value) — compared as a canonical Data tree. */
  record TData() implements Ty {}

  /** A homogeneous list (Plutus indefinite array / cborg array). */
  record TList(Ty elem) implements Ty {}

  /**
   * A Plutus {@code Map} (Plutus CBOR map / cborg {@code AssocMap} newtype = {@code [0,[[k,v]…]]}).
   */
  record TMap(Ty key, Ty val) implements Ty {}

  /** A tuple {@code (f0,f1,…)} — Plutus {@code Constr 0 [..]} / cborg bare array {@code [..]}. */
  record TTuple(Ty[] fields) implements Ty {}

  /**
   * A {@code Maybe a} — Plutus {@code Just}=Constr 0 [x] / {@code Nothing}=Constr 1 []; cborg's
   * special {@code Serialise (Maybe a)} uses {@code Just}={@code [x]} (1-elem array) / {@code
   * Nothing}={@code []} (empty array) — NOT the Generic {@code [1,x]}/{@code [0]}.
   */
  record TMaybe(Ty inner) implements Ty {}

  /** A Haskell newtype — bare on the Plutus side, cborg-wrapped {@code [0, inner]}. */
  record TNewtype(Ty inner) implements Ty {}

  /** A single-constructor record — Plutus {@code Constr 0 [fields]} / cborg {@code [0, fields]}. */
  record TRecord(Ty[] fields) implements Ty {}

  /** A tagged union; each {@link Variant} maps its Plutus index to its cborg index. */
  record TUnion(Variant[] variants) implements Ty {}

  /**
   * One arm of a {@link TUnion}: its Plutus-Data index, its cborg-Generic index, and its fields.
   */
  record Variant(int plutusIdx, int cborgIdx, Ty[] fields) {}

  // ---- terse schema constructors (read like the spec) -------------------------

  static Ty I = new TInt();
  static Ty B = new TBytes();
  static Ty DATA = new TData();

  static Ty list(Ty e) {
    return new TList(e);
  }

  static Ty map(Ty k, Ty v) {
    return new TMap(k, v);
  }

  static Ty tuple(Ty... f) {
    return new TTuple(f);
  }

  static Ty newtype(Ty inner) {
    return new TNewtype(inner);
  }

  static Ty record(Ty... f) {
    return new TRecord(f);
  }

  static Ty union(Variant... v) {
    return new TUnion(v);
  }

  static Variant arm(int idx, Ty... f) {
    return new Variant(idx, idx, f); // Plutus index == cborg index (the common case)
  }

  static Variant arm(int plutusIdx, int cborgIdx, Ty... f) {
    return new Variant(plutusIdx, cborgIdx, f); // indices differ (e.g. Maybe)
  }

  // ---- bean side: Plutus Data ------------------------------------------------

  /**
   * Canonical string of a Plutus-{@code Data} value of type {@code ty} at the reader's position.
   */
  static String beanCanon(Ty ty, CborReader r) {
    return switch (ty) {
      case TInt ignored -> "I" + readPlutusInt(r);
      case TBytes ignored -> "B" + hex(readBytes(r));
      case TBool ignored -> {
        long tag = r.readTag(); // Plutus Bool: False=Constr 0, True=Constr 1
        int idx = tag >= 1280 ? (int) (tag - 1280 + 7) : (int) (tag - 121);
        long n = r.readArrayHeader(); // empty field array
        if (n < 0) r.tryReadBreak();
        yield idx == 1 ? "true" : "false";
      }
      case TData ignored -> dataCanonBean(r);
      case TMaybe mb -> {
        long tag = r.readTag(); // Just=Constr 0, Nothing=Constr 1
        int idx = tag >= 1280 ? (int) (tag - 1280 + 7) : (int) (tag - 121);
        long n = r.readArrayHeader();
        if (idx == 0) { // Just [x]
          String s = beanCanon(mb.inner(), r);
          if (n < 0) r.tryReadBreak();
          yield "J(" + s + ")";
        }
        if (n < 0) r.tryReadBreak(); // Nothing
        yield "N";
      }
      case TNewtype nt -> beanCanon(nt.inner(), r); // bare on the Plutus side
      case TList t -> {
        StringBuilder sb = new StringBuilder("[");
        long n = r.readArrayHeader(); // Plutus list = (in)definite array
        boolean indef = n < 0;
        boolean first = true;
        for (long i = 0; indef ? !r.tryReadBreak() : i < n; i++) {
          if (!first) sb.append(',');
          first = false;
          sb.append(beanCanon(t.elem(), r));
        }
        yield sb.append(']').toString();
      }
      case TMap t -> {
        StringBuilder sb = new StringBuilder("{");
        long n = r.readMapHeader();
        boolean indef = n < 0;
        boolean first = true;
        for (long i = 0; indef ? !r.tryReadBreak() : i < n; i++) {
          if (!first) sb.append(',');
          first = false;
          sb.append(beanCanon(t.key(), r)).append('=').append(beanCanon(t.val(), r));
        }
        yield sb.append('}').toString();
      }
      case TTuple t -> {
        r.readTag(); // Plutus tuple = Constr 0
        long n = r.readArrayHeader();
        boolean indef = n < 0;
        StringBuilder sb = new StringBuilder("(");
        for (int i = 0; i < t.fields().length; i++) {
          if (indef) r.tryReadBreak(); // ignore — fixed arity
          if (i > 0) sb.append(',');
          sb.append(beanCanon(t.fields()[i], r));
        }
        if (indef) r.tryReadBreak();
        yield sb.append(')').toString();
      }
      case TRecord t -> {
        r.readTag(); // Plutus record = Constr 0
        long n = r.readArrayHeader();
        boolean indef = n < 0;
        StringBuilder sb = new StringBuilder("R(");
        for (int i = 0; i < t.fields().length; i++) {
          if (i > 0) sb.append(',');
          sb.append(beanCanon(t.fields()[i], r));
        }
        if (indef) r.tryReadBreak();
        yield sb.append(')').toString();
      }
      case TUnion t -> {
        long tag = r.readTag(); // Plutus Constr tag 121.. / 1280..
        int plutusIdx = tag >= 1280 ? (int) (tag - 1280 + 7) : (int) (tag - 121);
        Variant v = variantByPlutus(t, plutusIdx);
        long n = r.readArrayHeader();
        boolean indef = n < 0;
        StringBuilder sb = new StringBuilder("C").append(plutusIdx).append('(');
        for (int i = 0; i < v.fields().length; i++) {
          if (i > 0) sb.append(',');
          sb.append(beanCanon(v.fields()[i], r));
        }
        if (indef) r.tryReadBreak();
        yield sb.append(')').toString();
      }
    };
  }

  // ---- golden side: cborg-Generic --------------------------------------------

  /** Canonical string of a cborg-Generic value of type {@code ty} at the reader's position. */
  static String goldenCanon(Ty ty, CborReader r) {
    return switch (ty) {
      case TInt ignored -> "I" + readCborgInt(r);
      case TBytes ignored -> "B" + hex(readBytes(r));
      case TBool ignored -> {
        if (r.peekMajorType() == 7) {
          yield r.readBool() ? "true" : "false"; // cborg Serialise Bool = a major-7 boolean
        }
        r.readArrayHeader(); // fallback: Generic nullary [idx]
        yield r.readUInt() == 1 ? "true" : "false";
      }
      case TData ignored -> dataCanonBean(r); // BuiltinData is Plutus-Data CBOR in the golden too
      case TMaybe mb -> {
        long n = r.readArrayHeader(); // cborg Maybe: Nothing=[] (len 0), Just=[x] (len 1)
        if (n == 0) yield "N";
        String s = goldenCanon(mb.inner(), r);
        if (n < 0) r.tryReadBreak();
        yield "J(" + s + ")";
      }
      case TNewtype nt -> {
        r.readArrayHeader(); // [0, inner]
        r.readUInt(); // ctorIdx 0
        yield goldenCanon(nt.inner(), r);
      }
      case TList t -> {
        StringBuilder sb = new StringBuilder("[");
        long n = r.readArrayHeader();
        boolean indef = n < 0;
        boolean first = true;
        for (long i = 0; indef ? !r.tryReadBreak() : i < n; i++) {
          if (!first) sb.append(',');
          first = false;
          sb.append(goldenCanon(t.elem(), r));
        }
        yield sb.append(']').toString();
      }
      case TMap t -> {
        // cborg AssocMap = newtype Map [(k,v)] -> [0, [ [k,v], [k,v], ... ]].
        r.readArrayHeader(); // [0, pairs]
        r.readUInt(); // ctorIdx 0
        StringBuilder sb = new StringBuilder("{");
        long n = r.readArrayHeader(); // the [(k,v)] list
        boolean indef = n < 0;
        boolean first = true;
        for (long i = 0; indef ? !r.tryReadBreak() : i < n; i++) {
          r.readArrayHeader(); // the (k,v) 2-tuple
          if (!first) sb.append(',');
          first = false;
          sb.append(goldenCanon(t.key(), r)).append('=').append(goldenCanon(t.val(), r));
        }
        yield sb.append('}').toString();
      }
      case TTuple t -> {
        r.readArrayHeader(); // bare array [f0, f1, ...] — no ctor index
        StringBuilder sb = new StringBuilder("(");
        for (int i = 0; i < t.fields().length; i++) {
          if (i > 0) sb.append(',');
          sb.append(goldenCanon(t.fields()[i], r));
        }
        yield sb.append(')').toString();
      }
      case TRecord t -> {
        r.readArrayHeader(); // [0, fields]
        r.readUInt(); // ctorIdx 0
        StringBuilder sb = new StringBuilder("R(");
        for (int i = 0; i < t.fields().length; i++) {
          if (i > 0) sb.append(',');
          sb.append(goldenCanon(t.fields()[i], r));
        }
        yield sb.append(')').toString();
      }
      case TUnion t -> {
        r.readArrayHeader(); // [cborgIdx, fields...]
        int cborgIdx = (int) r.readUInt();
        Variant v = variantByCborg(t, cborgIdx);
        StringBuilder sb = new StringBuilder("C").append(v.plutusIdx()).append('(');
        for (int i = 0; i < v.fields().length; i++) {
          if (i > 0) sb.append(',');
          sb.append(goldenCanon(v.fields()[i], r));
        }
        yield sb.append(')').toString();
      }
    };
  }

  // ---- arbitrary Plutus Data (datum / redeemer values) -----------------------

  /** Canonical Data tree from bean's Plutus-{@code Data} CBOR. */
  static String dataCanonBean(CborReader r) {
    int m = r.peekMajorType();
    switch (m) {
      case 0, 1:
        return "I" + r.readBigInteger();
      case 2:
        return "B" + hex(readBytes(r));
      case 4:
        {
          long n = r.readArrayHeader();
          boolean indef = n < 0;
          StringBuilder sb = new StringBuilder("L[");
          boolean first = true;
          for (long i = 0; indef ? !r.tryReadBreak() : i < n; i++) {
            if (!first) sb.append(',');
            first = false;
            sb.append(dataCanonBean(r));
          }
          return sb.append(']').toString();
        }
      case 5:
        {
          long n = r.readMapHeader();
          boolean indef = n < 0;
          StringBuilder sb = new StringBuilder("M{");
          boolean first = true;
          for (long i = 0; indef ? !r.tryReadBreak() : i < n; i++) {
            if (!first) sb.append(',');
            first = false;
            sb.append(dataCanonBean(r)).append('=').append(dataCanonBean(r));
          }
          return sb.append('}').toString();
        }
      case 6:
        {
          long tag = r.readTag();
          if (tag == 2) return "I" + new BigInteger(1, readBytes(r));
          if (tag == 3)
            return "I" + BigInteger.valueOf(-1).subtract(new BigInteger(1, readBytes(r)));
          int idx = tag >= 1280 ? (int) (tag - 1280 + 7) : (int) (tag - 121);
          long n = r.readArrayHeader();
          boolean indef = n < 0;
          StringBuilder sb = new StringBuilder("C").append(idx).append('[');
          boolean first = true;
          for (long i = 0; indef ? !r.tryReadBreak() : i < n; i++) {
            if (!first) sb.append(',');
            first = false;
            sb.append(dataCanonBean(r));
          }
          return sb.append(']').toString();
        }
      default:
        throw new IllegalStateException("dataCanonBean: unexpected major " + m);
    }
  }

  /**
   * Canonical Data tree from the golden's cborg-Generic {@code Data}: {@code
   * Constr=[0,idx,[Data]]}, {@code Map=[1,[[k,v]]]}, {@code List=[2,[Data]]}, {@code I=[3,int]},
   * {@code B=[4,bytes]}.
   */
  static String dataCanonGolden(CborReader r) {
    r.readArrayHeader(); // [ctorIdx, ...]
    int ctor = (int) r.readUInt();
    switch (ctor) {
      case 0:
        { // Constr Integer [Data]
          int idx = (int) r.readUInt();
          StringBuilder sb = new StringBuilder("C").append(idx).append('[');
          long n = r.readArrayHeader();
          boolean indef = n < 0;
          boolean first = true;
          for (long i = 0; indef ? !r.tryReadBreak() : i < n; i++) {
            if (!first) sb.append(',');
            first = false;
            sb.append(dataCanonGolden(r));
          }
          return sb.append(']').toString();
        }
      case 1:
        { // Map [(Data,Data)]
          StringBuilder sb = new StringBuilder("M{");
          long n = r.readArrayHeader();
          boolean indef = n < 0;
          boolean first = true;
          for (long i = 0; indef ? !r.tryReadBreak() : i < n; i++) {
            r.readArrayHeader(); // (k,v)
            if (!first) sb.append(',');
            first = false;
            sb.append(dataCanonGolden(r)).append('=').append(dataCanonGolden(r));
          }
          return sb.append('}').toString();
        }
      case 2:
        { // List [Data]
          StringBuilder sb = new StringBuilder("L[");
          long n = r.readArrayHeader();
          boolean indef = n < 0;
          boolean first = true;
          for (long i = 0; indef ? !r.tryReadBreak() : i < n; i++) {
            if (!first) sb.append(',');
            first = false;
            sb.append(dataCanonGolden(r));
          }
          return sb.append(']').toString();
        }
      case 3: // I Integer
        return "I" + r.readBigInteger();
      case 4: // B ByteString
        return "B" + hex(readBytes(r));
      default:
        throw new IllegalStateException("dataCanonGolden: unexpected Data ctor " + ctor);
    }
  }

  // ---- small helpers ----------------------------------------------------------

  private static Variant variantByPlutus(TUnion u, int plutusIdx) {
    for (Variant v : u.variants()) if (v.plutusIdx() == plutusIdx) return v;
    throw new IllegalStateException("no variant for Plutus index " + plutusIdx);
  }

  private static Variant variantByCborg(TUnion u, int cborgIdx) {
    for (Variant v : u.variants()) if (v.cborgIdx() == cborgIdx) return v;
    throw new IllegalStateException("no variant for cborg index " + cborgIdx);
  }

  private static BigInteger readPlutusInt(CborReader r) {
    if (r.peekMajorType() == 6) {
      long tag = r.readTag();
      byte[] bs = readBytes(r);
      return tag == 2
          ? new BigInteger(1, bs)
          : BigInteger.valueOf(-1).subtract(new BigInteger(1, bs));
    }
    return r.readBigInteger();
  }

  private static BigInteger readCborgInt(CborReader r) {
    if (r.peekMajorType() == 6) {
      long tag = r.readTag();
      byte[] bs = readBytes(r);
      return tag == 2
          ? new BigInteger(1, bs)
          : BigInteger.valueOf(-1).subtract(new BigInteger(1, bs));
    }
    return r.readBigInteger();
  }

  private static byte[] readBytes(CborReader r) {
    return r.readByteString().toArray(ValueLayout.JAVA_BYTE);
  }

  private static String hex(byte[] b) {
    return HexFormat.of().formatHex(b);
  }

  /** A fresh reader over {@code bytes}. */
  static CborReader reader(byte[] bytes) {
    return new CborReader(MemorySegment.ofArray(bytes));
  }
}
