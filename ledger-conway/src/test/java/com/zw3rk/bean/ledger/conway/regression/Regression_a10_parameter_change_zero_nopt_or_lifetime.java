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
 * A10: a parameter change that sets {@code govActionLifetime} to 0, or {@code nOpt} to 0 from
 * protocol major 11, is refused as {@code MalformedProposal}.
 *
 * <p>The rule, cardano-ledger {@code a8202cd7f3}: GOV runs {@code actionWellFormed} on every
 * proposal ({@code eras/conway/impl/src/Cardano/Ledger/Conway/Rules/Gov.hs:393-399}, called at
 * {@code :501-502}), which for a {@code ParameterChange} is {@code ppuWellFormed pv ppd} ({@code
 * eras/conway/impl/src/Cardano/Ledger/Conway/PParams.hs:936-956}). Among its tests: {@code isValid
 * (/= EpochInterval 0) ppuGovActionLifetimeL} at every version, and {@code pvMajor pv <
 * natVersion @11 || isValid (/= 0) ppuNOptL}. A field the update does not set passes. Dijkstra's
 * instance tests {@code nOpt} at every version of its era ({@code
 * eras/dijkstra/impl/src/Cardano/Ledger/Dijkstra/PParams.hs:895-913}), which is major 12. The
 * relays' {@code cardano-ledger-conway-1.22.1.0} has the same two tests ({@code
 * Conway/PParams.hs:934-954}, {@code Conway/Rules/Gov.hs:404-410}, called at {@code :512-513}).
 *
 * <p>bean read keys 8 and 29 of an update only when it was enacted, with no test, and judged no
 * value of an update when it was proposed.
 */
final class Regression_a10_parameter_change_zero_nopt_or_lifetime {

  private static final int N_OPT = 8;
  private static final int GOV_ACTION_LIFETIME = 29;

  private static final Transaction.Input SPENT = input(0x01);

  // ---- the defect ---------------------------------------------------------------------------

  /** (−) A lifetime of 0 is refused at every Conway and Dijkstra version, on both paths. */
  @Test
  void aZeroGovActionLifetimeIsRefused() {
    for (int major : new int[] {9, 10, 11, 12}) {
      assertMalformed(admit(major, update(GOV_ACTION_LIFETIME, 0)), "admission, major " + major);
      assertMalformed(follow(major, update(GOV_ACTION_LIFETIME, 0)), "block, major " + major);
    }
  }

  /** (−) An {@code nOpt} of 0 is refused from protocol major 11, on both paths. */
  @Test
  void aZeroNOptIsRefusedFromProtocolMajorEleven() {
    for (int major : new int[] {11, 12}) {
      assertMalformed(admit(major, update(N_OPT, 0)), "admission, major " + major);
      assertMalformed(follow(major, update(N_OPT, 0)), "block, major " + major);
    }
  }

  /** (−) The zero is found among the other fields of an update, whatever their order. */
  @Test
  void aZeroBesideOtherFieldsIsRefused() {
    byte[] lifetimeLast =
        new CborWriter()
            .writeMapHeader(3)
            .writeUInt(N_OPT)
            .writeUInt(500)
            .writeUInt(2)
            .writeUInt(90_112)
            .writeUInt(GOV_ACTION_LIFETIME)
            .writeUInt(0)
            .toByteArray();
    assertMalformed(admit(11, lifetimeLast), "lifetime 0 after two other fields");
    byte[] nOptFirst =
        new CborWriter()
            .writeMapHeader(2)
            .writeUInt(N_OPT)
            .writeUInt(0)
            .writeUInt(GOV_ACTION_LIFETIME)
            .writeUInt(6)
            .toByteArray();
    assertMalformed(admit(11, nOptFirst), "nOpt 0 before a good lifetime");
  }

  // ---- the valid neighbours -----------------------------------------------------------------

  /** (+) A lifetime of 1 and an {@code nOpt} of 1 are well formed, on both paths. */
  @Test
  void theSmallestNonZeroValuesAreAccepted() {
    for (int major : new int[] {9, 10, 11, 12}) {
      for (byte[] update :
          List.of(update(GOV_ACTION_LIFETIME, 1), update(N_OPT, 1), update(N_OPT, 500))) {
        LedgerValidator admitting = validator(major);
        assertDoesNotThrow(
            () -> admitting.applyTransaction(proposing(parameterChange(update)), noWits()),
            "admission, major " + major);
        assertFalse(admitting.contains(SPENT), "the proposal is admitted");

        LedgerValidator following = validator(major);
        assertDoesNotThrow(
            () -> following.applyBlockTransaction(blockTx(parameterChange(update), true)),
            "block, major " + major);
        assertFalse(following.contains(SPENT), "the proposal is applied");
      }
    }
  }

  /**
   * (+) Below protocol major 11 a Conway update may set {@code nOpt} to 0: the test is {@code
   * pvMajor pv < natVersion @11 || …}, and a block of majors 9 or 10 that carries such a proposal
   * is one every stock node adopted.
   */
  @Test
  void belowProtocolMajorElevenAZeroNOptIsAccepted() {
    for (int major : new int[] {9, 10}) {
      LedgerValidator admitting = validator(major);
      assertDoesNotThrow(
          () -> admitting.applyTransaction(proposing(parameterChange(update(N_OPT, 0))), noWits()),
          "admission, major " + major);
      LedgerValidator following = validator(major);
      assertDoesNotThrow(
          () -> following.applyBlockTransaction(blockTx(parameterChange(update(N_OPT, 0)), true)),
          "block, major " + major);
    }
  }

  /** (+) An update that sets neither field, and an action that is no parameter change. */
  @Test
  void whatTheRuleDoesNotReadIsAccepted() {
    LedgerValidator other = validator(11);
    assertDoesNotThrow(
        () -> other.applyTransaction(proposing(parameterChange(update(2, 90_112))), noWits()));
    LedgerValidator info = validator(11);
    assertDoesNotThrow(
        () -> info.applyTransaction(proposing(new GovAction.InfoAction()), noWits()));
  }

  /**
   * (+) GOV runs on the phase-2-valid arm of LEDGER only ({@code Conway/Rules/Ledger.hs:377-400}):
   * a chain-invalid transaction's proposal is never judged.
   */
  @Test
  void aChainInvalidTransactionIsNotJudged() {
    Transaction.Input collateral = input(0x02);
    Map<Transaction.Input, UtxoEntry> utxo = new HashMap<>();
    utxo.put(SPENT, UtxoEntry.ofCoin(1_000));
    utxo.put(collateral, UtxoEntry.ofCoin(5_000_000));
    LedgerValidator validator = new LedgerValidator(utxo, new ProtocolParams(0, 0));
    validator.setProtocolMajor(11);
    Transaction tx =
        transaction(
            parameterChange(update(GOV_ACTION_LIFETIME, 0)),
            new Transaction.Collateral(List.of(collateral), null, 0));
    assertDoesNotThrow(
        () ->
            validator.applyBlockTransaction(
                new ConwayBlockBody.BlockTransaction(
                    tx, filled(20, 0), noWits(), filled(10, 0), null, false)));
    assertTrue(validator.contains(SPENT), "a chain-invalid transaction spends its collateral only");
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

  /** A {@code protocol_param_update} that sets {@code key} to {@code value}. */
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

  /** Spends {@link #SPENT} into one output of the same coin and tables {@code action}. */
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
