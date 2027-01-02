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

/**
 * Plutus {@code Data} builtins (iData/bData/constrData/mapData/listData and their un* duals,
 * equalsData, serialiseData, mkPairData, mkNilData, mkNilPairData, chooseData) — a
 * behaviour-preserving split out of {@link Builtins} to keep that file under the size limit.
 *
 * <p>These wrap the {@link BuiltinCbor} Data CBOR codec with the typed-constant glue and the
 * structural {@code equalsData} (derived Eq Data, not byte equality) and canonical {@code
 * serialiseData}. Methods are package-private and dispatched from {@link Builtins#evaluateBuiltin};
 * argument validation reuses the shared {@code Builtins.*} helpers. Behaviour is byte-for-byte
 * identical to the prior in-line implementation.
 */
final class BuiltinData {

  private BuiltinData() {}

  // Data constants:
  // I  → integer (CBOR major type 0/1, or tagged 2/3 for bignum)
  // B  → bytestring (CBOR major type 2)
  // Constr → tagged array: tag 121+n (compact 0-6), tag 1280+(n-7) (7-127), or tag 102 (general)
  // Map → map (CBOR major type 5)
  // List → indefinite array (0x9f ... 0xff)

  static UplcAst.Const iData(List<UplcAst.Const> args) {
    Builtins.checkArgCount(Builtins.builtinName("iData"), args, 1);
    return iDataOf(args.get(0));
  }

  static UplcAst.Const iDataOf(UplcAst.Const arg) {
    if (!(arg instanceof UplcAst.Const.IntegerValue iv)) {
      throw new IllegalArgumentException(
          "iData: argument 0 must be IntegerValue, got " + arg.getClass().getSimpleName());
    }
    var n = iv.value();
    byte[] cbor = BuiltinCbor.encodeCborInteger(n);
    var dv = UplcAst.Const.DataValue.fromOwnedBytes(cbor);
    BuiltinCbor.seedLeafCache(dv.cbor(), iv, 4L + ExMemory.memInteger(n));
    return dv;
  }

  static UplcAst.Const bData(List<UplcAst.Const> args) {
    Builtins.checkArgCount(Builtins.builtinName("bData"), args, 1);
    return bDataOf(args.get(0));
  }

  static UplcAst.Const bDataOf(UplcAst.Const arg) {
    if (!(arg instanceof UplcAst.Const.ByteStringValue bsv)) {
      throw new IllegalArgumentException(
          "bData: argument 0 must be ByteStringValue, got " + arg.getClass().getSimpleName());
    }
    byte[] bs = bsv.bytes();
    byte[] cbor = BuiltinCbor.encodeCborByteString(bs);
    var dv = UplcAst.Const.DataValue.fromOwnedBytes(cbor);
    BuiltinCbor.seedLeafCache(dv.cbor(), bsv, 4L + ExMemory.byteStringWords(bs.length));
    return dv;
  }

  static UplcAst.Const unIData(List<UplcAst.Const> args) {
    Builtins.checkArgCount(Builtins.builtinName("unIData"), args, 1);
    return unIDataOf(args.get(0));
  }

  /**
   * Single-constant entry for the CEK direct unary path: the same Data check as {@link
   * Builtins#getData} at index 0, without the argument-list plumbing.
   */
  static UplcAst.Const unIDataOf(UplcAst.Const arg) {
    if (!(arg instanceof UplcAst.Const.DataValue dv)) {
      throw new IllegalArgumentException(
          "unIData: argument 0 must be DataValue, got " + arg.getClass().getSimpleName());
    }
    return DataNodes.unI(dv);
  }

  static UplcAst.Const unBData(List<UplcAst.Const> args) {
    Builtins.checkArgCount(Builtins.builtinName("unBData"), args, 1);
    return unBDataOf(args.get(0));
  }

  /**
   * Single-constant entry for the CEK direct unary path: the same Data check as {@link
   * Builtins#getData} at index 0, without the argument-list plumbing.
   */
  static UplcAst.Const unBDataOf(UplcAst.Const arg) {
    if (!(arg instanceof UplcAst.Const.DataValue dv)) {
      throw new IllegalArgumentException(
          "unBData: argument 0 must be DataValue, got " + arg.getClass().getSimpleName());
    }
    return DataNodes.unB(dv);
  }

