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

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.plutus.uplc.UplcFlatEncoder;
import com.zw3rk.bean.plutus.uplc.UplcParser;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/** ADR-07: an enforced plan compares every declared validity tag with the local verdict. */
final class ScriptValidityTagTest {

  private static byte[] filled(int n, int value) {
    byte[] out = new byte[n];
    Arrays.fill(out, (byte) value);
    return out;
  }

  private static Transaction.Output output(long coin) {
    return new Transaction.Output(filled(29, 0), Transaction.Value.ada(coin));
  }

  private static ConwayBlockBody.BlockTransaction block(
      Transaction tx, WitnessSet witnesses, boolean valid) {
    return new ConwayBlockBody.BlockTransaction(
        tx, new byte[10], witnesses, new byte[] {(byte) 0xa0}, null, valid);
  }

  @Test
  void falseNonPlutusBlockRejectsWhileTrueKeyTransactionRemainsLive() {
    withEnforcement(
        () -> {
          Transaction.Input collateral = new Transaction.Input(filled(32, 1), 0);
          Transaction falseKey =
              new Transaction(
                  filled(32, 2),
                  List.of(),
                  List.of(),
                  0,
                  0,
                  0,
                  Certificates.NONE,
                  new Transaction.Collateral(List.of(collateral), null, 0));
          assertThrows(
              ValidationException.class,
              () ->
                  new LedgerValidator(Map.of(collateral, UtxoEntry.ofCoin(10)))
                      .applyBlockTransaction(block(falseKey, new WitnessSet(List.of()), false)));

          Transaction.Input spent = new Transaction.Input(filled(32, 3), 0);
          Transaction trueKey =
              new Transaction(filled(32, 4), List.of(spent), List.of(output(10)), 0);
          LedgerValidator validator =
              new LedgerValidator(new HashMap<>(Map.of(spent, UtxoEntry.ofCoin(10))));
          assertDoesNotThrow(
              () ->
                  validator.applyBlockTransaction(block(trueKey, new WitnessSet(List.of()), true)));
          assertFalse(validator.contains(spent));
        });
  }

  @Test
  void validPlutusMarkedFalseRejectsButGenuineFailureConsumesCollateral() {
    withEnforcement(
        () -> {
          WitnessSet.PlutusScript pass =
              new WitnessSet.PlutusScript(
                  WitnessSet.PlutusScript.Language.V3,
                  new CborWriter()
                      .writeBytes(
                          UplcFlatEncoder.encode(
                              UplcParser.toDeBruijn(UplcParser.parse("(program 1.0.0 (lam ctx (con unit ())))"))))
                      .toByteArray());
          assertThrows(ValidationException.class, () -> applyFalsePlutus(pass, 10));

          WitnessSet.PlutusScript failing =
              new WitnessSet.PlutusScript(
                  WitnessSet.PlutusScript.Language.V3,
                  new CborWriter()
                      .writeBytes(
                          UplcFlatEncoder.encode(
                              UplcParser.toDeBruijn(UplcParser.parse("(program 1.0.0 (lam ctx (error)))"))))
                      .toByteArray());
          LedgerValidator applied = applyFalsePlutus(failing, 20);
          assertFalse(
              applied.contains(new Transaction.Input(filled(32, 21), 0)),
              "a locally failing Plutus false-tag consumes collateral");
          assertTrue(
              applied.contains(new Transaction.Input(filled(32, 20), 0)),
              "the regular script input remains unspent on phase-2 failure");
        });
  }

