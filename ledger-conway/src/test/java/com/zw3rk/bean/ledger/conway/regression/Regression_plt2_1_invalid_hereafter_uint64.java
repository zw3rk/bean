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
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.ledger.conway.Certificates;
import com.zw3rk.bean.ledger.conway.ConwayApplyTxErr;
import com.zw3rk.bean.ledger.conway.ConwayTx;
import com.zw3rk.bean.ledger.conway.ForecastHorizon;
import com.zw3rk.bean.ledger.conway.Governance;
import com.zw3rk.bean.ledger.conway.LedgerValidator;
import com.zw3rk.bean.ledger.conway.MultiAsset;
import com.zw3rk.bean.ledger.conway.NativeScript;
import com.zw3rk.bean.ledger.conway.Transaction;
import com.zw3rk.bean.ledger.conway.ValidationException;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.OptionalLong;
import java.util.Set;
import org.junit.jupiter.api.Test;

/**
 * PLT2-1: {@code ConwayTx.decodeBody} must preserve a declared {@code invalid_hereafter} in {@code
 * [2^63, 2^64-1]} instead of dropping it to {@code OptionalLong.empty()}.
 *
 * <p>Upstream keeps the bound ({@code ValidityInterval _ (SJust top)}): on Plutus transactions the
 * horizon translation then rejects the block with {@code TimeTranslationPastHorizon}, and {@code
 * NativeScript.InvalidHereafter} compares it unsigned. Bean used the sign of the raw 64-bit word as
 * the "absent" sentinel, so {@code 2^64-1} (whose bits equal the old {@code -1} sentinel) decoded
 * as unconstrained — skipping the horizon check and falsifying timelocks.
 */
final class Regression_plt2_1_invalid_hereafter_uint64 {

  private static final HexFormat HEX = HexFormat.of();

  /** Minimal top-level body: {@code {0: [], 1: [], 2: 0}} plus an optional key-3 uint. */
  private static byte[] bodyWithEnd(String uintHex) {
    String base = "a4" + "00" + "80" + "01" + "80" + "02" + "00";
    return HEX.parseHex(uintHex == null ? base.replaceFirst("^a4", "a3") : base + "03" + uintHex);
  }

  private static Transaction txWithEnd(OptionalLong end) {
    byte[] txId = new byte[32];
    Arrays.fill(txId, (byte) 0x99);
    Transaction.Input spent = new Transaction.Input(new byte[32], 0);
    return new Transaction(
        txId,
        List.of(spent),
        List.of(),
        0,
        0,
        0,
        Certificates.NONE,
        Transaction.Collateral.NONE,
        List.of(),
        new Transaction.ValidityInterval(OptionalLong.empty(), end),
        MultiAsset.EMPTY,
        List.of(),
        -1,
        -1,
        List.of(),
        List.of(),
        List.of(),
        true,
        Governance.TxGovernance.EMPTY);
  }

  // ── Adversarial: fail pre-fix, pass post-fix ──────────────────────────────────────────

  @Test
  void maxUintInvalidHereafterSurvivesDecode() {
    Transaction tx = ConwayTx.decodeBody(bodyWithEnd("1bffffffffffffffff"));
    assertTrue(tx.validityInterval().end().isPresent(), "declared 2^64-1 must stay present");
    assertEquals(-1L, tx.validityInterval().end().getAsLong());
  }

  @Test
  void twoPow63InvalidHereafterSurvivesDecode() {
    Transaction tx = ConwayTx.decodeBody(bodyWithEnd("1b8000000000000000"));
    assertTrue(tx.validityInterval().end().isPresent(), "declared 2^63 must stay present");
    assertEquals(Long.MIN_VALUE, tx.validityInterval().end().getAsLong());
  }

  @Test
  void hugeBoundKeepsRepresentableSlotInsideInterval() {
    // Signed `at >= end` reads every real slot as expired against a negative-held bound;
    // unsigned comparison keeps the tx inside its interval exactly as upstream computes it.
    LedgerValidator validator = new LedgerValidator(Map.of());
    Transaction tx = txWithEnd(OptionalLong.of(-1L));
    validator.requireValidityInterval(tx, 100);
  }

  @Test
  void nativeScriptInvalidHereafterReadsHugeBound() {
    Transaction tx = ConwayTx.decodeBody(bodyWithEnd("1bffffffffffffffff"));
    NativeScript script = new NativeScript.InvalidHereafter(-1L);
    assertTrue(
        script.satisfied(Set.of(), OptionalLong.empty(), tx.validityInterval().end()),
        "InvalidHereafter(2^64-1) must be satisfied by invalid_hereafter 2^64-1");
  }

  @Test
  void pastHorizonDetailRendersHugeBoundUnsigned() {
    String detail = ForecastHorizon.ofEndSlot(1_000L).pastHorizonDetail(-1L);
    assertTrue(
        detail.contains("18446744073709551615"), "huge slot must render unsigned, got: " + detail);
  }

  // ── Positive controls: pass both pre- and post-fix ────────────────────────────────────

  @Test
  void absentBoundStaysUnconstrained() {
    Transaction tx = ConwayTx.decodeBody(bodyWithEnd(null));
    assertEquals(Transaction.ValidityInterval.ALWAYS, tx.validityInterval());
  }

  @Test
  void smallBoundBehavesAsBefore() {
    Transaction tx = ConwayTx.decodeBody(bodyWithEnd("1832"));
    assertTrue(tx.validityInterval().end().isPresent());
    assertEquals(50L, tx.validityInterval().end().getAsLong());
    // Slot 100 is past invalid_hereafter 50: still expired, with the structured error.
    LedgerValidator validator = new LedgerValidator(Map.of());
    ValidationException ex =
        assertThrows(ValidationException.class, () -> validator.requireValidityInterval(tx, 100));
    assertTrue(
        ex.structuredError()
            .filter(ConwayApplyTxErr.OutsideValidityInterval.class::isInstance)
            .isPresent());
    // Slot 49 is inside: still admitted.
    validator.requireValidityInterval(tx, 49);
  }

  @Test
  void nativeScriptTimelockStillRejectsTightBound() {
    Transaction tx = ConwayTx.decodeBody(bodyWithEnd("1bffffffffffffffff"));
    NativeScript script = new NativeScript.InvalidHereafter(50L);
    assertTrue(
        !script.satisfied(Set.of(), OptionalLong.empty(), tx.validityInterval().end()),
        "a huge invalid_hereafter must not satisfy a tight InvalidHereafter(50)");
  }
}
