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
package com.zw3rk.bean.ledger.dijkstra.regression;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.ledger.conway.ConwayBlockBody;
import com.zw3rk.bean.ledger.conway.TxLevelProjection;
import com.zw3rk.bean.ledger.dijkstra.DijkstraTx;
import com.zw3rk.bean.ledger.dijkstra.DijkstraTxLevels;
import java.util.HexFormat;
import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * ZD M4: a Dijkstra block that carries a certificate of the removed tag 0 or 1 is refused. The
 * Conway decoder reads it as a stake registration or deregistration with no deposit; the Dijkstra
 * decoder fails it ({@code Dijkstra/TxCert.hs:241} at cardano-ledger {@code 9df9f98c}:
 * "Certificates without deposits are no longer supported"). A block below the Dijkstra decoder
 * version keeps the Conway read. Hand-built inputs.
 */
final class Regression_zd_m4_dijkstra_block_refuses_removed_certificate_tags {

  private static final TxLevelProjection DIJKSTRA = DijkstraTxLevels.INSTANCE;

  private static final String H28 = "581c" + "1c".repeat(28);

  /** {@code {0: [input], 1: [output], 2: fee}} plus {@code extra} key-value pairs, keys ascending. */
  private static String body(int extraPairs, String extra) {
    return "a"
        + (3 + extraPairs)
        + " 00 81 82 5820"
        + "33".repeat(32)
        + " 00 01 81 a2 00 581d"
        + "00".repeat(29)
        + " 01 1a 00989680 02 00 "
        + extra;
  }

  private static byte[] hex(String spaced) {
    return HexFormat.of().parseHex(spaced.replace(" ", ""));
  }

  /** A non-segregated block body of one {@code [body, witness_set, nil]}. */
  private static byte[] block(String body) {
    return new CborWriter()
        .writeArrayHeader(4)
        .writeNull()
        .writeArrayHeader(1)
        .writeArrayHeader(3)
        .writeEncoded(hex(body))
        .writeEncoded(hex("a0"))
        .writeNull()
        .writeNull()
        .writeNull()
        .toByteArray();
  }

  private static ConwayBlockBody.BlockTransaction dijkstraBlockTx(String body) {
    return ConwayBlockBody.decodeNonSegregated(block(body), 12, DIJKSTRA).transactions().get(0);
  }

  private static final String TAG0_CERT = "04 81 82 00 82 00 " + H28;
  private static final String TAG1_CERT = "04 81 82 01 82 00 " + H28;
  private static final String TAG7_CERT = "04 81 83 07 82 00 " + H28 + " 1a 001e8480";

  // ---- M4 ---------------------------------------------------------------------------------------

  @Test
  void aRemovedCertificateTagRefusesTheDijkstraBlock() {
    assertThrows(RuntimeException.class, () -> dijkstraBlockTx(body(1, TAG0_CERT)));
    assertThrows(RuntimeException.class, () -> dijkstraBlockTx(body(1, TAG1_CERT)));
  }

  @Test
  void aSurvivingCertificateTagStaysAnOrdinaryDecodedTransaction() {
    ConwayBlockBody.BlockTransaction bt = dijkstraBlockTx(body(1, TAG7_CERT));
    assertTrue(bt.decoded());
    assertFalse(DijkstraTx.carriesRemovedCertificateTag(hex(body(1, TAG7_CERT))));
  }

  @Test
  void theSameTagOneBodyIsStillReadInAConwayBlock() {
    // History: a block below the Dijkstra decoder version keeps the Conway read of tags 0/1.
    ConwayBlockBody conway =
        ConwayBlockBody.decode(
            List.of(hex("81" + body(1, TAG1_CERT)), hex("81a0"), hex("a0"), hex("80")),
            false,
            9,
            DIJKSTRA);
    assertTrue(conway.transactions().get(0).decoded());
  }

  @Test
  void theScanNeverThrowsOnAMalformedBody() {
    assertFalse(DijkstraTx.carriesRemovedCertificateTag(new byte[] {(byte) 0xa1, 0x04}));
    assertFalse(DijkstraTx.carriesRemovedCertificateTag(new byte[] {(byte) 0xff}));
  }

  @Test
  void theScanSeesTagsZeroAndOneOnly() {
    assertTrue(DijkstraTx.carriesRemovedCertificateTag(hex(body(1, TAG0_CERT))));
    assertTrue(DijkstraTx.carriesRemovedCertificateTag(hex(body(1, TAG1_CERT))));
    assertFalse(DijkstraTx.carriesRemovedCertificateTag(hex(body(1, TAG7_CERT))));
  }
}
