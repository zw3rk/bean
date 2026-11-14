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
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;

import com.zw3rk.bean.ledger.conway.Cert;
import com.zw3rk.bean.ledger.conway.Certificates;
import com.zw3rk.bean.ledger.conway.Credential;
import com.zw3rk.bean.ledger.conway.Governance;
import com.zw3rk.bean.ledger.conway.MultiAsset;
import com.zw3rk.bean.ledger.conway.Phase2Validator;
import com.zw3rk.bean.ledger.conway.Transaction;
import com.zw3rk.bean.ledger.conway.WitnessSet;
import com.zw3rk.bean.plutus.uplc.UplcAst;
import com.zw3rk.bean.plutus.uplc.UplcFlatEncoder;
import java.util.Arrays;
import java.util.EnumSet;
import java.util.List;
import java.util.Map;
import java.util.OptionalLong;
import java.util.Set;
import org.junit.jupiter.api.Test;

/**
 * HC10: {@code Phase2Validator}'s plan-less redeemer resolution carried a stale copy of the
 * Certifying-need table that resolved the stake credential of a deposit-less {@code reg} cert.
 * Upstream's {@code getScriptWitnessConwayTxCert} answers {@code Nothing} for {@code ConwayRegCert
 * _ SNothing} (cardano-ledger {@code a8202cd7f3} {@code Conway/TxCert.hs:814}), so no script is
 * needed and a CERT redeemer pointing at it is an extra redeemer ({@code Alonzo/Rules/Utxow.hs}).
 *
 * <p>(-) Before the fix the deposit-less registration resolved the witness script, so phase 2 ran
 * it and the script-integrity language set counted it. (+) A registration with a deposit still
 * resolves its script.
 */
final class Regression_hc10_depositless_reg_cert_needs_no_script {

  private static byte[] filled(int n, int b) {
    byte[] a = new byte[n];
    Arrays.fill(a, (byte) b);
    return a;
  }

  private static final WitnessSet.PlutusScript SCRIPT = script();

  private static WitnessSet.PlutusScript script() {
    UplcAst.Term body =
        new UplcAst.Term.Lambda(
            UplcAst.Name.deBruijn(0), new UplcAst.Term.Constant(new UplcAst.Const.UnitValue()));
    byte[] flat = UplcFlatEncoder.encode(new UplcAst.Program(new UplcAst.Version(1, 1, 0), body));
    return new WitnessSet.PlutusScript(WitnessSet.PlutusScript.Language.V3, flat);
  }

  private static Transaction regTx(OptionalLong deposit) {
    Credential scriptCred = Credential.scriptHash(SCRIPT.scriptHash());
    Certificates certs =
        new Certificates(0, 0, false, 0, 0, List.of(new Cert.RegStaking(scriptCred, deposit)));
    return new Transaction(
        filled(32, 0x10),
        List.of(),
        List.of(),
        0,
        0,
        0,
        certs,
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
        false,
        new Governance.TxGovernance(List.of(), Map.of()));
  }

  private static WitnessSet certRedeemerWs() {
    WitnessSet.Redeemer redeemer =
        new WitnessSet.Redeemer(
            WitnessSet.Redeemer.Tag.CERT, 0, new byte[0], new byte[] {0x00}, 1_000, 1_000);
    return new WitnessSet(
        List.of(), List.of(), List.of(), List.of(), List.of(SCRIPT), List.of(), List.of(redeemer));
  }

  @Test
  void depositlessRegistrationResolvesNoScript() {
    // (-) before HC10: the stale copy returned the stake credential, so SCRIPT resolved.
    Transaction tx = regTx(OptionalLong.empty());
    WitnessSet ws = certRedeemerWs();
    assertNull(
        Phase2Validator.resolveScriptForRedeemer(ws.redeemers().getFirst(), tx, ws, Map.of()));
  }

  @Test
  void depositlessRegistrationContributesNoLanguage() {
    // (-) before HC10: the plan-less script_data_hash language set held V3.
    Transaction tx = regTx(OptionalLong.empty());
    Set<WitnessSet.PlutusScript.Language> languages =
        Phase2Validator.plutusLanguagesUsed(tx, certRedeemerWs(), Map.of(), null);
    assertEquals(EnumSet.noneOf(WitnessSet.PlutusScript.Language.class), languages);
  }

  @Test
  void registrationWithDepositResolvesItsScript() {
    // (+) control: ConwayRegCert cred (SJust _) needs the credential's script.
    Transaction tx = regTx(OptionalLong.of(2_000_000L));
    WitnessSet ws = certRedeemerWs();
    assertSame(
        SCRIPT,
        Phase2Validator.resolveScriptForRedeemer(ws.redeemers().getFirst(), tx, ws, Map.of()));
  }
}
