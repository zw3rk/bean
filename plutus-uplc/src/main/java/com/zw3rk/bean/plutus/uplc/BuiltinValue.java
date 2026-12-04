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

import com.zw3rk.bean.cbor.CborWriter;
import java.math.BigInteger;
import java.util.HexFormat;
import java.util.List;
import java.util.SortedMap;
import java.util.TreeMap;

/**
 * Multi-asset Value / MaryEraValue builtins (CIP-153, VanRossum/PV11) — a behaviour-preserving
 * split out of {@link Builtins} to keep that file under the size limit.
 *
 * <p>A Value is a canonical nested map policyId -&gt; tokenName -&gt; quantity, keyed by lowercase
 * hex (hex order == byte order). Invariants kept on every result: sorted unique keys, no empty
 * inner maps, no zero quantities, quantity within [-2^127, 2^127-1]. {@code valueData}/{@code
 * unValueData} convert to/from the existing on-chain Value Data encoding (Map cs (Map tn qty)).
 *
 * <p>Methods are package-private and dispatched from {@link Builtins#evaluateBuiltin}. Argument
 * validation reuses the shared {@code Builtins.*} helpers and the {@link BuiltinCbor} Data codec,
 * so behaviour is byte-for-byte identical to the prior in-line implementation.
 */
final class BuiltinValue {

  private BuiltinValue() {}

  private static final BigInteger COIN_MAX = BigInteger.ONE.shiftLeft(127).subtract(BigInteger.ONE);
  private static final BigInteger COIN_MIN = BigInteger.ONE.shiftLeft(127).negate();
  private static final int ASSET_KEY_MAX = 32;
  private static final HexFormat HEX = HexFormat.of();

  private static UplcAst.Const.ValueValue getValue(List<UplcAst.Const> args, int idx, String name) {
    var a = args.get(idx);
    if (a instanceof UplcAst.Const.ValueValue v) return v;
    throw new CekMachine.CekException(
        name + ": expected value, got " + a.getClass().getSimpleName());
  }

  private static void checkCoinBounds(BigInteger q, String name) {
    if (q.compareTo(COIN_MIN) < 0 || q.compareTo(COIN_MAX) > 0)
      throw new CekMachine.CekException(name + ": quantity out of range [-2^127, 2^127-1]");
  }

  private static void requireAllPositive(UplcAst.Const.ValueValue v, String name) {
    for (var inner : v.assets().values())
      for (var q : inner.values())
        if (q.signum() < 0)
          throw new CekMachine.CekException(name + ": negative quantity not allowed");
  }

  /**
   * Clone a single policy's inner map for writing; unaffected policies keep sharing their frozen
   * inner maps, which {@link UplcAst.Const.ValueValue#wrapOwned} re-freezes without copying.
   */
  private static TreeMap<String, BigInteger> mutableInner(SortedMap<String, BigInteger> oldInner) {
    return oldInner == null ? new TreeMap<>() : new TreeMap<>(oldInner);
  }

  static UplcAst.Const lookupCoin(List<UplcAst.Const> args) {
    Builtins.checkArgCount(Builtins.builtinName("lookupCoin"), args, 3);
    byte[] cs = Builtins.getByteString(args, 0, "lookupCoin");
    byte[] tn = Builtins.getByteString(args, 1, "lookupCoin");
    var v = getValue(args, 2, "lookupCoin");
    var inner = v.assets().get(HEX.formatHex(cs));
    BigInteger q =
        inner == null ? BigInteger.ZERO : inner.getOrDefault(HEX.formatHex(tn), BigInteger.ZERO);
    return new UplcAst.Const.IntegerValue(q);
  }

