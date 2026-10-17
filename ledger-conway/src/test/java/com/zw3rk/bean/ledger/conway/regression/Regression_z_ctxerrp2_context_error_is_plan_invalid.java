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
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.ledger.conway.AssetId;
import com.zw3rk.bean.ledger.conway.Cert;
import com.zw3rk.bean.ledger.conway.Certificates;
import com.zw3rk.bean.ledger.conway.Credential;
import com.zw3rk.bean.ledger.conway.Governance;
import com.zw3rk.bean.ledger.conway.MultiAsset;
import com.zw3rk.bean.ledger.conway.Phase2Validator;
import com.zw3rk.bean.ledger.conway.ScriptContextBuilder;
import com.zw3rk.bean.ledger.conway.Transaction;
import com.zw3rk.bean.ledger.conway.UtxoEntry;
import com.zw3rk.bean.ledger.conway.WitnessSet;
import com.zw3rk.bean.plutus.uplc.Builtins;
import com.zw3rk.bean.plutus.uplc.UplcAst;
import com.zw3rk.bean.plutus.uplc.UplcFlatEncoder;
import java.math.BigInteger;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalLong;
import org.junit.jupiter.api.Test;

/**
 * Regression test for {@code Z-CTXERRP2} (+ {@code Z-CTXCLAMP}):
 *
 * <ol>
 *   <li>{@link Phase2Validator#evaluateScripts} must catch {@link
 *       ScriptContextBuilder.ContextError} BEFORE {@code catch (Throwable e)} and mark the result
 *       {@code planValid = false} ({@link Phase2Validator.Result#planInvalid}), so an {@code
 *       is_valid = false} transaction whose script context translation fails (e.g. a V1 script with
 *       an inline datum or Byron output, or an out-of-range redeemer pointer) is rejected as a
 *       Phase-1 {@code CollectErrors [BadTranslation]} failure rather than accepted as an expected
 *       Phase-2 script failure.
 *   <li>Out-of-range redeemer pointers in {@link ScriptContextBuilder} must throw {@link
 *       ScriptContextBuilder.ContextError#redeemerPointerPointsToNothing} instead of clamping via
 *       {@code Math.min(index, size - 1)}, and {@link Phase2Validator#resolveScriptForRedeemer}
 *       must return {@code null} when {@code index < 0 || index >= size}.
 * </ol>
 */
final class Regression_z_ctxerrp2_context_error_is_plan_invalid {

  private static final int BABBAGE_PV = 8;
  private static final int CONWAY_PV = 10;

  private static byte[] filled(int n, int b) {
    byte[] a = new byte[n];
    Arrays.fill(a, (byte) b);
    return a;
  }

  private static byte[] shelleyAddr(int fill) {
    byte[] addr = new byte[29];
    addr[0] = 0x60;
    Arrays.fill(addr, 1, 29, (byte) fill);
    return addr;
  }

  private static byte[] byronAddr() {
    byte[] addr = filled(40, 0x11);
    addr[0] = (byte) 0x82;
    return addr;
  }

  private static WitnessSet.PlutusScript v1AlwaysSucceeds() {
    UplcAst.Term body = new UplcAst.Term.Constant(new UplcAst.Const.UnitValue());
    for (int i = 0; i < 3; i++) {
      body = new UplcAst.Term.Lambda(UplcAst.Name.deBruijn(0), body);
    }
    byte[] flat = UplcFlatEncoder.encode(new UplcAst.Program(new UplcAst.Version(1, 0, 0), body));
    return new WitnessSet.PlutusScript(
        WitnessSet.PlutusScript.Language.V1, new CborWriter().writeBytes(flat).toByteArray());
  }

  private static WitnessSet.PlutusScript v3AlwaysSucceeds() {
    UplcAst.Term body =
        new UplcAst.Term.Lambda(
            UplcAst.Name.deBruijn(0), new UplcAst.Term.Constant(new UplcAst.Const.UnitValue()));
    byte[] flat = UplcFlatEncoder.encode(new UplcAst.Program(new UplcAst.Version(1, 1, 0), body));
    return new WitnessSet.PlutusScript(
        WitnessSet.PlutusScript.Language.V3, new CborWriter().writeBytes(flat).toByteArray());
  }

