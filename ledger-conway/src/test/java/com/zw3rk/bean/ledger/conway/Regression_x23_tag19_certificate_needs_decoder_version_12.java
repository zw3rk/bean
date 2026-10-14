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
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * X23: a Conway transaction or block that carries certificate tag 19 ({@code
 * bls_key_registration_cert}) does not decode. The wire and block cases of the X23 probe ({@code
 * Probe_x23_dijkstra_shapes_in_conway}, shape 2), turned into regressions.
 *
 * <p><b>The rule</b>, cardano-ledger {@code a8202cd7f3}: {@code
 * eras/conway/impl/src/Cardano/Ledger/Conway/TxCert.hs:719-726} dispatches tag 19 to {@code
 * conwayTxCertDelegDecoder}, which reads tags 7 to 18 and ends in {@code k -> invalidKey k} ({@code
 * :728-764}). A Conway transaction is decoded at decoder version 9 ({@code eraProtVerLow}), and a
 * block whose transaction does not decode does not decode. The tag the relays run, {@code
 * cardano-ledger-conway-1.22.1.0}, has the same rule ({@code Conway/TxCert.hs:647-654, :656-692}).
 *
 * <p>Before the fix the mempool's decode at a Conway tip and the follow's Conway block decode both
 * read tag 19, the full certificate and a bare {@code [19]} alike. At decoder version 12 bean still
 * reads the well-formed certificate (the owner's Leios decisions cover it). Hand-built inputs.
 */
final class Regression_x23_tag19_certificate_needs_decoder_version_12 {

  private static final byte[] POOL = filled(28, 0xAA);

  /** {@code [19, pool_keyhash, bls_pubkey, bls_possession_proof]}. */
  private static final byte[] TAG_19 =
      cat(hex("8413"), bstr(POOL), bstr(filled(96, 0xBB)), bstr(filled(48, 0xCC)));

  /** {@code [19]}: no fields at all. */
  private static final byte[] BARE_TAG_19 = hex("8113");

  /** {@code [4, pool_keyhash, epoch]}: the control. */
  private static final byte[] RETIREMENT = cat(hex("8304"), bstr(POOL), hex("05"));

  private static byte[] body(byte[] certificate) {
    return bodyWith(4, cat(hex("81"), certificate));
  }

  private static List<byte[]> segments(byte[] body) {
    return List.of(cat(hex("81"), body), hex("81a0"), hex("a0"), hex("80"));
  }

  private static final int[] CONWAY_MAJORS = {9, 10, 11};

  @Test
  void tag19IsRefusedAtAConwayTipAndInAConwayBlock() {
    for (byte[] certificate : new byte[][] {TAG_19, BARE_TAG_19}) {
      byte[] tx = txWithBody(body(certificate));
      for (int major : CONWAY_MAJORS) {
        assertThrows(
            RuntimeException.class, () -> Mempool.Tx.decode(tx, major), "wire at PV" + major);
      }
      assertThrows(RuntimeException.class, () -> ConwayTx.decodeConwayTransaction(tx));
      assertThrows(
          RuntimeException.class,
          () ->
              ConwayBlockBody.decode(
                  segments(body(certificate)), false, ConwayBlockBody.CONWAY_DECODER_VERSION),
          "Conway block");
      assertThrows(
          RuntimeException.class,
          () -> ConwayBlockBody.decode(segments(body(certificate)), true),
          "pre-Conway block");
    }
  }

  /** At decoder version 12 the well-formed certificate is read, as before. */
  @Test
  void theWellFormedCertificateIsStillReadAtADijkstraTip() {
    Transaction t = Mempool.Tx.decode(txWithBody(body(TAG_19)), 12).transaction();
    Cert.LeiosKeyRegister reg =
        assertInstanceOf(Cert.LeiosKeyRegister.class, t.certificates().certs().get(0));
    assertArrayEquals(POOL, reg.poolId());
    ConwayBlockBody block = ConwayBlockBody.decode(segments(body(TAG_19)), false, 12);
    assertTrue(block.transactions().get(0).decoded());
  }

  /** The valid neighbour: another certificate decodes at every boundary. */
  @Test
  void anotherCertificateDecodesAtEveryBoundary() {
    byte[] tx = txWithBody(body(RETIREMENT));
    for (int major : new int[] {9, 10, 11, 12}) {
      Transaction t = Mempool.Tx.decode(tx, major).transaction();
      assertInstanceOf(Cert.PoolRetire.class, t.certificates().certs().get(0));
    }
    ConwayBlockBody block =
        ConwayBlockBody.decode(
            segments(body(RETIREMENT)), false, ConwayBlockBody.CONWAY_DECODER_VERSION);
    assertEquals(1, block.transactions().get(0).tx().certificates().certs().size());
  }
}
