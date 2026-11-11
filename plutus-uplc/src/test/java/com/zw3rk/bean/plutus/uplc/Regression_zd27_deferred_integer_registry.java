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

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.math.BigInteger;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;

/**
 * ZD27: deferred products used to live in a 64-slot ring; the 65th live product evicted the first,
 * after which the first's 2047-bit sentinel was treated as a concrete integer.
 */
class Regression_zd27_deferred_integer_registry {

  private static final BigInteger BASE = BigInteger.ONE.shiftLeft(3000).add(BigInteger.valueOf(7));

  /** Distinct large products: (2^3000 + 7 + i) squared, large enough to be deferred. */
  private static List<BigInteger> products(int n, boolean negative) {
    List<BigInteger> out = new ArrayList<>();
    for (int i = 0; i < n; i++) {
      BigInteger a = BASE.add(BigInteger.valueOf(i));
      BigInteger b = negative ? a.negate() : a;
      out.add(DeferredBigInteger.multiply(a, b));
    }
    return out;
  }

  @Test
  void manyLiveDeferredValuesAllKeepTheirTrueValue() {
    for (boolean negative : new boolean[] {false, true}) {
      int n = 300;
      List<BigInteger> live = products(n, negative);
      for (int i = 0; i < n; i++) {
        BigInteger a = BASE.add(BigInteger.valueOf(i));
        BigInteger want = negative ? a.multiply(a.negate()) : a.multiply(a);
        BigInteger s = live.get(i);
        assertEquals(DeferredBigInteger.SENTINEL_BIT_LENGTH, s.bitLength());
        assertTrue(DeferredBigInteger.find(s) != null, "live value " + i + " must be registered");
        assertEquals(want, DeferredBigInteger.materialize(s), "value " + i);
        assertTrue(DeferredBigInteger.equals(s, want), "equals vs concrete " + i);
        assertEquals(0, DeferredBigInteger.compare(s, want), "compare vs concrete " + i);
        // sentinels of the same sign share bit length but must not compare equal to each other
        if (i > 0) {
          assertFalse(DeferredBigInteger.equals(s, live.get(i - 1)), "distinct " + i);
        }
      }
    }
  }

  @Test
  void aGenuineIntegerOfSentinelWidthIsNotMistakenForADeferredValue() {
    BigInteger genuine = BigInteger.ONE.shiftLeft(2046).add(BigInteger.ONE);
    assertEquals(DeferredBigInteger.SENTINEL_BIT_LENGTH, genuine.bitLength());
    assertEquals(null, DeferredBigInteger.find(genuine));
    assertEquals(genuine, DeferredBigInteger.materialize(genuine));
  }

  @Test
  void aDeferredValueIsResolvedOnAnotherThread() throws Exception {
    BigInteger s = products(1, false).get(0);
    AtomicReference<BigInteger> seen = new AtomicReference<>();
    Thread t = new Thread(() -> seen.set(DeferredBigInteger.materialize(s)));
    t.start();
    t.join();
    assertEquals(BASE.multiply(BASE), seen.get());
  }

  @Test
  void deadSentinelsAreReleasedFromTheRegistry() throws Exception {
    products(2000, false); // dropped immediately
    BigInteger keep = products(1, false).get(0);
    int size = 0;
    for (int i = 0; i < 50; i++) {
      System.gc();
      Thread.sleep(20);
      products(1, false); // a registration drains the reference queue
      size = DeferredBigInteger.registrySize();
      if (size < 1000) {
        break;
      }
    }
    assertTrue(size < 1000, "registry must not retain dead sentinels, size=" + size);
    assertTrue(DeferredBigInteger.find(keep) != null);
  }
}