  /**
   * M-ISVALID: a standalone submission declaring {@code is_valid=false} is refused whatever the
   * owner gate says.
   *
   * <p>This test previously asserted the opposite — that with {@code ScriptPurposePlan.ENFORCE}
   * cleared the submission was ACCEPTED — and was named {@code
   * standaloneFalseIsRejectedOnlyWhenOwnerGateIsEnabled}. That was the M-ISVALID defect written
   * down as an expectation: because the gate defaults OFF, any peer could submit a script-free tx
   * with the wire bool {@code 0xf4}, have bean admit, re-diffuse and pack it, and at bean's next
   * leader slot the forged body listed that index in {@code invalid_transactions}. Every stock node
   * recomputes the tag, finds the tx valid, and rejects the block — bean self-orphans and the
   * attacker pays nothing, because a rejected block charges no fee.
   *
   * <p>Inverted deliberately, with the owner's approval, rather than quietly: the gate is not a
   * rollout risk here. This binds ADMISSION only, so it cannot reject a canonical block — bean still
   * FOLLOWS blocks carrying {@code is_valid=false} transactions, which is the chain's business, not
   * the mempool's. Upstream refuses the same submission unconditionally
   * ({@code ValidationTagMismatch}), and the invariant was already stated in the comment at {@code
   * Mempool.java:1810-1811}; only the wiring sat behind the gate.
   */
  @Test
  void standaloneFalseIsRejectedWhateverTheOwnerGateSays() {
    byte[] standalone = standalone(false);
    String prior = System.getProperty(ScriptPurposePlan.ENFORCE_PROPERTY);
    try {
      System.clearProperty(ScriptPurposePlan.ENFORCE_PROPERTY);
      Mempool ungated = Mempool.witnessesValid(1 << 20);
      Mempool.Rejected offGate =
          assertInstanceOf(
              Mempool.Rejected.class,
              ungated.admit(standalone),
              "the default posture must refuse a peer-declared is_valid=false (M-ISVALID)");
      assertTrue(offGate.reason().contains("is_valid=false"));

      System.setProperty(ScriptPurposePlan.ENFORCE_PROPERTY, "true");
      Mempool gated = Mempool.witnessesValid(1 << 20);
      Mempool.Rejected rejected = assertInstanceOf(Mempool.Rejected.class, gated.admit(standalone));
      assertTrue(rejected.reason().contains("is_valid=false"));
    } finally {
      restoreProperty(prior);
    }
  }

  private static LedgerValidator applyFalsePlutus(WitnessSet.PlutusScript script, int seed) {
    Transaction.Input regular = new Transaction.Input(filled(32, seed), 0);
    Transaction.Input collateral = new Transaction.Input(filled(32, seed + 1), 0);
    Transaction tx =
        new Transaction(
            filled(32, seed + 2),
            List.of(regular),
            List.of(),
            0,
            0,
            0,
            Certificates.NONE,
            new Transaction.Collateral(List.of(collateral), null, 0));
    WitnessSet witnesses =
        new WitnessSet(
            List.of(),
            List.of(),
            List.of(),
            List.of(),
            List.of(script),
            List.of(),
            List.of(
                new WitnessSet.Redeemer(
                    WitnessSet.Redeemer.Tag.SPEND,
                    0,
                    null,
                    new byte[] {(byte) 0xd8, 0x79, (byte) 0x80},
                    10_000_000,
                    10_000_000)));
    Map<Transaction.Input, UtxoEntry> utxo = new HashMap<>();
    utxo.put(
        regular,
        new UtxoEntry(
            10,
            Credential.scriptHash(script.scriptHash()),
            null,
            MultiAsset.EMPTY,
            null,
            null,
            new Transaction.Output.OutputDatum(null, new byte[] {(byte) 0x80}),
            0));
    utxo.put(collateral, UtxoEntry.ofCoin(10));
    LedgerValidator validator = new LedgerValidator(utxo);
    validator.applyBlockTransaction(block(tx, witnesses, false));
    return validator;
  }

  private static byte[] standalone(boolean valid) {
    CborWriter body = new CborWriter().writeMapHeader(3);
    body.writeUInt(0)
        .writeArrayHeader(1)
        .writeArrayHeader(2)
        .writeBytes(filled(32, 50))
        .writeUInt(0);
    body.writeUInt(1)
        .writeArrayHeader(1)
        .writeArrayHeader(2)
        .writeBytes(com.zw3rk.bean.testkit.TestAddresses.enterprise(0))
        .writeUInt(1);
    body.writeUInt(2).writeUInt(0);
    return new CborWriter()
        .writeArrayHeader(4)
        .writeEncoded(body.toByteArray())
        .writeMapHeader(0)
        .writeBool(valid)
        .writeNull()
        .toByteArray();
  }

  private static void withEnforcement(Runnable body) {
    String prior = System.getProperty(ScriptPurposePlan.ENFORCE_UNRAISED_PROPERTY);
    try {
      System.setProperty(ScriptPurposePlan.ENFORCE_UNRAISED_PROPERTY, "true");
      body.run();
    } finally {
      if (prior == null) {
        System.clearProperty(ScriptPurposePlan.ENFORCE_UNRAISED_PROPERTY);
      } else {
        System.setProperty(ScriptPurposePlan.ENFORCE_UNRAISED_PROPERTY, prior);
      }
    }
  }

  private static void restoreProperty(String value) {
    if (value == null) {
      System.clearProperty(ScriptPurposePlan.ENFORCE_PROPERTY);
    } else {
      System.setProperty(ScriptPurposePlan.ENFORCE_PROPERTY, value);
    }
  }
}
