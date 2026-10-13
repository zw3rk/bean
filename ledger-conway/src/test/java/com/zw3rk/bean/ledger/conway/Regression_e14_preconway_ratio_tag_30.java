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
 * Regression (defect <b>E14</b>): a ratio of a pre-Conway {@code protocol_param_update} was read
 * with its tag optional and unchecked. A list of two terms under no tag, or under any tag other
 * than 30, was decoded as the ratio, and those bytes were kept as the value to enact.
 *
 * <p>The Haskell rule, cardano-ledger {@code a8202cd7f3}: {@code a0} is a {@code
 * NonNegativeInterval} and {@code rho}, {@code tau} and {@code d} are {@code UnitInterval}s ({@code
 * eras/shelley/impl/src/Cardano/Ledger/Shelley/PParams.hs:117-123}), and the two fields of {@code
 * Prices} are {@code NonNegativeInterval}s ({@code
 * libs/cardano-ledger-core/src/Cardano/Ledger/Plutus/ExUnits.hs:173-174, :235-239}). Each is a
 * newtype of a {@code BoundedRatio} that derives its decoder ({@code
 * libs/cardano-ledger-core/src/Cardano/Ledger/BaseTypes.hs:469-477, :544-552}), and below decoder
 * version 12 that decoder is {@code fromPlainDecoder fromCBOR} ({@code :407-428}), which is {@code
 * Plain.decodeRationalWithTag} ({@code :387-403}). Its first step is {@code assertTag 30} ({@code
 * libs/cardano-ledger-binary/src/Cardano/Ledger/Binary/Plain.hs:159-161}): {@code decodeTagMaybe}
 * gives no tag for an item that is not one, which fails with "Expected tag", and a tag that is not
 * 30 fails too ({@code :180-197}). So the decode of the transaction fails, at every decoder version
 * a body with an update is read at.
 *
 * <p>The tag is compared by its value. cborg reads a tag head of any width ({@code tryConsumeTag},
 * {@code Codec/CBOR/Read.hs:2115-2152} at cborg 0.2.10.0), so tag 30 written as {@code d9 00 1e} is
 * still tag 30.
 *
 * <p>The same at {@code cardano-ledger-conway-1.22.1.0}: {@code BaseTypes.hs:371-387} ({@code
 * FromCBOR}), {@code :391-393} (the decoder of every version is that one, {@code
 * libs/cardano-ledger-binary/src/Cardano/Ledger/Binary/Decoding/DecCBOR.hs:93-97}), {@code
 * Plain.hs:159-161, :180-197}; {@code Shelley/PParams.hs:116-122}, {@code ExUnits.hs:157-158,
 * :213-214}.
 */
final class Regression_e14_preconway_ratio_tag_30 {

  private static final HexFormat HEX = HexFormat.of();

  private static ParamsUpdate decode(String updateHex) {
    return UpdateProposals.decodeParamsUpdate(HEX.parseHex(updateHex));
  }

  /** Refused, and for the tag: not for a vector that is malformed in some other way. */
  private static void assertTagRefused(String updateHex) {
    CborException refusal = assertThrows(CborException.class, () -> decode(updateHex), updateHex);
    assertTrue(
        refusal.getMessage().contains("expected tag 30"), updateHex + ": " + refusal.getMessage());
  }

  // ---- fails before the fix ------------------------------------------------------------------

  /** {@code {10: [1, 2]}}: a list of two terms under no tag is not a ratio. */
  @Test
  void aRatioWithoutATagIsRefused() {
    assertTagRefused("a10a820102"); // {10: [1, 2]}
    assertTagRefused("a10a9f0102ff"); // {10: [_ 1, 2]}
  }

  /** {@code {10: 31([1, 2])}}: a tag other than 30 does not make the list a ratio. */
  @Test
  void aRatioUnderAnotherTagIsRefused() {
    assertTagRefused("a10ad81f820102"); // {10: 31([1, 2])}
    assertTagRefused("a10ad81d820102"); // {10: 29([1, 2])}
    assertTagRefused("a10ac4820102"); // {10: 4([1, 2])}, a decimal fraction
    assertTagRefused("a10ad9011e820102"); // {10: 286([1, 2])}: only the low byte is 30
  }

