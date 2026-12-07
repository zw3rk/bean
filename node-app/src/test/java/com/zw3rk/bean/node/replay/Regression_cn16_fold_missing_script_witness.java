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
package com.zw3rk.bean.node.replay;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.ledger.conway.ConwayTx;
import com.zw3rk.bean.ledger.conway.Transaction;
import com.zw3rk.bean.ledger.conway.WitnessSet;
import com.zw3rk.bean.node.sync.SyntheticConwayChain;
import com.zw3rk.bean.node.sync.SyntheticTxChain;
import com.zw3rk.bean.node.sync.SyntheticTxChain.In;
import com.zw3rk.bean.node.sync.SyntheticTxChain.Out;
import java.io.ByteArrayOutputStream;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

/**
 * CN16 (count-first, default-off): a transaction that spends a script-locked output must supply the
 * script ({@code MissingScriptWitnessesUTXOW}, cardano-ledger {@code Shelley/Rules/Utxow.hs:389-397}).
 * The fold judged only key and bootstrap credentials. It now COUNTS a spent script credential no
 * witness supplies and refuses only under {@value FoldWitnessRule#ENFORCE_MISSING_SCRIPT_PROPERTY}.
 * A failed ({@code is_valid=false}) transaction consumes collateral, so no script is judged.
 */
final class Regression_cn16_fold_missing_script_witness {

  private static final byte[] PLUTUS_V2 = {0x01, 0x02, 0x03};

  @AfterEach
  void clear() {
    System.clearProperty(FoldWitnessRule.ENFORCE_MISSING_SCRIPT_PROPERTY);
  }

  private static Transaction tx(Map<Integer, byte[]> fields) {
    byte[] body =
        SyntheticTxChain.body(
            List.of(new In(SyntheticConwayChain.filled(32, 0x01), 0)),
            List.of(new Out(SyntheticConwayChain.filled(29, 0x61), 1_000_000L)),
            200_000L,
            fields);
    ByteArrayOutputStream out = new ByteArrayOutputStream();
    out.writeBytes(HexFormat.of().parseHex("84"));
    out.writeBytes(body);
    out.writeBytes(HexFormat.of().parseHex("a0f5f6"));
    return ConwayTx.decodeTransaction(out.toByteArray()).body();
  }

  private static byte[] scriptCredential(byte[] hash) {
    byte[] credential = new byte[CoinUtxoMap.CREDENTIAL_BYTES];
    credential[0] = OutputCredential.SCRIPT;
    System.arraycopy(hash, 0, credential, 1, 28);
    return credential;
  }

  private static WitnessSet withPlutusV2() {
    return new WitnessSet(
        List.of(),
        List.of(),
        List.of(),
        List.of(new WitnessSet.PlutusScript(WitnessSet.PlutusScript.Language.V2, PLUTUS_V2)),
        List.of(),
        List.of(),
        List.of(),
        List.of());
  }

  private static WitnessSet empty() {
    return new WitnessSet(List.of(), List.of());
  }

  private static byte[] suppliedHash() {
    return new WitnessSet.PlutusScript(WitnessSet.PlutusScript.Language.V2, PLUTUS_V2)
        .scriptHash();
  }

  /** (+) The script is in the witness set: accepted, flag on or off, nothing counted. */
  @Test
  void aSuppliedScriptIsAccepted() {
    Transaction tx = tx(Map.of());
    byte[] credential = scriptCredential(suppliedHash());
    long before = FoldWitnessRule.missingScriptWitnesses();
    assertNull(FoldWitnessRule.firstMissing(tx, withPlutusV2(), credential));
    System.setProperty(FoldWitnessRule.ENFORCE_MISSING_SCRIPT_PROPERTY, "true");
    assertNull(FoldWitnessRule.firstMissing(tx, withPlutusV2(), credential));
    assertEquals(before, FoldWitnessRule.missingScriptWitnesses());
  }

  /** (-) Flag on: a spent script nobody supplies is refused as MissingScriptWitnessesUTXOW. */
  @Test
  void anUnsuppliedScriptIsRefusedWhenTheFlagIsOn() {
    Transaction tx = tx(Map.of());
    System.setProperty(FoldWitnessRule.ENFORCE_MISSING_SCRIPT_PROPERTY, "true");
    long before = FoldWitnessRule.missingScriptWitnesses();
    String refused =
        FoldWitnessRule.firstMissing(tx, empty(), scriptCredential(suppliedHash()), false);
    assertNotNull(refused);
    assertTrue(refused.startsWith("MissingScriptWitnessesUTXOW"), refused);
    assertEquals(before + 1, FoldWitnessRule.missingScriptWitnesses());
  }

  /** Regression CN16: default-off, the fold admits the transaction but counts the disagreement. */
  @Test
  void cn16IsCountedAndAdmittedByDefault() {
    Transaction tx = tx(Map.of());
    long before = FoldWitnessRule.missingScriptWitnesses();
    assertNull(FoldWitnessRule.firstMissing(tx, empty(), scriptCredential(suppliedHash())));
    assertEquals(before + 1, FoldWitnessRule.missingScriptWitnesses());
  }

  /** A failed transaction consumes collateral only: no script is judged, even with the flag on. */
  @Test
  void aFailedTransactionIsNotJudgedForScripts() {
    Transaction tx = tx(Map.of());
    System.setProperty(FoldWitnessRule.ENFORCE_MISSING_SCRIPT_PROPERTY, "true");
    long before = FoldWitnessRule.missingScriptWitnesses();
    assertNull(
        FoldWitnessRule.firstMissing(tx, empty(), scriptCredential(suppliedHash()), true));
    assertEquals(before, FoldWitnessRule.missingScriptWitnesses());
  }

  /** A transaction with reference inputs may be supplied by a reference script: not judged. */
  @Test
  void aTransactionWithReferenceInputsIsNotJudged() {
    Transaction tx =
        tx(
            Map.of(
                18,
                SyntheticTxChain.inputList(new In(SyntheticConwayChain.filled(32, 0x02), 0))));
    assertEquals(1, tx.referenceInputs().size());
    System.setProperty(FoldWitnessRule.ENFORCE_MISSING_SCRIPT_PROPERTY, "true");
    long before = FoldWitnessRule.missingScriptWitnesses();
    assertNull(FoldWitnessRule.firstMissing(tx, empty(), scriptCredential(suppliedHash())));
    assertEquals(before, FoldWitnessRule.missingScriptWitnesses());
  }
}