  static UplcAst.Const insertCoin(List<UplcAst.Const> args) {
    Builtins.checkArgCount(Builtins.builtinName("insertCoin"), args, 4);
    byte[] cs = Builtins.getByteString(args, 0, "insertCoin");
    byte[] tn = Builtins.getByteString(args, 1, "insertCoin");
    BigInteger q = Builtins.getInteger(args, 2, "insertCoin");
    var v = getValue(args, 3, "insertCoin");
    String csHex = HEX.formatHex(cs), tnHex = HEX.formatHex(tn);
    if (q.signum() == 0) {
      // Removing a policy/token that is not there changes nothing: return the value untouched
      // instead of copying its whole outer map.
      SortedMap<String, BigInteger> existingInner = v.assets().get(csHex);
      if (existingInner == null || !existingInner.containsKey(tnHex)) {
        return v;
      }
    }
    var assets = UplcAst.Const.ValueValue.newOwnedOuter(v.assets());
    if (q.signum() == 0) {
      SortedMap<String, BigInteger> oldInner = assets.get(csHex);
      if (oldInner != null) {
        var inner = new TreeMap<>(oldInner);
        inner.remove(tnHex);
        if (inner.isEmpty()) {
          assets.remove(csHex);
        } else {
          assets.put(csHex, inner);
        }
      }
    } else {
      if (cs.length > ASSET_KEY_MAX || tn.length > ASSET_KEY_MAX)
        throw new CekMachine.CekException(
            "insertCoin: currency symbol / token name exceeds 32 bytes");
      checkCoinBounds(q, "insertCoin");
      var inner = mutableInner(assets.get(csHex));
      inner.put(tnHex, q);
      assets.put(csHex, inner);
    }
    return UplcAst.Const.ValueValue.wrapOwned(assets);
  }

  static UplcAst.Const unionValue(List<UplcAst.Const> args) {
    Builtins.checkArgCount(Builtins.builtinName("unionValue"), args, 2);
    var a = getValue(args, 0, "unionValue");
    var b = getValue(args, 1, "unionValue");
    var assets = UplcAst.Const.ValueValue.newOwnedOuter(a.assets());
    for (var pe : b.assets().entrySet()) {
      var rightInner = pe.getValue();
      if (!assets.containsKey(pe.getKey())
          && !rightInner.isEmpty()
          && isCanonicalInBounds(rightInner)) {
        // The left value has no entry for this policy and every right quantity is already a
        // canonical in-bounds nonzero amount: share the right inner map instead of re-summing
        // token by token (the sums would equal these quantities, bounds-checked the same way).
        assets.put(pe.getKey(), rightInner);
        continue;
      }
      var inner = mutableInner(assets.get(pe.getKey()));
      for (var te : pe.getValue().entrySet()) {
        BigInteger sum = inner.getOrDefault(te.getKey(), BigInteger.ZERO).add(te.getValue());
        if (sum.signum() == 0) {
          inner.remove(te.getKey());
        } else {
          checkCoinBounds(sum, "unionValue"); // a summed quantity must stay in range
          inner.put(te.getKey(), sum);
        }
      }
      if (inner.isEmpty()) {
        assets.remove(pe.getKey());
      } else {
        assets.put(pe.getKey(), inner);
      }
    }
    return UplcAst.Const.ValueValue.wrapOwned(assets);
  }

  /**
   * Whether every quantity in {@code inner} is a canonical nonzero amount within coin bounds, so a
   * union may share (rather than re-sum) a policy the other operand lacks.
   */
  private static boolean isCanonicalInBounds(java.util.SortedMap<String, BigInteger> inner) {
    for (BigInteger q : inner.values()) {
      if (q.signum() == 0 || q.compareTo(COIN_MIN) < 0 || q.compareTo(COIN_MAX) > 0) {
        return false;
      }
    }
    return true;
  }

  static UplcAst.Const valueContains(List<UplcAst.Const> args) {
    Builtins.checkArgCount(Builtins.builtinName("valueContains"), args, 2);
    var a = getValue(args, 0, "valueContains");
    var b = getValue(args, 1, "valueContains");
    // CIP-153: containment requires positive amounts in both values; a negative
    // quantity in either operand is an evaluation failure (not a false result).
    requireAllPositive(a, "valueContains");
    requireAllPositive(b, "valueContains");
    for (var pe : b.assets().entrySet()) {
      var ai = a.assets().get(pe.getKey());
      for (var te : pe.getValue().entrySet()) {
        BigInteger qa =
            ai == null ? BigInteger.ZERO : ai.getOrDefault(te.getKey(), BigInteger.ZERO);
        if (qa.compareTo(te.getValue()) < 0) return UplcAst.Const.BoolValue.of(false);
      }
    }
    return UplcAst.Const.BoolValue.of(true);
  }