  private static final WitnessSet.PlutusScript V1_SCRIPT = v1AlwaysSucceeds();
  private static final WitnessSet.PlutusScript V3_SCRIPT = v3AlwaysSucceeds();
  private static final byte[] DATUM_CBOR = Builtins.encodeCborInteger(BigInteger.valueOf(42));
  private static final byte[] REDEEMER_CBOR = Builtins.encodeCborInteger(BigInteger.valueOf(7));

  private static Transaction.Output.OutputDatum inlineDatum() {
    return new Transaction.Output.OutputDatum(null, DATUM_CBOR);
  }

  private static Transaction.Output richOut(
      byte[] address, long coin, Transaction.Output.OutputDatum datum, byte[] refScriptHash) {
    return new Transaction.Output(
        address, Transaction.Value.ada(coin), 0, 0, null, null, refScriptHash, datum, 0);
  }

  @Test
  void v1InlineDatumAndByronOutputContextErrorsArePlanInvalidForIsValidFalseTx() {
    Transaction.Input in = new Transaction.Input(filled(32, 0xAA), 0);
    Map<Transaction.Input, UtxoEntry> utxo =
        Map.of(
            in,
            new UtxoEntry(
                1_000,
                Credential.scriptHash(V1_SCRIPT.scriptHash()),
                null,
                MultiAsset.EMPTY,
                null,
                null,
                null,
                null,
                0));

    // 1. V1 script with an inline-datum output (is_valid = false on wire)
    Transaction txInline =
        new Transaction(
            filled(32, 0x01),
            List.of(in),
            List.of(richOut(shelleyAddr(0x22), 500, inlineDatum(), null)),
            100,
            0,
            0,
            Certificates.NONE,
            Transaction.Collateral.NONE,
            List.of(),
            new Transaction.ValidityInterval(OptionalLong.empty(), OptionalLong.empty()),
            MultiAsset.EMPTY,
            List.of(),
            -1,
            -1,
            List.of(),
            List.of(),
            List.of(),
            /* valid (is_valid=false) */ false,
            new Governance.TxGovernance(List.of(), Map.of()));
    WitnessSet ws =
        new WitnessSet(
            List.of(),
            List.of(),
            List.of(V1_SCRIPT),
            List.of(),
            List.of(),
            List.of(DATUM_CBOR),
            List.of(
                new WitnessSet.Redeemer(
                    WitnessSet.Redeemer.Tag.SPEND,
                    0,
                    new byte[0],
                    REDEEMER_CBOR,
                    10_000_000,
                    10_000_000)));

    Phase2Validator.Result rInline =
        Phase2Validator.evaluateScripts(txInline, ws, null, utxo, null, BABBAGE_PV);
    assertFalse(rInline.valid(), "ContextError must mark valid=false");
    assertFalse(
        rInline.planValid(),
        "ContextError (InlineDatumsNotSupported) must mark planValid=false so is_valid=false tx is"
            + " rejected in Phase 1");
    assertTrue(
        rInline.errors().stream().anyMatch(e -> e.contains("InlineDatumsNotSupported")),
        "errors must include InlineDatumsNotSupported: " + rInline.errors());

    // 2. V1 script with a Byron output (is_valid = false on wire)
    Transaction txByron =
        new Transaction(
            filled(32, 0x02),
            List.of(in),
            List.of(richOut(byronAddr(), 500, null, null)),
            100,
            0,
            0,
            Certificates.NONE,
            Transaction.Collateral.NONE,
            List.of(),
            new Transaction.ValidityInterval(OptionalLong.empty(), OptionalLong.empty()),
            MultiAsset.EMPTY,
            List.of(),
            -1,
            -1,
            List.of(),
            List.of(),
            List.of(),
            /* valid (is_valid=false) */ false,
            new Governance.TxGovernance(List.of(), Map.of()));

    Phase2Validator.Result rByron =
        Phase2Validator.evaluateScripts(txByron, ws, null, utxo, null, BABBAGE_PV);
    assertFalse(rByron.valid(), "ContextError must mark valid=false");
    assertFalse(
        rByron.planValid(),
        "ContextError (ByronTxOutInContext) must mark planValid=false so is_valid=false tx is"
            + " rejected in Phase 1");
    assertTrue(
        rByron.errors().stream().anyMatch(e -> e.contains("ByronTxOutInContext")),
        "errors must include ByronTxOutInContext: " + rByron.errors());
  }

