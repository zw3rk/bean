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
 * distributed by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package com.zw3rk.bean.ledger.conway.regression;

import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;

import com.zw3rk.bean.crypto.Blake2b;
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
import java.util.List;
import java.util.Map;
import java.util.OptionalLong;
import org.junit.jupiter.api.Test;

/**
 * PLT-4 — on the {@code plan == null} fallback path (dry runs, monitor-mode follow, guarded
 * Dijkstra transactions) {@code Phase2Validator} resolved {@code CERT}, {@code REWARD} and {@code
 * VOTE} redeemers through a lone-witness-script fallback: when the credential was key-based (or
 * absent, as for key-only certificates) it executed the transaction's single unrelated witness
 * script against the mismatched purpose instead of failing the redeemer as missing/extraneous.
 *
 * <p>Oracle: upstream always resolves by credential hash; a key credential has no script need, so
 * no script resolves. The pre-fix code returned the lone witness script in every case below.
 */
final class Regression_sec_plt4_no_lone_script_fallback {

  private static byte[] filled(int n, int b) {
    byte[] a = new byte[n];
    Arrays.fill(a, (byte) b);
    return a;
  }

  private static WitnessSet.PlutusScript script() {
    UplcAst.Term body =
        new UplcAst.Term.Lambda(
            UplcAst.Name.deBruijn(0), new UplcAst.Term.Constant(new UplcAst.Const.UnitValue()));
    byte[] flat = UplcFlatEncoder.encode(new UplcAst.Program(new UplcAst.Version(1, 1, 0), body));
    return new WitnessSet.PlutusScript(WitnessSet.PlutusScript.Language.V3, flat);
  }

  private static final WitnessSet.PlutusScript SCRIPT = script();

  private static Credential keyCred(int fill) {
    return Credential.keyHash(Blake2b.hash224(filled(32, fill)));
  }

  /** A 29-byte key-hash reward account on network 1. */
  private static byte[] keyRewardAccount(int fill) {
    byte[] addr = filled(29, fill);
    addr[0] = (byte) 0xE1;
    return addr;
  }

  private static Transaction baseTx(Certificates certs, List<Transaction.Withdrawal> withdrawals) {
    long total = withdrawals.stream().mapToLong(Transaction.Withdrawal::coin).sum();
    return new Transaction(
        filled(32, 0x04),
        List.of(),
        List.of(),
        0,
        total,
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
        withdrawals,
        List.of(),
        false,
        new Governance.TxGovernance(List.of(), Map.of()));
  }

  private static WitnessSet singleScriptWs(WitnessSet.Redeemer redeemer) {
    return new WitnessSet(
        List.of(), List.of(), List.of(), List.of(), List.of(SCRIPT), List.of(), List.of(redeemer));
  }

  private static WitnessSet.Redeemer redeemer(WitnessSet.Redeemer.Tag tag) {
    return new WitnessSet.Redeemer(tag, 0, new byte[0], new byte[] {0x00}, 10_000_000, 10_000_000);
  }

  @Test
  void certRedeemerForKeyCredentialResolvesToNull() {
    Certificates certs =
        new Certificates(
            0, 0, false, 0, 0, List.of(new Cert.RegStaking(keyCred(0xA1), OptionalLong.empty())));
    Transaction tx = baseTx(certs, List.of());
    WitnessSet ws = singleScriptWs(redeemer(WitnessSet.Redeemer.Tag.CERT));
    assertNull(
        Phase2Validator.resolveScriptForRedeemer(
            ws.redeemers().getFirst(), tx, ws, Map.of()),
        "a CERT redeemer for a key-hash certificate must resolve to no script, not the lone"
            + " witness script");
  }

  @Test
  void rewardRedeemerForKeyCredentialResolvesToNull() {
    Transaction.Withdrawal withdrawal =
        new Transaction.Withdrawal(keyRewardAccount(0xB2), 1_000_000L);
    Transaction tx = baseTx(Certificates.NONE, List.of(withdrawal));
    WitnessSet ws = singleScriptWs(redeemer(WitnessSet.Redeemer.Tag.REWARD));
    assertNull(
        Phase2Validator.resolveScriptForRedeemer(
            ws.redeemers().getFirst(), tx, ws, Map.of()),
        "a REWARD redeemer for a key-hash reward account must resolve to no script, not the lone"
            + " witness script");
  }

  @Test
  void certRedeemerForScriptCredentialStillResolves() {
    Credential scriptCred = Credential.scriptHash(SCRIPT.scriptHash());
    // HC10: a registration WITH a deposit — a deposit-less one has no Certifying script need
    // upstream (getScriptWitnessConwayTxCert), so it resolves no script.
    Certificates certs =
        new Certificates(
            0,
            0,
            false,
            0,
            0,
            List.of(new Cert.RegStaking(scriptCred, OptionalLong.of(2_000_000L))));
    Transaction tx = baseTx(certs, List.of());
    WitnessSet ws = singleScriptWs(redeemer(WitnessSet.Redeemer.Tag.CERT));
    assertSame(
        SCRIPT,
        Phase2Validator.resolveScriptForRedeemer(ws.redeemers().getFirst(), tx, ws, Map.of()),
        "a CERT redeemer for the witness script's own credential must keep resolving");
  }
}
