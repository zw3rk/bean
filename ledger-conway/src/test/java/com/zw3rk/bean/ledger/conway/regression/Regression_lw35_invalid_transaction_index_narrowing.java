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

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborException;
import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.ledger.conway.ConwayBlockBody;
import java.util.Arrays;
import org.junit.jupiter.api.Test;

/**
 * Regression (review finding <b>L-W35</b>): the {@code prototype-2026w35} non-segregated {@code
 * block_body} read its {@code invalid_transactions} indices with a narrowing {@code (int)
 * readUInt()}, so an index above the 32-bit domain aliased onto a real, in-range transaction
 * position.
 *
 * <p><b>The fork.</b> {@code 0x1_0000_0000} kept only its low 32 bits and came out as index
 * <b>0</b>. A phase-2-invalid transaction 0 was therefore applied as valid (spending its inputs
 * where the network spends its collateral), or — the encoded direction below — a perfectly valid
 * transaction 0 was marked invalid and charged collateral. Nothing on the wire announces either;
 * the block hash still verifies, because the bytes are exactly what the header committed. That is a
 * silent ledger fork, not a codec nicety.
 *
 * <p><b>Upstream ground truth — the index is bounded twice.</b>
 *
 * <ul>
 *   <li><b>By the grammar.</b> The respin CDDL rule is {@code invalid_transactions =
 *       nonempty_set<transaction_index>} with {@code transaction_index = uint .size 2}
 *       (lode/research/leios/respin-wire-2026-07.md, lode/plan/leios-fork-recovery.md) — a 16-bit
 *       domain, well inside the 32-bit one this decoder now enforces.
 *   <li><b>By the decoder.</b> The block-body decoder that has carried this field since Alonzo
 *       segregated {@code is_valid} range-checks every index against the transactions actually
 *       present and fails the <em>whole block</em> otherwise:
 *       <pre>
 * -- the Alonzo/Conway block-body decoder (unchanged through the Dijkstra prototypes)
 * let b = length bodies
 *     inRange x = (0 &lt;= x) &amp;&amp; (x &lt;= (b - 1))
 * unless (all inRange isValIdxs) $
 *   fail ("Some Non-Valid transaction index is not in the range: 0 .. " ++ show (b - 1))
 *       </pre>
 *       With at most {@code MAX_NON_SEGREGATED_TRANSACTIONS} (13,888) transactions in a body,
 *       {@code 0x1_0000_0000} is out of range by nine orders of magnitude. Rejecting it is
 *       therefore <b>not</b> stricter than cardano-node: the node refuses the same bytes.
 * </ul>
 *
 * <p><b>Why {@code long} and not {@code readWord32}.</b> The full {@code uint .size 4} domain does
 * not fit a non-negative Java {@code int}: {@code readWord32()} would hand back {@code 2^32-1} as
 * {@code -1}, trading an alias-onto-0 for an alias-onto-"no index". The index set holds {@code
 * Long}, so every representable index is itself.
 *
 * <p>The Conway segregated segment of the same name ({@code ConwayTx.decodeInvalidTransactions})
 * and the redeemer indices were fixed earlier; this was the last site in the class.
 *
 * <p><b>Reachability.</b> The generation is read off the body's own arity, so this path runs for
 * any 4-element body — a peer still speaking w35, or replay of retained pre-w36 history — and is
 * dormant while every body on the wire is the 3-element {@code prototype-2026w36} shape magic-164
 * forges today. Dormancy lowers the urgency, not the correctness.
 */
final class Regression_lw35_invalid_transaction_index_narrowing {

  private static final int SET_TAG = 258;

  private static byte[] filled(int n, int b) {
    byte[] a = new byte[n];
    Arrays.fill(a, (byte) b);
    return a;
  }

  /** A minimal, decodable Conway transaction body (one input, one output, a fee). */
  private static byte[] txBody(int fee) {
    return new CborWriter()
        .writeMapHeader(3)
        .writeUInt(0)
        .writeTag(SET_TAG)
        .writeArrayHeader(1)
        .writeArrayHeader(2)
        .writeBytes(filled(32, 0x01))
        .writeUInt(0)
        .writeUInt(1)
        .writeArrayHeader(1)
        .writeMapHeader(2)
        .writeUInt(0)
        .writeBytes(com.zw3rk.bean.testkit.TestAddresses.enterprise(0x00))
        .writeUInt(1)
        .writeUInt(1_000_000)
        .writeUInt(2)
        .writeUInt(fee)
        .toByteArray();
  }

  private static byte[] witnessSet() {
    return new CborWriter()
        .writeMapHeader(1)
        .writeUInt(0)
        .writeArrayHeader(1)
        .writeArrayHeader(2)
        .writeBytes(filled(32, 0x11))
        .writeBytes(filled(64, 0x22))
        .toByteArray();
  }