  /** Every key whose value is a ratio: {@code a0} (9), {@code rho}, {@code tau}, {@code d}. */
  @Test
  void theTagIsRequiredForEveryRatioKey() {
    for (String key : new String[] {"09", "0a", "0b", "0c"}) {
      assertTagRefused("a1" + key + "820102"); // [1, 2]
      assertTagRefused("a1" + key + "d81f820102"); // 31([1, 2])
    }
  }

  /** {@code ex_unit_prices} (key 19): each of its two fields is such a ratio. */
  @Test
  void theTagIsRequiredForEachPrice() {
    assertTagRefused("a11382820102d81e820102"); // {19: [[1, 2], 30([1, 2])]}
    assertTagRefused("a11382d81e820102820102"); // {19: [30([1, 2]), [1, 2]]}
    assertTagRefused("a11382d81e820102d81f820102"); // {19: [30([1, 2]), 31([1, 2])]}
  }

  /** The update is refused as a whole: the known key beside the ratio does not carry it. */
  @Test
  void aKeyBesideTheUntaggedRatioDoesNotCarryTheUpdate() {
    assertTagRefused("a2000a0a820102"); // {0: 10, 10: [1, 2]}
    assertTagRefused("a20a820102000a"); // {10: [1, 2], 0: 10}
  }

  /** The transaction body carrying such an update does not decode. */
  @Test
  void theBodyCarryingAnUntaggedRatioDoesNotDecode() {
    for (String update : new String[] {"a10a820102", "a10ad81f820102"}) {
      // {6: [{h'aa…' (28 bytes): update}, 5]}
      byte[] body = HEX.parseHex("a10682a1581c" + "aa".repeat(28) + update + "05");
      CborException refusal =
          assertThrows(CborException.class, () -> UpdateProposals.fromTxBody(body), update);
      assertTrue(refusal.getMessage().contains("expected tag 30"), refusal.getMessage());
    }
  }

  // ---- the neighbours ------------------------------------------------------------------------

  /** {@code {10: 30([1, 2])}} decodes as before, and the value kept is the tagged item. */
  @Test
  void theRatioUnderTag30StillDecodes() {
    for (int key : new int[] {9, 10, 11, 12}) {
      ParamsUpdate update = decode("a1" + String.format("%02x", key) + "d81e820102");
      assertEquals(Set.of(key), update.fields().keySet());
      ParamValue.Rational ratio = (ParamValue.Rational) update.value(key).orElseThrow();
      assertEquals(Ratio.of(1, 2), ratio.ratio(), "key " + key);
      assertArrayEquals(HEX.parseHex("d81e820102"), ratio.raw(), "key " + key);
    }
  }

  /** The indefinite list under tag 30 and the two prices under tag 30 decode as before. */
  @Test
  void theOtherFormsUnderTag30StillDecode() {
    ParamValue.Rational rho =
        (ParamValue.Rational) decode("a10ad81e9f0102ff").value(10).orElseThrow();
    assertEquals(Ratio.of(1, 2), rho.ratio());
    assertArrayEquals(HEX.parseHex("d81e9f0102ff"), rho.raw());

    ParamsUpdate prices = decode("a11382d81e820102d81e820102"); // {19: [30([1, 2]), 30([1, 2])]}
    assertArrayEquals(HEX.parseHex("82d81e820102d81e820102"), prices.value(19).orElseThrow().raw());
  }

  /** Tag 30 in a wider head is tag 30: the tag is read by its value, and the bytes are kept. */
  @Test
  void tag30InAWiderHeadStillDecodes() {
    for (String tag : new String[] {"d9001e", "da0000001e", "db000000000000001e"}) {
      ParamValue.Rational rho =
          (ParamValue.Rational) decode("a10a" + tag + "820102").value(10).orElseThrow();
      assertEquals(Ratio.of(1, 2), rho.ratio(), tag);
      assertArrayEquals(HEX.parseHex(tag + "820102"), rho.raw(), tag);
    }
  }

  /** The body carrying a tagged ratio decodes as before. */
  @Test
  void theBodyCarryingATaggedRatioStillDecodes() {
    // {6: [{h'aa…' (28 bytes): {10: 30([1, 2])}}, 5]}
    byte[] body = HEX.parseHex("a10682a1581c" + "aa".repeat(28) + "a10ad81e820102" + "05");
    ParamsUpdate update =
        UpdateProposals.fromTxBody(body).orElseThrow().byGenesisKey().get("aa".repeat(28));
    assertEquals(Ratio.of(1, 2), ((ParamValue.Rational) update.value(10).orElseThrow()).ratio());
  }
}
