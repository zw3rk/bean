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
package com.zw3rk.bean.ledger.conway.regression;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import com.zw3rk.bean.cbor.CborException;
import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.ledger.conway.ConwayBlockBody;
import com.zw3rk.bean.ledger.conway.ConwayTx;
import java.util.HexFormat;
import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * Regression (C8): a segregated block body whose {@code auxiliary_data_set} names a transaction
 * index twice decoded, the later payload replacing the earlier one, so a block the Haskell node
 * fails to deserialize was read as a block.
 *
 * <p>The rule, cardano-ledger {@code a8202cd7f3}. The body decoder reads the segment as an {@code
 * IntMap} first ({@code auxDataMap <- decCBOR}, {@code
 * eras/alonzo/impl/src/Cardano/Ledger/Alonzo/BlockBody/Internal.hs:226-228}; Conway's body is that
 * decoder, {@code eras/conway/impl/src/Cardano/Ledger/Conway/BlockBody.hs:34}, at decoder version
 * 9, {@code libs/cardano-ledger-core/internal/Cardano/Ledger/Internal/Definition/Era.hs:132}).
 * {@code decodeIntMap} from decoder version 9 fails when the map it built is smaller than the
 * number of pairs it read ({@code libs/cardano-ledger-binary/src/Cardano/Ledger/Binary/Decoding/
 * Decoder.hs:848-868}, the failure at {@code :1046-1051}). The tag the relays run, {@code
 * cardano-ledger-conway-1.22.1.0}, has the same rule ({@code Alonzo/BlockBody/Internal.hs:223-225},
 * {@code Decoding/Decoder.hs:823-843, :1021-1026}).
 *
 * <p>The refusal is a refusal of the block, like the three vector rules of {@code
 * Regression_d_bvec_segregated_body_vectors}: it is raised before any transaction is paired, so it
 * is not contained to one transaction.
 */
final class Regression_c8_auxiliary_data_set_repeated_index {

  /** Shelley metadata {@code {1: 2}}. */
  private static final byte[] AUX_A = HexFormat.of().parseHex("a10102");

  /** Shelley metadata {@code {1: 3}}. */
  private static final byte[] AUX_B = HexFormat.of().parseHex("a10103");

  // ────────────────────────────── (−) a repeated index ──────────────────────────────

  /** One transaction, {@code auxiliary_data_set = {0: A, 0: B}}: the block is refused. */
  @Test
  void aBodyWhoseAuxiliaryDataSetRepeatsAnIndexIsRefused() {
    List<byte[]> segments =
        List.of(bodies(1), witnesses(1), auxSet(0, AUX_A, 0, AUX_B), invalidSet());
    assertThrows(CborException.class, () -> ConwayBlockBody.decode(segments));
  }

  /** The same body read at decoder version 12 (a segregated ranking block) is refused too. */
  @Test
  void theSameBodyIsRefusedAtDecoderVersion12() {
    List<byte[]> segments =
        List.of(bodies(1), witnesses(1), auxSet(0, AUX_A, 0, AUX_B), invalidSet());
    assertThrows(CborException.class, () -> ConwayBlockBody.decode(segments, false, 12));
  }

  /** The segment reader the strict wire checks use refuses it as well (one reader, one rule). */
  @Test
  void theAuxiliaryDataSetReaderRefusesARepeatedIndex() {
    assertThrows(
        CborException.class, () -> ConwayTx.decodeAuxiliaryDataSet(auxSet(1, AUX_A, 1, AUX_B)));
  }

  // ────────────────────────────── (+) the valid neighbours ──────────────────────────────

  /** Two transactions, one payload each: every payload comes back verbatim at its index. */
  @Test
  void distinctIndicesStillDecodeVerbatim() {
    List<byte[]> segments =
        List.of(bodies(2), witnesses(2), auxSet(0, AUX_A, 1, AUX_B), invalidSet());
    ConwayBlockBody decoded = ConwayBlockBody.decode(segments);
    assertEquals(2, decoded.transactions().size());
    assertArrayEquals(AUX_A, decoded.transactions().get(0).auxBytes());
    assertArrayEquals(AUX_B, decoded.transactions().get(1).auxBytes());
  }

  /** The decoder does not ask for sorted keys: {@code {1: B, 0: A}} is the same set. */
  @Test
  void distinctIndicesOutOfOrderStillDecode() {
    List<byte[]> segments =
        List.of(bodies(2), witnesses(2), auxSet(1, AUX_B, 0, AUX_A), invalidSet());
    ConwayBlockBody decoded = ConwayBlockBody.decode(segments);
    assertArrayEquals(AUX_A, decoded.transactions().get(0).auxBytes());
    assertArrayEquals(AUX_B, decoded.transactions().get(1).auxBytes());
  }

  // ────────────────────────────── fixtures ──────────────────────────────

  /** A minimal real-shape Conway {@code transaction_body} the strict body decoder accepts. */
  private static byte[] validBody() {
    return HexFormat.of()
        .parseHex(
            ("a4"
                    + "00 81 82 5820"
                    + " 0000000000000000000000000000000000000000000000000000000000000000 00"
                    + "01 81 82 581d60" + "00".repeat(28) + " 1a000dbba0"
                    + "02 1a000186a0"
                    + "09 a1 581c 11111111111111111111111111111111111111111111111111111111"
                    + "      a1 4141 1a000f4240")
                .replace(" ", ""));
  }

  private static byte[] emptyMap() {
    return new CborWriter().writeMapHeader(0).toByteArray();
  }

  private static byte[] bodies(int count) {
    CborWriter w = new CborWriter().writeArrayHeader(count);
    for (int i = 0; i < count; i++) {
      w.writeEncoded(validBody());
    }
    return w.toByteArray();
  }

  private static byte[] witnesses(int count) {
    CborWriter w = new CborWriter().writeArrayHeader(count);
    for (int i = 0; i < count; i++) {
      w.writeEncoded(emptyMap());
    }
    return w.toByteArray();
  }

  /** {@code {index => auxiliary_data}} from {@code index, payload} pairs, in the order given. */
  private static byte[] auxSet(Object... indexThenPayload) {
    CborWriter w = new CborWriter().writeMapHeader(indexThenPayload.length / 2);
    for (int i = 0; i < indexThenPayload.length; i += 2) {
      w.writeUInt((Integer) indexThenPayload[i]).writeEncoded((byte[]) indexThenPayload[i + 1]);
    }
    return w.toByteArray();
  }

  private static byte[] invalidSet() {
    return new CborWriter().writeArrayHeader(0).toByteArray();
  }
}
