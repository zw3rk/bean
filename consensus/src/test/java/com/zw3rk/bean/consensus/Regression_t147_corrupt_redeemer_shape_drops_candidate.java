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
package com.zw3rk.bean.consensus;

import static org.junit.jupiter.api.Assertions.assertEquals;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.ledger.conway.RawTx;
import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * T147: a corrupt redeemer shape must skip the whole candidate — {@code declaredExUnits} falls back
 * to {@code decodeDijkstraExUnits}, and a fault there drops the transaction for ex-units instead of
 * halting the forge.
 *
 * <p>The witness below is an array-form redeemer entry in the indefinite spelling whose {@code mem}
 * budget is 2<sup>63</sup>: the Conway decode reads the entry fields but rejects the out-of-range
 * budget with an {@link IllegalStateException}, and the Dijkstra fallback rejects the indefinite
 * entry header (it requires a definite 4-element entry) with an {@link IllegalStateException} — so
 * the candidate drops via the fallback-only convention.
 */
final class Regression_t147_corrupt_redeemer_shape_drops_candidate {

  private static RawTx tx(byte[] body, byte[] witnessSet) {
    return new RawTx(body, witnessSet, null, true);
  }

  private static byte[] uintItem(long value) {
    return new CborWriter().writeUInt(value).toByteArray();
  }

  /**
   * Witness set with one array-form redeemer entry in the indefinite spelling: purpose tag 0, index
   * 0, an opaque datum, and an ex-units pair whose {@code mem} component is 2<sup>63</sup>.
   */
  private static byte[] indefiniteRedeemerWitness() {
    return new CborWriter()
        .writeMapHeader(1)
        .writeUInt(5)
        .writeArrayHeader(1)
        .beginIndefiniteArray()
        .writeUInt(0)
        .writeUInt(0)
        .writeUInt(0)
        .writeArrayHeader(2)
        .writeUInt(Long.MIN_VALUE)
        .writeUInt(0)
        .writeBreak()
        .toByteArray();
  }

  @Test
  void corruptRedeemerShapeDropsTheCandidate() {
    BlockPacker.Packed<RawTx> packed =
        BlockPacker.packRaw(
            List.of(tx(uintItem(2), indefiniteRedeemerWitness())),
            new BlockPacker.Limits(1_000_000, 0, 0));
    assertEquals(List.of(), packed.selected());
    assertEquals(1, packed.droppedForExUnits());
  }
}
