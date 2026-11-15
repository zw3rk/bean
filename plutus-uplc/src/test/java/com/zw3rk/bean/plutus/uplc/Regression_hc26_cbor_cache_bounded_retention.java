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

import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.lang.ref.WeakReference;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * Regression HC26 (sibling path): {@code BuiltinCbor}'s process-lifetime {@code DECODE_CACHE},
 * {@code LEAF_CACHE} and {@code SIZE_CACHE} are keyed by the {@code Data}'s own CBOR array. The
 * write-through seeding of {@code constrData}/{@code listData}/{@code mapData} was already bounded
 * (4,096 bytes), but the decode paths ({@code unConstrData}, {@code unListData}, {@code unMapData},
 * {@code unIData}, {@code unBData}), {@code bData}/{@code iData} seeding and the {@code Data} size
 * measure admitted any size with no total bound, so every decoded or measured {@code Data} — up to
 * the 2 MiB construction cap, in 4,096 slots per cache — stayed reachable after the evaluation
 * ended. Construction and decoding builtins are constant-cost, so one budget-legal script can fill
 * every slot with distinct megabyte arrays. Upstream {@code Data} values die with the evaluation.
 * The caches now charge each entry against a total budget and clear when it is spent.
 *
 * <p>(-) cases fail before the fix; (+) cases hold on both.
 */
final class Regression_hc26_cbor_cache_bounded_retention {

  private static final int ONE_MIB = 1 << 20;

  private static boolean clears(WeakReference<?> ref) throws InterruptedException {
    for (int i = 0; i < 20 && ref.get() != null; i++) {
      System.gc();
      Thread.sleep(20);
    }
    return ref.get() == null;
  }

  private static int cleared(List<WeakReference<Object>> refs) throws InterruptedException {
    for (int i = 0; i < 20; i++) {
      System.gc();
      Thread.sleep(20);
    }
    int n = 0;
    for (WeakReference<Object> r : refs) {
      n += r.get() == null ? 1 : 0;
    }
    return n;
  }

  /** A {@code B} Data of one 1 MiB bytestring (CBOR major type 2, 4-byte length head). */
  private static UplcAst.Const.DataValue bigBytesData() {
    byte[] cbor = new byte[5 + ONE_MIB];
    cbor[0] = 0x5a;
    cbor[2] = 0x10;
    return new UplcAst.Const.DataValue(cbor);
  }

  private static UplcAst.Const eval(UplcAst.BuiltinFunction fn, UplcAst.Const... args) {
    return Builtins.evaluateBuiltin(fn, List.of(args));
  }

  /** listData seeds the caches with its fresh encoding; return a weak handle on that encoding. */
  private static WeakReference<Object> buildLargeList() {
    UplcAst.Const list = new UplcAst.Const.ProtoList(UplcAst.Type.DATA, List.of(bigBytesData()));
    UplcAst.Const.DataValue built =
        (UplcAst.Const.DataValue) eval(UplcAst.BuiltinFunction.LIST_DATA, list);
    return new WeakReference<>(built.cbor());
  }

  /** Decode {@code n} distinct 1 MiB one-element lists; return weak handles on their encodings. */
  private static List<WeakReference<Object>> decodeManyLargeLists(int n) {
    List<WeakReference<Object>> refs = new ArrayList<>();
    for (int i = 0; i < n; i++) {
      byte[] cbor = new byte[1 + 5 + ONE_MIB];
      cbor[0] = (byte) 0x81; // array(1)
      cbor[1] = 0x5a;
      cbor[3] = 0x10;
      UplcAst.Const.DataValue data = new UplcAst.Const.DataValue(cbor);
      eval(UplcAst.BuiltinFunction.UN_LIST_DATA, data);
      refs.add(new WeakReference<>(data.cbor()));
    }
    return refs;
  }

  /** Decode one list of 100,000 one-byte integers (beyond the per-entry cap). */
  private static WeakReference<Object> decodeHugeElementCountList() {
    int n = 100_000;
    byte[] cbor = new byte[5 + n];
    cbor[0] = (byte) 0x9a; // array, 4-byte length
    cbor[1] = (byte) (n >>> 24);
    cbor[2] = (byte) (n >>> 16);
    cbor[3] = (byte) (n >>> 8);
    cbor[4] = (byte) n;
    UplcAst.Const.DataValue data = new UplcAst.Const.DataValue(cbor);
    eval(UplcAst.BuiltinFunction.UN_LIST_DATA, data);
    return new WeakReference<>(data.cbor());
  }

  /**
   * (-) 48 decoded 1 MiB lists (about 96 MiB of admitted weight) cannot all stay reachable: what
   * the caches keep is bounded by their total budget.
   */
  @Test
  void decodedContainersAreBoundedInTotal() throws InterruptedException {
    List<WeakReference<Object>> refs = decodeManyLargeLists(48);
    int live = refs.size() - cleared(refs);
    long perEntry = 2L * (1 + 5 + ONE_MIB) + 48;
    long bound = 64L * ONE_MIB / perEntry + 1;
    assertTrue(live <= bound, () -> live + " decoded 1 MiB lists still reachable, bound " + bound);
  }

  /** (-) A decoded container beyond the per-entry cap is not kept alive at all. */
  @Test
  void oversizedDecodedContainerIsNotRetained() throws InterruptedException {
    assertTrue(clears(decodeHugeElementCountList()), "a static cache kept a 100,000-element list");
  }

  /**
   * (+) A built 1 MiB list encoding is not kept alive by write-through seeding (bounded before).
   */
  @Test
  void builtEncodingIsNotRetained() throws InterruptedException {
    assertTrue(clears(buildLargeList()), "a static cache kept the 1 MiB listData result alive");
  }

  /** (+) A small container still hits the cache: a repeat decode returns the same instance. */
  @Test
  void smallContainerStillCached() {
    UplcAst.Const.DataValue small =
        (UplcAst.Const.DataValue)
            eval(
                UplcAst.BuiltinFunction.LIST_DATA,
                new UplcAst.Const.ProtoList(
                    UplcAst.Type.DATA,
                    List.of(
                        eval(UplcAst.BuiltinFunction.I_DATA, UplcAst.Const.IntegerValue.of(5L)))));
    UplcAst.Const first = eval(UplcAst.BuiltinFunction.UN_LIST_DATA, small);
    assertSame(first, eval(UplcAst.BuiltinFunction.UN_LIST_DATA, small));
  }
}
