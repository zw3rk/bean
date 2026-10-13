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
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import org.junit.jupiter.api.Test;

/**
 * Regression (defect <b>A17</b>): a pre-Conway {@code protocol_param_update} that named a key no
 * era gives a parameter was decoded, its unknown key kept as an opaque value, and its known keys
 * tallied and enacted without it.
 *
 * <p>The Haskell rule, cardano-ledger {@code a8202cd7f3}: below decoder version 12 a {@code
 * PParamsUpdate} is {@code decode $ SparseKeyed name emptyPParamsUpdate updateField []} ({@code
 * libs/cardano-ledger-core/src/Cardano/Ledger/Core/PParams.hs:262-267}), and {@code updateField} is
 * the field of the key in the era's parameters, or {@code invalidField k} for any other key ({@code
 * :278-288}). {@code invalidField} decodes with {@code Invalid k} ({@code
 * libs/cardano-ledger-binary/src/Cardano/Ledger/Binary/Decoding/Coders.hs:158-160}), which is
 * {@code invalidKey k}, a decoder error ({@code :524}; {@code
 * libs/cardano-ledger-binary/src/Cardano/Ledger/Binary/Plain.hs:95-98}), run by {@code applyField}
 * as the value of that key ({@code Coders.hs:565-572}). So a key that is no parameter of the era
 * fails the decode of the transaction, whatever its value and whatever the other keys are.
 *
 * <p>The keys of an era are those of its {@code eraPParams} that carry a {@code PParamUpdate}: 0 to
 * 16 in Shelley, Allegra and Mary ({@code
 * eras/shelley/impl/src/Cardano/Ledger/Shelley/PParams.hs:346-498}), 0 to 14 and 16 to 24 in Alonzo
 * ({@code eras/alonzo/impl/src/Cardano/Ledger/Alonzo/PParams.hs:653-716}), 0 to 11, 14 and 16 to 24
 * in Babbage. Their union is 0 to 24, and that is what is tested here: a key above 24 is a
 * parameter of no era. A key of the union that the era of the body does not have (15 in Babbage) is
 * another defect (L1) and is not decided here.
 *
 * <p>The same at {@code cardano-ledger-conway-1.22.1.0}: {@code Core/PParams.hs:245-264} ({@code
 * SparseKeyed} at every version, {@code invalidField} at {@code :254-258}) over the same {@code
 * Coders.hs:158-160, :524, :565-572} and {@code Plain.hs:95-98}; keys at {@code
 * Shelley/PParams.hs:342-478}, {@code Alonzo/PParams.hs:663-719}.
 */
final class Regression_a17_preconway_update_unknown_key {

  private static final HexFormat HEX = HexFormat.of();

  private static ParamsUpdate decode(String updateHex) {
    return UpdateProposals.decodeParamsUpdate(HEX.parseHex(updateHex));
  }

  /** Refused, and for the key: not for a vector that is malformed in some other way. */
  private static void assertUnknownKeyRefused(String updateHex) {
    CborException refusal = assertThrows(CborException.class, () -> decode(updateHex), updateHex);
    assertTrue(
        refusal.getMessage().contains("is not a parameter"),
        updateHex + ": " + refusal.getMessage());
  }

  // ---- fails before the fix ------------------------------------------------------------------

  /** {@code {0: 5, 99: 1}}: the known key does not carry the update. */
  @Test
  void anUnknownKeyBesideAKnownOneIsRefused() {
    assertUnknownKeyRefused("a20005186301");
    assertUnknownKeyRefused("a21863010005"); // {99: 1, 0: 5}: in either order
    assertUnknownKeyRefused("bf0005186301ff"); // {_ 0: 5, 99: 1}
  }

  /** {@code {25: 1}}: the first key above those of every era, and any key above it. */
  @Test
  void everyKeyAboveTheKeysOfEveryEraIsRefused() {
    assertUnknownKeyRefused("a1181901"); // {25: 1}
    assertUnknownKeyRefused("a1186301"); // {99: 1}
    assertUnknownKeyRefused("a119010001"); // {256: 1}
    assertUnknownKeyRefused("a11a7fffffff01"); // {2^31 - 1: 1}
  }

