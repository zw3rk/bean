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

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.ledger.conway.Certificates;
import com.zw3rk.bean.ledger.conway.ConwayBlockBody;
import com.zw3rk.bean.ledger.conway.GovStateChecks;
import com.zw3rk.bean.ledger.conway.Governance;
import com.zw3rk.bean.ledger.conway.Governance.GovAction;
import com.zw3rk.bean.ledger.conway.Governance.ProposalProcedure;
import com.zw3rk.bean.ledger.conway.LedgerValidator;
import com.zw3rk.bean.ledger.conway.MultiAsset;
import com.zw3rk.bean.ledger.conway.ProtocolParams;
import com.zw3rk.bean.ledger.conway.Transaction;
import com.zw3rk.bean.ledger.conway.UtxoEntry;
import com.zw3rk.bean.ledger.conway.ValidationException;
import com.zw3rk.bean.ledger.conway.WitnessSet;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.Test;

/**
 * LED9-1: a parameter change is {@code MalformedProposal} when its update is empty or sets a
 * guarded field to 0 — the full {@code ppuWellFormed}, not just keys 8 and 29.
 *
 * <p>The rule, cardano-ledger {@code a8202cd7f3}: GOV runs {@code actionWellFormed} on every
 * proposal ({@code eras/conway/impl/src/Cardano/Ledger/Conway/Rules/Gov.hs:393-399}), which for a
 * {@code ParameterChange} is {@code ppuWellFormed pv ppd} ({@code Conway/PParams.hs:936-956},
 * Dijkstra's at {@code Dijkstra/PParams.hs:1149-1166}): the update must differ from {@code
 * emptyPParamsUpdate}, and the non-zero tests are the ungated keys {@code 2, 3, 4, 6, 22, 23, 28,
 * 29, 30, 31}, key {@code 17} unless protocol major 9, key {@code 8} from major 11, and key {@code
 * 7} from major 12.
 *
 * <p>bean judged only a zero {@code govActionLifetime} (key 29) and, from major 11, a zero {@code
 * nOpt} (key 8): an empty update and a zero size, deposit, collateral percentage, {@code
 * coinsPerUtxoByte} or {@code eMax} were well formed.
 */
final class Regression_led9_1_ppu_well_formed_checks {

  private static final Transaction.Input SPENT = input(0x01);

  /** Ungated zero tests: refused at every Conway and Dijkstra major. */
  private static final int[] UNGATED_ZERO_KEYS = {2, 3, 4, 6, 22, 23, 28, 29, 30, 31};

  // ---- the defect ---------------------------------------------------------------------------

  /** (−) An empty update — definite or indefinite — is malformed at every major. */
  @Test
  void anEmptyUpdateIsRefused() {
    byte[] definiteEmpty = new CborWriter().writeMapHeader(0).toByteArray();
    byte[] indefiniteEmpty = new byte[] {(byte) 0xbf, (byte) 0xff};
    for (int major : new int[] {9, 10, 11, 12}) {
      for (byte[] update : new byte[][] {definiteEmpty, indefiniteEmpty}) {
        assertTrue(
            GovStateChecks.malformedParameterChange(parameterChange(update), major).isPresent(),
            "empty update at major " + major);
      }
    }
  }

  /** (−) A zero on any ungated key is malformed at every major. */
  @Test
  void aZeroOnAnUngatedKeyIsRefused() {
    for (int key : UNGATED_ZERO_KEYS) {
      for (int major : new int[] {9, 10, 11, 12}) {
        assertTrue(
            GovStateChecks.malformedParameterChange(parameterChange(update(key, 0)), major)
                .isPresent(),
            "key " + key + " to 0 at major " + major);
      }
    }
  }

  /** (−) A zero {@code coinsPerUtxoByte} (key 17) is malformed everywhere except major 9. */
  @Test
  void aZeroCoinsPerUtxoByteIsRefusedExceptAtMajorNine() {
    for (int major : new int[] {10, 11, 12}) {
      assertTrue(
          GovStateChecks.malformedParameterChange(parameterChange(update(17, 0)), major)
              .isPresent(),
          "key 17 to 0 at major " + major);
    }
  }

  /**
   * (−) A zero {@code nOpt} (key 8) is malformed from major 11; a zero {@code eMax} (key 7) from
   * 12.
   */
  @Test
  void gatedZeroKeysAreRefusedFromTheirMajor() {
    for (int major : new int[] {11, 12}) {
      assertTrue(
          GovStateChecks.malformedParameterChange(parameterChange(update(8, 0)), major).isPresent(),
          "key 8 to 0 at major " + major);
    }
    assertTrue(
        GovStateChecks.malformedParameterChange(parameterChange(update(7, 0)), 12).isPresent(),
        "key 7 to 0 at major 12");
  }

  /** (−) The zero is found among other fields, whatever their order. */
  @Test
  void aZeroBesideOtherFieldsIsRefused() {
    byte[] zeroLast =
        new CborWriter()
            .writeMapHeader(3)
            .writeUInt(8)
            .writeUInt(500)
            .writeUInt(2)
            .writeUInt(90_112)
            .writeUInt(23)
            .writeUInt(0)
            .toByteArray();
    assertTrue(
        GovStateChecks.malformedParameterChange(parameterChange(zeroLast), 11).isPresent(),
        "collateral percentage 0 after two other fields");
  }

