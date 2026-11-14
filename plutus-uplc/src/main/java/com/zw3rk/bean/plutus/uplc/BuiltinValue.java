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
    // 252301cbb7:457-461). The encoding is linear in a Value that is already resident at a larger
    // size (at most 40,000 entries, about 3.4 MiB encoded), so the 2 MiB construction backstop of
    // BuiltinCbor.MAX_ENCODED_DATA_BYTES bounds nothing here and only refused valid scripts.
    return new UplcAst.Const.DataValue(w.toByteArray());
  }

  static UplcAst.Const unValueData(List<UplcAst.Const> args) {
    Builtins.checkArgCount(Builtins.builtinName("unValueData"), args, 1);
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
}
