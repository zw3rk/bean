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
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;

/**
 * The static {@code BuiltinCbor} caches move as one epoch: {@link BuiltinCbor#admits} charges an
 * entry's weight against exactly the epoch the entry is stored into, and spending the budget
 * atomically replaces all three arrays at once. These tests pin the accounting (every admitted byte
 * is charged exactly once, a rollover pre-charges exactly the triggering entry, oversized entries
 * charge nothing) and stress the caches from many threads (no lost charges, no unbounded growth,
 * lookups keep working).
 */
final class BuiltinCborCacheEpochTest {

  private static final int ONE_MIB = 1 << 20;

  /** A definite 1 MiB bytestring: {@code 0x5a} + 4-byte length {@code 0x00100000} + payload. */
  private static byte[] bigBytesCbor() {
    byte[] cbor = new byte[5 + ONE_MIB];
    cbor[0] = 0x5a;
    cbor[2] = 0x10;
    return cbor;
  }

  /**
   * Admitting exactly enough 1 MiB entries to spend the budget rolls the epoch once, and the fresh
   * epoch is pre-charged with exactly the triggering entry's weight — no more, no less. Follow-up
   * admissions then charge exactly their own weight on top.
   */
  @Test
  void weightAccountingIsExactAcrossEpochRollover() {
    long entryWeight = 2L * (5 + ONE_MIB);
    assertTrue(entryWeight <= BuiltinCbor.MAX_CACHED_ENTRY_WEIGHT);

    long start = BuiltinCbor.cachedWeight();
    // The smallest n whose admission must exceed the budget; no call after it can roll again.
    long n = (BuiltinCbor.CACHED_WEIGHT_BUDGET - start) / entryWeight + 1;
    for (long i = 0; i < n; i++) {
      BuiltinCbor.dataSizeOnePass(bigBytesCbor());
    }
    assertEquals(entryWeight, BuiltinCbor.cachedWeight());

    int tiny = 256;
    for (int i = 0; i < tiny; i++) {
      BuiltinCbor.decodeCborIntegerConst(new byte[] {0x18, (byte) i});
    }
    assertEquals(entryWeight + tiny * 4L, BuiltinCbor.cachedWeight());
  }

  /** An entry above the per-entry cap is rejected and charges nothing. */
  @Test
  void oversizedEntryChargesNothing() {
    byte[] cbor = new byte[5 + 3 * ONE_MIB];
    cbor[0] = 0x5a;
    cbor[2] = 0x30;
    assertTrue(2L * cbor.length > BuiltinCbor.MAX_CACHED_ENTRY_WEIGHT);
    long before = BuiltinCbor.cachedWeight();
    BuiltinCbor.dataSizeOnePass(cbor);
    assertEquals(before, BuiltinCbor.cachedWeight());
  }

  /**
   * Many threads hammering every cache path at once (leaf decodes, size measures, container
   * decodes) never throw, never lose charges past the budget, and leave the caches functional.
   */
  @Test
  void concurrentStressKeepsWeightBoundedAndCacheFunctional() throws Exception {
    UplcAst.Const.DataValue shared =
        (UplcAst.Const.DataValue)
            Builtins.evaluateBuiltin(
                UplcAst.BuiltinFunction.LIST_DATA,
                List.of(
                    new UplcAst.Const.ProtoList(
                        UplcAst.Type.DATA,
                        List.of(
                            Builtins.evaluateBuiltin(
                                UplcAst.BuiltinFunction.I_DATA,
                                List.of(UplcAst.Const.IntegerValue.of(7L)))))));
    int threads = 8;
    int iterations = 2_000;
    ExecutorService pool = Executors.newFixedThreadPool(threads);
    CountDownLatch gate = new CountDownLatch(1);
    List<Future<?>> futures = new ArrayList<>();
    for (int t = 0; t < threads; t++) {
      final int seed = t;
      futures.add(
          pool.submit(
              () -> {
                gate.await();
                for (int i = 0; i < iterations; i++) {
                  BuiltinCbor.decodeCborIntegerConst(new byte[] {0x18, (byte) (seed * 31 + i)});
                  BuiltinCbor.dataSizeOnePass(new byte[] {0x18, (byte) (i >>> 3)});
                  if ((i & 7) == 0) {
                    Builtins.evaluateBuiltin(UplcAst.BuiltinFunction.UN_LIST_DATA, List.of(shared));
                  }
                }
                return null;
              }));
    }
    gate.countDown();
    pool.shutdown();
    assertTrue(pool.awaitTermination(5, TimeUnit.MINUTES), "cache stress pool did not finish");
    for (Future<?> f : futures) {
      f.get(1, TimeUnit.MINUTES);
    }
    assertTrue(
        BuiltinCbor.cachedWeight() <= BuiltinCbor.CACHED_WEIGHT_BUDGET,
        () -> "cache weight escaped the budget: " + BuiltinCbor.cachedWeight());

    UplcAst.Const.DataValue fresh =
        (UplcAst.Const.DataValue)
            Builtins.evaluateBuiltin(
                UplcAst.BuiltinFunction.LIST_DATA,
                List.of(
                    new UplcAst.Const.ProtoList(
                        UplcAst.Type.DATA,
                        List.of(
                            Builtins.evaluateBuiltin(
                                UplcAst.BuiltinFunction.I_DATA,
                                List.of(UplcAst.Const.IntegerValue.of(9L)))))));
    assertSame(
        Builtins.evaluateBuiltin(UplcAst.BuiltinFunction.UN_LIST_DATA, List.of(fresh)),
        Builtins.evaluateBuiltin(UplcAst.BuiltinFunction.UN_LIST_DATA, List.of(fresh)));
  }
}
