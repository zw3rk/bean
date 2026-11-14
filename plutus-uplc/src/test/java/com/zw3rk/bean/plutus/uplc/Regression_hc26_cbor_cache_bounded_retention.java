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
import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * Regression HC26 (sibling path): {@code BuiltinCbor}'s process-lifetime {@code DECODE_CACHE},
 * {@code LEAF_CACHE} and {@code SIZE_CACHE} are keyed by the {@code Data}'s own CBOR array. The
 * write-through seeding of {@code constrData}/{@code listData}/{@code mapData} was already bounded
 * (4,096 bytes), but the decode paths ({@code unConstrData}, {@code unListData}, {@code unMapData},
 * {@code unIData}, {@code unBData}), {@code bData}/{@code iData} seeding and the {@code Data} size
 * measure admitted any size, so each decoded or measured {@code Data} — up to the 2 MiB
 * construction cap, in 4,096 slots per cache — stayed reachable after the evaluation ended.
 * Construction and decoding builtins are constant-cost, so one budget-legal script can fill every
 * slot with distinct megabyte arrays. Upstream {@code Data} values die with the evaluation.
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

  /** unListData decodes into the container cache; return a weak handle on the decoded input. */
  private static WeakReference<Object> decodeLargeList() {
    byte[] cbor = new byte[1 + 5 + ONE_MIB];
    cbor[0] = (byte) 0x81; // array(1)
    cbor[1] = 0x5a;
    cbor[3] = 0x10;
    UplcAst.Const.DataValue data = new UplcAst.Const.DataValue(cbor);
    eval(UplcAst.BuiltinFunction.UN_LIST_DATA, data);
    return new WeakReference<>(data.cbor());
  }

  /** unBData decodes into the leaf cache; return a weak handle on the decoded input. */
  private static WeakReference<Object> decodeLargeLeaf() {
    UplcAst.Const.DataValue data = bigBytesData();
    eval(UplcAst.BuiltinFunction.UN_B_DATA, data);
    return new WeakReference<>(data.cbor());
  }

  /**
   * (+) A built 1 MiB list encoding is not kept alive by write-through seeding (bounded before).
   */
  @Test
  void builtEncodingIsNotRetained() throws InterruptedException {
    assertTrue(clears(buildLargeList()), "a static cache kept the 1 MiB listData result alive");
  }

  /** (-) A decoded 1 MiB list is not kept alive by the container cache. */
  @Test
  void decodedContainerIsNotRetained() throws InterruptedException {
    assertTrue(clears(decodeLargeList()), "a static cache kept the decoded 1 MiB list alive");
  }

  /** (-) A decoded 1 MiB leaf is not kept alive by the leaf cache. */
  @Test
  void decodedLeafIsNotRetained() throws InterruptedException {
    assertTrue(clears(decodeLargeLeaf()), "a static cache kept the decoded 1 MiB leaf alive");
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
                        (UplcAst.Const)
                            eval(
                                UplcAst.BuiltinFunction.I_DATA,
                                UplcAst.Const.IntegerValue.of(5L)))));
    UplcAst.Const first = eval(UplcAst.BuiltinFunction.UN_LIST_DATA, small);
    assertSame(first, eval(UplcAst.BuiltinFunction.UN_LIST_DATA, small));
  }
}
