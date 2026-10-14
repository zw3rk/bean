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
import static com.zw3rk.bean.ledger.conway.ConwayCborDatasetWrappers.cat;
import static com.zw3rk.bean.ledger.conway.ConwayCborDatasetWrappers.hex;
import static com.zw3rk.bean.ledger.conway.ConwayCborDatasetWrappers.txWithBody;
import static com.zw3rk.bean.ledger.conway.TailFieldFixtures.filled;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.util.HexFormat;
import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * Q9: before Dijkstra, a {@code required_signers} element is a key hash, never a credential array.
 *
 * <p><b>The rule</b>, cardano-ledger {@code a8202cd7f3}: Conway's field is {@code
 * ctbrReqSignerHashes :: Set (KeyHash Guard)} ({@code
 * eras/conway/impl/src/Cardano/Ledger/Conway/TxBody.hs:134}, key 14 read at {@code :227}), as are
 * Alonzo's and Babbage's ({@code Alonzo/TxBody.hs:168}, {@code Babbage/TxBody.hs:138}). A {@code
 * Set} is read by {@code decodeSet decCBOR} ({@code
 * libs/cardano-ledger-binary/src/Cardano/Ledger/Binary/Decoding/DecCBOR.hs:469-471}), and a {@code
 * KeyHash} is a hash, a byte string, so an array element fails the decode. Only Dijkstra's {@code
 * decodeGuards} takes a credential ({@code
 * eras/dijkstra/impl/src/Cardano/Ledger/Dijkstra/TxBody.hs: 1418-1438}), at decoder version 12. The
 * tag the relays run, {@code cardano-ledger-conway-1.22.1.0}, has the same rule ({@code
 * Conway/TxBody.hs:134, :227}; {@code DecCBOR.hs:401-403}; {@code Dijkstra/TxBody.hs:1348-1368}).
 *
 * <p>Before the fix the body reader took a credential array at every decoder version: a key
 * credential became a signer, a script credential was dropped. Hand-built inputs.
 */
final class Regression_q9_required_signers_are_key_hashes_before_dijkstra {

  private static final HexFormat HEX = HexFormat.of();

  private static final byte[] SIGNER = filled(28, 0x61);

  private static byte[] body(byte[] requiredSigners) {
    return bodyWith(14, requiredSigners);
  }

  private static List<byte[]> segments(byte[] body) {
    return List.of(cat(hex("81"), body), hex("81a0"), hex("a0"), hex("80"));
  }

  /** {@code required_signers} fields holding a credential array, in each spelling. */
  private static final byte[][] CREDENTIALS = {
    cat(hex("81"), hex("8200"), bstr(SIGNER)),
    cat(hex("d9010281"), hex("8200"), bstr(SIGNER)),
    cat(hex("81"), hex("9f00"), bstr(SIGNER), hex("ff")),
    cat(hex("81"), hex("8201"), bstr(SIGNER)),
    cat(hex("82"), bstr(filled(28, 0x62)), hex("8200"), bstr(SIGNER)),
  };

  @Test
  void aCredentialIsRefusedBeforeDijkstra() {
    for (byte[] signers : CREDENTIALS) {
      byte[] body = body(signers);
      String what = HEX.formatHex(signers, 0, 6);
      assertThrows(
          RuntimeException.class,
          () -> ConwayTx.decodeBody(body, false, ConwayTx.BodyLevel.TOP_LEVEL, 9),
          what);
      assertThrows(
          RuntimeException.class, () -> ConwayBlockBody.decode(segments(body)), what + " (block)");
      assertThrows(
          RuntimeException.class,
          () -> ConwayBlockBody.decode(segments(body), true),
          what + " (pre-Conway block)");
      assertThrows(
          RuntimeException.class,
          () -> ConwayTx.decodeConwayTransaction(txWithBody(body)),
          what + " (Conway transaction)");
      for (int major : new int[] {9, 10, 11}) {
        assertThrows(
            RuntimeException.class,
            () -> ConwayTx.decodeTransaction(txWithBody(body), major),
            what + " @" + major);
      }
    }
  }

  /** At decoder version 12 the element may be a credential: a Dijkstra guard. */
  @Test
  void aCredentialIsADijkstraGuard() {
    byte[] key = body(cat(hex("81"), hex("8200"), bstr(SIGNER)));
    List<byte[]> signers = ConwayTx.decodeTransaction(txWithBody(key), 12).body().requiredSigners();
    assertEquals(1, signers.size());
    assertArrayEquals(SIGNER, signers.get(0));
    assertEquals(
        1,
        ConwayTx.decodeBody(key, false, ConwayTx.BodyLevel.TOP_LEVEL, 12).requiredSigners().size());
    byte[] script = body(cat(hex("81"), hex("8201"), bstr(SIGNER)));
    assertEquals(
        0, ConwayTx.decodeTransaction(txWithBody(script), 12).body().requiredSigners().size());
    // The re-read of an admitted or stored body takes the widest form.
    assertEquals(1, ConwayTx.decodeBody(key).requiredSigners().size());
  }

  /** The valid neighbour: bare 28-byte key hashes, with and without the set tag. */
  @Test
  void keyHashesDecodeAtEveryVersion() {
    for (byte[] signers :
        new byte[][] {
          cat(hex("81"), bstr(SIGNER)),
          cat(hex("d9010282"), bstr(SIGNER), bstr(filled(28, 0x62))),
          cat(hex("9f"), bstr(SIGNER), hex("ff"))
        }) {
      byte[] body = body(signers);
      for (int major : new int[] {9, 10, 11, 12}) {
        List<byte[]> kept =
            ConwayTx.decodeTransaction(txWithBody(body), major).body().requiredSigners();
        assertArrayEquals(SIGNER, kept.get(0), "protocol major " + major);
      }
      assertArrayEquals(
          SIGNER,
          ConwayBlockBody.decode(segments(body))
              .transactions()
              .get(0)
              .tx()
              .requiredSigners()
              .get(0));
    }
  }
}
