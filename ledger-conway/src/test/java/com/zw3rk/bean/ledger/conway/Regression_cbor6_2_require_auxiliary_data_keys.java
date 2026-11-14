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

import static com.zw3rk.bean.ledger.conway.ConwayCborDatasetWrappers.bodyWith;
import static com.zw3rk.bean.ledger.conway.ConwayCborDatasetWrappers.bstr;
import static com.zw3rk.bean.ledger.conway.ConwayCborDatasetWrappers.hex;
import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.crypto.Blake2b;
import org.junit.jupiter.api.Test;

/**
 * CBOR6-2 (batch-2 half): {@link LedgerValidator#requireAuxiliaryData(byte[], byte[], int)} judges
 * the {@code #6.259} auxiliary-data map keys — only keys {@code 0} to {@code 5}, key {@code 5}
 * (Plutus V4 scripts) only from protocol major 12, and no repeated key at any version (HC7).
 *
 * <p>Before, any key passed and any key repeated at any version, so the validator applied auxiliary
 * data the network drops at decode. (Batch 1 owns the {@link ConwayTx#requireValidMetadata} wire
 * checks this builds on.)
 */
final class Regression_cbor6_2_require_auxiliary_data_keys {

  /**
   * (+) the known keys pass at major 12; (-) HC7: a repeat is refused below 12 as well (it was
   * tolerated there, but both upstream engines refuse it: {@code Coders.hs:565-571} below 12).
   */
  @Test
  void knownKeysPassAndRepeatsAreRefusedBelowTwelve() {
    byte[] aux = tag259(new long[] {0, 1, 2, 3, 4, 5});
    assertDoesNotThrow(
        () -> LedgerValidator.requireAuxiliaryData(body(aux), aux, 12), "keys 0..5 at major 12");

    byte[] repeated = tag259(new long[] {0, 0});
    ValidationException refused =
        assertThrows(
            ValidationException.class,
            () -> LedgerValidator.requireAuxiliaryData(body(repeated), repeated, 11),
            "a repeat below 12 is refused");
    assertTrue(refused.getMessage().contains("duplicate auxiliary_data"), refused.getMessage());
  }

  /**
   * (+) the Shelley form (a bare metadata map, no tag) is untouched by the key rule. Passes before
   * and after the fix.
   */
  @Test
  void shelleyFormIgnoresTheKeyRule() {
    byte[] aux = hex("a10000");
    assertDoesNotThrow(() -> LedgerValidator.requireAuxiliaryData(body(aux), aux, 12));
  }

  /**
   * (-) an unknown key is refused. Before the fix any key passed, so this fails there and passes
   * here.
   */
  @Test
  void unknownKeyIsRefused() {
    byte[] aux = tag259(new long[] {0, 6});
    ValidationException refused =
        assertThrows(
            ValidationException.class,
            () -> LedgerValidator.requireAuxiliaryData(body(aux), aux, 12));
    assertTrue(
        refused.getMessage().contains("unknown auxiliary_data map key 6"), refused.getMessage());
  }

  /**
   * (-) key 5 (Plutus V4 scripts) is refused before protocol major 12. Before the fix it passed
   * everywhere, so this fails there and passes here.
   */
  @Test
  void keyFiveIsRefusedBeforeTwelve() {
    byte[] aux = tag259(new long[] {0, 5});
    ValidationException refused =
        assertThrows(
            ValidationException.class,
            () -> LedgerValidator.requireAuxiliaryData(body(aux), aux, 11));
    assertTrue(refused.getMessage().contains("key 5"), refused.getMessage());
  }

  /**
   * (-) a repeated key is refused from protocol major 12. Before the fix repeats passed, so this
   * fails there and passes here.
   */
  @Test
  void repeatedKeyIsRefusedFromTwelve() {
    byte[] aux = tag259(new long[] {2, 2});
    ValidationException refused =
        assertThrows(
            ValidationException.class,
            () -> LedgerValidator.requireAuxiliaryData(body(aux), aux, 12));
    assertTrue(
        refused.getMessage().contains("duplicate auxiliary_data map key 2"), refused.getMessage());
  }

  // ---- fixtures --------------------------------------------------------------------------------

  /**
   * {@code #6.259({key: ...})} with key 0 holding the empty metadata map (which {@link
   * ConwayTx#requireValidMetadata} accepts) and every other key an empty array (skipped, not
   * size-bounded).
   */
  private static byte[] tag259(long[] keys) {
    CborWriter w = new CborWriter().writeTag(259).writeMapHeader(keys.length);
    for (long key : keys) {
      w.writeUInt(key);
      if (key == 0) {
        w.writeMapHeader(0);
      } else {
        w.writeArrayHeader(0);
      }
    }
    return w.toByteArray();
  }

  private static byte[] body(byte[] aux) {
    return bodyWith(7, bstr(Blake2b.hash256(aux)));
  }
}
