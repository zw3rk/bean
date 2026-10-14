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

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.ledger.conway.Certificates;
import com.zw3rk.bean.ledger.conway.Governance;
import com.zw3rk.bean.ledger.conway.MultiAsset;
import com.zw3rk.bean.ledger.conway.Phase2Validator;
import com.zw3rk.bean.ledger.conway.Transaction;
import com.zw3rk.bean.ledger.conway.WitnessSet;
import com.zw3rk.bean.plutus.uplc.UplcAst;
import com.zw3rk.bean.plutus.uplc.UplcFlatEncoder;
import java.math.BigInteger;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalLong;
import org.junit.jupiter.api.Test;

/**
 * Regression: the from-genesis Preprod phase-2 soak reported "no Plutus script found for redeemer N
 * (tag=PROPOSE)" on three real, chain-accepted (is_valid=true) governance txs — a safe-direction
 * divergence (bean failed closed and marked the tx INVALID).
 *
 * <p>Root cause: {@code Phase2Validator.findScript}'s PROPOSE arm did not derive the proposal's
 * <b>guardrail script hash</b>; it fell back to "the single witness script when unambiguous". The
 * real txs carry the guardrail validator as a <em>reference</em> script (the witness set has no
 * Plutus script at all), so the fallback yielded {@code null}.
 *
 * <p>Per upstream Conway {@code getConwayScriptsNeeded} ({@code Cardano.Ledger.Conway.UTxO}), the
 * {@code ProposingPurpose} script need is the guardrails script hash of the proposal's gov action —
 * {@code ParameterChange _ _ (SJust h)} and {@code TreasuryWithdrawals _ (SJust h)} → {@code Just
 * h}; every other arm → {@code Nothing}. The redeemer index points into the tx's proposal
 * procedures in wire order.
 *
 * <p>Fix: resolve the PROPOSE redeemer by the guardrail hash of the proposal at the redeemer index,
 * via the same {@code resolveByHash} path as SPEND/MINT (witness OR reference scripts). These tests
 * put the real validator among a second (decoy) witness script so the old single-witness fallback
 * cannot disambiguate, mirroring the live txs where it is a reference script.
 */
final class Regression_phase2_propose_guardrail_script_resolution {

  /**
   * A trivial V3 validator {@code (lam ctx [(lam k (con unit ())) (con integer k)])} — ignores its
   * context and succeeds: it ends in unit, as a V3 script must (X54); {@code k} only gives each
   * script its own hash.
   */
  private static WitnessSet.PlutusScript v3Script(int k) {
    UplcAst.Program p =
        new UplcAst.Program(
            new UplcAst.Version(1, 1, 0),
            new UplcAst.Term.Lambda(
                UplcAst.Name.deBruijn(0),
                new UplcAst.Term.Apply(
                    new UplcAst.Term.Lambda(
                        UplcAst.Name.deBruijn(0),
                        new UplcAst.Term.Constant(new UplcAst.Const.UnitValue())),
                    new UplcAst.Term.Constant(
                        new UplcAst.Const.IntegerValue(BigInteger.valueOf(k))))));
    return new WitnessSet.PlutusScript(
        WitnessSet.PlutusScript.Language.V3,
        new CborWriter().writeBytes(UplcFlatEncoder.encode(p)).toByteArray());
  }

  /** A 29-byte stake reward account (header ‖ 28-byte hash) — the treasury-withdrawal target. */
  private static byte[] rewardAccount(int header, byte[] hash28) {
    byte[] a = new byte[29];
    a[0] = (byte) header;
    System.arraycopy(hash28, 0, a, 1, 28);
    return a;
  }

  private static WitnessSet witnessWith(
      WitnessSet.PlutusScript validator, WitnessSet.PlutusScript decoy) {
    return new WitnessSet(
        List.of(),
        List.of(),
        List.of(),
        List.of(),
        List.of(validator, decoy), // two scripts → single-witness fallback cannot disambiguate
        List.of(),
        List.of(
            new WitnessSet.Redeemer(
                WitnessSet.Redeemer.Tag.PROPOSE,
                0,
                null,
                new byte[] {0x00},
                100_000_000,
                100_000_000)));
  }

  private static boolean noScriptFound(Phase2Validator.Result r) {
    return r.errors().stream().anyMatch(e -> e.contains("no Plutus script found"));
  }

  private static Transaction txWithProposal(Governance.ProposalProcedure proposal) {
    Governance.TxGovernance gov =
        new Governance.TxGovernance(List.of(proposal), Map.of(), Map.of());
    return new Transaction(
        new byte[32],
        List.of(),
        List.of(),
        0,
        0,
        0,
        Certificates.NONE,
        Transaction.Collateral.NONE,
        List.of(),
        new Transaction.ValidityInterval(OptionalLong.empty(), OptionalLong.empty()),
        MultiAsset.EMPTY,
        List.of(),
        0,
        -1,
        List.of(),
        List.of(),
        List.of(),
        true,
        gov);
  }

  @Test
  void resolvesTreasuryWithdrawalGuardrailByItsHashAmongMultipleScripts() {
    WitnessSet.PlutusScript validator = v3Script(0);
    WitnessSet.PlutusScript decoy = v3Script(1);
    byte[] account = rewardAccount(0xE0, new byte[28]);
    // TreasuryWithdrawals guarded by the validator's hash (SJust guardrailsScriptHash).
    Governance.GovAction.TreasuryWithdrawals action =
        new Governance.GovAction.TreasuryWithdrawals(
            List.of(account), List.of(7L), 7, Optional.of(validator.scriptHash()));
    Transaction tx =
        txWithProposal(new Governance.ProposalProcedure(100_000_000_000L, account, action));

    Phase2Validator.Result r =
        Phase2Validator.evaluateScripts(tx, witnessWith(validator, decoy), null, Map.of());

    assertFalse(
        noScriptFound(r), "the PROPOSE validator must resolve by the proposal's guardrail hash");
    assertTrue(r.valid(), "the resolved trivial validator succeeds");
  }

  @Test
  void resolvesParameterChangeGuardrailByItsHashAmongMultipleScripts() {
    WitnessSet.PlutusScript validator = v3Script(0);
    WitnessSet.PlutusScript decoy = v3Script(1);
    // ParameterChange guarded by the validator's hash (SJust guardrailsScriptHash); the pparam
    // delta is an empty CBOR map (a0) — its content is irrelevant to script resolution.
    Governance.GovAction.ParameterChange action =
        new Governance.GovAction.ParameterChange(
            Optional.empty(), new byte[] {(byte) 0xa0}, Optional.of(validator.scriptHash()));
    Transaction tx =
        txWithProposal(
            new Governance.ProposalProcedure(
                100_000_000_000L, rewardAccount(0xE0, new byte[28]), action));

    Phase2Validator.Result r =
        Phase2Validator.evaluateScripts(tx, witnessWith(validator, decoy), null, Map.of());

    assertFalse(
        noScriptFound(r), "the PROPOSE validator must resolve by the proposal's guardrail hash");
    assertTrue(r.valid(), "the resolved trivial validator succeeds");
  }
}