  @Test
  void outOfRangeRedeemerPointersThrowRedeemerPointerPointsToNothingAndArePlanInvalid() {
    Transaction.Input in = new Transaction.Input(filled(32, 0xAA), 0);
    byte[] policy = V3_SCRIPT.scriptHash();
    MultiAsset mint =
        new MultiAsset(Map.of(new AssetId(policy, new byte[] {0x01}), BigInteger.ONE));
    byte[] rewardAcct = new byte[29];
    rewardAcct[0] = (byte) 0xF0;
    System.arraycopy(V3_SCRIPT.scriptHash(), 0, rewardAcct, 1, 28);
    Cert cert =
        new Cert.RegStaking(
            Credential.scriptHash(V3_SCRIPT.scriptHash()), OptionalLong.of(2_000_000));
    Governance.Voter voter =
        new Governance.Voter(Governance.Role.DREP_SCRIPT, V3_SCRIPT.scriptHash());
    Governance.ProposalProcedure proposal =
        new Governance.ProposalProcedure(
            500,
            rewardAcct,
            new Governance.GovAction.TreasuryWithdrawals(
                List.of(rewardAcct), List.of(100L), 100, Optional.of(V3_SCRIPT.scriptHash())));

    Transaction tx =
        new Transaction(
            filled(32, 0x03),
            List.of(in),
            List.of(new Transaction.Output(shelleyAddr(0x22), Transaction.Value.ada(500))),
            100,
            100,
            0,
            new Certificates(1, 0, false, 0, 0, List.of(cert)),
            Transaction.Collateral.NONE,
            List.of(),
            new Transaction.ValidityInterval(OptionalLong.empty(), OptionalLong.empty()),
            mint,
            List.of(),
            -1,
            -1,
            List.of(),
            List.of(new Transaction.Withdrawal(rewardAcct, 100)),
            List.of(),
            /* valid (is_valid=false) */ false,
            new Governance.TxGovernance(
                List.of(proposal),
                Map.of(
                    voter,
                    Map.of(new Governance.GovActionId(filled(32, 0xCC), 0), Governance.Vote.YES))));

    Map<Transaction.Input, UtxoEntry> utxo =
        Map.of(
            in,
            new UtxoEntry(1_000, Credential.scriptHash(V3_SCRIPT.scriptHash()), MultiAsset.EMPTY));

    for (WitnessSet.Redeemer.Tag tag :
        List.of(
            WitnessSet.Redeemer.Tag.SPEND,
            WitnessSet.Redeemer.Tag.MINT,
            WitnessSet.Redeemer.Tag.REWARD,
            WitnessSet.Redeemer.Tag.CERT,
            WitnessSet.Redeemer.Tag.VOTE,
            WitnessSet.Redeemer.Tag.PROPOSE)) {
      for (int badIndex : new int[] {1, 5, -1}) {
        WitnessSet.Redeemer outOfRange =
            new WitnessSet.Redeemer(
                tag, badIndex, new byte[0], REDEEMER_CBOR, 10_000_000, 10_000_000);
        WitnessSet ws =
            new WitnessSet(
                List.of(),
                List.of(),
                List.of(),
                List.of(),
                List.of(V3_SCRIPT),
                List.of(),
                List.of(outOfRange));

        // 1. ScriptContextBuilder.buildContext must throw RedeemerPointerPointsToNothing
        ScriptContextBuilder.ContextError err =
            assertThrows(
                ScriptContextBuilder.ContextError.class,
                () ->
                    ScriptContextBuilder.buildContext(
                        WitnessSet.PlutusScript.Language.V3,
                        outOfRange,
                        tx,
                        ws,
                        utxo,
                        null,
                        CONWAY_PV),
                "out-of-range " + tag + " index " + badIndex + " must throw ContextError");
        assertEquals(
            ScriptContextBuilder.ContextError.Reason.REDEEMER_POINTER_POINTS_TO_NOTHING,
            err.reason());

        // 2. Phase2Validator.resolveScriptForRedeemer (findScript) must return null, not clamp
        assertNull(
            Phase2Validator.resolveScriptForRedeemer(outOfRange, tx, ws, utxo),
            "findScript must return null for out-of-range " + tag + " index " + badIndex);

        // 3. Phase2Validator.evaluateScripts must return planValid = false
        Phase2Validator.Result r =
            Phase2Validator.evaluateScripts(tx, ws, null, utxo, null, CONWAY_PV);
        assertFalse(r.valid());
        assertFalse(
            r.planValid(),
            "out-of-range " + tag + " index " + badIndex + " must mark planValid=false");
      }
    }
  }
}
