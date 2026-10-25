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

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.lang.reflect.Constructor;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.math.BigInteger;
import org.junit.jupiter.api.Test;

/** {@link UplcFlatEncoder}: a negative natural is rejected instead of encoding zero bits. */
final class UplcFlatEncoderTest {

  private static Method writeNaturalRaw() throws Exception {
    Class<?> writer = Class.forName("com.zw3rk.bean.plutus.uplc.UplcFlatEncoder$Writer");
    Method m = writer.getDeclaredMethod("writeNaturalRaw", BigInteger.class);
    m.setAccessible(true);
    return m;
  }

  private static Object newWriter() throws Exception {
    Class<?> writer = Class.forName("com.zw3rk.bean.plutus.uplc.UplcFlatEncoder$Writer");
    Constructor<?> ctor = writer.getDeclaredConstructor();
    ctor.setAccessible(true);
    return ctor.newInstance();
  }

  @Test
  void negativeNaturalThrowsInsteadOfEmittingNothing() throws Exception {
    Method m = writeNaturalRaw();
    Object w = newWriter();
    InvocationTargetException e =
        assertThrows(InvocationTargetException.class, () -> m.invoke(w, BigInteger.valueOf(-1)));
    assertInstanceOf(IllegalArgumentException.class, e.getCause());
  }

  @Test
  void zeroAndPositiveNaturalsStillEncode() throws Exception {
    Method m = writeNaturalRaw();
    Object w = newWriter();
    assertDoesNotThrow(() -> m.invoke(w, BigInteger.ZERO));
    assertDoesNotThrow(() -> m.invoke(w, BigInteger.valueOf(42)));
    assertDoesNotThrow(() -> m.invoke(w, BigInteger.ONE.shiftLeft(100)));
  }

  @Test
  void ensureCapacityRejectsOverflowInsteadOfLoopingForever() throws Exception {
    Class<?> writerClass = Class.forName("com.zw3rk.bean.plutus.uplc.UplcFlatEncoder$Writer");
    Method ensure = writerClass.getDeclaredMethod("ensureCapacity", int.class);
    ensure.setAccessible(true);
    java.lang.reflect.Field lenField = writerClass.getDeclaredField("len");
    lenField.setAccessible(true);
    Object w = newWriter();
    lenField.setInt(w, 1 << 30);
    InvocationTargetException e =
        assertThrows(InvocationTargetException.class, () -> ensure.invoke(w, 1 << 30));
    assertInstanceOf(IllegalArgumentException.class, e.getCause());
  }
}
