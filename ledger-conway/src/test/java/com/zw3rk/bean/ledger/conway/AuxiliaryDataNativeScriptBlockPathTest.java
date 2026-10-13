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
import static com.zw3rk.bean.ledger.conway.TailFieldFixtures.h;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborException;
import com.zw3rk.bean.cbor.CborWriter;
import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * N3 on the block path: a block whose auxiliary data holds a native script the ledger decoder fails
 * is refused as a block, by both block-body decoders.
 *
 * <p>The rule, cardano-ledger {@code a8202cd7f3}: the body decoder decodes every auxiliary-data
 * item ({@code auxDataMap <- decCBOR}, {@code
 * eras/alonzo/impl/src/Cardano/Ledger/Alonzo/BlockBody/Internal.hs:226-228}; a Dijkstra block
 * transaction's {@code decodeNullStrictMaybe decCBOR}, {@code
 * eras/dijkstra/impl/src/Cardano/Ledger/Dijkstra/Tx.hs:167-173}), each native script in it as
 * {@code Summands "TimelockRaw"} ({@code Alonzo/TxAuxData.hs:245-252, :292-295}, {@code
 * eras/allegra/impl/src/Cardano/Ledger/Allegra/Scripts.hs:235-245}), whose tag 0 holds a 28-byte
 * {@code KeyHash} ({@code
 * libs/cardano-ledger-binary/src/Cardano/Ledger/Binary/Decoding/DecCBOR.hs:547-553}). The tag the
 * relays run, {@code cardano-ledger-conway-1.22.1.0}, has the same rule ({@code
 * Alonzo/BlockBody/Internal.hs:223-225}, {@code Alonzo/TxAuxData.hs:212-219, :227-230}, {@code
 * Allegra/Scripts.hs:211-221}).
 *
 * <p>The grammar itself is pinned in {@code cbor} ({@code TxPartGrammarAuxNativeScriptTest}); this
 * pins that the block decoders reach it. Before the fix both adopted the block. Hand-built inputs.
 */
final class AuxiliaryDataNativeScriptBlockPathTest {

  /** {@code [0, keyhash]} with a key hash of {@code n} bytes. */
  private static byte[] pubkey(int n) {
    return cat(hex("8200"), h(n));
  }

  /** The list form {@code [{}, [script]]}. */
  private static byte[] listForm(byte[] script) {
    return cat(hex("82a081"), script);
  }

  /** The tag-259 form {@code #6.259({1: [script]})}. */
  private static byte[] tagForm(byte[] script) {
    return cat(hex("d90103a10181"), script);
  }

  /** A one-transaction Conway block body whose transaction carries {@code aux}. */
  private static List<byte[]> segments(byte[] aux) {
    return List.of(cat(hex("81"), MIN_BODY), hex("81a0"), cat(hex("a100"), aux), hex("80"));
  }

  /** A one-transaction prototype-2026w35 non-segregated Dijkstra body. */
  private static byte[] nonSegregated(byte[] aux) {
    return new CborWriter()
        .writeArrayHeader(4)
        .writeNull()
        .writeArrayHeader(1)
        .writeArrayHeader(3)
        .writeEncoded(MIN_BODY)
        .writeEncoded(hex("a0"))
        .writeEncoded(aux)
        .writeNull()
        .writeNull()
        .toByteArray();
  }

  @Test
  void aShortKeyHashInAuxiliaryDataRefusesTheConwayBlock() {
    for (byte[] aux : new byte[][] {listForm(pubkey(27)), tagForm(pubkey(27))}) {
      assertThrows(CborException.class, () -> ConwayBlockBody.decode(segments(aux)));
      assertThrows(
          CborException.class,
          () -> ConwayBlockBody.decode(segments(aux), true),
          "the pre-Conway eras read the same native script");
    }
  }

  @Test
  void aShortKeyHashInAuxiliaryDataRefusesTheDijkstraBlock() {
    for (byte[] aux : new byte[][] {listForm(pubkey(27)), tagForm(pubkey(27))}) {
      assertThrows(
          CborException.class, () -> ConwayBlockBody.decodeNonSegregated(nonSegregated(aux), 12));
      assertThrows(
          CborException.class,
          () -> ConwayBlockBody.decode(segments(aux), false, 12),
          "the legacy segregated Dijkstra ranking block");
    }
  }

  @Test
  void aWrongCountNativeScriptInAuxiliaryDataRefusesTheBlock() {
    byte[] wrongCount = cat(hex("8300"), h(28), hex("00")); // [0, keyhash, extra]
    for (byte[] aux : new byte[][] {listForm(wrongCount), tagForm(wrongCount)}) {
      assertThrows(CborException.class, () -> ConwayBlockBody.decode(segments(aux)));
      assertThrows(
          CborException.class, () -> ConwayBlockBody.decodeNonSegregated(nonSegregated(aux), 12));
    }
  }

  @Test
  void a28ByteKeyHashKeepsTheTransactionDecodedWithItsAuxiliaryData() {
    for (byte[] aux : new byte[][] {listForm(pubkey(28)), tagForm(pubkey(28))}) {
      var conway = ConwayBlockBody.decode(segments(aux)).transactions().get(0);
      assertTrue(conway.decoded());
      assertArrayEquals(aux, conway.auxBytes());
      var dijkstra =
          ConwayBlockBody.decodeNonSegregated(nonSegregated(aux), 12).transactions().get(0);
      assertTrue(dijkstra.decoded());
      assertArrayEquals(aux, dijkstra.auxBytes());
    }
  }
}
