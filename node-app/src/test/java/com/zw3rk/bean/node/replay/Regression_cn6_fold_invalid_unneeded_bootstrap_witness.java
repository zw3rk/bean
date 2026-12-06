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

import com.zw3rk.bean.crypto.Ed25519;
import com.zw3rk.bean.ledger.conway.ConwayTx;
import com.zw3rk.bean.ledger.conway.Transaction;
import com.zw3rk.bean.ledger.conway.WitnessSet;
import com.zw3rk.bean.node.sync.SyntheticConwayChain;
import com.zw3rk.bean.node.sync.SyntheticTxChain;
import com.zw3rk.bean.node.sync.SyntheticTxChain.In;
import com.zw3rk.bean.node.sync.SyntheticTxChain.Key;
import com.zw3rk.bean.node.sync.SyntheticTxChain.Out;
import java.io.ByteArrayOutputStream;
import java.util.HexFormat;
import java.util.List;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

/**
 * CN6 (OWNER 2026-12-06, count-first, default-off): the ledger fails every invalid witness with
 * {@code InvalidWitnessesUTXOW} before the needed check; the fold took a transaction whose
 * bootstrap witness does not verify when no consumed output needs its root. The fold now COUNTS it always and
 * refuses it only under {@value FoldWitnessRule#ENFORCE_INVALID_BOOTSTRAP_PROPERTY}.
 */
final class Regression_cn6_fold_invalid_unneeded_bootstrap_witness {

  private static final Key BYRON_OWNER = Key.of(0x41);
  private static final byte[] CHAIN_CODE = SyntheticConwayChain.filled(32, 0x42);
  private static final byte[] NO_ATTRIBUTES = {(byte) 0xa0};

  @AfterEach
  void clear() {
    System.clearProperty(FoldWitnessRule.ENFORCE_INVALID_BOOTSTRAP_PROPERTY);
  }

  /** A transaction that consumes nothing the fold judges (no credentials are passed). */
  private static Transaction tx() {
    byte[] body =
        SyntheticTxChain.body(
            List.of(new In(SyntheticConwayChain.filled(32, 0x01), 0)),
            List.of(new Out(SyntheticConwayChain.filled(29, 0x61), 1_000_000L)),
            200_000L);
    ByteArrayOutputStream out = new ByteArrayOutputStream();
    out.writeBytes(HexFormat.of().parseHex("84"));
    out.writeBytes(body);
    out.writeBytes(HexFormat.of().parseHex("a0f5f6"));
    return ConwayTx.decodeTransaction(out.toByteArray()).body();
  }

  private static WitnessSet bootstrap(Transaction tx, boolean validSignature) {
    byte[] signature =
        validSignature ? Ed25519.sign(BYRON_OWNER.secret(), tx.txId()) : new byte[64];
    return new WitnessSet(
        List.of(),
        List.of(
            new WitnessSet.BootstrapWitness.Valid(
                BYRON_OWNER.vkey(), signature, CHAIN_CODE, NO_ATTRIBUTES)),
        List.of(),
        List.of(),
        List.of(),
        List.of(),
        List.of(),
        List.of());
  }

  /** (+) A verifying bootstrap witness is not a divergence, flag on or off. */
  @Test
  void aValidBootstrapWitnessIsAccepted() {
    Transaction tx = tx();
    long before = FoldWitnessRule.invalidUnneededBootstrapWitnesses();
    assertNull(FoldWitnessRule.firstMissing(tx, bootstrap(tx, true), new byte[0]));
    System.setProperty(FoldWitnessRule.ENFORCE_INVALID_BOOTSTRAP_PROPERTY, "true");
    assertNull(FoldWitnessRule.firstMissing(tx, bootstrap(tx, true), new byte[0]));
    assertEquals(before, FoldWitnessRule.invalidUnneededBootstrapWitnesses());
  }

  /** (-) Flag on: an unneeded invalid bootstrap witness is refused as InvalidWitnessesUTXOW. */
  @Test
  void anInvalidUnneededBootstrapWitnessIsRefusedWhenTheFlagIsOn() {
    Transaction tx = tx();
    System.setProperty(FoldWitnessRule.ENFORCE_INVALID_BOOTSTRAP_PROPERTY, "true");
    long before = FoldWitnessRule.invalidUnneededBootstrapWitnesses();
    String refused = FoldWitnessRule.firstMissing(tx, bootstrap(tx, false), new byte[0]);
    assertNotNull(refused);
    assertTrue(refused.startsWith("InvalidWitnessesUTXOW"), refused);
    assertEquals(before + 1, FoldWitnessRule.invalidUnneededBootstrapWitnesses());
  }

  /** Regression CN6: default-off, the fold takes the transaction but counts the disagreement. */
  @Test
  void cn6IsCountedAndAcceptedByDefault() {
    Transaction tx = tx();
    long before = FoldWitnessRule.invalidUnneededBootstrapWitnesses();
    assertNull(FoldWitnessRule.firstMissing(tx, bootstrap(tx, false), new byte[0]));
    assertEquals(before + 1, FoldWitnessRule.invalidUnneededBootstrapWitnesses());
    assertNotNull(FoldWitnessRule.invalidBootstrapWitness(tx, bootstrap(tx, false)));
    assertNull(FoldWitnessRule.invalidBootstrapWitness(tx, bootstrap(tx, true)));
  }
}
