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
import com.zw3rk.bean.ledger.conway.CostModels;
import com.zw3rk.bean.ledger.conway.ProtocolParams;
import com.zw3rk.bean.ledger.conway.Ratio;
import com.zw3rk.bean.ledger.conway.RawTx;
import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * CON3-2: {@link BlockPacker.Limits} and {@code exceedsExUnits} treated an enacted {@code 0} {@code
 * maxBlockExUnitsMem}/{@code maxBlockExUnitsSteps} protocol parameter as {@code UNBOUNDED}, so
 * {@link BlockPacker#pack} selected Plutus transactions with positive {@code exUnits} and the
 * producer forged blocks its peers reject ({@code TooManyExUnits}). The contract is now: the
 * unbounded sentinel is {@code -1L} per dimension (as on {@link ProtocolParams}, where a negative
 * cap means absent); an enacted {@code 0} is an active zero budget.
 *
 * <p>Each adversarial case below fails pre-fix (the Plutus transaction is packed) and passes
 * post-fix; each control passes both pre- and post-fix.
 */
final class Regression_con3_2_zero_block_ex_units_means_zero {

  @Test
  void explicitZeroExUnitLimitsDropAPlutusTransaction() {
    RawTx plutus = tx(1, 1, 1);

    BlockPacker.Packed<RawTx> packed =
        BlockPacker.packRaw(List.of(plutus), new BlockPacker.Limits(1_000_000, 0, 0));

    assertEquals(List.of(), packed.selected());
    assertEquals(1, packed.droppedForExUnits());
  }

  @Test
  void enactedZeroExUnitLimitsDropAPlutusTransaction() {
    ProtocolParams enactedZero = params(1_000_000, 0, 0);
    RawTx plutus = tx(1, 1, 1);

    BlockPacker.Packed<RawTx> packed =
        BlockPacker.packRaw(List.of(plutus), BlockPacker.Limits.from(enactedZero));

    assertEquals(List.of(), packed.selected());
    assertEquals(1, packed.droppedForExUnits());
  }

  @Test
  void aZeroMemBudgetAloneDropsAPlutusTransaction() {
    RawTx plutus = tx(1, 1, 1);

    BlockPacker.Packed<RawTx> packed =
        BlockPacker.packRaw(List.of(plutus), new BlockPacker.Limits(1_000_000, 0, -1L));

    assertEquals(List.of(), packed.selected());
    assertEquals(1, packed.droppedForExUnits());
  }

  @Test
  void aZeroStepsBudgetAloneDropsAPlutusTransaction() {
    RawTx plutus = tx(1, 1, 1);

    BlockPacker.Packed<RawTx> packed =
        BlockPacker.packRaw(List.of(plutus), new BlockPacker.Limits(1_000_000, -1L, 0));

    assertEquals(List.of(), packed.selected());
    assertEquals(1, packed.droppedForExUnits());
  }

  @Test
  void zeroExUnitLimitsStillPackTransactionsWithoutExUnits() {
    RawTx plain = tx(1, 0, 0);

    BlockPacker.Packed<RawTx> packed =
        BlockPacker.packRaw(List.of(plain), new BlockPacker.Limits(1_000_000, 0, 0));

    assertEquals(List.of(plain), packed.selected());
    assertEquals(0, packed.droppedForExUnits());
  }

  @Test
  void unboundedAndSizeOnlyLimitsStillPackAPlutusTransaction() {
    RawTx plutus = tx(1, 1, 1);

    BlockPacker.Packed<RawTx> unbounded =
        BlockPacker.packRaw(List.of(plutus), BlockPacker.Limits.UNBOUNDED);
    assertEquals(List.of(plutus), unbounded.selected());
    assertEquals(0, unbounded.droppedForExUnits());

    BlockPacker.Packed<RawTx> sizeOnly =
        BlockPacker.packRaw(List.of(plutus), new BlockPacker.Limits(1_000_000));
    assertEquals(List.of(plutus), sizeOnly.selected());
    assertEquals(0, sizeOnly.droppedForExUnits());

    BlockPacker.Packed<RawTx> fromNull =
        BlockPacker.packRaw(List.of(plutus), BlockPacker.Limits.from(null));
    assertEquals(List.of(plutus), fromNull.selected());
    assertEquals(0, fromNull.droppedForExUnits());
  }

  /** Protocol parameters with the given block body size and block execution-unit budgets. */
  private static ProtocolParams params(long maxBlockBodySize, long maxMem, long maxSteps) {
    return new ProtocolParams(
        0,
        0,
        0,
        0,
        0,
        0,
        Ratio.ZERO,
        0,
        0,
        0,
        0,
        0,
        0,
        CostModels.EMPTY,
        Ratio.ZERO,
        Ratio.ZERO,
        maxBlockBodySize,
        maxMem,
        maxSteps);
  }

  /** A transaction whose one redeemer declares {@code (mem, steps)} execution units. */
  private static RawTx tx(long id, long mem, long steps) {
    return new RawTx(uintItem(id), redeemerWitness(mem, steps), null, true);
  }

  private static byte[] uintItem(long value) {
    return new CborWriter().writeUInt(value).toByteArray();
  }

  private static byte[] redeemerWitness(long mem, long steps) {
    return new CborWriter()
        .writeMapHeader(1)
        .writeUInt(5)
        .writeMapHeader(1)
        .writeArrayHeader(2)
        .writeUInt(0)
        .writeUInt(0)
        .writeArrayHeader(2)
        .writeUInt(0)
        .writeArrayHeader(2)
        .writeUInt(mem)
        .writeUInt(steps)
        .toByteArray();
  }
}
