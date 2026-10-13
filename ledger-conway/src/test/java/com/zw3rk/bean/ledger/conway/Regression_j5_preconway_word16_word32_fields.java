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

import com.zw3rk.bean.cbor.CborException;
import com.zw3rk.bean.ledger.conway.UpdateProposals.ParamValue;
import com.zw3rk.bean.ledger.conway.UpdateProposals.ParamsUpdate;
import java.util.HexFormat;
import java.util.Set;
import org.junit.jupiter.api.Test;

/**
 * Regression (defect <b>J5</b>): the sizes and counts of a pre-Conway {@code protocol_param_update}
 * that are a {@code Word16} or a {@code Word32} were read as an unsigned integer of any size. A
 * value above the bound of its type was decoded, and its bytes were kept as the value to enact.
 *
 * <p>The Haskell rule, cardano-ledger {@code a8202cd7f3}. The fields are, in every era that has an
 * update ({@code eras/shelley/impl/src/Cardano/Ledger/Shelley/PParams.hs:103-115}, {@code
 * eras/alonzo/impl/src/Cardano/Ledger/Alonzo/PParams.hs:231-244}, {@code
 * eras/babbage/impl/src/Cardano/Ledger/Babbage/PParams.hs:95-108}):
 *
 * <ul>
 *   <li>2 {@code maxBBSize} and 3 {@code maxTxSize}: {@code Word32};
 *   <li>4 {@code maxBHSize} and 8 {@code nOpt}: {@code Word16};
 *   <li>7 {@code eMax}: {@code EpochInterval}, a newtype of {@code Word32} ({@code
 *       Cardano/Slotting/Slot.hs:128-130} at cardano-base {@code 242f1ebde}) that derives its
 *       decoder ({@code
 *       libs/cardano-ledger-binary/src/Cardano/Ledger/Binary/Decoding/DecCBOR.hs:669}).
 * </ul>
 *
 * Below decoder version 12 the value of a key is decoded by the {@code DecCBOR} of the type of its
 * field ({@code decode From}, {@code
 * libs/cardano-ledger-core/src/Cardano/Ledger/Core/PParams.hs:262-267, :283-297}; none of these
 * five has an era decoder, {@code Shelley/PParams.hs:369-372, :378-381, :387-390, :414-417,
 * :423-426}; the types of the fields at {@code Core/PParams.hs:671-709}). That is {@code
 * decodeWord16} or {@code decodeWord32} ({@code DecCBOR.hs:162-168}, {@code
 * Decoding/Decoder.hs:1664-1666, :1672-1674}), cborg's: an unsigned integer in a head of any width,
 * refused with "expected word16" above {@code 0xffff} or "expected word32" above {@code 0xffffffff}
 * ({@code Codec/CBOR/Read.hs:284-302, :765-783, :1595-1632} at cborg 0.2.10.0). So a larger value
 * fails the decode of the transaction.
 *
 * <p>The same at {@code cardano-ledger-conway-1.22.1.0}: {@code Shelley/PParams.hs:102-114}, {@code
 * Alonzo/PParams.hs:233-246}, {@code Babbage/PParams.hs:94-107}; {@code Core/PParams.hs:245-264}
 * ({@code field (set ppuLens . SJust) From} at every version) and {@code :608-646}; {@code
 * DecCBOR.hs:151-157, :571}, {@code Decoding/Decoder.hs:1469-1471, :1477-1479}.
 *
 * <p>A coin (keys 0, 1, 5, 6, 15, 16 and 17) is a {@code Word64} in both ({@code
 * libs/cardano-ledger-core/src/Cardano/Ledger/Coin.hs:108-113, :193-194, :220-222} at {@code
 * a8202cd7f3}; {@code :106-109, :189-190, :204-206} at {@code cardano-ledger-conway-1.22.1.0}) and
 * keeps its width.
 */
final class Regression_j5_preconway_word16_word32_fields {

  private static final HexFormat HEX = HexFormat.of();

  private static ParamsUpdate decode(String updateHex) {
    return UpdateProposals.decodeParamsUpdate(HEX.parseHex(updateHex));
  }

  /** Refused, and for the width: not for a vector that is malformed in some other way. */
  private static void assertRefused(String updateHex, String domain) {
    CborException refusal = assertThrows(CborException.class, () -> decode(updateHex), updateHex);
    assertTrue(
        refusal.getMessage().contains("is out of the " + domain + " domain"),
        updateHex + ": " + refusal.getMessage());
  }

  private static long uint(ParamsUpdate update, int key) {
    return ((ParamValue.Uint) update.value(key).orElseThrow()).value();
  }

  // ---- fails before the fix ------------------------------------------------------------------

  /** {@code maxBHSize} (4) and {@code nOpt} (8) are a {@code Word16}: 65536 is not one. */
  @Test
  void aWord16FieldAboveItsBoundIsRefused() {
    assertRefused("a1041a00010000", "uint16"); // {4: 65536}
    assertRefused("a1081a00010000", "uint16"); // {8: 65536}
    assertRefused("a1041a0001044c", "uint16"); // {4: 65536 + 1100}: the low 16 bits are 1100
    assertRefused("a1081b00000001000001f4", "uint16"); // {8: 2^32 + 500}
    assertRefused("a1081bffffffffffffffff", "uint16"); // {8: 2^64 - 1}
  }

