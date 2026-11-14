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
package com.zw3rk.bean.consensus.leios;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.io.InputStream;
import java.util.Optional;
import org.junit.jupiter.api.Test;

/**
 * Regression (M7): a certificate slot holding the empty array {@code []} ({@code 0x80}) used to
 * read as "no certificate". Upstream reads the slot with {@code decodeNullStrictMaybe decCBOR}
 * (cardano-ledger {@code 9df9f98c} {@code
 * eras/dijkstra/impl/src/Cardano/Ledger/Dijkstra/BlockBody/Internal.hs:202-203}): only {@code nil}
 * is absent, and {@code []} goes to the {@code LeiosCert} decoder, a record of 2 that refuses it.
 * So {@code []} is a present certificate here, for the judging checks to refuse; {@code nil} stays
 * absent.
 */
final class Regression_zd_m7_empty_array_cert_is_not_absent {

  private static final byte[] NIL = {(byte) 0xF6};
  private static final byte[] EMPTY_ARRAY = {(byte) 0x80};

  /** (-) The empty array is a present certificate slot, byte for byte. */
  @Test
  void theEmptyArrayIsAPresentCertificate() {
    Optional<byte[]> slot = DijkstraBlock.strictMaybe(EMPTY_ARRAY);
    assertTrue(slot.isPresent(), "[] is not the nil arm of leios_certificate / nil");
    assertArrayEquals(EMPTY_ARRAY, slot.get());
  }

  /** (+) nil (and no segment at all) is absent; a populated item is present. */
  @Test
  void nilIsAbsentAndAPopulatedItemIsPresent() {
    assertTrue(DijkstraBlock.strictMaybe(NIL).isEmpty());
    assertTrue(DijkstraBlock.strictMaybe(null).isEmpty());
    byte[] populated = {(byte) 0x82, 0x40, 0x40}; // [h'', h'']
    assertArrayEquals(populated, DijkstraBlock.strictMaybe(populated).orElseThrow());
  }

  /**
   * (-) The play.dev golden {@code rb-81117} carries {@code leios_cert = []}: it now reads as
   * carrying a certificate, through both the record decoder and the block-view extractor.
   */
  @Test
  void theLegacyPlayDevGoldenNowCarriesACertificate() throws IOException {
    byte[] raw;
    try (InputStream in =
        Regression_zd_m7_empty_array_cert_is_not_absent.class.getResourceAsStream(
            "/leios/rb-81117-dijkstra.cbor")) {
      raw = in.readAllBytes();
    }
    DijkstraBlock rb = DijkstraBlock.decode(raw);
    assertTrue(rb.carriesLeiosCert());
    assertArrayEquals(EMPTY_ARRAY, rb.leiosCert().orElseThrow());
    assertTrue(rb.perasCert().isEmpty(), "peras_cert is nil");
    assertArrayEquals(EMPTY_ARRAY, DijkstraBlock.extractLeiosCert(raw).orElseThrow());
  }
}
