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

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;

class DataValueOwnershipTest {

  @Test
  void fromOwnedBytesAdoptsWithoutCopying() {
    byte[] owned = new byte[] {0x01, 0x02, 0x03};
    UplcAst.Const.DataValue v = UplcAst.Const.DataValue.fromOwnedBytes(owned);
    assertSame(owned, v.cbor(), "fromOwnedBytes must adopt the array, not copy it");
    assertArrayEquals(owned, v.cbor());
  }

  @Test
  void directConstructionStillClones() {
    byte[] arr = new byte[] {0x01, 0x02};
    UplcAst.Const.DataValue v = new UplcAst.Const.DataValue(arr);
    assertNotSame(arr, v.cbor(), "plain construction must keep its defensive copy");
    assertArrayEquals(arr, v.cbor());
  }

  @Test
  void fromOwnedBytesRejectsNull() {
    assertThrows(NullPointerException.class, () -> UplcAst.Const.DataValue.fromOwnedBytes(null));
  }

  @Test
  void adoptionDoesNotLeakIntoLaterConstructions() {
    byte[] arr = new byte[] {0x42};
    UplcAst.Const.DataValue adopted = UplcAst.Const.DataValue.fromOwnedBytes(arr);
    assertSame(arr, adopted.cbor());
    // The ThreadLocal adoption is restored after the factory returns: an unrelated later
    // construction over the same array must clone again.
    UplcAst.Const.DataValue later = new UplcAst.Const.DataValue(arr);
    assertNotSame(arr, later.cbor(), "adoption must not leak past fromOwnedBytes");
    assertArrayEquals(arr, later.cbor());
  }

  @Test
  void concurrentUnListUnMapUnConstrDataIsDeterministic() throws Exception {
    // indefinite [42], definite {1: 2}, definite Constr 0 [b"deadbeef"].
    byte[] listCbor = new byte[] {(byte) 0x9f, 0x2a, (byte) 0xff};
    byte[] mapCbor = new byte[] {(byte) 0xa1, 0x01, 0x02};
    byte[] constrCbor =
        new byte[] {
          (byte) 0xd8, 0x79, (byte) 0x81, 0x44, (byte) 0xde, (byte) 0xad, (byte) 0xbe, (byte) 0xef
        };
    UplcAst.Const listExpected = evalUnList(listCbor);
    UplcAst.Const mapExpected = evalUnMap(mapCbor);
    UplcAst.Const constrExpected = evalUnConstr(constrCbor);
    int threads = 8;
    int iters = 50;
    CountDownLatch start = new CountDownLatch(1);
    CountDownLatch done = new CountDownLatch(threads);
    AtomicReference<Throwable> failure = new AtomicReference<>();
    for (int t = 0; t < threads; t++) {
      Thread worker =
          new Thread(
              () -> {
                try {
                  assertTrue(start.await(30, TimeUnit.SECONDS));
                  for (int i = 0; i < iters; i++) {
                    assertStructurallyEqual(listExpected, evalUnList(listCbor), "unListData");
                    assertStructurallyEqual(mapExpected, evalUnMap(mapCbor), "unMapData");
                    assertStructurallyEqual(
                        constrExpected, evalUnConstr(constrCbor), "unConstrData");
                  }
                } catch (Throwable th) {
                  failure.compareAndSet(null, th);
                } finally {
                  done.countDown();
                }
              });
      worker.setDaemon(true);
      worker.start();
    }
    start.countDown();
    assertTrue(done.await(300, TimeUnit.SECONDS), "all workers must finish");
    if (failure.get() != null) {
      throw new AssertionError("concurrent Data decode diverged", failure.get());
    }
  }

  private static UplcAst.Const evalUnList(byte[] cbor) {
    return Builtins.evaluateBuiltin(
        UplcAst.BuiltinFunction.UN_LIST_DATA, List.of(new UplcAst.Const.DataValue(cbor)));
  }

  private static UplcAst.Const evalUnMap(byte[] cbor) {
    return Builtins.evaluateBuiltin(
        UplcAst.BuiltinFunction.UN_MAP_DATA, List.of(new UplcAst.Const.DataValue(cbor)));
  }