  /**
   * {@code constrData i [Data] -> Data}. The constructor index's type is <b>semantics-variant
   * keyed</b> upstream: an unbounded {@code Integer} before van Rossem, a {@code Word64} from van
   * Rossem on — see {@link CostModelFromFlat.CostModelTemplate#constrDataIndexMustFitWord64()} for
   * the pinned source. bean rejected every negative index unconditionally, which false-rejected a
   * script the deployed chain evaluates, and accepted indices at or above {@code 2^64}, which van
   * Rossem's {@code Word64} unlifting refuses.
   */
  static UplcAst.Const constrData(
      List<UplcAst.Const> args, CostModelFromFlat.CostModelTemplate variant) {
    Builtins.checkArgCount(Builtins.builtinName("constrData"), args, 2);
    var tag = Builtins.getInteger(args, 0, "constrData");
    // The list is unlifted as [Data]: its type is checked before its elements, see getProtoListOf.
    var list = Builtins.getProtoListOf(args, 1, UplcAst.Type.DATA, "constrData");

    if (variant.constrDataIndexMustFitWord64() && (tag.signum() < 0 || tag.bitLength() > 64)) {
      throw new CekMachine.CekException(
          "constrData: constructor index must fit an unsigned 64-bit integer, got " + tag);
    }

    // Validate that list elements are Data values (spine walk: no ConsList iterator).
    int i = 0;
    List<UplcAst.Const> cur = list.elements();
    while (cur instanceof Builtins.ConsList cl) {
      var elem = cl.headVal();
      if (!(elem instanceof UplcAst.Const.DataValue)) {
        throw new IllegalArgumentException("constrData: argument " + i + " is not a Data value");
      }
      i++;
      cur = cl.tailList();
    }
    for (int j = 0, n = cur.size(); j < n; j++) {
      var elem = cur.get(j);
      if (!(elem instanceof UplcAst.Const.DataValue)) {
        throw new IllegalArgumentException("constrData: argument " + i + " is not a Data value");
      }
      i++;
    }

    // HC9: a node over the fields, O(1) — encoded only where bytes are the result.
    return UplcAst.Const.DataValue.constrNode(tag, typed(list, UplcAst.Type.DATA));
  }

  static UplcAst.Const mapData(List<UplcAst.Const> args) {
    Builtins.checkArgCount(Builtins.builtinName("mapData"), args, 1);
    // The list is unlifted as [(Data, Data)]: its type is checked before its elements.
    var list = Builtins.getProtoListOf(args, 0, PAIR_OF_DATA, "mapData");

    // The list must contain ProtoPairs of DataValues (spine walk: no ConsList iterator).
    int i = 0;
    List<UplcAst.Const> cur = list.elements();
    while (cur instanceof Builtins.ConsList cl) {
      var elem = cl.headVal();
      if (!(elem instanceof UplcAst.Const.ProtoPair pair)) {
        throw new IllegalArgumentException("mapData: element " + i + " is not a pair");
      }
      if (!(pair.fst() instanceof UplcAst.Const.DataValue)) {
        throw new IllegalArgumentException("mapData: element " + i + " key is not a Data value");
      }
      if (!(pair.snd() instanceof UplcAst.Const.DataValue)) {
        throw new IllegalArgumentException("mapData: element " + i + " value is not a Data value");
      }
      i++;
      cur = cl.tailList();
    }
    for (int j = 0, n = cur.size(); j < n; j++) {
      var elem = cur.get(j);
      if (!(elem instanceof UplcAst.Const.ProtoPair pair)) {
        throw new IllegalArgumentException("mapData: element " + i + " is not a pair");
      }
      if (!(pair.fst() instanceof UplcAst.Const.DataValue)) {
        throw new IllegalArgumentException("mapData: element " + i + " key is not a Data value");
      }
      if (!(pair.snd() instanceof UplcAst.Const.DataValue)) {
        throw new IllegalArgumentException("mapData: element " + i + " value is not a Data value");
      }
      i++;
    }

    // HC9: a node over the pairs, O(1) — encoded only where bytes are the result.
    return UplcAst.Const.DataValue.mapNode(typed(list, PAIR_OF_DATA));
  }

  static UplcAst.Const listData(List<UplcAst.Const> args) {
    Builtins.checkArgCount(Builtins.builtinName("listData"), args, 1);
    // The list is unlifted as [Data]: its type is checked before its elements.
    var list = Builtins.getProtoListOf(args, 0, UplcAst.Type.DATA, "listData");

    // Validate that list elements are Data values (spine walk: no ConsList iterator).
    int i = 0;
    List<UplcAst.Const> cur = list.elements();
    while (cur instanceof Builtins.ConsList cl) {
      var elem = cl.headVal();
      if (!(elem instanceof UplcAst.Const.DataValue)) {
        throw new IllegalArgumentException("listData: element " + i + " is not a Data value");
      }
      i++;
      cur = cl.tailList();
    }
    for (int j = 0, n = cur.size(); j < n; j++) {
      var elem = cur.get(j);
      if (!(elem instanceof UplcAst.Const.DataValue)) {
        throw new IllegalArgumentException("listData: element " + i + " is not a Data value");
      }
      i++;
    }

    // HC9: a node over the elements, O(1) — encoded only where bytes are the result.
    return UplcAst.Const.DataValue.listNode(typed(list, UplcAst.Type.DATA));
  }

