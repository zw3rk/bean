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
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;

import com.zw3rk.bean.cbor.CborWriter;
import java.util.HexFormat;
import org.junit.jupiter.api.Test;

/**
 * T12: a tag-19 certificate that is not {@code [19, bytes .size 28, bytes .size 96, bytes .size
 * 48]} fails the transaction's decode, instead of being skipped while the rest of the transaction
 * applies.
 *
 * <p><b>The rule.</b> No Haskell decoder reads tag 19 at all: cardano-ledger {@code a8202cd7f3}
 * {@code eras/conway/impl/src/Cardano/Ledger/Conway/TxCert.hs:719-726, :728-764} and {@code
 * eras/dijkstra/impl/src/Cardano/Ledger/Dijkstra/TxCert.hs:238-249} end in {@code invalidKey};
 * {@code cardano-ledger-conway-1.22.1.0} has the same ({@code Conway/TxCert.hs:647-654, :656-692},
 * {@code Dijkstra/TxCert.hs:206-217}), and so has the Leios node's revision {@code d93c6546}
 * ({@code Dijkstra/TxCert.hs:239-250}). A failed certificate fails the transaction and its block
 * ({@code Alonzo/BlockBody/Internal.hs:221-230}). Bean reads the surveyed Leios prototype layout at
 * decoder version 12 (X23 refuses tag 19 below it); a tag-19 certificate of any other shape is
 * refused by every tree, so the verdict reader refuses it too. The owner ruled on 2026-10-13 that a
 * transaction decode error refuses the block.
 *
 * <p>Before the fix the verdict reader logged the shape and returned, so the transaction decoded
 * with no certificate for it and applied. The re-read of an admitted or stored body keeps its
 * leniency. Hand-built inputs.
 */
final class Regression_t12_malformed_tag19_certificate_does_not_decode {

  private static final HexFormat HEX = HexFormat.of();

  private static final byte[] POOL = filled(28, 0xAA);
  private static final byte[] PUBKEY = filled(96, 0xBB);
  private static final byte[] POP = filled(48, 0xCC);

  /** {@code [19, pool_keyhash, bls_pubkey, bls_possession_proof]}. */
  private static final byte[] WELL_FORMED = cat(hex("8413"), bstr(POOL), bstr(PUBKEY), bstr(POP));

  /** Tag 19 of every other shape: no fields, too few, too many, a wrong size, not bytes. */
  private static final byte[][] MALFORMED = {
    hex("8113"),
    hex("9f13ff"),
    cat(hex("8213"), bstr(POOL)),
    cat(hex("8313"), bstr(POOL), bstr(PUBKEY)),
    cat(hex("8513"), bstr(POOL), bstr(PUBKEY), bstr(POP), hex("09")),
    cat(hex("8413"), bstr(POOL), bstr(filled(32, 0xBB)), bstr(POP)),
    cat(hex("8413"), bstr(com.zw3rk.bean.testkit.TestAddresses.enterprise(0xAA)), bstr(PUBKEY), bstr(POP)),
    cat(hex("8413"), bstr(POOL), bstr(PUBKEY), bstr(filled(47, 0xCC))),
    cat(hex("8413"), bstr(POOL), bstr(PUBKEY), hex("00")),
  };

  /** {@code [4, pool_keyhash, epoch]}: decoded alongside, so the transaction has a certificate. */
  private static final byte[] RETIREMENT = cat(hex("8304"), bstr(filled(28, 0xDD)), hex("05"));

  private static byte[] body(byte[] certificate) {
    return bodyWith(4, cat(hex("82"), certificate, RETIREMENT));
  }

  /** A w35 non-segregated Dijkstra block body holding one transaction with {@code body}. */
  private static byte[] dijkstraBlock(byte[] body) {
    return new CborWriter()
        .writeArrayHeader(4)
        .writeNull() // invalid_transactions
        .writeArrayHeader(1)
        .writeArrayHeader(3) // [transaction_body, transaction_witness_set, auxiliary_data/nil]
        .writeEncoded(body)
        .writeMapHeader(0)
        .writeNull()
        .writeNull() // leios_certificate
        .writeNull() // peras_certificate
        .toByteArray();
  }

  @Test
  void aMalformedTag19FailsTheVerdictReader() {
    for (byte[] certificate : MALFORMED) {
      byte[] body = body(certificate);
      String what = HEX.formatHex(certificate, 0, Math.min(3, certificate.length));
      assertThrows(
          RuntimeException.class,
          () -> ConwayTx.decodeBody(body, false, ConwayTx.BodyLevel.TOP_LEVEL, 12),
          what);
      assertThrows(
          RuntimeException.class,
          () -> ConwayTx.decodeTransaction(txWithBody(body), 12),
          what + " on the wire at a Dijkstra tip");
      assertThrows(
          RuntimeException.class,
          () -> ConwayBlockBody.decodeNonSegregated(dijkstraBlock(body), 12),
          what + " in a Dijkstra block");
    }
  }

  /** The valid neighbour: the surveyed layout still decodes, beside another certificate. */
  @Test
  void theWellFormedCertificateStillDecodes() {
    byte[] body = body(WELL_FORMED);
    Transaction tx = ConwayTx.decodeTransaction(txWithBody(body), 12).body();
    assertEquals(2, tx.certificates().certs().size());
    Cert.LeiosKeyRegister reg =
        assertInstanceOf(Cert.LeiosKeyRegister.class, tx.certificates().certs().get(0));
    assertArrayEquals(POOL, reg.poolId());
    assertArrayEquals(PUBKEY, reg.blsPubKey());
    assertArrayEquals(POP, reg.blsPop());
    assertInstanceOf(Cert.PoolRetire.class, tx.certificates().certs().get(1));
    assertEquals(
        2,
        ConwayBlockBody.decodeNonSegregated(dijkstraBlock(body), 12)
            .transactions()
            .get(0)
            .tx()
            .certificates()
            .certs()
            .size());
  }
}
