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

import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.ledger.conway.LeiosPrototype;
import com.zw3rk.bean.ledger.conway.Mempool;
import com.zw3rk.bean.ledger.dijkstra.DijkstraTxAdmission;
import java.util.HexFormat;
import org.junit.jupiter.api.Test;

/**
 * ZD M4 (review): the mempool refuses a standalone transaction with a certificate of the removed
 * tag 0 or 1 at decoder version 12 (Dijkstra), as the block path does ({@code
 * Dijkstra/TxCert.hs:241} at cardano-ledger {@code 9df9f98c}). Before the refusal moved into the
 * Conway certificate decoder, {@code DijkstraTxAdmission.hasScriptGuard} swallowed the Dijkstra
 * decode failure and the Conway decode admitted a deposit-less registration, even with the key-14
 * script guard dropped. A Conway-era (major 9) transaction keeps tag 0/1. Hand-built inputs.
 */
final class Regression_zd_m4_mempool_refuses_removed_certificate_tags {

  private static final DijkstraTxAdmission SEAM = DijkstraTxAdmission.of(LeiosPrototype.W42);

  private static final String H28 = "581c" + "1c".repeat(28);
  private static final String TAG0_CERT = "04 81 82 00 82 00 " + H28;
  private static final String TAG1_CERT = "04 81 82 01 82 00 " + H28;
  private static final String TAG7_CERT = "04 81 83 07 82 00 " + H28 + " 1a 001e8480";
  /** Key 14: one script guard, the credential pair {@code [1, hash]}. */
  private static final String SCRIPT_GUARD = "0e 81 82 01 " + H28;

  private static byte[] hex(String spaced) {
    return HexFormat.of().parseHex(spaced.replace(" ", ""));
  }

  /** {@code {0: [input], 1: [output], 2: fee}} plus {@code extraPairs} pairs, keys ascending. */
  private static String body(int extraPairs, String extra) {
    return "a"
        + (3 + extraPairs)
        + " 00 81 82 5820"
        + "33".repeat(32)
        + " 00 01 81 a2 00 581d 60"
        + "00".repeat(28)
        + " 01 1a 00989680 02 00 "
        + extra;
  }

  /** The Dijkstra 3-element standalone form, or the Conway 4-element form. */
  private static byte[] tx(String body, boolean conway) {
    CborWriter w = new CborWriter().writeArrayHeader(conway ? 4 : 3).writeEncoded(hex(body));
    w.writeEncoded(hex("a0"));
    if (conway) {
      w.writeBool(true);
    }
    return w.writeNull().toByteArray();
  }

  private static void assertRefused(String body) {
    RuntimeException refused =
        assertThrows(RuntimeException.class, () -> Mempool.Tx.decode(tx(body, false), 12, SEAM));
    assertTrue(
        refused.getMessage().contains("no longer supported"),
        "the removed-certificate refusal, not another decode failure: " + refused);
  }

  @Test
  void aTagZeroTransactionIsRefusedAtMajorTwelve() {
    assertRefused(body(1, TAG0_CERT));
  }

  @Test
  void aTagOneTransactionIsRefusedAtMajorTwelve() {
    assertRefused(body(1, TAG1_CERT));
  }

  @Test
  void aTagZeroBodyWithAScriptGuardIsRefusedNotAdmittedWithTheGuardDropped() {
    // Keys ascending: 4 (certificates) before 14 (guards).
    assertRefused(body(2, TAG0_CERT + " " + SCRIPT_GUARD));
  }

  @Test
  void aSurvivingTagIsStillAdmittedAtMajorTwelve() {
    assertTrue(Mempool.Tx.decode(tx(body(1, TAG7_CERT), false), 12, SEAM).valid());
  }

  @Test
  void aConwayEraTagOneTransactionStillDecodes() {
    assertTrue(Mempool.Tx.decode(tx(body(1, TAG1_CERT), true), 9, SEAM).valid());
    assertTrue(Mempool.Tx.decode(tx(body(1, TAG0_CERT), true), 9, SEAM).valid());
  }
}
