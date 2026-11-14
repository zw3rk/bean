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
 * Regression HC26: {@code CekValue.Con}'s process-lifetime identity cache admitted any {@code
 * ProtoList} of at most 64 visible elements and almost any {@code ProtoPair}, so a builtin result
 * kept whatever it references reachable after the evaluation ended: the whole root list behind a
 * {@code dropList}/{@code tailList} view, or a large element or pair component. Upstream wraps
 * every builtin result in a fresh {@code VCon} that dies with the evaluation (Cek/Internal.hs
 * {@code evalBuiltinApp}, plutus d42f3e6897:648-663); nothing outlives it.
 *
 * <p>(-) cases fail before the fix (the payload stays reachable through the cache); (+) cases hold
 * on both. The retention cases need a collector that honours {@code System.gc()} (the default).
 */
final class Regression_hc26_con_cache_bounded_retention {

  private static final int ONE_MIB = 1 << 20;

  /** Whether {@code ref} clears once nothing but the cache could hold its referent. */
  private static boolean clears(WeakReference<?> ref) throws InterruptedException {
    for (int i = 0; i < 20 && ref.get() != null; i++) {
      System.gc();
      Thread.sleep(20);
    }
    return ref.get() == null;
  }

  private static WeakReference<Object> wrapDroppedView() {
    List<UplcAst.Const> root = new ArrayList<>(100_000);
    for (int i = 0; i < 100_000; i++) {
      root.add(UplcAst.Const.IntegerValue.of(1_000_000L + i));
    }
    UplcAst.Const whole = new UplcAst.Const.ProtoList(UplcAst.Type.INTEGER, root);
    UplcAst.Const view =
        Builtins.evaluateBuiltin(
            UplcAst.BuiltinFunction.DROP_LIST,
            List.of(UplcAst.Const.IntegerValue.of(99_990L), whole));
    CekMachine.CekValue.Con.ofBuiltinResult(view);
    return new WeakReference<>(root);
  }

  private static WeakReference<Object> wrapListOfLargeElement() {
    UplcAst.Const.DataValue big = bigBytesData();
    CekMachine.CekValue.Con.ofBuiltinResult(
        new UplcAst.Const.ProtoList(UplcAst.Type.DATA, List.of(big)));
    return new WeakReference<>(big);
  }

  private static WeakReference<Object> wrapPairOfLargeComponent() {
    UplcAst.Const.ByteStringValue big = new UplcAst.Const.ByteStringValue(new byte[ONE_MIB]);
    CekMachine.CekValue.Con.ofBuiltinResult(
        new UplcAst.Const.ProtoPair(UplcAst.Const.IntegerValue.of(0L), big));
    return new WeakReference<>(big);
  }

  /** A {@code B} Data of one 1 MiB bytestring (CBOR major type 2, 4-byte length head). */
  private static UplcAst.Const.DataValue bigBytesData() {
    byte[] cbor = new byte[5 + ONE_MIB];
    cbor[0] = 0x5a;
    cbor[1] = 0x00;
    cbor[2] = 0x10;
    return new UplcAst.Const.DataValue(cbor);
  }

  /** (-) A 10-element dropList view must not keep its 100,000-element root alive. */
  @Test
  void droppedViewDoesNotPinItsRoot() throws InterruptedException {
    assertTrue(clears(wrapDroppedView()), "the cached view kept the whole root list reachable");
  }

  /** (-) A one-element list must not keep a 1 MiB element alive. */
  @Test
  void smallListDoesNotPinALargeElement() throws InterruptedException {
    assertTrue(clears(wrapListOfLargeElement()), "the cached list kept its 1 MiB element alive");
  }

  /** (-) A pair must not keep a 1 MiB component alive. */
  @Test
  void pairDoesNotPinALargeComponent() throws InterruptedException {
    assertTrue(clears(wrapPairOfLargeComponent()), "the cached pair kept its 1 MiB component");
  }

  /** (+) A small compact list result is still cached (the identity hit returns the same Con). */
  @Test
  void smallCompactListStillCached() {
    UplcAst.Const list =
        new UplcAst.Const.ProtoList(
            UplcAst.Type.INTEGER,
            List.of(UplcAst.Const.IntegerValue.of(7L), UplcAst.Const.IntegerValue.of(8L)));
    CekMachine.CekValue.Con first = CekMachine.CekValue.Con.ofBuiltinResult(list);
    assertSame(first, CekMachine.CekValue.Con.ofBuiltinResult(list));
  }

  /** (+) A small pair result is still cached. */
  @Test
  void smallPairStillCached() {
    UplcAst.Const pair =
        new UplcAst.Const.ProtoPair(
            UplcAst.Const.IntegerValue.of(1L),
            new UplcAst.Const.ByteStringValue(new byte[] {1, 2, 3}));
    CekMachine.CekValue.Con first = CekMachine.CekValue.Con.ofBuiltinResult(pair);
    assertSame(first, CekMachine.CekValue.Con.ofBuiltinResult(pair));
  }
}
