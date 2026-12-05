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

import java.util.HexFormat;
import java.util.Optional;
import org.junit.jupiter.api.Test;

/**
 * rc-2026w49 (cardano-ledger {@code cf400247}, {@code
 * eras/dijkstra/impl/src/Cardano/Ledger/Dijkstra/Rules/Pool.hs:119-148}): the POOL
 * predicate-failure bytes with the uncompressed {@code BlsKey}.
 *
 * <p>Tag 7 keeps its tag and moves sizes: {@code [7, pool, [vk192, pop96]]} ({@code
 * dijkstra.cddl:488}, cardano-ledger #6290). Tag 8 ({@code BlsKeyAlreadyRegistered}) is new and
 * exists only here: {@code [8, pool, [vk192, pop96]]}. The goldens below are assembled by hand from
 * the encoder lines and read back by the decoder of the same generation: two routes over one
 * revision (the same discipline as {@code HardForkApplyTxErrCodecW41PoolTest}).
 */
final class HardForkApplyTxErrCodecW49PoolTest {

  private static final HexFormat HEX = HexFormat.of();

  private static final byte[] POOL = filled(28, 0x11);
  private static final byte[] BLS_VK = filled(192, 0x33);
  private static final byte[] BLS_POP = filled(96, 0x44);

  private static final String KH = "581c" + "11".repeat(28);
  private static final String TAG7_W49 =
      "8307" + KH + "82" + "58c0" + "33".repeat(192) + "5860" + "44".repeat(96);
  private static final String TAG7_W42 =
      "8307" + KH + "82" + "5860" + "33".repeat(96) + "5830" + "44".repeat(48);
  private static final String TAG8_W49 =
      "8308" + KH + "82" + "58c0" + "33".repeat(192) + "5860" + "44".repeat(96);

  /** (+) Tag 7 under W49 is [7, pool, [vk192, pop96]], and the generations do not cross-read. */
  @Test
  void w49BlsKeyInvalidProofOfPossessionIsTagSevenUncompressed() {
    ConwayApplyTxErr failure =
        new ConwayApplyTxErr.BlsKeyInvalidProofOfPossession(POOL, BLS_VK, BLS_POP);
    ConwayApplyTxErr.BlsKeyInvalidProofOfPossession decoded =
        (ConwayApplyTxErr.BlsKeyInvalidProofOfPossession)
            roundTrip(failure, LeiosPrototype.W49, TAG7_W49);
    assertArrayEquals(POOL, decoded.poolKeyHash());
    assertArrayEquals(BLS_VK, decoded.blsPubKey());
    assertArrayEquals(BLS_POP, decoded.possessionProof());

    // The W49 bytes do not decode under W42 or NONE, and the W42 bytes do not decode under W49:
    // decodeFixedSized gates the exact sizes per generation.
    assertTrue(
        HardForkApplyTxErrCodec.decodePoolFailure(HEX.parseHex(TAG7_W49), LeiosPrototype.W42)
            .isEmpty());
    assertTrue(
        HardForkApplyTxErrCodec.decodePoolFailure(HEX.parseHex(TAG7_W49), LeiosPrototype.NONE)
            .isEmpty());
    assertTrue(
        HardForkApplyTxErrCodec.decodePoolFailure(HEX.parseHex(TAG7_W42), LeiosPrototype.W49)
            .isEmpty());

    // A BlsKey of the wrong size in the tag-7 slot is refused too.
    assertTrue(
        HardForkApplyTxErrCodec.decodePoolFailure(
                HEX.parseHex(
                    "8307" + KH + "82" + "58c0" + "33".repeat(191) + "5860" + "44".repeat(96)),
                LeiosPrototype.W49)
            .isEmpty());
  }

  /** (+) Tag 8 exists only in the W49 pin: [8, pool, [vk192, pop96]]. */
  @Test
  void w49BlsKeyAlreadyRegisteredIsTagEight() {
    ConwayApplyTxErr failure = new ConwayApplyTxErr.BlsKeyAlreadyRegistered(POOL, BLS_VK, BLS_POP);
    ConwayApplyTxErr.BlsKeyAlreadyRegistered decoded =
        (ConwayApplyTxErr.BlsKeyAlreadyRegistered) roundTrip(failure, LeiosPrototype.W49, TAG8_W49);
    assertArrayEquals(POOL, decoded.poolKeyHash());
    assertArrayEquals(BLS_VK, decoded.blsPubKey());
    assertArrayEquals(BLS_POP, decoded.possessionProof());

    // No earlier generation encodes or decodes it.
    assertThrows(
        IllegalArgumentException.class,
        () -> HardForkApplyTxErrCodec.encodePoolFailure(failure, LeiosPrototype.W42));
    assertThrows(
        IllegalArgumentException.class,
        () -> HardForkApplyTxErrCodec.encodePoolFailure(failure, LeiosPrototype.NONE));
    assertThrows(IllegalArgumentException.class, () -> HardForkApplyTxErrCodec.encode(failure));
    assertTrue(
        HardForkApplyTxErrCodec.decodePoolFailure(HEX.parseHex(TAG8_W49), LeiosPrototype.W42)
            .isEmpty());
    assertTrue(
        HardForkApplyTxErrCodec.decodePoolFailure(HEX.parseHex(TAG8_W49), LeiosPrototype.NONE)
            .isEmpty());
  }

  /**
   * (+) The generation-blind Dijkstra envelope writes tag 8 (the writer is size-agnostic); only the
   * generation-parameterized readers gate it — dropped below W49, carried at W49.
   */
  @Test
  void w49DijkstraEnvelopeCarriesTagEight() {
    ConwayApplyTxErr failure = new ConwayApplyTxErr.BlsKeyAlreadyRegistered(POOL, BLS_VK, BLS_POP);
    byte[] envelope = HardForkApplyTxErrCodec.encodeDijkstra(failure);
    Optional<ConwayApplyTxErr> decoded = HardForkApplyTxErrCodec.decodeFirst(envelope);
    assertTrue(decoded.isEmpty(), "tag 8 is unmodelled below W49");
    Optional<ConwayApplyTxErr> decodedW49 =
        HardForkApplyTxErrCodec.decodeFirst(envelope, LeiosPrototype.W49);
    ConwayApplyTxErr.BlsKeyAlreadyRegistered back =
        (ConwayApplyTxErr.BlsKeyAlreadyRegistered)
            decodedW49.orElseThrow(() -> new AssertionError("tag 8 does not decode under W49"));
    assertArrayEquals(POOL, back.poolKeyHash());
    assertArrayEquals(BLS_VK, back.blsPubKey());
    assertArrayEquals(BLS_POP, back.possessionProof());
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

  private static byte[] filled(int length, int value) {
    byte[] out = new byte[length];
    java.util.Arrays.fill(out, (byte) value);
    return out;
  }
}