  /** {@code maxBBSize} (2), {@code maxTxSize} (3) and {@code eMax} (7) are a {@code Word32}. */
  @Test
  void aWord32FieldAboveItsBoundIsRefused() {
    assertRefused("a1021b0000000100000000", "uint32"); // {2: 2^32}
    assertRefused("a1031b0000000100000000", "uint32"); // {3: 2^32}
    assertRefused("a1071b0000000100000000", "uint32"); // {7: 2^32}
    assertRefused("a1031b0000000100004000", "uint32"); // {3: 2^32 + 16384}
    assertRefused("a1071b8000000000000000", "uint32"); // {7: 2^63}
    assertRefused("a1021bffffffffffffffff", "uint32"); // {2: 2^64 - 1}
  }

  /** The update is refused as a whole: the valid key beside the wide one does not carry it. */
  @Test
  void aKeyBesideTheWideFieldDoesNotCarryTheUpdate() {
    assertRefused("a2000a081a00010000", "uint16"); // {0: 10, 8: 65536}
    assertRefused("a2031b0000000100000000050a", "uint32"); // {3: 2^32, 5: 10}
  }

  /** The transaction body carrying such an update does not decode. */
  @Test
  void theBodyCarryingAWideFieldDoesNotDecode() {
    for (String update : new String[] {"a1081a00010000", "a1031b0000000100000000"}) {
      // {6: [{h'aa…' (28 bytes): update}, 5]}
      byte[] body = HEX.parseHex("a10682a1581c" + "aa".repeat(28) + update + "05");
      CborException refusal =
          assertThrows(CborException.class, () -> UpdateProposals.fromTxBody(body), update);
      assertTrue(refusal.getMessage().contains("is out of the uint"), refusal.getMessage());
    }
  }

  // ---- the neighbours ------------------------------------------------------------------------

  /** The highest value of each type decodes as before. */
  @Test
  void theBoundOfEachTypeStillDecodes() {
    assertEquals(0xFFFFL, uint(decode("a10419ffff"), 4)); // {4: 65535}
    assertEquals(0xFFFFL, uint(decode("a10819ffff"), 8)); // {8: 65535}
    assertEquals(0xFFFF_FFFFL, uint(decode("a1021affffffff"), 2)); // {2: 2^32 - 1}
    assertEquals(0xFFFF_FFFFL, uint(decode("a1031affffffff"), 3)); // {3: 2^32 - 1}
    assertEquals(0xFFFF_FFFFL, uint(decode("a1071affffffff"), 7)); // {7: 2^32 - 1}
  }

  /** The values these parameters have had decode as before, and none is dropped. */
  @Test
  void ordinaryValuesStillDecode() {
    // {2: 90112, 3: 16384, 4: 1100, 7: 18, 8: 500}
    ParamsUpdate update = decode("a5021a00016000031940000419044c0712081901f4");
    assertEquals(Set.of(2, 3, 4, 7, 8), update.fields().keySet());
    assertEquals(90112L, uint(update, 2));
    assertEquals(16384L, uint(update, 3));
    assertEquals(1100L, uint(update, 4));
    assertEquals(18L, uint(update, 7));
    assertEquals(500L, uint(update, 8));
    assertArrayEquals(HEX.parseHex("1901f4"), update.value(8).orElseThrow().raw());
  }

  /**
   * A value within the bound in a wider head than it needs decodes as before, and its bytes are
   * kept: the bound is on the value, not on the width of the head.
   */
  @Test
  void anInRangeValueInAWiderHeadStillDecodes() {
    ParamsUpdate nOpt = decode("a1081b00000000000001f4"); // {8: 500} as a 64-bit head
    assertEquals(500L, uint(nOpt, 8));
    assertArrayEquals(HEX.parseHex("1b00000000000001f4"), nOpt.value(8).orElseThrow().raw());
    assertEquals(1100L, uint(decode("a1041a0000044c"), 4)); // {4: 1100} as a 32-bit head
    assertEquals(16384L, uint(decode("a1031b0000000000004000"), 3)); // {3: 16384}, 64-bit head
  }

  /** A coin is a {@code Word64} and keeps its width: {@code keyDeposit} (5) above 2^32. */
  @Test
  void aCoinAboveWord32StillDecodes() {
    assertEquals(1L << 32, uint(decode("a1051b0000000100000000"), 5)); // {5: 2^32}
    assertEquals(1L << 32, uint(decode("a1001b0000000100000000"), 0)); // {0: 2^32}
  }

  /** The body carrying an update within the bounds decodes as before. */
  @Test
  void theBodyCarryingFieldsWithinTheirBoundsStillDecodes() {
    // {6: [{h'aa…' (28 bytes): {3: 16384, 8: 500}}, 5]}
    byte[] body = HEX.parseHex("a10682a1581c" + "aa".repeat(28) + "a203194000081901f4" + "05");
    ParamsUpdate update =
        UpdateProposals.fromTxBody(body).orElseThrow().byGenesisKey().get("aa".repeat(28));
    assertEquals(16384L, uint(update, 3));
    assertEquals(500L, uint(update, 8));
  }
}
