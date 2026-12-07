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
package com.zw3rk.bean.cbor;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import com.zw3rk.bean.cbor.TxPartGrammar.Part;
import com.zw3rk.bean.cbor.TxPartGrammar.StrictKeys;
import java.util.HexFormat;
import java.util.concurrent.atomic.LongAdder;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

/**
 * AD169 (duplicate witness-set key), AD170 (foreign auxiliary_data tag), AD171 (unknown tag-259
 * auxiliary_data key), AD172 (duplicate body key): the walk counts these disagreements and admits
 * by default, and refuses them only under {@code cardano.bean.txpart.strictkeys.enforce}.
 */
final class TxPartGrammarStrictKeysTest {

  private static final String PROP = "cardano.bean.txpart.strictkeys.enforce";
  private static final int V = 9;

  @AfterEach
  void clearGate() {
    System.clearProperty(PROP);
  }

  private static void check(String hex, Part part) {
    TxPartGrammar.check(HexFormat.of().parseHex(hex), part, V);
  }

  /** Default-off: admitted and counted (+1); enforced: refused with the reference error. */
  private static void gated(String hex, Part part, LongAdder counter) {
    System.clearProperty(PROP);
    long before = counter.sum();
    assertDoesNotThrow(() -> check(hex, part), "default-off admits " + hex);
    assertEquals(before + 1, counter.sum(), "default-off counts the disagreement");
    System.setProperty(PROP, "true");
    assertThrows(TxPartGrammar.Refused.class, () -> check(hex, part), "enforced refuses " + hex);
  }

  /** (+) well-formed parts are admitted in both modes and never counted. */
  @Test
  void wellFormedPartsAreAdmittedAndUncounted() {
    long before =
        StrictKeys.DUPLICATE_BODY_KEY.sum()
            + StrictKeys.DUPLICATE_WITNESS_KEY.sum()
            + StrictKeys.FOREIGN_AUX_TAG.sum()
            + StrictKeys.UNKNOWN_AUX_KEY.sum();
    for (String mode : new String[] {"false", "true"}) {
      System.setProperty(PROP, mode);
      check("a2" + "0201" + "0302", Part.BODY);
      check("a2" + "0580" + "0780", Part.WITNESS_SET);
      check("d90103" + "a1" + "0080", Part.AUXILIARY_DATA); // tag 259, key 0 only
    }
    assertEquals(
        before,
        StrictKeys.DUPLICATE_BODY_KEY.sum()
            + StrictKeys.DUPLICATE_WITNESS_KEY.sum()
            + StrictKeys.FOREIGN_AUX_TAG.sum()
            + StrictKeys.UNKNOWN_AUX_KEY.sum());
  }

  /** AD172 (-): a repeated transaction_body key. */
  @Test
  void ad172_duplicateBodyKey() {
    gated("a2" + "0201" + "0202", Part.BODY, StrictKeys.DUPLICATE_BODY_KEY);
  }

  /** AD169 (-): a repeated witness_set key (key 5 routes to redeemers each time). */
  @Test
  void ad169_duplicateWitnessKey() {
    gated("a2" + "0580" + "0580", Part.WITNESS_SET, StrictKeys.DUPLICATE_WITNESS_KEY);
  }

  /** AD170 (-): tag 260 where upstream requires 259. */
  @Test
  void ad170_foreignAuxTag() {
    gated("d90104" + "a0", Part.AUXILIARY_DATA, StrictKeys.FOREIGN_AUX_TAG);
  }

  /** AD171 (-): an unknown key (6) in a tag-259 auxiliary_data map. */
  @Test
  void ad171_unknownAuxKey() {
    gated("d90103" + "a1" + "0640", Part.AUXILIARY_DATA, StrictKeys.UNKNOWN_AUX_KEY);
  }

  /** (regression) normalize mode (any version) never refuses, even enforced. */
  @Test
  void normalizeNeverRefuses() {
    System.setProperty(PROP, "true");
    byte[] dup = HexFormat.of().parseHex("a2" + "0201" + "0202");
    assertDoesNotThrow(() -> TxPartGrammar.normalize(dup, Part.BODY));
  }
}
