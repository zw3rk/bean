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

import java.lang.foreign.MemorySegment;
import java.util.HexFormat;
import org.junit.jupiter.api.Test;

/**
 * Tag-3 snapshot outputs store {@code DataHash32} as four host-endian {@code Word64}s
 * (cardano-ledger {@code a8202cd7f3}, {@code Alonzo/TxOut.hs} {@code encodeDataHash32}). The bytes
 * below are the real Preview {@code tables} values for the two UTxOs the WS6 soak reported as
 * {@code MissingRequiredDatums}. The canonical hash is Blake2b-256 of the witness datum in the
 * spending transaction (chunk {@code 28669}), which is also the hash Koios reports.
 */
final class MemPackDataHash32Test {

  private static final HexFormat HEX = HexFormat.of();

  /**
   * {@code af755aa0…#0}, spent by {@code 71e97eb4…}. Witness datum {@code 1a0085b728} (int
   * 8763176). On-disk tail is that hash with each 8-byte group reversed.
   */
  private static final byte[] AF755AA0_IX0 =
      HEX.parseHex(
          "03016295b946e4aa897a705b201fe20f05eea44bc973281e9f57313ae807615e7a614631f367"
              + "cb17213bdb8160938af5483712d29bf500000000568667c900829d86e43ad9a96af32abc831b"
              + "b4117bf5ca12e2c6c1ce9d02675c860f1a577771573510b9");

  private static final byte[] AF755AA0_HASH =
      HEX.parseHex("1b83bc2af36aa9d9c6e212caf57b11b40f865c67029dcec1b91035577177571a");

  /**
   * {@code 016176f5…#0}, spent by {@code dc2ee8ad…}. Witness datum {@code d87980} (constructor 0,
   * no fields). Same 8-byte reversal on disk.
   */
  private static final byte[] TX016176F5_IX0 =
      HEX.parseHex(
          "030165ea220670c3dda9e48770296a33332e322fb3ee54c979769c6f042a615e7a614631f367"
              + "cb17213bdb8160938af5483712d29bf500000000568667c900fa8900c343bf03e418399204ee"
              + "b28eb4f64e4bb9d1d82073d1bebaec446fe886d09aff");

  private static final byte[] TX016176F5_HASH =
      HEX.parseHex("923918e403bf43c34b4ef6b48eb2ee04babed17320d8d1b9ff9ad086e86f44ec");

  @Test
  void tag3DatumHashOfAf755aa0IsCanonical() {
    UtxoEntry entry = MemPackTxOut.toUtxoEntry(MemorySegment.ofArray(AF755AA0_IX0), 0);
    assertEquals(597_799_482L, entry.coin());
    assertArrayEquals(AF755AA0_HASH, entry.datum().hash(), "af755aa0#0 datum hash");
  }

  @Test
  void tag3DatumHashOf016176f5IsCanonical() {
    UtxoEntry entry = MemPackTxOut.toUtxoEntry(MemorySegment.ofArray(TX016176F5_IX0), 0);
    assertEquals(2_000_000L, entry.coin());
    assertArrayEquals(TX016176F5_HASH, entry.datum().hash(), "016176f5#0 datum hash");
  }
}
