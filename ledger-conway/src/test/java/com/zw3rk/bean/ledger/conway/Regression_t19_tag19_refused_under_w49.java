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
import static com.zw3rk.bean.ledger.conway.ConwayCborDatasetWrappers.list1;
import static com.zw3rk.bean.ledger.conway.ConwayCborDatasetWrappers.txWithBody;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.Arrays;
import java.util.List;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * W49 (cardano-ledger #6290): the {@code leios-main} line has no tag-19 {@code
 * bls_key_registration_cert} — the BLS key moved into {@code pool_params} — so a W49-armed process
 * refuses the tag outright: the verdict reader (admission) fails the decode, the tolerant re-read
 * warns past it, and in neither case does a key or a proof reach ledger state. Below W49 the
 * surveyed layout still decodes (see {@code
 * Regression_t12_malformed_tag19_certificate_does_not_decode}).
 */
final class Regression_t19_tag19_refused_under_w49 {

  private static final byte[] POOL = filled(28, 0xAA);
  private static final byte[] PUBKEY = filled(96, 0xBB);
  private static final byte[] POP = filled(48, 0xCC);

  /** {@code [19, pool_keyhash, bls_pubkey96, bls_possession_proof48]}: valid below W49. */
  private static final byte[] WELL_FORMED = cat(hex("8413"), bstr(POOL), bstr(PUBKEY), bstr(POP));

  @BeforeEach
  void armW49() {
    LeiosPrototype.resetForTesting();
    LeiosPrototype.arm(LeiosPrototype.W49);
  }

  @AfterEach
  void reset() {
    LeiosPrototype.resetForTesting();
  }

  /** (−) The verdict reader fails a tag-19 certificate under W49. */
  @Test
  void tag19FailsTheVerdictReaderUnderW49() {
    RuntimeException refused =
        assertThrows(
            RuntimeException.class,
            () -> ConwayTx.decodeTransaction(txWithBody(body(WELL_FORMED)), 12));
    assertTrue(
        refused.getMessage().contains("tag 19) does not exist on W49"), refused.getMessage());
  }

  /** (+) The tolerant re-read (the LENIENT archive rules) warns past the tag and seats nothing. */
  @Test
  void tag19SkipsSilentlyOnTheTolerantPath() {
    Transaction tx = ConwayTx.decodeBody(body(WELL_FORMED), false, ConwayTx.BodyLevel.TOP_LEVEL);
    assertTrue(
        tx.certificates().certs().stream().noneMatch(Cert.LeiosKeyRegister.class::isInstance),
        "no LeiosKeyRegister may reach ledger state under W49");
  }

  /**
   * (−) A block carrying tag-19 is refused at block decode under W49 — the same fail-closed verdict
   * as the transaction path, so a followed block can neither apply the certificate nor warn past it
   * into state. At decoder version 9 the part walk refuses the tag first (X23: no decoder before
   * Dijkstra reads it); the W49 refusal above covers version 12.
   */
  @Test
  void tag19RefusesTheBlockDecodeUnderW49() {
    List<byte[]> segments =
        List.of(list1(body(WELL_FORMED)), list1(hex("a0")), hex("a0"), hex("80"));
    RuntimeException refused =
        assertThrows(RuntimeException.class, () -> ConwayBlockBody.decode(segments));
    assertTrue(
        refused.getMessage().contains("certificate tag 19 (bls_key_registration_cert)"),
        refused.getMessage());
  }

  /** (+) Below W49 the same bytes still decode to the surveyed layout. */
  @Test
  void tag19StillDecodesBelowW49() {
    LeiosPrototype.resetForTesting();
    LeiosPrototype.arm(LeiosPrototype.W42);
    try {
      Transaction tx = ConwayTx.decodeTransaction(txWithBody(body(WELL_FORMED)), 12).body();
      assertEquals(1, tx.certificates().certs().size());
    } finally {
      LeiosPrototype.resetForTesting();
      LeiosPrototype.arm(LeiosPrototype.W49);
    }
  }

  private static byte[] body(byte[] certificate) {
    return bodyWith(4, cat(hex("81"), certificate));
  }

  private static byte[] filled(int n, int b) {
    byte[] a = new byte[n];
    Arrays.fill(a, (byte) b);
    return a;
  }
}
