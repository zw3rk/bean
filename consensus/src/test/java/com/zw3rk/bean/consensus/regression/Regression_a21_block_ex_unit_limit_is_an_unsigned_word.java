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
package com.zw3rk.bean.consensus.regression;

import static org.junit.jupiter.api.Assertions.assertEquals;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.consensus.BlockPacker;
import com.zw3rk.bean.ledger.conway.RawTx;
import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * A21: the forge packs a block against {@code maxBlockExUnits} as the 64-bit unsigned words the
 * genesis gives (a limit at or above {@code 2^63} is a negative {@code long} here). The packer read
 * such a limit as "no limit" and summed the transactions' units as signed integers, so a block
 * whose units passed {@code 2^63 - 1} stopped the pack with an {@link ArithmeticException}, and a
 * transaction past a limit in {@code [2^63, 2^64)} was not left out.
 *
 * <p>The rule, cardano-ledger {@code a8202cd7f3}: a block's units, summed as {@code Natural}s, must
 * be at most {@code maxBlockExUnits} point-wise ({@code
 * eras/alonzo/impl/src/Cardano/Ledger/Alonzo/Rules/Bbody.hs:167-169}, {@code pointWiseExUnits},
 * {@code libs/cardano-ledger-core/src/Cardano/Ledger/Plutus/ExUnits.hs:152-153}), a limit the
 * genesis may set to any {@code Word64} ({@code ExUnits.hs:120-130}); {@code
 * cardano-ledger-conway-1.22.1.0} the same ({@code Bbody.hs:246-248}; {@code ExUnits.hs:146-147,
 * :115-125}).
 */
final class Regression_a21_block_ex_unit_limit_is_an_unsigned_word {

  private static final long TWO_TO_62 = 1L << 62;

  // ---- fails before the fix ------------------------------------------------------------------

  /** Under a limit of {@code 2^64 - 1}, three transactions of {@code 2^62} each all fit. */
  @Test
  void unitsPastASignedWordFitALimitOfAWholeWord() {
    RawTx first = tx(1, TWO_TO_62);
    RawTx second = tx(2, TWO_TO_62);
    RawTx third = tx(3, TWO_TO_62);

    BlockPacker.Packed<RawTx> packed =
        BlockPacker.packRaw(
            List.of(first, second, third), new BlockPacker.Limits(1_000_000, -1L, -1L));

    assertEquals(List.of(first, second, third), packed.selected());
    assertEquals("13835058055282163712", Long.toUnsignedString(packed.exUnitsMem()));
    assertEquals("13835058055282163712", Long.toUnsignedString(packed.exUnitsSteps()));
    assertEquals(0, packed.droppedForExUnits());
  }

  /**
   * Under a memory limit of {@code 2^63 + 5}: {@code 2^62} twice fits exactly to {@code 2^63}, a
   * further 10 would pass the limit and is left out, a further 5 reaches it and is taken.
   */
  @Test
  void aLimitPastASignedWordIsStillALimit() {
    RawTx first = tx(1, TWO_TO_62);
    RawTx second = tx(2, TWO_TO_62);
    RawTx tooMany = tx(3, 10);
    RawTx exact = tx(4, 5);

    BlockPacker.Packed<RawTx> packed =
        BlockPacker.packRaw(
            List.of(first, second, tooMany, exact),
            new BlockPacker.Limits(1_000_000, Long.MIN_VALUE + 5, -1L));

    assertEquals(List.of(first, second, exact), packed.selected());
    assertEquals("9223372036854775813", Long.toUnsignedString(packed.exUnitsMem()));
    assertEquals(1, packed.droppedForExUnits());
  }

  // ---- the neighbour -------------------------------------------------------------------------

  /** A limit within a signed word, and no limit at all, pack as before. */
  @Test
  void limitsWithinASignedWordPackAsBefore() {
    RawTx first = tx(1, 4);
    RawTx overLimit = tx(2, 7);
    RawTx later = tx(3, 3);

    // CON3-2: an explicit 0 is now a zero budget, so the "steps unbounded" half of this case is
    // spelled with the -1L sentinel — the packing verdicts below are unchanged.
    BlockPacker.Packed<RawTx> limited =
        BlockPacker.packRaw(
            List.of(first, overLimit, later), new BlockPacker.Limits(1_000_000, 8, -1L));
    assertEquals(List.of(first, later), limited.selected());
    assertEquals(7, limited.exUnitsMem());
    assertEquals(1, limited.droppedForExUnits());

    BlockPacker.Packed<RawTx> unlimited =
        BlockPacker.packRaw(List.of(first, overLimit, later), BlockPacker.Limits.UNBOUNDED);
    assertEquals(List.of(first, overLimit, later), unlimited.selected());
    assertEquals(14, unlimited.exUnitsMem());
    assertEquals(0, unlimited.droppedForExUnits());
  }

  /** A transaction whose body is {@code id} and whose one redeemer declares {@code units} twice. */
  private static RawTx tx(long id, long units) {
    byte[] body = new CborWriter().writeUInt(id).toByteArray();
    byte[] witnessSet =
        new CborWriter()
            .writeMapHeader(1)
            .writeUInt(5)
            .writeMapHeader(1)
            .writeArrayHeader(2)
            .writeUInt(0)
            .writeUInt(0)
            .writeArrayHeader(2)
            .writeUInt(0)
            .writeArrayHeader(2)
            .writeUInt(units)
            .writeUInt(units)
            .toByteArray();
    return new RawTx(body, witnessSet, null, true);
  }
}
