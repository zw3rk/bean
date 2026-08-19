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
import java.util.Arrays;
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

  /**
   * Generous {@code Data} nesting backstop, mirroring {@link BuiltinCbor#MAX_DATA_DEPTH}. The
   * phase-2 eval runs on a large stack (DeepStack), so realistic-deep Data (a ~8 000-deep redeemer)
   * is handled like cardano-node; this cap only fails closed on a truly-pathological depth, keeping
   * the worker stack from overflowing (U-2). Used by {@link #dataStructEquals} (equalsData).
   */
  private static final int MAX_DATA_DEPTH = BuiltinCbor.MAX_DATA_DEPTH;

  // Data constants:
  // I  → integer (CBOR major type 0/1, or tagged 2/3 for bignum)
  // B  → bytestring (CBOR major type 2)
  // Constr → tagged array: tag 121+n (compact 0-6), tag 1280+(n-7) (7-127), or tag 102 (general)
  // Map → map (CBOR major type 5)
  // List → indefinite array (0x9f ... 0xff)

  static UplcAst.Const iData(List<UplcAst.Const> args) {
    Builtins.checkArgCount(Builtins.builtinName("iData"), args, 1);
    var n = Builtins.getInteger(args, 0, "iData");
    byte[] cbor = BuiltinCbor.encodeCborInteger(n);
    return new UplcAst.Const.DataValue(cbor);
  }

  static UplcAst.Const bData(List<UplcAst.Const> args) {
    Builtins.checkArgCount(Builtins.builtinName("bData"), args, 1);
    byte[] bs = Builtins.getByteString(args, 0, "bData");
    byte[] cbor = BuiltinCbor.encodeCborByteString(bs);
    return new UplcAst.Const.DataValue(cbor);
  }

  static UplcAst.Const unIData(List<UplcAst.Const> args) {
    Builtins.checkArgCount(Builtins.builtinName("unIData"), args, 1);
    byte[] cbor = Builtins.getData(args, 0, "unIData");
    BigInteger n = BuiltinCbor.decodeCborInteger(cbor);
    return new UplcAst.Const.IntegerValue(n);
  }

  static UplcAst.Const unBData(List<UplcAst.Const> args) {
    Builtins.checkArgCount(Builtins.builtinName("unBData"), args, 1);
    byte[] cbor = Builtins.getData(args, 0, "unBData");
    byte[] bs = BuiltinCbor.decodeCborByteString(cbor);
    return new UplcAst.Const.ByteStringValue(bs);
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
    var list = Builtins.getProtoList(args, 1, "constrData");

    if (variant.constrDataIndexMustFitWord64()
        && (tag.signum() < 0 || tag.bitLength() > 64)) {
      throw new CekMachine.CekException(
          "constrData: constructor index must fit an unsigned 64-bit integer, got " + tag);
    }

    // Validate that list elements are Data values
    for (int i = 0; i < list.elements().size(); i++) {
      if (!(list.elements().get(i) instanceof UplcAst.Const.DataValue)) {
        throw new IllegalArgumentException("constrData: argument " + i + " is not a Data value");
      }
    }

    byte[] cbor = BuiltinCbor.encodeCborConstr(tag, list);
    return new UplcAst.Const.DataValue(cbor);
  }

  static UplcAst.Const mapData(List<UplcAst.Const> args) {
    Builtins.checkArgCount(Builtins.builtinName("mapData"), args, 1);
    var list = Builtins.getProtoList(args, 0, "mapData");

    // The list must contain ProtoPairs of DataValues
    List<UplcAst.Const.ProtoPair> pairs = new ArrayList<>();
    for (int i = 0; i < list.elements().size(); i++) {
      var elem = list.elements().get(i);
      if (!(elem instanceof UplcAst.Const.ProtoPair pair)) {
        throw new IllegalArgumentException("mapData: element " + i + " is not a pair");
      }
      if (!(pair.fst() instanceof UplcAst.Const.DataValue)) {
        throw new IllegalArgumentException("mapData: element " + i + " key is not a Data value");
      }
      if (!(pair.snd() instanceof UplcAst.Const.DataValue)) {
        throw new IllegalArgumentException("mapData: element " + i + " value is not a Data value");
      }
      pairs.add(pair);
    }

    byte[] cbor = BuiltinCbor.encodeCborMap(pairs);
    return new UplcAst.Const.DataValue(cbor);
  }

  static UplcAst.Const listData(List<UplcAst.Const> args) {
    Builtins.checkArgCount(Builtins.builtinName("listData"), args, 1);
    var list = Builtins.getProtoList(args, 0, "listData");

    // Validate that list elements are Data values
    for (int i = 0; i < list.elements().size(); i++) {
      if (!(list.elements().get(i) instanceof UplcAst.Const.DataValue)) {
        throw new IllegalArgumentException("listData: element " + i + " is not a Data value");
      }
    }

    byte[] cbor = BuiltinCbor.encodeCborList(list);
    return new UplcAst.Const.DataValue(cbor);
  }

  static UplcAst.Const unConstrData(List<UplcAst.Const> args) {
    Builtins.checkArgCount(Builtins.builtinName("unConstrData"), args, 1);
    byte[] cbor = Builtins.getData(args, 0, "unConstrData");
    var pair = BuiltinCbor.decodeCborConstr(cbor);
    return pair;
  }

  static UplcAst.Const unMapData(List<UplcAst.Const> args) {
    Builtins.checkArgCount(Builtins.builtinName("unMapData"), args, 1);
    byte[] cbor = Builtins.getData(args, 0, "unMapData");
    return BuiltinCbor.decodeCborMap(cbor);
  }

  static UplcAst.Const unListData(List<UplcAst.Const> args) {
    Builtins.checkArgCount(Builtins.builtinName("unListData"), args, 1);
    byte[] cbor = Builtins.getData(args, 0, "unListData");
    return BuiltinCbor.decodeCborList(cbor);
  }

  static UplcAst.Const equalsData(List<UplcAst.Const> args) {
    Builtins.checkArgCount(Builtins.builtinName("equalsData"), args, 2);
    byte[] a = Builtins.getData(args, 0, "equalsData");
    byte[] b = Builtins.getData(args, 1, "equalsData");
    // Plutus `equalsData` is STRUCTURAL (derived Eq Data), not byte equality:
    // two Data values can be semantically equal yet differ in CBOR (definite vs
    // indefinite lengths, bignum vs not, chunked vs not). A bean-constructed Data
    // compared against an on-chain one byte-wise would wrongly differ — so compare
    // the decoded trees.
    return new UplcAst.Const.BoolValue(dataStructEquals(a, b));
  }

  /** Structural equality of two CBOR-encoded Plutus {@code Data} values. */
  static boolean dataStructEquals(byte[] a, byte[] b) {
    return dataStructEquals(a, b, 0);
  }

  static boolean dataStructEquals(byte[] a, byte[] b, int depth) {
    if (depth > MAX_DATA_DEPTH) {
      throw new CekMachine.CekException("equalsData: Data nesting exceeds " + MAX_DATA_DEPTH);
    }
    int ca = BuiltinCbor.classifyData(a);
    int cb = BuiltinCbor.classifyData(b);
    if (ca != cb) {
      return false;
    }
    return switch (ca) {
      case 4 -> BuiltinCbor.decodeCborInteger(a).equals(BuiltinCbor.decodeCborInteger(b)); // I
      case 5 ->
          Arrays.equals(
              BuiltinCbor.decodeCborByteString(a), BuiltinCbor.decodeCborByteString(b)); // B
      case 3 ->
          dataListEquals(
              BuiltinCbor.decodeCborList(a), BuiltinCbor.decodeCborList(b), depth); // List
      case 1 -> { // Constr: tag + fields
        var pa = BuiltinCbor.decodeCborConstr(a);
        var pb = BuiltinCbor.decodeCborConstr(b);
        yield ((UplcAst.Const.IntegerValue) pa.fst())
                .value()
                .equals(((UplcAst.Const.IntegerValue) pb.fst()).value())
            && dataListEquals(
                (UplcAst.Const.ProtoList) pa.snd(), (UplcAst.Const.ProtoList) pb.snd(), depth);
      }
      case 2 -> { // Map: positional list of (Data, Data) pairs
        var ma = BuiltinCbor.decodeCborMap(a).elements();
        var mb = BuiltinCbor.decodeCborMap(b).elements();
        if (ma.size() != mb.size()) {
          yield false;
        }
        for (int i = 0; i < ma.size(); i++) {
          var pa = (UplcAst.Const.ProtoPair) ma.get(i);
          var pb = (UplcAst.Const.ProtoPair) mb.get(i);
          if (!dataStructEquals(dataBytes(pa.fst()), dataBytes(pb.fst()), depth + 1)
              || !dataStructEquals(dataBytes(pa.snd()), dataBytes(pb.snd()), depth + 1)) {
            yield false;
          }
        }
        yield true;
      }
      default -> Arrays.equals(a, b); // unreachable; defensive
    };
  }

  static boolean dataListEquals(UplcAst.Const.ProtoList la, UplcAst.Const.ProtoList lb, int depth) {
    if (la.elements().size() != lb.elements().size()) {
      return false;
    }
    for (int i = 0; i < la.elements().size(); i++) {
      if (!dataStructEquals(
          dataBytes(la.elements().get(i)), dataBytes(lb.elements().get(i)), depth + 1)) {
        return false;
      }
    }
    return true;
  }

  static byte[] dataBytes(UplcAst.Const c) {
    return ((UplcAst.Const.DataValue) c).cbor();
  }

  static UplcAst.Const serialiseData(List<UplcAst.Const> args) {
    Builtins.checkArgCount(Builtins.builtinName("serialiseData"), args, 1);
    byte[] cbor = Builtins.getData(args, 0, "serialiseData");
    // serialiseData yields the CANONICAL Plutus Data encoding (PlutusCore.Data.encodeData), NOT
    // bean's stored CBOR — which may be non-canonical: constrData builds Constr field arrays with a
    // DEFINITE length (e.g. 0x82), but Plutus encodes a non-empty Constr/List array as INDEFINITE
    // (0x9f … 0xff), and an empty one as 0x80. Returning the stored bytes made
    // blake2b(serialiseData d) diverge from the node, so a hash-checking validator hit `error`
    // where the chain succeeded (e.g. mint tx 26fe5318… — a self-inflicted phase-2 divergence).
    // Re-encode canonically here. See phase2-cost-application-drift + Cardano PlutusCore.Data.
    // The canonical re-encoder lives in BuiltinCbor (the Data CBOR codec extracted from this file).
    return new UplcAst.Const.ByteStringValue(BuiltinCbor.canonicalizeData(cbor));
  }

  static UplcAst.Const chooseData(List<UplcAst.Const> args) {
    Builtins.checkArgCount(Builtins.builtinName("chooseData"), args, 6);
    byte[] cbor = Builtins.getData(args, 0, "chooseData");

    // Determine which branch to take based on CBOR major type
    // args[0] = data, args[1] = constr_case, args[2] = map_case,
    // args[3] = list_case, args[4] = int_case, args[5] = byte_case
    int branchIdx =
        BuiltinCbor.classifyData(cbor); // 1=constr, 2=map, 3=list, 4=integer, 5=bytestring
    return args.get(branchIdx);
  }

  static UplcAst.Const mkPairData(List<UplcAst.Const> args) {
    Builtins.checkArgCount(Builtins.builtinName("mkPairData"), args, 2);
    var fst = getDataValue(args, 0, "mkPairData");
    var snd = getDataValue(args, 1, "mkPairData");
    return new UplcAst.Const.ProtoPair(fst, snd);
  }

  // mkNilData : () -> list data   and   mkNilPairData : () -> list (pair data data)
  // both yield an EMPTY LIST (not a Data value). The list is tagged with its
  // element type so that a later `mkCons` unlifts its head as that type — consing
  // a Data onto it succeeds, consing a mismatched value fails (conformance
  // mkCons-fail; real validators build the ScriptContext list this way).
  static UplcAst.Const mkNilData(List<UplcAst.Const> args) {
    Builtins.checkArgCount(Builtins.builtinName("mkNilData"), args, 1);
    Builtins.getUnit(args, 0, "mkNilData");
    return new UplcAst.Const.ProtoList(UplcAst.Type.DATA, List.of());
  }

  static UplcAst.Const mkNilPairData(List<UplcAst.Const> args) {
    Builtins.checkArgCount(Builtins.builtinName("mkNilPairData"), args, 1);
    Builtins.getUnit(args, 0, "mkNilPairData");
    return new UplcAst.Const.ProtoList(UplcAst.Type.PAIR, List.of());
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