  private static UplcAst.Const evalUnConstr(byte[] cbor) {
    return Builtins.evaluateBuiltin(
        UplcAst.BuiltinFunction.UN_CONSTR_DATA, List.of(new UplcAst.Const.DataValue(cbor)));
  }

  private static void assertStructurallyEqual(
      UplcAst.Const expected, UplcAst.Const actual, String what) {
    assertTrue(
        structurallyEqual(expected, actual),
        () -> what + " result differs across evaluations: " + expected + " vs " + actual);
  }

  private static boolean structurallyEqual(UplcAst.Const a, UplcAst.Const b) {
    if (a instanceof UplcAst.Const.ByteStringValue x
        && b instanceof UplcAst.Const.ByteStringValue y) {
      return java.util.Arrays.equals(x.bytes(), y.bytes());
    }
    if (a instanceof UplcAst.Const.DataValue x && b instanceof UplcAst.Const.DataValue y) {
      return java.util.Arrays.equals(x.cbor(), y.cbor());
    }
    if (a instanceof UplcAst.Const.ProtoList x && b instanceof UplcAst.Const.ProtoList y) {
      if (x.elements().size() != y.elements().size()) {
        return false;
      }
      for (int i = 0; i < x.elements().size(); i++) {
        if (!structurallyEqual(x.elements().get(i), y.elements().get(i))) {
          return false;
        }
      }
      return true;
    }
    if (a instanceof UplcAst.Const.ProtoPair x && b instanceof UplcAst.Const.ProtoPair y) {
      return structurallyEqual(x.fst(), y.fst()) && structurallyEqual(x.snd(), y.snd());
    }
    return a.equals(b);
  }

  @Test
  void definiteConstrFieldsDecodeThroughTheAdoptedPath() {
    // Constr 0 [b"deadbeef"], definite array: exercises decodeCborArrayElements' definite loop.
    byte[] cbor =
        new byte[] {
          (byte) 0xd8, 0x79, (byte) 0x81, 0x44, (byte) 0xde, (byte) 0xad, (byte) 0xbe, (byte) 0xef
        };
    UplcAst.Const r = evalUnConstr(cbor);
    List<UplcAst.Const> fields = constrFields(r);
    assertEquals(1, fields.size());
    assertTrue(fields.get(0) instanceof UplcAst.Const.DataValue, "got " + fields.get(0));
    assertArrayEquals(
        new byte[] {0x44, (byte) 0xde, (byte) 0xad, (byte) 0xbe, (byte) 0xef},
        ((UplcAst.Const.DataValue) fields.get(0)).cbor());
  }

  @Test
  void indefiniteConstrFieldsDecodeThroughTheAdoptedPath() {
    // Constr 0 [b"deadbeef"], indefinite array: exercises the indefinite branch.
    byte[] cbor =
        new byte[] {
          (byte) 0xd8,
          0x79,
          (byte) 0x9f,
          0x44,
          (byte) 0xde,
          (byte) 0xad,
          (byte) 0xbe,
          (byte) 0xef,
          (byte) 0xff
        };
    UplcAst.Const r = evalUnConstr(cbor);
    List<UplcAst.Const> fields = constrFields(r);
    assertEquals(1, fields.size());
    assertTrue(fields.get(0) instanceof UplcAst.Const.DataValue, "got " + fields.get(0));
    assertArrayEquals(
        new byte[] {0x44, (byte) 0xde, (byte) 0xad, (byte) 0xbe, (byte) 0xef},
        ((UplcAst.Const.DataValue) fields.get(0)).cbor());
  }

  private static List<UplcAst.Const> constrFields(UplcAst.Const unConstr) {
    assertTrue(unConstr instanceof UplcAst.Const.ProtoPair, "got " + unConstr);
    UplcAst.Const snd = ((UplcAst.Const.ProtoPair) unConstr).snd();
    assertTrue(snd instanceof UplcAst.Const.ProtoList, "got " + snd);
    return new ArrayList<>(((UplcAst.Const.ProtoList) snd).elements());
  }
}