  static UplcAst.Const scaleValue(List<UplcAst.Const> args) {
    Builtins.checkArgCount(Builtins.builtinName("scaleValue"), args, 2);
    BigInteger n = Builtins.getInteger(args, 0, "scaleValue");
    var v = getValue(args, 1, "scaleValue");
    var assets = UplcAst.Const.ValueValue.newOwnedOuter();
    if (n.signum() != 0) {
      for (var pe : v.assets().entrySet()) {
        var inner = new TreeMap<String, BigInteger>();
        for (var te : pe.getValue().entrySet()) {
          BigInteger scaled = te.getValue().multiply(n);
          checkCoinBounds(scaled, "scaleValue");
          inner.put(te.getKey(), scaled);
        }
        if (!inner.isEmpty()) assets.put(pe.getKey(), inner);
      }
    }
    return UplcAst.Const.ValueValue.wrapOwned(assets);
  }

  // ---- Batch 7 (Dijkstra/PV12, plutus 1.73) --------------------------------------------
  //
  // plutus-core 1.73.0.0 PlutusCore/Value.hs + PlutusCore/Arrays.hs. The policy-filter
  // semantics below are the 1.73 ones: the id list — repeats and over-32-byte ids included —
  // may hold at most 256 ids, and the 8191-policy cap on the Value is gone (1.71 failed a
  // Value with more than 8191 policies and put no bound on the list). The W42 line is
  // superseded by the rc-2026w49 respin, so no 1.71 denotation is kept: a filter with more
  // than 256 ids, which the 1.71 node would still evaluate, fails here. No live chain carries
  // such a filter (it names hundreds of distinct policies in one call).

  /**
   * The most policy ids {@code keepPolicies} and {@code dropPolicies} accept; every element of the
   * id list counts, repeated ids and ids longer than 32 bytes included.
   */
  private static final int POLICY_FILTER_MAX_IDS = 256;

  /** The most indices {@code multiIndexArray} accepts, checked during the traversal. */
  private static final int MULTI_INDEX_MAX_COUNT = 1024;

  /**
   * plutus 1.73 {@code multiIndexArray}: look up every index of the list in the array, failing on
   * an out-of-bounds index or more than {@value #MULTI_INDEX_MAX_COUNT} indices (checked during the
   * traversal, so the count is exact without walking the list twice).
   */
  static UplcAst.Const multiIndexArray(List<UplcAst.Const> args) {
    Builtins.checkArgCount(Builtins.builtinName("multiIndexArray"), args, 2);
    var array = args.get(0);
    if (!(array instanceof UplcAst.Const.ProtoArray arr)) {
      throw new CekMachine.CekException(
          "multiIndexArray: expected array, got " + array.getClass().getSimpleName());
    }
    var indices = Builtins.getProtoList(args, 1, "multiIndexArray");
    var elements = arr.elements();
    var out = new java.util.ArrayList<UplcAst.Const>(indices.elements().size());
    int taken = 0;
    for (var index : indices.elements()) {
      if (!(index instanceof UplcAst.Const.IntegerValue iv)) {
        throw new CekMachine.CekException(
            "multiIndexArray: expected integer index, got " + index.getClass().getSimpleName());
      }
      if (taken >= MULTI_INDEX_MAX_COUNT) {
        throw new CekMachine.CekException(
            "multiIndexArray: too many indices (maximum is " + MULTI_INDEX_MAX_COUNT + ")");
      }
      BigInteger i = iv.value();
      if (i.signum() < 0 || i.bitLength() > 31 || i.intValue() >= elements.size()) {
        throw new CekMachine.CekException(
            "multiIndexArray: array index out of bounds; Index: " + i);
      }
      out.add(elements.get(i.intValue()));
      taken++;
    }
    // The result list carries the array's element type, as listToArray propagates its list's.
    return new UplcAst.Const.ProtoList(
        arr.elementType() == null ? null : new UplcAst.Type.ListOf(arr.elementType()),
        List.copyOf(out));
  }

