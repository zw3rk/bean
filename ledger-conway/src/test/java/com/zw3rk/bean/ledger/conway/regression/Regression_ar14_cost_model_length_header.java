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
package com.zw3rk.bean.ledger.conway.regression;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;

import com.zw3rk.bean.cbor.CborReader;
import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.ledger.conway.CostModels;
import java.lang.foreign.MemorySegment;
import org.junit.jupiter.api.Test;

/**
 * BEAN-AR-20260818-14 — a cost-model vector's definite length header must not drive the allocation.
 *
 * <p>{@code decodeIntVector} did {@code new long[(int) len]} straight off the header: nine bytes of
 * input could demand a multi-gigabyte array before a single element was read, and a count at or
 * above {@code 2^31} narrowed to a negative int, so the failure mode was
 * {@code NegativeArraySizeException} rather than a clean rejection. Reachable from a corrupted or
 * hostile snapshot file — governance updates carry {@code cost_models} verbatim — and a length
 * header is attacker-controlled data wherever it arrives from.
 *
 * <p>The fix grows the buffer to fit the DATA, so an overstated header simply runs the reader out of
 * input. These tests assert that shape: a decode failure, not an allocation failure.
 */
final class Regression_ar14_cost_model_length_header {

  private static CborReader reader(byte[] b) {
    return new CborReader(MemorySegment.ofArray(b));
  }

  /** {@code {0: [<claimed> ...]}} carrying only three real elements. */
  private static byte[] costModelsClaiming(long claimed) {
    CborWriter w = new CborWriter().writeMapHeader(1).writeUInt(0);
    w.writeArrayHeader(claimed);
    w.writeInt(1).writeInt(2).writeInt(3);
    return w.toByteArray();
  }

  @Test
  void anOverstatedLengthFailsTheDecodeRatherThanTheAllocator() {
    // 2^31: `(int) len` is Integer.MIN_VALUE, so the pre-fix code threw NegativeArraySizeException
    // before reading anything — an allocator failure standing in for input validation.
    RuntimeException e =
        assertThrows(
            RuntimeException.class, () -> CostModels.decode(reader(costModelsClaiming(1L << 31))));
    assertFalse(
        e instanceof NegativeArraySizeException,
        "a lying length header must fail as a DECODE error, not as a negative allocation: " + e);
  }

  @Test
  void aHugeLengthDoesNotAttemptAHugeAllocation() {
    // 2^40 longs would be 8 TiB. If the header still drove the allocation this would either throw
    // OutOfMemoryError or take the JVM down; it must instead run out of input almost immediately.
    // assertThrows(RuntimeException.class) is itself the assertion here: OutOfMemoryError is an
    // Error, not a RuntimeException, so an allocation blow-up would fail this test rather than
    // satisfy it.
    assertThrows(
        RuntimeException.class,
        () -> CostModels.decode(reader(costModelsClaiming(1L << 40))),
        "the header must not be trusted to size the buffer");
  }

  @Test
  void honestVectorsStillDecodeExactly() {
    // The over-rejection direction: incremental growth must return precisely the same vector,
    // including the boundary where the initial 64-element buffer has to grow.
    CborWriter w = new CborWriter().writeMapHeader(1).writeUInt(0);
    int n = 200; // above the 64-element seed, and the scale of a real Plutus cost vector
    w.writeArrayHeader(n);
    long[] expected = new long[n];
    for (int i = 0; i < n; i++) {
      expected[i] = i - 50; // spans negative and positive, as real cost models do
      w.writeInt(expected[i]);
    }
    CostModels decoded = CostModels.decode(reader(w.toByteArray()));
    assertArrayEquals(expected, decoded.byLanguage().get(0), "the vector must round-trip exactly");
  }

  @Test
  void anEmptyVectorIsStillEmpty() {
    CborWriter w = new CborWriter().writeMapHeader(1).writeUInt(0).writeArrayHeader(0);
    CostModels decoded = CostModels.decode(reader(w.toByteArray()));
    assertEquals(0, decoded.byLanguage().get(0).length, "a zero-length vector stays zero-length");
  }
}