  // unConstrData : data -> pair integer (list data), unMapData : data -> list (pair data data) and
  // unListData : data -> list data. The codec hands back lists without an element type; the type
  // is the builtin's (upstream `UnConstrData`, `UnMapData`, `UnListData`, plutus-core
  // PlutusCore/Default/Builtins.hs:1783-1815 at 1.67.0.0), and the result carries it so that a
  // later `mkCons` checks its head against it.
  static UplcAst.Const unConstrData(List<UplcAst.Const> args) {
    Builtins.checkArgCount(Builtins.builtinName("unConstrData"), args, 1);
    return unConstrDataOf(args.get(0));
  }

  /**
   * Single-constant entry for the CEK direct unary path: the same Data check as {@link
   * Builtins#getData} at index 0, without the argument-list plumbing.
   */
  static UplcAst.Const unConstrDataOf(UplcAst.Const arg) {
    if (!(arg instanceof UplcAst.Const.DataValue dv)) {
      throw new IllegalArgumentException(
          "unConstrData: argument 0 must be DataValue, got " + arg.getClass().getSimpleName());
    }
    return DataNodes.unConstr(dv);
  }

  static UplcAst.Const unMapData(List<UplcAst.Const> args) {
    Builtins.checkArgCount(Builtins.builtinName("unMapData"), args, 1);
    return unMapDataOf(args.get(0));
  }

  static UplcAst.Const unMapDataOf(UplcAst.Const arg) {
    if (!(arg instanceof UplcAst.Const.DataValue dv)) {
      throw new IllegalArgumentException(
          "unMapData: argument 0 must be DataValue, got " + arg.getClass().getSimpleName());
    }
    return DataNodes.unMap(dv);
  }

  static UplcAst.Const unListData(List<UplcAst.Const> args) {
    Builtins.checkArgCount(Builtins.builtinName("unListData"), args, 1);
    return unListDataOf(args.get(0));
  }

  /**
   * Single-constant entry for the CEK direct unary path: the same Data check as {@link
   * Builtins#getData} at index 0, without the argument-list plumbing.
   */
  static UplcAst.Const unListDataOf(UplcAst.Const arg) {
    if (!(arg instanceof UplcAst.Const.DataValue dv)) {
      throw new IllegalArgumentException(
          "unListData: argument 0 must be DataValue, got " + arg.getClass().getSimpleName());
    }
    return DataNodes.unList(dv);
  }

  static UplcAst.Const equalsData(List<UplcAst.Const> args) {
    Builtins.checkArgCount(Builtins.builtinName("equalsData"), args, 2);
    var a = getDataValue(args, 0, "equalsData");
    var b = getDataValue(args, 1, "equalsData");
    // Plutus `equalsData` is STRUCTURAL (derived Eq Data), not byte equality:
    // two Data values can be semantically equal yet differ in CBOR (definite vs
    // indefinite lengths, bignum vs not, chunked vs not). A bean-constructed Data
    // compared against an on-chain one byte-wise would wrongly differ — so compare
    // the decoded trees.
    return UplcAst.Const.BoolValue.of(DataNodes.equal(a, b));
  }

  /** Structural equality of two CBOR-encoded Plutus {@code Data} values. */
  static boolean dataStructEquals(byte[] a, byte[] b) {
    // P-EQ: one lockstep pass over both encodings (BuiltinCbor.dataEqualsOnePass). The per-node
    // recursion this replaced re-decoded every child and cost O(bytes x depth).
    return BuiltinCbor.dataEqualsOnePass(a, b);
  }

  static UplcAst.Const serialiseData(List<UplcAst.Const> args) {
    Builtins.checkArgCount(Builtins.builtinName("serialiseData"), args, 1);
    // A node is serialised structurally in one pass (F1); serialiseData is charged by the value's
    // size first, which counts every occurrence of a shared sub-term as upstream's does.
    var data = getDataValue(args, 0, "serialiseData");
    if (data.isNode()) {
      return UplcAst.Const.ByteStringValue.fromOwnedBytes(BuiltinCbor.serialiseNode(data));
    }
    byte[] cbor = data.cbor();
    // serialiseData yields the CANONICAL Plutus Data encoding (PlutusCore.Data.encodeData), NOT
    // bean's stored CBOR — which may be non-canonical: constrData builds Constr field arrays with a
    // DEFINITE length (e.g. 0x82), but Plutus encodes a non-empty Constr/List array as INDEFINITE
    // (0x9f … 0xff), and an empty one as 0x80. Returning the stored bytes made
    // blake2b(serialiseData d) diverge from the node, so a hash-checking validator hit `error`
    // where the chain succeeded (e.g. mint tx 26fe5318… — a self-inflicted phase-2 divergence).
    // Re-encode canonically here. See phase2-cost-application-drift + Cardano PlutusCore.Data.
    // The canonical re-encoder lives in BuiltinCbor (the Data CBOR codec extracted from this file).
    return UplcAst.Const.ByteStringValue.fromOwnedBytes(BuiltinCbor.canonicalizeData(cbor));
  }