  /**
   * plutus 1.73 {@code policies}: the currency symbols of a {@code Value} in ascending order, the
   * lovelace (empty) symbol included first. The assets map is already in that order (hex order
   * equals byte order), so this walks it once.
   */
  static UplcAst.Const policies(List<UplcAst.Const> args) {
    Builtins.checkArgCount(Builtins.builtinName("policies"), args, 1);
    var v = getValue(args, 0, "policies");
    var out = new java.util.ArrayList<UplcAst.Const>(v.assets().size());
    for (String policyHex : v.assets().keySet()) {
      out.add(new UplcAst.Const.ByteStringValue(HEX.parseHex(policyHex)));
    }
    return new UplcAst.Const.ProtoList(
        new UplcAst.Type.ListOf(UplcAst.Type.BYTESTRING), List.copyOf(out));
  }

  /**
   * plutus 1.73 {@code assetCount}: the number of distinct (policy, token) pairs (upstream {@code
   * toInteger . Value.totalSize}).
   */
  static UplcAst.Const assetCount(List<UplcAst.Const> args) {
    Builtins.checkArgCount(Builtins.builtinName("assetCount"), args, 1);
    var v = getValue(args, 0, "assetCount");
    long total = 0;
    for (var inner : v.assets().values()) {
      total += inner.size();
    }
    return new UplcAst.Const.IntegerValue(BigInteger.valueOf(total));
  }

  /**
   * plutus 1.73 {@code keepPolicies}: the {@code Value} restricted to the given currency symbols.
   * Fails if the id list holds more than {@value #POLICY_FILTER_MAX_IDS} elements — every element
   * counts, repeats and longer-than-32-byte ids included. Ids the value does not have, including
   * longer-than-32-byte ones, are ignored. The 8191-policy cap on the value is gone.
   */
  static UplcAst.Const keepPolicies(List<UplcAst.Const> args) {
    Builtins.checkArgCount(Builtins.builtinName("keepPolicies"), args, 2);
    var ids = getIdList(args, 0, "keepPolicies");
    var v = getValue(args, 1, "keepPolicies");
    if (ids.size() > POLICY_FILTER_MAX_IDS) {
      throw new CekMachine.CekException(
          "keepPolicies: maximum number of policy ids (" + POLICY_FILTER_MAX_IDS + ") exceeded");
    }
    var keep = new java.util.LinkedHashSet<String>();
    for (byte[] id : ids) {
      if (id.length <= ASSET_KEY_MAX) {
        keep.add(HEX.formatHex(id));
      }
    }
    var assets = UplcAst.Const.ValueValue.newOwnedOuter();
    for (var pe : v.assets().entrySet()) {
      if (keep.contains(pe.getKey())) {
        assets.put(pe.getKey(), pe.getValue());
      }
    }
    return UplcAst.Const.ValueValue.wrapOwned(assets);
  }

  /**
   * plutus 1.73 {@code dropPolicies}: the {@code Value} with the given currency symbols removed.
   * Same list bound and unknown-id rule as {@link #keepPolicies}.
   */
  static UplcAst.Const dropPolicies(List<UplcAst.Const> args) {
    Builtins.checkArgCount(Builtins.builtinName("dropPolicies"), args, 2);
    var ids = getIdList(args, 0, "dropPolicies");
    var v = getValue(args, 1, "dropPolicies");
    if (ids.size() > POLICY_FILTER_MAX_IDS) {
      throw new CekMachine.CekException(
          "dropPolicies: maximum number of policy ids (" + POLICY_FILTER_MAX_IDS + ") exceeded");
    }
    var drop = new java.util.HashSet<String>();
    for (byte[] id : ids) {
      if (id.length <= ASSET_KEY_MAX) {
        drop.add(HEX.formatHex(id));
      }
    }
    if (drop.isEmpty()) {
      return v;
    }
    var assets = UplcAst.Const.ValueValue.newOwnedOuter();
    for (var pe : v.assets().entrySet()) {
      if (!drop.contains(pe.getKey())) {
        assets.put(pe.getKey(), pe.getValue());
      }
    }
    return UplcAst.Const.ValueValue.wrapOwned(assets);
  }

