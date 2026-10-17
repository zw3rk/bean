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

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.Arrays;
import java.util.HexFormat;
import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * LF4, rc-2026w41 step 7b: the POOL predicate-failure bytes per generation.
 *
 * <p>Under {@link LeiosPrototype#W41} the Dijkstra POOL rule fails with {@code
 * DijkstraPoolPredFailure}, cardano-ledger {@code 505fa722}, {@code
 * eras/dijkstra/impl/src/Cardano/Ledger/Dijkstra/Rules/Pool.hs:99-117} (encoder) and {@code
 * :119-148} (decoder): tags 1, 3 and 4 nest each {@code Mismatch} as {@code [supplied, expected]}
 * ({@code libs/cardano-ledger-core/src/Cardano/Ledger/BaseTypes.hs:861-873}), and tag 7 {@code
 * BlsKeyInvalidProofOfPossession [7, pool, [vk96, pop48]]} is new ({@code
 * libs/cardano-ledger-core/src/Cardano/Ledger/State/StakePool.hs:517-527} for the key). Before W41
 * the Dijkstra POOL rule used Shelley's flat encoder ({@code
 * eras/shelley/impl/src/Cardano/Ledger/Shelley/Rules/Pool.hs:153-170} at {@code d93c6546}, the same
 * lines at {@code 505fa722}), which is also what the pin {@code a8202cd7f3} and the relays {@code
 * cardano-ledger-conway-1.22.1.0} encode for the Conway POOL rule.
 *
 * <p>The goldens below are assembled by hand from those encoder lines and read back by the decoder
 * of the same generation: two routes over one revision.
 */
final class HardForkApplyTxErrCodecW41PoolTest {

  private static final HexFormat HEX = HexFormat.of();

  private static final byte[] POOL = filled(28, 0x11);
  private static final byte[] VRF = filled(32, 0x22);
  private static final byte[] BLS_VK = filled(96, 0x33);
  private static final byte[] BLS_POP = filled(48, 0x44);

  private static final String KH = "581c" + "11".repeat(28);

  /**
   * (−) W41 nests the retirement mismatches: {@code [1, [declared, current], [declared, limit]]}.
   */
  @Test
  void w41RetirementWrongEpochNestsBothMismatches() {
    ConwayApplyTxErr failure = new ConwayApplyTxErr.StakePoolRetirementWrongEpoch(100, 50, 118);
    assertEquals(failure, roundTrip(failure, LeiosPrototype.W42, "830182183218648218321876"));
    assertEquals(failure, roundTrip(failure, LeiosPrototype.W36, "8401186418321876"));
    // two different supplied epochs cannot be one StakePoolRetirementWrongEpoch: unmodelled
    assertTrue(
        HardForkApplyTxErrCodec.decodePoolFailure(
                HEX.parseHex("830182183218648218331876"), LeiosPrototype.W42)
            .isEmpty());
  }

  /** (−) W41 nests the cost mismatch: {@code [3, [declared, minimum]]}. */
  @Test
  void w41CostTooLowNestsTheMismatch() {
    ConwayApplyTxErr failure = new ConwayApplyTxErr.StakePoolCostTooLow(100, 170_000_000);
    assertEquals(failure, roundTrip(failure, LeiosPrototype.W42, "82038218641a0a21fe80"));
    assertEquals(failure, roundTrip(failure, LeiosPrototype.W36, "830318641a0a21fe80"));
  }

  /** (−) W41 nests the network mismatch as {@code [supplied, expected]} before the pool id. */
  @Test
  void w41WrongNetworkNestsTheMismatchSuppliedFirst() {
    ConwayApplyTxErr failure = new ConwayApplyTxErr.WrongNetworkPool(1, 0, POOL);
    for (LeiosPrototype generation : List.of(LeiosPrototype.W42, LeiosPrototype.W36)) {
      ConwayApplyTxErr.WrongNetworkPool decoded =
          (ConwayApplyTxErr.WrongNetworkPool)
              roundTrip(
                  failure,
                  generation,
                  generation == LeiosPrototype.W42 ? "830482" + "0001" + KH : "8404" + "0100" + KH);
      assertEquals(1, decoded.expectedNetId());
      assertEquals(0, decoded.suppliedNetId());
      assertArrayEquals(POOL, decoded.poolKeyHash());
    }
  }

  /** (−) Tag 7 exists from W41 on: {@code [7, pool, [vk96, pop48]]}, and has no earlier shape. */
  @Test
  void w41BlsKeyInvalidProofOfPossessionIsTagSeven() {
    ConwayApplyTxErr failure =
        new ConwayApplyTxErr.BlsKeyInvalidProofOfPossession(POOL, BLS_VK, BLS_POP);
    ConwayApplyTxErr.BlsKeyInvalidProofOfPossession decoded =
        (ConwayApplyTxErr.BlsKeyInvalidProofOfPossession)
            roundTrip(
                failure,
                LeiosPrototype.W42,
                "8307" + KH + "82" + "5860" + "33".repeat(96) + "5830" + "44".repeat(48));
    assertArrayEquals(POOL, decoded.poolKeyHash());
    assertArrayEquals(BLS_VK, decoded.blsPubKey());
    assertArrayEquals(BLS_POP, decoded.possessionProof());

    assertThrows(
        IllegalArgumentException.class,
        () -> HardForkApplyTxErrCodec.encodePoolFailure(failure, LeiosPrototype.W36));
    assertThrows(IllegalArgumentException.class, () -> HardForkApplyTxErrCodec.encode(failure));
    byte[] w41 = HardForkApplyTxErrCodec.encodePoolFailure(failure, LeiosPrototype.W42);
    assertTrue(HardForkApplyTxErrCodec.decodePoolFailure(w41, LeiosPrototype.W36).isEmpty());
  }

