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

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import com.zw3rk.bean.cbor.CborException;
import java.math.BigInteger;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.Test;

/**
 * N5: an enacted {@code protocol_param_update} whose pool pledge influence, expansion rate or
 * treasury growth rate has a reduced term in {@code [2^63, 2^64)} reaches σ with that exact value.
 *
 * <p>The rule (cardano-ledger {@code a8202cd7f3}, {@code
 * libs/cardano-ledger-core/src/Cardano/Ledger/BaseTypes.hs}): a bounded ratio is a {@code Ratio
 * Word64} ({@code :295}; {@code UnitInterval} {@code :544-545}, {@code NonNegativeInterval} {@code
 * :469}). Its decoder reads the tag-30 pair as a {@code Rational} and keeps it when both terms of
 * the reduced value are within {@code [minBound, maxBound]} of {@code Word64} ({@code
 * fromRationalBoundedRatio}, {@code :349-361}) and the value is within the bounds of the type
 * ({@code fromRatioBoundedRatio}, {@code :366-379}; {@code [0, 1]} at {@code :559-561}, {@code [0,
 * maxBound]} at {@code :484-486}); the decoder is {@code :387-403} and {@code :407-428}. {@code
 * cardano-ledger-conway-1.22.1.0} has the same type and the same two bounds at {@code :279}, {@code
 * :333-345}, {@code :350-363}, and the same decoder at {@code :371-393}; the pin differs only from
 * decoder version 12, where it reads each written term as a {@code Word64} ({@code :419-427})
 * before the same bounds. So {@code 1 % 2^63} is a legal expansion rate, and the ledger applies the
 * update that carries it ({@code eras/conway/impl/src/Cardano/Ledger/Conway/Rules/ Enact.hs:89-91})
 * and pays {@code floor(min 1 eta * rho * reserves)} from it ({@code
 * eras/shelley/impl/src/Cardano/Ledger/Shelley/LedgerState/PulsingReward.hs:121-125}).
 *
 * <p>Inputs are hand-built CBOR.
 */
final class EnactedRatioTermPastLongTest {

  private static final BigInteger TWO_POW_63 = BigInteger.ONE.shiftLeft(63);
  private static final BigInteger WORD64_MAX =
      BigInteger.ONE.shiftLeft(64).subtract(BigInteger.ONE);

  private static final RewardParams SIGMAS_OWN =
      new RewardParams(Ratio.of(3, 1000), Ratio.of(2, 10), Ratio.of(3, 10), 150);

  private static byte[] hex(String s) {
    return HexFormat.of().parseHex(s.replace(" ", ""));
  }

  private static LedgerPoint point(long slot) {
    byte[] h = new byte[32];
    h[0] = (byte) slot;
    return new LedgerPoint(slot, h);
  }

  /**
   * {@code {10: 30([1, 2^63])}}: the reduced denominator is one past {@code Long}, and within
   * {@code Word64} ({@code fromRationalBoundedRatio}, {@code BaseTypes.hs:349-361}). The value is
   * the positive {@code 1 % 2^63}.
   */
  @Test
  void aUnitIntervalWithAReducedTermPastLongIsReadExactly() {
    EnactedParamUpdate u = EnactedParamUpdate.decode(hex("a1 0a d81e82 01 1b8000000000000000"));
    assertEquals(Optional.of(new Ratio(BigInteger.ONE, TWO_POW_63)), u.rho());
  }

  /**
   * The widest terms the type holds: pledge influence {@code maxBound % 1} ({@code
   * NonNegativeInterval}, {@code BaseTypes.hs:484-486}) and treasury growth rate {@code (2^64 - 2)
   * % (2^64 - 1)}, a unit interval whose two reduced terms are both past {@code Long}.
   */
  @Test
  void theWidestWord64TermsAreReadExactly() {
    EnactedParamUpdate u =
        EnactedParamUpdate.decode(
            hex(
                "a2 09 d81e82 1bffffffffffffffff 01"
                    + " 0b d81e82 1bfffffffffffffffe 1bffffffffffffffff"));
    assertEquals(Optional.of(new Ratio(WORD64_MAX, BigInteger.ONE)), u.a0());
    assertEquals(Optional.of(new Ratio(WORD64_MAX.subtract(BigInteger.ONE), WORD64_MAX)), u.tau());
  }