  /**
   * The raw bytes of a list-of-bytestring argument, in order (repeats kept: the caller counts every
   * element).
   */
  private static List<byte[]> getIdList(List<UplcAst.Const> args, int idx, String name) {
    var list = Builtins.getProtoList(args, idx, name);
    var out = new java.util.ArrayList<byte[]>(list.elements().size());
    for (var element : list.elements()) {
      if (!(element instanceof UplcAst.Const.ByteStringValue b)) {
        throw new CekMachine.CekException(
            name + ": expected bytestring, got " + element.getClass().getSimpleName());
      }
      out.add(b.bytes().clone());
    }
    return out;
  }

  /**
   * Upstream {@code PlutusCore/Value.hs:585-598} {@code valueDataMaxSize}: {@code valueData}
   * rejects a {@code Value} whose total entry count (the number of {@code (currency, token,
   * quantity)} triples across all inner maps) exceeds {@code 40_000}.
   */
  private static final long VALUE_DATA_MAX_SIZE = 40_000L;

  static UplcAst.Const valueData(List<UplcAst.Const> args) {
    Builtins.checkArgCount(Builtins.builtinName("valueData"), args, 1);
    var v = getValue(args, 0, "valueData");
    long totalSize = ExMemory.valueTotalSize(v.assets());
    if (totalSize > VALUE_DATA_MAX_SIZE) {
      throw new CekMachine.CekException("valueData: total size exceeds 40000");
    }
    // Direct single-pass CBOR encoding: the assets maps are already in canonical (hex == byte)
    // order, and CborWriter's writeBytes/writeInteger/writeMapHeader emit exactly the bytes the
    // ProtoPair/DataValue tree path assembled (plain integers delegate to writeInteger by
    // construction; headers are the same canonical shortest form) — without the per-entry
    // DataValue wrappers and the intermediate byte arrays.
    CborWriter w = new CborWriter(Math.max(16, (int) totalSize * 48));
    w.writeMapHeader(v.assets().size());
    for (var pe : v.assets().entrySet()) {
      w.writeHexBytes(pe.getKey());
      w.writeMapHeader(pe.getValue().size());
      for (var te : pe.getValue().entrySet()) {
        w.writeHexBytes(te.getKey());
        w.writeInteger(te.getValue());
      }
    }
    // No encoded-size bound (HC9): upstream fails only on the entry count above (Value.hs,
    // 252301cbb7:457-461). The writer's fresh array is adopted, not copied a second time.
    return UplcAst.Const.DataValue.fromOwnedBytes(w.toByteArray());
  }