  /** (+) Tags 0, 5 and 6 are the same bytes in both shapes. */
  @Test
  void tagsZeroFiveAndSixAreUnchanged() {
    for (LeiosPrototype generation : List.of(LeiosPrototype.W36, LeiosPrototype.W42)) {
      roundTrip(new ConwayApplyTxErr.PoolNotRegistered(POOL), generation, "8200" + KH);
      roundTrip(
          new ConwayApplyTxErr.PoolMetadataHashTooBig(POOL, 33), generation, "8305" + KH + "1821");
      roundTrip(
          new ConwayApplyTxErr.StakePoolVrfKeyAlreadyRegistered(POOL, VRF),
          generation,
          "8306" + KH + "5820" + "22".repeat(32));
    }
  }

  /** (+) W36 and W35 are the bytes the Conway envelope has always carried. */
  @Test
  void beforeW41ThePoolBytesAreTheEnvelopesBytes() {
    List<ConwayApplyTxErr> failures =
        List.of(
            new ConwayApplyTxErr.PoolNotRegistered(POOL),
            new ConwayApplyTxErr.StakePoolRetirementWrongEpoch(100, 50, 118),
            new ConwayApplyTxErr.StakePoolCostTooLow(100, 170_000_000),
            new ConwayApplyTxErr.WrongNetworkPool(1, 0, POOL),
            new ConwayApplyTxErr.PoolMetadataHashTooBig(POOL, 33),
            new ConwayApplyTxErr.StakePoolVrfKeyAlreadyRegistered(POOL, VRF));
    for (ConwayApplyTxErr failure : failures) {
      byte[] envelope = HardForkApplyTxErrCodec.encode(failure);
      for (LeiosPrototype generation : List.of(LeiosPrototype.NONE, LeiosPrototype.W36)) {
        byte[] pool = HardForkApplyTxErrCodec.encodePoolFailure(failure, generation);
        assertArrayEquals(
            pool,
            Arrays.copyOfRange(envelope, envelope.length - pool.length, envelope.length),
            failure + " under " + generation);
      }
      assertArrayEquals(
          envelope,
          HardForkApplyTxErrCodec.encode(
              HardForkApplyTxErrCodec.decodeFirst(envelope).orElseThrow()));
    }
  }

  /** (−) Each generation's decoder refuses the other's shape for tags 1, 3 and 4. */
  @Test
  void eachShapeIsRefusedByTheOtherGeneration() {
    for (String flat :
        new String[] {"840118641832" + "1876", "830318641a0a21fe80", "84040100" + KH}) {
      assertTrue(
          HardForkApplyTxErrCodec.decodePoolFailure(HEX.parseHex(flat), LeiosPrototype.W42)
              .isEmpty(),
          flat);
    }
    for (String nested :
        new String[] {"830182183218648218321876", "82038218641a0a21fe80", "8304820001" + KH}) {
      assertTrue(
          HardForkApplyTxErrCodec.decodePoolFailure(HEX.parseHex(nested), LeiosPrototype.W36)
              .isEmpty(),
          nested);
    }
    // a BlsKey of the wrong size, and trailing bytes, are refused too
    assertTrue(
        HardForkApplyTxErrCodec.decodePoolFailure(
                HEX.parseHex(
                    "8307" + KH + "82" + "585f" + "33".repeat(95) + "5830" + "44".repeat(48)),
                LeiosPrototype.W42)
            .isEmpty());
    assertTrue(
        HardForkApplyTxErrCodec.decodePoolFailure(
                HEX.parseHex("8200" + KH + "00"), LeiosPrototype.W42)
            .isEmpty());
  }

  /**
   * The encoder writes {@code hex}; the decoder of the same generation reads {@code hex} back to a
   * failure that re-encodes to the same bytes, and returns it.
   */
  private static ConwayApplyTxErr roundTrip(
      ConwayApplyTxErr failure, LeiosPrototype generation, String hex) {
    byte[] golden = HEX.parseHex(hex);
    assertArrayEquals(
        golden,
        HardForkApplyTxErrCodec.encodePoolFailure(failure, generation),
        failure.getClass().getSimpleName() + " under " + generation);
    ConwayApplyTxErr decoded =
        HardForkApplyTxErrCodec.decodePoolFailure(golden, generation)
            .orElseThrow(() -> new AssertionError(hex + " does not decode under " + generation));
    assertEquals(failure.getClass(), decoded.getClass());
    assertArrayEquals(golden, HardForkApplyTxErrCodec.encodePoolFailure(decoded, generation));
    return decoded;
  }

  private static byte[] filled(int size, int value) {
    byte[] bytes = new byte[size];
    Arrays.fill(bytes, (byte) value);
    return bytes;
  }
}