  /**
   * A {@code prototype-2026w35} body — {@code [invalid_transactions/nil, [* transaction],
   * leios_certificate/nil, peras_certificate/nil]} — carrying {@code txCount} distinct
   * transactions and the given {@code invalid_transactions} indices (definite or indefinite array,
   * with or without the optional set tag).
   */
  private static byte[] w35Body(int txCount, boolean indefiniteSet, boolean tagged, long... idx) {
    CborWriter w = new CborWriter().writeArrayHeader(4);
    if (tagged) {
      w.writeTag(SET_TAG);
    }
    if (indefiniteSet) {
      w.beginIndefiniteArray();
      for (long i : idx) {
        w.writeUInt(i);
      }
      w.writeBreak();
    } else {
      w.writeArrayHeader(idx.length);
      for (long i : idx) {
        w.writeUInt(i);
      }
    }
    w.writeArrayHeader(txCount);
    for (int i = 0; i < txCount; i++) {
      w.writeArrayHeader(3)
          .writeEncoded(txBody(170_000 + i))
          .writeEncoded(witnessSet())
          .writeNull();
    }
    return w.writeNull().writeNull().toByteArray();
  }

  // ─────────────────────────── − the alias, red before the fix ───────────────────────────

  @Test
  void anIndexAboveTheUint32DomainIsRefusedRatherThanAliasedOntoTransactionZero() {
    // 0x1_0000_0000 with one transaction: `(int)` narrowing reported "transaction 0 is invalid",
    // so the only tx in the block lost its inputs' effect and paid collateral instead.
    byte[] body = w35Body(1, false, true, 0x1_0000_0000L);

    CborException ex =
        assertThrows(CborException.class, () -> ConwayBlockBody.decodeNonSegregated(body));
    assertTrue(
        ex.getMessage().contains("uint32"),
        "the refusal names the violated domain: " + ex.getMessage());
  }

  @Test
  void anIndexAboveTheUint32DomainIsRefusedRatherThanAliasedOntoANonZeroPosition() {
    // The alias is not special to 0: 0x1_0000_0001 narrowed to index 1 and invalidated the second
    // transaction of a two-transaction block.
    byte[] body = w35Body(2, false, true, 0x1_0000_0001L);

    assertThrows(CborException.class, () -> ConwayBlockBody.decodeNonSegregated(body));
  }

  @Test
  void theIndefiniteSetArmIsCheckedToo() {
    // Both loops in decodeInvalidTransactionIndices carried the cast; the indefinite arm is the
    // one a hostile encoder reaches for, since it skips the declared length entirely.
    byte[] body = w35Body(1, true, false, 0x1_0000_0000L);

    assertThrows(CborException.class, () -> ConwayBlockBody.decodeNonSegregated(body));
  }

  // ─────────────────────────── + the domain that must keep working ───────────────────────────

  @Test
  void indexZeroStillMarksTheFirstTransactionInvalid() {
    ConwayBlockBody bb = ConwayBlockBody.decodeNonSegregated(w35Body(2, false, true, 0L));

    assertEquals(2, bb.transactions().size());
    assertFalse(bb.transactions().get(0).valid(), "index 0 ⇒ transaction 0 is phase-2 invalid");
    assertTrue(bb.transactions().get(1).valid(), "transaction 1 is untouched");
  }

  @Test
  void theTopOfTheUint32DomainDecodesAsItselfAndNeverAsAnInRangeIndex() {
    // 2^32-1 is inside the domain, so it must decode — and it must decode as 4294967295, not as
    // `(int) -1` and not as 0. With one transaction in the block it names no transaction, so the
    // range check (D-IDXRANGE) refuses it, reporting the index as itself.
    IllegalStateException ex =
        assertThrows(
            IllegalStateException.class,
            () -> ConwayBlockBody.decodeNonSegregated(w35Body(1, false, true, 0xFFFF_FFFFL)));
    assertTrue(
        ex.getMessage().contains("4294967295"),
        "index 2^32-1 is refused as itself, not aliased onto index 0: " + ex.getMessage());
  }

  @Test
  void anIndexAboveTheSixteenBitCddlDomainIsRefusedByTheRangeCheck() {
    // Upstream refuses 65536 twice over: w35's decodeInvalidTxs reads each index as
    // `decCBOR @Word16`, which fails on 65536 outright, and the 0..numTxs-1 range check would
    // refuse it next (cardano-ledger d97c6dcaf0^,
    // eras/dijkstra/impl/src/Cardano/Ledger/Dijkstra/BlockBody/Internal.hs:212-227). bean keeps
    // its wider uint32 read (L-W35) and applies only the range check, the weaker of the two, so
    // 65536 decodes as an index and is then refused for naming no transaction.
    assertThrows(
        IllegalStateException.class,
        () -> ConwayBlockBody.decodeNonSegregated(w35Body(1, false, true, 65_536L)));
  }

  @Test
  void severalInRangeIndicesStillSelectExactlyThoseTransactions() {
    ConwayBlockBody bb = ConwayBlockBody.decodeNonSegregated(w35Body(4, true, false, 1L, 3L));

    assertEquals(4, bb.transactions().size());
    assertTrue(bb.transactions().get(0).valid());
    assertFalse(bb.transactions().get(1).valid());
    assertTrue(bb.transactions().get(2).valid());
    assertFalse(bb.transactions().get(3).valid());
  }
}