  static UplcAst.Const unValueData(List<UplcAst.Const> args) {
    Builtins.checkArgCount(Builtins.builtinName("unValueData"), args, 1);
    UplcAst.Const arg = args.get(0);
    if (arg instanceof UplcAst.Const.DataValue dv && dv.isNode()) {
      // F1: a node is read as a tree, as upstream's unValueData reads the in-memory Data
      // (Value.hs@252301cbb7:469-499); it is never encoded. The charge is by node count, which
      // does not see leaf bytes, so encoding a shared large leaf was unbounded work.
      try {
        return unValueDataNode(dv);
      } catch (IllegalArgumentException malformed) {
        throw new CekMachine.CekException("unValueData: malformed Data: " + malformed.getMessage());
      }
    }
    byte[] d = Builtins.getData(args, 0, "unValueData");
    // Direct cursor decode: no intermediate ProtoList/ProtoPair/DataValue allocations, and no
    // per-key/per-value sub-array slices. Validation order is unchanged (currency-symbol bytes and
    // ascending order, inner map header, token-name bytes and ascending order, quantity zero and
    // coin bounds, non-empty inner map).
    try {
      int[] posRef = {0};
      long numPairs = BuiltinCbor.decodeCborMapHeader(d, posRef);
      var assets = UplcAst.Const.ValueValue.newOwnedOuter();
      String prevCs = null;
      for (long i = 0; BuiltinCbor.hasNextCborMapEntry(d, posRef, numPairs, i); i++) {
        byte[] cs = BuiltinCbor.decodeCborByteString(d, posRef);
        if (cs.length > ASSET_KEY_MAX)
          throw new CekMachine.CekException("unValueData: currency symbol exceeds 32 bytes");
        String csHex = HEX.formatHex(cs);
        if (prevCs != null && csHex.compareTo(prevCs) <= 0)
          throw new CekMachine.CekException(
              "unValueData: non-canonical (currency keys not strictly ascending)");
        prevCs = csHex;
        long numTokens = BuiltinCbor.decodeCborMapHeader(d, posRef);
        var inner = new TreeMap<String, BigInteger>();
        String prevTn = null;
        for (long j = 0; BuiltinCbor.hasNextCborMapEntry(d, posRef, numTokens, j); j++) {
          byte[] tn = BuiltinCbor.decodeCborByteString(d, posRef);
          if (tn.length > ASSET_KEY_MAX)
            throw new CekMachine.CekException("unValueData: token name exceeds 32 bytes");
          String tnHex = HEX.formatHex(tn);
          if (prevTn != null && tnHex.compareTo(prevTn) <= 0)
            throw new CekMachine.CekException(
                "unValueData: non-canonical (token keys not strictly ascending)");
          prevTn = tnHex;
          BigInteger q = BuiltinCbor.decodeCborInteger(d, posRef);
          if (q.signum() == 0)
            throw new CekMachine.CekException("unValueData: non-canonical (zero quantity)");
          checkCoinBounds(q, "unValueData");
          inner.put(tnHex, q);
        }
        if (inner.isEmpty())
          throw new CekMachine.CekException("unValueData: non-canonical (empty inner map)");
        assets.put(csHex, inner);
      }
      if (posRef[0] != d.length) {
        throw new CekMachine.CekException("unValueData: trailing bytes in Data");
      }
      return UplcAst.Const.ValueValue.wrapOwned(assets);
    } catch (IllegalArgumentException malformed) {
      // The cursor codec signals malformed CBOR with IllegalArgumentException (CekException, the
      // builtin-failure signal, is a sibling type and passes through untouched).
      throw new CekMachine.CekException("unValueData: malformed Data: " + malformed.getMessage());
    }
  }

  /**
   * {@link #unValueData} over a {@code Data} node: the same checks in the same order as the cursor
   * decode of its encoding — the top node a map; each currency symbol a byte string of at most 32
   * bytes, strictly ascending; each value a map; each token name a byte string of at most 32 bytes,
   * strictly ascending; each quantity a non-zero integer within the coin bounds; no empty inner
   * map. A byte-backed key, inner map or quantity is read from its first item, as the eager
   * encoding copied it; a node where a leaf belongs fails at once. Work is bounded by the nodes
   * visited (charged) plus the key and quantity leaves read, each checked before it is used.
   */
  private static UplcAst.Const unValueDataNode(UplcAst.Const.DataValue top) {
    if (top.kind() != UplcAst.Const.DataValue.MAP) {
      throw new IllegalArgumentException("expected a map, got a " + nodeKind(top) + " node");
    }
    var assets = UplcAst.Const.ValueValue.newOwnedOuter();
    String prevCs = null;
    for (UplcAst.Const e : DataNodes.spine(top.children().elements())) {
      var pair = (UplcAst.Const.ProtoPair) e;
      byte[] cs = leafByteString((UplcAst.Const.DataValue) pair.fst(), "currency symbol");
      if (cs.length > ASSET_KEY_MAX)
        throw new CekMachine.CekException("unValueData: currency symbol exceeds 32 bytes");
      String csHex = HEX.formatHex(cs);
      if (prevCs != null && csHex.compareTo(prevCs) <= 0)
        throw new CekMachine.CekException(
            "unValueData: non-canonical (currency keys not strictly ascending)");
      prevCs = csHex;
      var inner = new TreeMap<String, BigInteger>();
      var tokens = (UplcAst.Const.DataValue) pair.snd();
      if (tokens.isNode()) {
        if (tokens.kind() != UplcAst.Const.DataValue.MAP) {
          throw new IllegalArgumentException("expected a map, got a " + nodeKind(tokens) + " node");
        }
        String prevTn = null;
        for (UplcAst.Const t : DataNodes.spine(tokens.children().elements())) {
          var tp = (UplcAst.Const.ProtoPair) t;
          byte[] tn = leafByteString((UplcAst.Const.DataValue) tp.fst(), "token name");
          prevTn = putToken(inner, prevTn, tn, leafInteger((UplcAst.Const.DataValue) tp.snd()));
        }
      } else {
        byte[] d = tokens.cbor();
        int[] posRef = {0};
        long numTokens = BuiltinCbor.decodeCborMapHeader(d, posRef);
        String prevTn = null;
        for (long j = 0; BuiltinCbor.hasNextCborMapEntry(d, posRef, numTokens, j); j++) {
          byte[] tn = BuiltinCbor.decodeCborByteString(d, posRef);
          if (tn.length > ASSET_KEY_MAX)
            throw new CekMachine.CekException("unValueData: token name exceeds 32 bytes");
          prevTn = putToken(inner, prevTn, tn, BuiltinCbor.decodeCborInteger(d, posRef));
        }
      }
      if (inner.isEmpty())
        throw new CekMachine.CekException("unValueData: non-canonical (empty inner map)");
      assets.put(csHex, inner);
    }
    return UplcAst.Const.ValueValue.wrapOwned(assets);
  }

