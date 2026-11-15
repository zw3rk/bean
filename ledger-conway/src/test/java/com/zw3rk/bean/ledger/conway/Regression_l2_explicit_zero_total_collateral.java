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

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborWriter;
import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * Regression for finding <b>L2</b> of the 2026-09-08 full-codebase adversarial review: an
 * explicitly declared {@code total_collateral} of zero was indistinguishable from an absent field,
 * so the balance equality the field exists to trigger was skipped.
 *
 * <p><b>The pinned rule.</b> Babbage {@code Rules/Utxo.hs} (cardano-ledger 9edd1c66, lines 295-300)
 * skips the equality only for {@code SNothing}. {@code SJust 0} must equal the collected collateral
 * balance, and a mismatch is {@code IncorrectTotalCollateralField}.
 *
 * <p><b>The defect.</b> {@code ConwayTx} initialised the field to {@code 0} and dropped the fact
 * that key 17 had been seen; {@code LedgerValidator} then gated the comparison on {@code
 * collateral.total() != 0}. A transaction declaring {@code SJust 0} while actually collecting a
 * positive balance therefore passed a check upstream rejects. The in-source comment claimed the
 * residue was unreachable with positive fees, but that reasoning runs the wrong way: a positive
 * collected balance can satisfy the minimum-collateral percentage while the submitted total is
 * explicitly zero, and the minimum-collateral check does not reconstruct field presence.
 *
 * <p>These tests pin presence itself — decode and model — rather than only the validator verdict,
 * because presence is the information that was being lost.
 */
final class Regression_l2_explicit_zero_total_collateral {

  private static Transaction.Input input(int n) {
    byte[] id = new byte[32];
    id[0] = (byte) n;
    return new Transaction.Input(id, 0);
  }

  // ── The model must be able to represent "present, and zero" ─────────────────────────────────

  @Test
  void anExplicitZeroTotalIsRecordedAsPresent() {
    Transaction.Collateral present =
        new Transaction.Collateral(List.of(input(1)), null, 0L, /* totalPresent= */ true);
    assertTrue(
        present.totalPresent(),
        "SJust 0 must be representable: it is the case the pinned rule still compares");
  }

  @Test
  void anAbsentTotalIsRecordedAsAbsent() {
    Transaction.Collateral absent =
        new Transaction.Collateral(List.of(input(1)), null, 0L, /* totalPresent= */ false);
    assertFalse(absent.totalPresent(), "SNothing stays the one case the comparison is skipped for");
  }

  @Test
  void theLegacyThreeArgConstructorKeepsTodaysMeaningExactly() {
    // Every pre-existing caller uses the 3-arg form. It must keep behaving as it does now —
    // nonzero means present, zero means absent — so this change cannot alter any existing verdict
    // on its own. Only the decoder, which knows whether key 17 was actually on the wire, supplies
    // presence explicitly.
    assertTrue(new Transaction.Collateral(List.of(input(1)), null, 7L).totalPresent());
    assertFalse(new Transaction.Collateral(List.of(input(1)), null, 0L).totalPresent());
    assertFalse(Transaction.Collateral.NONE.totalPresent());
  }

  // ── The decoder must preserve presence off the wire ─────────────────────────────────────────

  @Test
  void decodingKey17WithValueZeroYieldsAPresentTotal() {
    // A transaction body carrying total_collateral = 0 explicitly. Presence is exactly what the
    // decoder was throwing away.
    Transaction tx = decodeBodyWithCollateral(0L);
    assertTrue(
        tx.collateral().totalPresent(),
        "an explicit total_collateral of 0 on the wire must decode as PRESENT, not as absent");
  }

  @Test
  void decodingABodyWithoutKey17YieldsAnAbsentTotal() {
    // POSITIVE control: the ordinary omitted-field case is unchanged.
    Transaction tx = decodeBodyWithoutTotalCollateral();
    assertFalse(tx.collateral().totalPresent());
  }

  @Test
  void decodingKey17WithAPositiveValueYieldsAPresentTotal() {
    Transaction tx = decodeBodyWithCollateral(1_000_000L);
    assertTrue(tx.collateral().totalPresent());
  }

  /**
   * A minimal Conway transaction body: inputs (0), outputs (1), fee (2), collateral inputs (13),
   * and — when {@code withTotal} — an explicit {@code total_collateral} (17).
   */
  private static byte[] body(boolean withTotal, long total) {
    CborWriter w = new CborWriter().writeMapHeader(withTotal ? 5 : 4);
    w.writeUInt(0) // inputs
        .writeTag(258)
        .writeArrayHeader(1)
        .writeArrayHeader(2)
        .writeBytes(new byte[32])
        .writeUInt(0);
    w.writeUInt(1) // outputs
        .writeArrayHeader(1)
        .writeMapHeader(2)
        .writeUInt(0)
        .writeBytes(com.zw3rk.bean.testkit.TestAddresses.enterprise(0))
        .writeUInt(1)
        .writeUInt(1_000_000L);
    w.writeUInt(2).writeUInt(170_000L); // fee
    w.writeUInt(13) // collateral inputs
        .writeTag(258)
        .writeArrayHeader(1)
        .writeArrayHeader(2)
        .writeBytes(new byte[32])
        .writeUInt(1);
    if (withTotal) {
      w.writeUInt(17).writeUInt(total); // total_collateral
    }
    return w.toByteArray();
  }

  private static Transaction decodeBodyWithCollateral(long total) {
    return ConwayTx.decodeBody(body(true, total));
  }

  private static Transaction decodeBodyWithoutTotalCollateral() {
    return ConwayTx.decodeBody(body(false, 0L));
  }
}
