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

import com.zw3rk.bean.ledger.conway.UpdateProposals.ParamValue;
import com.zw3rk.bean.ledger.conway.UpdateProposals.ParamsUpdate;
import java.util.HexFormat;
import java.util.Set;
import org.junit.jupiter.api.Test;

/**
 * Regression (defect <b>E12</b>): the {@code extra_entropy} nonce of a pre-Conway update (key 13)
 * was read as an array header and a tag, with a byte string of any length after tag 1 and every
 * other tag taken as the neutral nonce. The length of the array was not compared with the tag and
 * the break of an indefinite array was not read.
 *
 * <p>The Haskell rule, cardano-ledger {@code a8202cd7f3}, {@code
 * libs/cardano-ledger-core/src/Cardano/Ledger/BaseTypes.hs:580-594}: below decoder version 12
 * {@code Summands "Nonce"} with {@code 0 -> SumD NeutralNonce}, {@code 1 -> SumD Nonce <! From},
 * {@code k -> Invalid k}, which is {@code decodeRecordSum} ({@code
 * libs/cardano-ledger-binary/src/Cardano/Ledger/Binary/Decoding/Coders.hs:479}): a list in either
 * length form, a {@code Word} tag, the fields of the tag, then the declared length equal to the
 * fields read ({@code matchSize}) or the break ({@code Decoding/Decoder.hs:660-698}). The field of
 * tag 1 is a {@code Hash Blake2b_256} ({@code BaseTypes.hs:567-568}): a definite byte string of
 * exactly 32 bytes ({@code Decoding/DecCBOR.hs:547-553}, {@code Decoding/Decoder.hs:358-363}). So a
 * nonce is {@code [0]} or {@code [1, hash32]}, or the same inside {@code 9f … ff}. The same at
 * {@code cardano-ledger-conway-1.22.1.0} ({@code BaseTypes.hs:542-555} over {@code
 * Plain.decodeRecordSum}, {@code Plain.hs:116-141}).
 */
final class Regression_e12_preconway_extra_entropy_nonce {

  private static final HexFormat HEX = HexFormat.of();

  /** A 32-byte hash and its definite CBOR item. */
  private static final String HASH = "7e".repeat(32);

  private static final String HASH_ITEM = "5820" + HASH;

  private static ParamsUpdate decode(String updateHex) {
    return UpdateProposals.decodeParamsUpdate(HEX.parseHex(updateHex));
  }

  private static ParamValue.Nonce nonce(String updateHex) {
    return (ParamValue.Nonce) decode(updateHex).value(13).orElseThrow();
  }

  private static void assertRefused(String updateHex) {
    assertThrows(RuntimeException.class, () -> decode(updateHex), updateHex);
  }

  // ---- fails before the fix: accepted what is not a nonce ------------------------------------

  /** {@code [2]} and every other tag is {@code Invalid}, not the neutral nonce. */
  @Test
  void anUnknownTagIsRefused() {
    assertRefused("a10d8102"); // {13: [2]}
    assertRefused("a10d8218ff" + HASH_ITEM); // {13: [255, hash]}
  }

  /** The hash of tag 1 is 32 bytes in one definite string. */
  @Test
  void aHashOfAnotherLengthIsRefused() {
    assertRefused("a10d82014100"); // {13: [1, h'00']}
    assertRefused("a10d8201581f" + "7e".repeat(31));
    assertRefused("a10d82015821" + "7e".repeat(33));
    // 32 bytes in two chunks
    assertRefused("a10d82015f" + "50" + "7e".repeat(16) + "50" + "7e".repeat(16) + "ff");
  }

  /** The declared length is the length of the tag's record: 1 for tag 0, 2 for tag 1. */
  @Test
  void aDefiniteLengthThatIsNotTheTagsIsRefused() {
    assertRefused("a10d820000"); // {13: [0, 0]}
    assertRefused("a10d8301" + HASH_ITEM + "00"); // {13: [1, hash, 0]}
    assertRefused("a10d9f0000ff"); // {13: [_ 0, 0]}: a term before the break
  }

  /** The update is refused as a whole: no sibling field of the map is returned. */
  @Test
  void theBodyCarryingAnInvalidNonceDoesNotDecode() {
    // {6: [{h'aa…' (28 bytes): {0: 44, 13: [2]}}, 5]}
    byte[] body = HEX.parseHex("a10682a1581c" + "aa".repeat(28) + "a200182c0d8102" + "05");
    assertThrows(RuntimeException.class, () -> UpdateProposals.fromTxBody(body));
  }

  // ---- fails before the fix: the indefinite form, which is a nonce ---------------------------

  /** {@code {13: [_ 1, hash], 0: 5}}: the break ends the nonce and the next key is read. */
  @Test
  void theBreakEndsTheNonceAndTheNextKeyIsRead() {
    ParamsUpdate update = decode("a20d9f01" + HASH_ITEM + "ff0005");
    assertEquals(Set.of(0, 13), update.fields().keySet());
    ParamValue.Nonce entropy = (ParamValue.Nonce) update.value(13).orElseThrow();
    assertArrayEquals(HEX.parseHex(HASH), entropy.hash().orElseThrow());
    assertArrayEquals(HEX.parseHex("9f01" + HASH_ITEM + "ff"), entropy.raw());
  }

  /** {@code {13: [_ 0]}}: the neutral nonce, its stored value the whole item. */
  @Test
  void theIndefiniteNeutralNonceHoldsItsBreak() {
    ParamValue.Nonce entropy = nonce("a10d9f00ff");
    assertTrue(entropy.hash().isEmpty());
    assertArrayEquals(HEX.parseHex("9f00ff"), entropy.raw());
  }

  // ---- the neighbours ------------------------------------------------------------------------

  /** {@code [0]} and {@code [1, hash32]} decode as before. */
  @Test
  void theTwoNoncesStillDecode() {
    ParamValue.Nonce neutral = nonce("a10d8100");
    assertTrue(neutral.hash().isEmpty());
    assertArrayEquals(HEX.parseHex("8100"), neutral.raw());

    ParamValue.Nonce hashed = nonce("a10d8201" + HASH_ITEM);
    assertArrayEquals(HEX.parseHex(HASH), hashed.hash().orElseThrow());
    assertArrayEquals(HEX.parseHex("8201" + HASH_ITEM), hashed.raw());
  }

  /** A tag 1 without its hash was refused before and still is. */
  @Test
  void aTagOneWithoutItsHashStaysRefused() {
    assertRefused("a10d8101"); // {13: [1]}
    assertRefused("a10d9f01ff"); // {13: [_ 1]}
  }
}