  /** One token entry with the cursor decode's checks after the name was read; the new prev. */
  private static String putToken(
      TreeMap<String, BigInteger> inner, String prevTn, byte[] tn, BigInteger q) {
    if (tn.length > ASSET_KEY_MAX)
      throw new CekMachine.CekException("unValueData: token name exceeds 32 bytes");
    String tnHex = HEX.formatHex(tn);
    if (prevTn != null && tnHex.compareTo(prevTn) <= 0)
      throw new CekMachine.CekException(
          "unValueData: non-canonical (token keys not strictly ascending)");
    if (q.signum() == 0)
      throw new CekMachine.CekException("unValueData: non-canonical (zero quantity)");
    checkCoinBounds(q, "unValueData");
    inner.put(tnHex, q);
    return tnHex;
  }

  /**
   * A byte-backed {@code B} leaf's bytes (its first item); a node fails. A key longer than 32 bytes
   * fails before its payload is copied.
   */
  private static byte[] leafByteString(UplcAst.Const.DataValue d, String what) {
    if (d.isNode()) {
      throw new IllegalArgumentException("expected a byte string, got a " + nodeKind(d) + " node");
    }
    byte[] b = d.cbor();
    int head = b.length == 0 ? -1 : b[0] & 0xFF;
    // A definite byte string longer than 32 bytes fails as the decoded key would, without the copy.
    if (head >= 0x58 && head <= 0x5b && definiteLength(b, head) > ASSET_KEY_MAX) {
      throw new CekMachine.CekException("unValueData: " + what + " exceeds 32 bytes");
    }
    // L1: the leaf cache (keyed by the leaf's array) decodes a shared leaf once, not per use.
    return BuiltinCbor.decodeCborByteStringConst(b).bytes();
  }

  private static long definiteLength(byte[] b, int head) {
    int n = 1 << (head - 0x58);
    if (b.length < 1 + n) {
      return 0; // truncated: let the decoder report it
    }
    long len = 0;
    for (int i = 1; i <= n; i++) {
      len = (len << 8) | (b[i] & 0xFF);
    }
    return len;
  }

  /** A byte-backed {@code I} leaf's integer (its first item); a node fails. */
  private static BigInteger leafInteger(UplcAst.Const.DataValue d) {
    if (d.isNode()) {
      throw new IllegalArgumentException("expected an integer, got a " + nodeKind(d) + " node");
    }
    return BuiltinCbor.decodeCborIntegerConst(d.cbor()).value(); // L1: leaf cache
  }

  private static String nodeKind(UplcAst.Const.DataValue d) {
    return switch (d.kind()) {
      case UplcAst.Const.DataValue.CONSTR -> "Constr";
      case UplcAst.Const.DataValue.MAP -> "Map";
      default -> "List";
    };
  }
}