  /** The value of the unknown key does not matter: it is not read as a parameter of any type. */
  @Test
  void anUnknownKeyIsRefusedWhateverItsValue() {
    assertUnknownKeyRefused("a11863820102"); // {99: [1, 2]}
    assertUnknownKeyRefused("a11863d81e820102"); // {99: 30([1, 2])}
    assertUnknownKeyRefused("a11863a0"); // {99: {}}
    assertUnknownKeyRefused("a11863f6"); // {99: null}
  }

  /** The update is refused as a whole: the transaction body carrying it does not decode. */
  @Test
  void theBodyCarryingAnUnknownKeyDoesNotDecode() {
    // {6: [{h'aa…' (28 bytes): {0: 5, 99: 1}}, 5]}
    byte[] body = HEX.parseHex("a10682a1581c" + "aa".repeat(28) + "a20005186301" + "05");
    CborException refusal =
        assertThrows(CborException.class, () -> UpdateProposals.fromTxBody(body));
    assertTrue(refusal.getMessage().contains("is not a parameter"), refusal.getMessage());
  }

  // ---- the neighbours ------------------------------------------------------------------------

  /** {@code {0: 5}} decodes as before, and so does the highest key of any era beside it. */
  @Test
  void theKnownKeysStillDecode() {
    ParamsUpdate one = decode("a10005");
    assertEquals(Set.of(0), one.fields().keySet());
    assertEquals(5L, ((ParamValue.Uint) one.value(0).orElseThrow()).value());

    ParamsUpdate edges = decode("a20005181803"); // {0: 5, 24: 3}
    assertEquals(Set.of(0, 24), edges.fields().keySet());
    assertEquals(3L, ((ParamValue.Uint) edges.value(24).orElseThrow()).value());
    assertArrayEquals(HEX.parseHex("a20005181803"), edges.rawBytes());
  }

  /** A value of each key of the union of the eras, by the type of the key. */
  private static final Map<Integer, String> A_VALUE_OF_EVERY_KEY = aValueOfEveryKey();

  private static Map<Integer, String> aValueOfEveryKey() {
    Map<Integer, String> values = new TreeMap<>();
    for (int key : new int[] {0, 1, 2, 3, 4, 5, 6, 7, 8, 15, 16, 17, 22, 23, 24}) {
      values.put(key, "01"); // an unsigned integer
    }
    for (int key : new int[] {9, 10, 11, 12}) {
      values.put(key, "d81e820102"); // 30([1, 2])
    }
    values.put(13, "8100"); // the neutral nonce
    values.put(14, "820700"); // [7, 0]
    values.put(18, "a0"); // no cost model
    values.put(19, "82d81e820102d81e820102"); // [30([1, 2]), 30([1, 2])]
    values.put(20, "820101"); // [1, 1]
    values.put(21, "820101");
    return values;
  }

  private static String keyHex(int key) {
    return key < 24 ? String.format("%02x", key) : "18" + String.format("%02x", key);
  }

  /** Every key from 0 to 24 is the parameter of some era and decodes alone, as before. */
  @Test
  void everyKeyOfSomeEraStillDecodesAlone() {
    assertEquals(25, A_VALUE_OF_EVERY_KEY.size());
    A_VALUE_OF_EVERY_KEY.forEach(
        (key, valueHex) -> {
          ParamsUpdate update = decode("a1" + keyHex(key) + valueHex);
          assertEquals(Set.of(key), update.fields().keySet(), "key " + key);
          assertArrayEquals(
              HEX.parseHex(valueHex), update.value(key).orElseThrow().raw(), "key " + key);
        });
  }

  /** All 25 keys in one update decode, and none is dropped. */
  @Test
  void allKeysOfTheUnionStillDecodeTogether() {
    StringBuilder update = new StringBuilder("b819"); // a map of 25 pairs
    A_VALUE_OF_EVERY_KEY.forEach((key, valueHex) -> update.append(keyHex(key)).append(valueHex));
    assertEquals(A_VALUE_OF_EVERY_KEY.keySet(), decode(update.toString()).fields().keySet());
  }
}
