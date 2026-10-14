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
package com.zw3rk.bean.ledger.conway;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.stream.LongStream;
import org.junit.jupiter.api.Test;

/**
 * A21: {@code maxTxExUnits} is a pair of 64-bit unsigned words, which a genesis may set at or above
 * {@code 2^63} (a negative {@code long} here). The validator refused every transaction with a
 * redeemer under such a limit ("protocol execution-unit limits must be non-negative"), and refused
 * a transaction whose units summed past {@code 2^63 - 1} whatever the limit.
 *
 * <p>The rule, cardano-ledger {@code a8202cd7f3}: {@code validateExUnitsTooBigUTxO} requires {@code
 * pointWiseExUnits (<=) (totExUnits tx) maxTxExUnits} ({@code
 * eras/alonzo/impl/src/Cardano/Ledger/Alonzo/Rules/Utxo.hs:472-479}), the units and the limit
 * {@code Natural}s ({@code libs/cardano-ledger-core/src/Cardano/Ledger/Plutus/ExUnits.hs:104,
 * :152-153}) and the limit any {@code Word64} ({@code ExUnits.hs:120-130}); {@code
 * cardano-ledger-conway-1.22.1.0} the same ({@code Utxo.hs:475-481}; {@code ExUnits.hs:99,
 * :146-147, :115-125}).
 */
final class Regression_a21_tx_ex_unit_limit_is_an_unsigned_word {

  private static final long TWO_TO_62 = 1L << 62;
  private static final Transaction TX = new Transaction(filled(32, 1), List.of(), List.of(), 0);

  // ---- fails before the fix ------------------------------------------------------------------

  /** Under limits of {@code 2^64 - 1}, units up to {@code 2^64 - 2} are within them. */
  @Test
  void aLimitOfAWholeWordAdmitsUnitsPastASignedWord() {
    LedgerValidator validator = new LedgerValidator(new HashMap<>(), limits(-1L, -1L));
    assertDoesNotThrow(() -> validator.requireExUnits(TX, redeemers(1, 1, 1, 1)));
    assertDoesNotThrow(
        () ->
            validator.requireExUnits(
                TX, redeemers(Long.MAX_VALUE, Long.MAX_VALUE, Long.MAX_VALUE, Long.MAX_VALUE)));
  }

  /**
   * Under a memory limit of {@code 2^63 + 5}: {@code 2^63} is within it, {@code 2^63 + 6} passes it
   * with {@code ExUnitsTooBigUTxO} carrying both as unsigned words, and three redeemers of {@code
   * 2^63 - 1} pass {@code 2^64 - 1} and are reported at it.
   */
  @Test
  void aLimitPastASignedWordIsStillALimit() {
    long limit = Long.MIN_VALUE + 5;
    LedgerValidator validator = new LedgerValidator(new HashMap<>(), limits(limit, -1L));
    assertDoesNotThrow(() -> validator.requireExUnits(TX, redeemers(TWO_TO_62, 1, TWO_TO_62, 1)));

    ValidationException over =
        assertThrows(
            ValidationException.class,
            () -> validator.requireExUnits(TX, redeemers(TWO_TO_62, 1, TWO_TO_62 + 6, 1)));
    assertEquals(
        new ConwayApplyTxErr.ExecutionUnitsTooLarge(Long.MIN_VALUE + 6, 2L, limit, -1L),
        over.structuredError().orElseThrow());

    ValidationException beyond =
        assertThrows(
            ValidationException.class,
            () ->
                validator.requireExUnits(
                    TX, redeemersOf(Long.MAX_VALUE, Long.MAX_VALUE, Long.MAX_VALUE)));
    assertEquals(
        new ConwayApplyTxErr.ExecutionUnitsTooLarge(-1L, 3L, limit, -1L),
        beyond.structuredError().orElseThrow());
  }

  // ---- the neighbour -------------------------------------------------------------------------

  /** Limits within a signed word decide as before, and a negative redeemer is still refused. */
  @Test
  void limitsWithinASignedWordDecideAsBefore() {
    LedgerValidator validator = new LedgerValidator(new HashMap<>(), limits(1_000, 2_000));
    assertDoesNotThrow(() -> validator.requireExUnits(TX, redeemers(400, 750, 600, 1_250)));
    ValidationException over =
        assertThrows(
            ValidationException.class,
            () -> validator.requireExUnits(TX, redeemers(1_000, 2_000, 1, 0)));
    assertEquals(
        new ConwayApplyTxErr.ExecutionUnitsTooLarge(1_001, 2_000, 1_000, 2_000),
        over.structuredError().orElseThrow());
    assertThrows(
        ValidationException.class,
        () -> validator.requireExUnits(TX, redeemers(Long.MAX_VALUE, 1, Long.MAX_VALUE, 1)));
    assertThrows(
        ValidationException.class, () -> validator.requireExUnits(TX, redeemers(-1, 1, 1, 1)));
  }

  private static ProtocolParams limits(long mem, long steps) {
    return new ProtocolParams(0, 0, 0, 0, 0, 0, Ratio.ZERO, 0, 0, 0, mem, steps);
  }

  private static WitnessSet redeemers(
      long firstMem, long firstSteps, long secondMem, long secondSteps) {
    return witnessSet(
        List.of(redeemer(0, firstMem, firstSteps), redeemer(1, secondMem, secondSteps)));
  }

  /** One redeemer of {@code mem} memory and one step per entry. */
  private static WitnessSet redeemersOf(long... mem) {
    return witnessSet(
        LongStream.range(0, mem.length)
            .mapToObj(index -> redeemer((int) index, mem[(int) index], 1))
            .toList());
  }

  private static WitnessSet.Redeemer redeemer(int index, long mem, long steps) {
    return new WitnessSet.Redeemer(
        WitnessSet.Redeemer.Tag.SPEND, index, new byte[0], new byte[] {0}, mem, steps);
  }

  private static WitnessSet witnessSet(List<WitnessSet.Redeemer> redeemers) {
    return new WitnessSet(
        List.of(), List.of(), List.of(), List.of(), List.of(), List.of(), redeemers);
  }

  private static byte[] filled(int size, int value) {
    byte[] bytes = new byte[size];
    Arrays.fill(bytes, (byte) value);
    return bytes;
  }
}