  static UplcAst.Const chooseData(List<UplcAst.Const> args) {
    Builtins.checkArgCount(Builtins.builtinName("chooseData"), args, 6);
    var data = getDataValue(args, 0, "chooseData");

    // Determine which branch to take based on the Data shape
    // args[0] = data, args[1] = constr_case, args[2] = map_case,
    // args[3] = list_case, args[4] = int_case, args[5] = byte_case
    int branchIdx = DataNodes.classify(data); // 1=constr, 2=map, 3=list, 4=integer, 5=bytestring
    return args.get(branchIdx);
  }

  static UplcAst.Const mkPairData(List<UplcAst.Const> args) {
    Builtins.checkArgCount(Builtins.builtinName("mkPairData"), args, 2);
    var fst = getDataValue(args, 0, "mkPairData");
    var snd = getDataValue(args, 1, "mkPairData");
    return new UplcAst.Const.ProtoPair(fst, snd);
  }

  /** {@code pair data data}: the element type of {@code mkNilPairData} and {@code unMapData}. */
  static final UplcAst.Type PAIR_OF_DATA =
      new UplcAst.Type.PairOf(UplcAst.Type.DATA, UplcAst.Type.DATA);

  /** Shared empty {@code [Data]} list (Slice 5.3: avoids one allocation per empty decode). */
  static final UplcAst.Const.ProtoList NIL_DATA =
      new UplcAst.Const.ProtoList(UplcAst.Type.DATA, List.of());

  /** Shared empty {@code [pair data data]} list (Slice 5.3). */
  static final UplcAst.Const.ProtoList NIL_PAIR_DATA =
      new UplcAst.Const.ProtoList(PAIR_OF_DATA, List.of());

  // mkNilData : () -> list data   and   mkNilPairData : () -> list (pair data data)
  // both yield an EMPTY LIST (not a Data value). The list is tagged with its
  // element type so that a later `mkCons` unlifts its head as that type — consing
  // a Data onto it succeeds, consing a mismatched value fails (conformance
  // mkCons-fail; real validators build the ScriptContext list this way).
  static UplcAst.Const mkNilData(List<UplcAst.Const> args) {
    Builtins.checkArgCount(Builtins.builtinName("mkNilData"), args, 1);
    Builtins.getUnit(args, 0, "mkNilData");
    return NIL_DATA;
  }

  static UplcAst.Const mkNilPairData(List<UplcAst.Const> args) {
    Builtins.checkArgCount(Builtins.builtinName("mkNilPairData"), args, 1);
    Builtins.getUnit(args, 0, "mkNilPairData");
    return NIL_PAIR_DATA;
  }

  /**
   * A node's children: {@code list} carrying the builtin's element type (a Java-built list may have
   * none), its elements wrapped as a decode would wrap them ({@link
   * Builtins.DroppedHeadList#wrapRoot}, so a {@code tailList} walk over the destructured value
   * reuses its tails), and the shared empty lists for an empty one. O(1).
   */
  private static UplcAst.Const.ProtoList typed(UplcAst.Const.ProtoList list, UplcAst.Type type) {
    List<UplcAst.Const> elements = list.elements();
    if (elements.isEmpty()) {
      return type == UplcAst.Type.DATA ? NIL_DATA : NIL_PAIR_DATA;
    }
    List<UplcAst.Const> wrapped = Builtins.DroppedHeadList.wrapRoot(elements);
    return wrapped == elements && Builtins.typeEquals(type, list.elementType())
        ? list
        : new UplcAst.Const.ProtoList(type, wrapped);
  }

  private static UplcAst.Const.DataValue getDataValue(
      List<UplcAst.Const> args, int idx, String name) {
    var arg = args.get(idx);
    if (!(arg instanceof UplcAst.Const.DataValue dv)) {
      throw new IllegalArgumentException(
          name + ": argument " + idx + " must be DataValue, got " + arg.getClass().getSimpleName());
    }
    return dv;
  }
}