  /**
   * (−) Admission and the block path refuse an empty update and a zeroed size as MalformedProposal.
   */
  @Test
  void admissionAndBlockRefuseAnEmptyUpdateAndAZeroSize() {
    byte[] empty = new CborWriter().writeMapHeader(0).toByteArray();
    for (byte[] update : new byte[][] {empty, update(2, 0)}) {
      assertMalformed(admit(11, update), "admission");
      assertMalformed(follow(11, update), "block");
    }
  }

  // ---- the valid neighbours -----------------------------------------------------------------

  /** (+) Non-zero values on every guarded key are well formed. */
  @Test
  void nonZeroValuesAreAccepted() {
    int[] keys = {2, 3, 4, 6, 7, 8, 17, 22, 23, 28, 29, 30, 31};
    for (int key : keys) {
      for (int major : new int[] {9, 10, 11, 12}) {
        assertFalse(
            GovStateChecks.malformedParameterChange(parameterChange(update(key, 1)), major)
                .isPresent(),
            "key " + key + " to 1 at major " + major);
      }
    }
  }

  /** (+) Below its gate a zero is accepted: key 17 at 9, key 8 at 9/10, key 7 at 9/10/11. */
  @Test
  void aZeroBelowItsGateIsAccepted() {
    assertFalse(
        GovStateChecks.malformedParameterChange(parameterChange(update(17, 0)), 9).isPresent(),
        "key 17 to 0 at major 9");
    for (int major : new int[] {9, 10}) {
      assertFalse(
          GovStateChecks.malformedParameterChange(parameterChange(update(8, 0)), major).isPresent(),
          "key 8 to 0 at major " + major);
    }
    for (int major : new int[] {9, 10, 11}) {
      assertFalse(
          GovStateChecks.malformedParameterChange(parameterChange(update(7, 0)), major).isPresent(),
          "key 7 to 0 at major " + major);
    }
  }

  /** (+) An action that is no parameter change, and admission of a valid update. */
  @Test
  void whatTheRuleDoesNotReadIsAccepted() {
    assertFalse(
        GovStateChecks.malformedParameterChange(new GovAction.InfoAction(), 11).isPresent(),
        "an info action");
    LedgerValidator validator = validator(11);
    assertDoesNotThrow(
        () -> validator.applyTransaction(proposing(parameterChange(update(2, 90_112))), noWits()));
    assertFalse(validator.contains(SPENT), "the proposal is admitted");
  }

  // ---- fixtures --------------------------------------------------------------------------------

  private static ValidationException admit(int major, byte[] update) {
    LedgerValidator validator = validator(major);
    ValidationException refused =
        assertThrows(
            ValidationException.class,
            () -> validator.applyTransaction(proposing(parameterChange(update)), noWits()),
            "admission at major " + major);
    assertTrue(validator.contains(SPENT), "a refused proposal spends nothing");
    return refused;
  }

  private static ValidationException follow(int major, byte[] update) {
    LedgerValidator validator = validator(major);
    ValidationException refused =
        assertThrows(
            ValidationException.class,
            () -> validator.applyBlockTransaction(blockTx(parameterChange(update), true)),
            "block path at major " + major);
    assertTrue(validator.contains(SPENT), "a refused proposal spends nothing");
    return refused;
  }

  private static void assertMalformed(ValidationException refused, String what) {
    assertTrue(
        refused.getMessage().contains("MalformedProposal"), what + ": " + refused.getMessage());
  }

  private static byte[] update(int key, long value) {
    return new CborWriter().writeMapHeader(1).writeUInt(key).writeUInt(value).toByteArray();
  }

  private static GovAction parameterChange(byte[] update) {
    return new GovAction.ParameterChange(Optional.empty(), update, Optional.empty());
  }

  private static LedgerValidator validator(int major) {
    Map<Transaction.Input, UtxoEntry> utxo = new HashMap<>();
    utxo.put(SPENT, UtxoEntry.ofCoin(1_000));
    LedgerValidator validator = new LedgerValidator(utxo, new ProtocolParams(0, 0));
    validator.setProtocolMajor(major);
    return validator;
  }

  private static Transaction proposing(GovAction action) {
    return transaction(action, Transaction.Collateral.NONE);
  }

  private static Transaction transaction(GovAction action, Transaction.Collateral collateral) {
    return new Transaction(
        filled(32, 0x5A),
        List.of(SPENT),
        List.of(new Transaction.Output(com.zw3rk.bean.testkit.TestAddresses.noCredential(), Transaction.Value.ada(1_000))),
        0,
        0,
        0,
        Certificates.NONE,
        collateral,
        List.of(),
        Transaction.ValidityInterval.ALWAYS,
        MultiAsset.EMPTY,
        List.of(),
        -1,
        -1,
        List.of(),
        List.of(),
        List.of(),
        true,
        new Governance.TxGovernance(
            List.of(new ProposalProcedure(0, filled(29, 0xE0), action)), Map.of()));
  }

  private static ConwayBlockBody.BlockTransaction blockTx(GovAction action, boolean valid) {
    return new ConwayBlockBody.BlockTransaction(
        proposing(action), filled(20, 0), noWits(), filled(10, 0), null, valid);
  }

  private static WitnessSet noWits() {
    return new WitnessSet(List.of());
  }

  private static Transaction.Input input(int fill) {
    return new Transaction.Input(filled(32, fill), 0);
  }

  private static byte[] filled(int n, int b) {
    byte[] a = new byte[n];
    Arrays.fill(a, (byte) b);
    return a;
  }
}
