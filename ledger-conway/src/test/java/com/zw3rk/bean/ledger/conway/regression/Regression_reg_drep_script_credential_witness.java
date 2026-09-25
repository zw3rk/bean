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
import com.zw3rk.bean.ledger.conway.ConwayTx;
import com.zw3rk.bean.ledger.conway.Transaction;
import java.util.Arrays;
import org.junit.jupiter.api.Test;

/**
 * Regression: a DRep <em>registration</em> certificate ({@code reg_drep_cert}, cert tag 16) must
 * contribute its credential as a required witness — a <em>script</em> credential is a certifying
 * script need, a <em>key</em> credential a vkey witness need. bean's {@code
 * ConwayTx.decodeCertificates} skipped tag 16 entirely (a comment wrongly claimed "registration
 * needs no witness"), so a script-DRep registration's script hash never reached {@code
 * requiredScriptWitnesses}. The extraneous-script check ({@code ExtraneousScriptWitnessesUTXOW})
 * then saw that script in the witness set as <em>not needed</em> and false-rejected the tx — a
 * self-inflicted divergence on the live PV11 Preprod soak (e.g. tx {@code
 * ef1e5839fa60a9dfb8eaab74a97ea6f45d50ca13fd68b23d769c88f02661f239}, slot 125833189: spends inputs
 * locked by native script {@code 1187b83c…} and registers a script-DRep whose credential ==
 * plutusV3 script {@code 84e9f974…}; the node accepts it, bean flagged {@code 84e9f974}
 * extraneous).
 *
 * <p>Grounded in upstream Conway {@code getScriptWitnessConwayTxCert}/{@code
 * getVKeyWitnessConwayTxCert} (IntersectMBO/cardano-ledger, {@code
 * eras/conway/impl/src/Cardano/Ledger/Conway/TxCert.hs}): {@code ConwayRegDRep cred _ _ ->
 * credScriptHash cred} (and likewise {@code credKeyHashWitness cred}). The transitional "no
 * witness" exception applies ONLY to {@code ConwayRegCert _ SNothing} (stake registration without a
 * deposit), never to DRep registration.
 */
final class Regression_reg_drep_script_credential_witness {

  private static byte[] filled(int n, int b) {
    byte[] a = new byte[n];
    Arrays.fill(a, (byte) b);
    return a;
  }

  /**
   * A minimal tx body {0: inputs(empty), 1: outputs(empty), 2: fee, 4: [ reg_drep [16, [credType,
   * hash], deposit, anchor] ]}.
   */
  private static Transaction decodeRegDRep(int credType, byte[] credHash) {
    byte[] body =
        new CborWriter()
            .writeMapHeader(4)
            .writeUInt(0)
            .writeArrayHeader(0) // inputs
            .writeUInt(1) // outputs
            .writeArrayHeader(0)
            .writeUInt(2)
            .writeUInt(170_000) // fee
            .writeUInt(4) // certificates
            .writeArrayHeader(1)
            .writeArrayHeader(4) // reg_drep_cert = [16, drep_credential, deposit, anchor]
            .writeUInt(16)
            .writeArrayHeader(2)
            .writeUInt(credType) // 0 = key, 1 = script
            .writeBytes(credHash)
            .writeUInt(500_000_000L) // deposit
            .writeNull() // anchor / nil
            .toByteArray();
    return ConwayTx.decodeBody(body);
  }

  @Test
  void scriptCredentialDRepRegistrationIsACertifyingScriptNeed() {
    // POSITIVE (the live bug): a script-credential reg_drep contributes a needed script witness.
    byte[] drepScript = filled(28, 0x84);
    Transaction tx = decodeRegDRep(1, drepScript);
    assertTrue(
        tx.requiredScriptWitnesses().stream().anyMatch(h -> Arrays.equals(h, drepScript)),
        "script-DRep registration credential must be captured as a needed script witness");
    assertFalse(
        tx.requiredKeyWitnesses().stream().anyMatch(h -> Arrays.equals(h, drepScript)),
        "a script credential is not a vkey witness need");
  }

  @Test
  void keyCredentialDRepRegistrationIsAVkeyWitnessNeed() {
    // POSITIVE companion: a key-credential reg_drep contributes a needed vkey witness, not a
    // script.
    byte[] drepKey = filled(28, 0x42);
    Transaction tx = decodeRegDRep(0, drepKey);
    assertTrue(
        tx.requiredKeyWitnesses().stream().anyMatch(h -> Arrays.equals(h, drepKey)),
        "key-DRep registration credential must be captured as a needed vkey witness");
    assertFalse(
        tx.requiredScriptWitnesses().stream().anyMatch(h -> Arrays.equals(h, drepKey)),
        "a key credential is not a script witness need");
  }
}
