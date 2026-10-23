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

import static com.zw3rk.bean.ledger.conway.ConwayCborDatasetWrappers.MIN_BODY;
import static com.zw3rk.bean.ledger.conway.ConwayCborDatasetWrappers.cat;
import static com.zw3rk.bean.ledger.conway.ConwayCborDatasetWrappers.hex;
import static com.zw3rk.bean.ledger.conway.ConwayCborDatasetWrappers.tx;
import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborException;
import org.junit.jupiter.api.Test;

/**
 * CBOR6-2: in {@code #6.259} map-form auxiliary data, upstream {@code auxDataMapDecoder} ({@code
 * Alonzo/TxAuxData.hs:226,258-301}) is {@code decodeSparseKeyed "AuxiliaryData"}: any key outside
 * {@code 0..5} is refused, key {@code 5} ({@code plutus_v4_scripts}) needs PlutusV4 (PV {@code >=
 * 12}), and from PV {@code 12} no key repeats (below it the last value is kept).
 *
 * <p>(-) cases fail before the fix (silently skipped/kept) and pass after; (+) cases hold on both.
 */
final class Regression_cbor6_2_aux_data_259_keys {

  /** {@code #6.259(map)}. */
  private static byte[] aux(byte[] map) {
    return cat(hex("d90103"), map);
  }

  /** {@code {0: {1: 42}}}: metadata only. */
  private static final byte[] METADATA_ONLY = aux(hex("a100a101182a"));

  /** {@code {0: {}, 7: []}}: unknown key. */
  private static final byte[] UNKNOWN_KEY = aux(cat(hex("a2"), hex("00a0"), hex("0780")));

  /** {@code {-1: []}}: negative key. */
  private static final byte[] NEGATIVE_KEY = aux(cat(hex("a1"), hex("2080")));

  /** {@code {0: {}, 5: []}}: plutus_v4_scripts. */
  private static final byte[] KEY_FIVE = aux(cat(hex("a2"), hex("00a0"), hex("0580")));

  /** {@code {0: {}, 0: {}}}: repeated key. */
  private static final byte[] DUPLICATE_KEY = aux(cat(hex("a2"), hex("00a0"), hex("00a0")));

  /** (-) An unknown map key is refused. */
  @Test
  void unknownKeyRefused() {
    for (int major : new int[] {0, 9, 11, 12, 13}) {
      CborException refused =
          assertThrows(
              CborException.class,
              () -> ConwayTx.requireValidMetadata(UNKNOWN_KEY, major),
              "PV " + major);
      assertTrue(
          refused.getMessage().contains("unknown auxiliary_data map key 7"), refused.getMessage());
    }
    CborException refused =
        assertThrows(CborException.class, () -> ConwayTx.requireValidMetadata(NEGATIVE_KEY, 12));
    assertTrue(
        refused.getMessage().contains("unknown auxiliary_data map key -1"), refused.getMessage());
  }

  /** (-) Key 5 needs protocol major 12. */
  @Test
  void keyFiveNeedsPv12() {
    for (int major : new int[] {1, 9, 11}) {
      CborException refused =
          assertThrows(CborException.class, () -> ConwayTx.requireValidMetadata(KEY_FIVE, major));
      assertTrue(
          refused.getMessage().contains("not supported before protocol major 12"),
          refused.getMessage());
    }
    for (int major : new int[] {0, 12, 13}) {
      assertDoesNotThrow(() -> ConwayTx.requireValidMetadata(KEY_FIVE, major), "PV " + major);
    }
  }

  /** (-) A repeated key is refused from PV 12 and kept (last wins) below it. */
  @Test
  void duplicateKeyRefusedAtPv12() {
    for (int major : new int[] {12, 13}) {
      CborException refused =
          assertThrows(
              CborException.class, () -> ConwayTx.requireValidMetadata(DUPLICATE_KEY, major));
      assertTrue(
          refused.getMessage().contains("duplicate auxiliary_data map key 0"),
          refused.getMessage());
    }
    for (int major : new int[] {0, 9, 11}) {
      assertDoesNotThrow(() -> ConwayTx.requireValidMetadata(DUPLICATE_KEY, major), "PV " + major);
    }
  }

  /** (+) Metadata-only aux data stays valid at every version. */
  @Test
  void metadataOnlyValidAtEveryVersion() {
    for (int major : new int[] {0, 9, 11, 12, 13}) {
      assertDoesNotThrow(() -> ConwayTx.requireValidMetadata(METADATA_ONLY, major), "PV " + major);
    }
    assertDoesNotThrow(() -> ConwayTx.requireValidMetadata(null, 12));
    assertDoesNotThrow(() -> ConwayTx.requireValidMetadata(METADATA_ONLY));
  }

  /**
   * (+) Standalone decode keeps rejecting bad aux slots end to end (the envelope grammar judges
   * first) and admits key 5 at PV 12.
   */
  @Test
  void standaloneDecodeJudgesAuxAtMajor() {
    byte[] withKeyFive = tx(MIN_BODY, hex("a0"), KEY_FIVE);
    assertDoesNotThrow(() -> ConwayTx.decodeTransaction(withKeyFive, 12));
    // At PV 11 the envelope's PlutusV4 guard fires before the metadata walk.
    assertThrows(CborException.class, () -> ConwayTx.decodeTransaction(withKeyFive, 11));
    byte[] withUnknown = tx(MIN_BODY, hex("a0"), UNKNOWN_KEY);
    assertThrows(CborException.class, () -> ConwayTx.decodeTransaction(withUnknown, 12));
    byte[] withDup = tx(MIN_BODY, hex("a0"), DUPLICATE_KEY);
    assertThrows(CborException.class, () -> ConwayTx.decodeTransaction(withDup, 12));
  }
}