  /**
   * {@code {10: 30([2^63, 2^64 - 1]), 29: 7}} enacted for epoch 5. The ledger applies the whole
   * update ({@code Enact.hs:89-91}): σ stages the expansion rate, adopts the lifetime the same map
   * sets, pays {@code floor(rho * reserves)} from it ({@code PulsingReward.hs:121-125}; ten
   * lovelace of reserves release five), and the value survives a checkpoint.
   */
  @Test
  void anEnactedUpdateWithTermsPastLongReachesSigmaAndItsCheckpoint() {
    LedgerState s = new LedgerState();
    s.seedRewardParams(SIGMAS_OWN);
    s.seedGovActionLifetime(100L);
    s.enableJournal(10);
    s.beginBlock(point(1));
    byte[] update = hex("a2 0a d81e82 1b8000000000000000 1bffffffffffffffff 181d 07");
    s.applyEnactedParameterUpdates(5, List.of(update));
    s.commitBlock();

    Ratio rho = new Ratio(TWO_POW_63, WORD64_MAX);
    Map<Long, RewardParams> staged =
        Map.of(5L, new RewardParams(rho, SIGMAS_OWN.tau(), SIGMAS_OWN.a0(), SIGMAS_OWN.nOpt()));
    assertEquals(staged, s.snapshot().stagedRewardParams(), "the expansion rate is staged");
    assertEquals(7L, s.govActionLifetime(), "and the other key of the same update is applied");
    assertEquals(5L, Rewards.incentives(Ratio.ONE, rho, 10L), "floor(10 * 2^63 / (2^64 - 1))");

    LedgerState restored = new LedgerState();
    restored.restore(
        LedgerStateCheckpointCodec.decode(LedgerStateCheckpointCodec.encode(s.snapshot())));
    assertEquals(staged, restored.snapshot().stagedRewardParams(), "a checkpoint keeps it");
  }

  /**
   * The valid neighbours, read before and after: {@code 1 % (2^63 - 1)}, the widest term a {@code
   * Long} holds, and {@code 2^62 % 2^63}, whose written denominator is past {@code Long} and whose
   * reduced value is the positive one half ({@code Plain.decodeRationalWithTag} builds {@code n %
   * d}, {@code libs/cardano-ledger-binary/src/Cardano/Ledger/Binary/Plain.hs:159-168}).
   */
  @Test
  void aTermWithinLongAndAWrittenTermThatReducesWithinLongAreRead() {
    assertEquals(
        Optional.of(Ratio.of(1, Long.MAX_VALUE)),
        EnactedParamUpdate.decode(hex("a1 0a d81e82 01 1b7fffffffffffffff")).rho());
    assertEquals(
        Optional.of(Ratio.of(1, 2)),
        EnactedParamUpdate.decode(hex("a1 0a d81e82 1b4000000000000000 1b8000000000000000")).rho());
  }

  /**
   * The bound that stays: {@code {10: 30([1, 2^64])}}, the denominator a bignum. Its reduced
   * denominator is past {@code maxBound :: Word64}, so {@code fromRationalBoundedRatio} gives
   * {@code Nothing} ({@code BaseTypes.hs:355}) and the decoder fails ({@code :400-402}).
   */
  @Test
  void aReducedTermPastWord64IsRefused() {
    assertThrows(
        CborException.class,
        () -> EnactedParamUpdate.decode(hex("a1 0a d81e82 01 c249010000000000000000")));
  }
}
