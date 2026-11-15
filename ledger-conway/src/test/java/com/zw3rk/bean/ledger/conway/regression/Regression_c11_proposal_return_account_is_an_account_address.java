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

import com.zw3rk.bean.ledger.conway.CertState;
import com.zw3rk.bean.ledger.conway.Certificates;
import com.zw3rk.bean.ledger.conway.ConwayBlockBody;
import com.zw3rk.bean.ledger.conway.Credential;
import com.zw3rk.bean.ledger.conway.Governance;
import com.zw3rk.bean.ledger.conway.LedgerValidator;
import com.zw3rk.bean.ledger.conway.MultiAsset;
import com.zw3rk.bean.ledger.conway.ProtocolParams;
import com.zw3rk.bean.ledger.conway.Ratio;
import com.zw3rk.bean.ledger.conway.Transaction;
import com.zw3rk.bean.ledger.conway.UtxoEntry;
import com.zw3rk.bean.ledger.conway.ValidationException;
import com.zw3rk.bean.ledger.conway.WitnessSet;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/**
 * C11: a governance proposal whose deposit-return account is not an account address is refused, and
 * its deposit stays where it was.
 *
 * <p>The rule, cardano-ledger {@code a8202cd7f3}: {@code pProcReturnAddr} is an {@code
 * AccountAddress} ({@code eras/conway/impl/src/Cardano/Ledger/Conway/Governance/
 * Procedures.hs:535-540}), read by {@code fromCborAccountAddress} ({@code
 * libs/cardano-ledger-core/src/Cardano/Ledger/Address.hs:913-916}), whose {@code
 * decodeAccountAddressT} ({@code :938-955}) requires the header to satisfy {@code header .&.
 * 0b11101110 == 0b11100000} ({@code headerIsAccountAddress}, {@code :930-932}), reads the 28-byte
 * credential and then requires the buffer to be consumed. So the account is exactly 29 bytes with
 * header {@code e0}, {@code e1}, {@code f0} or {@code f1}; a transaction that carries anything else
 * does not decode, whatever its {@code is_valid} flag. The relays' {@code
 * cardano-ledger-conway-1.22.1.0} has the same decoder ({@code Address.hs:906-909, :923-925,
 * :931-948}; {@code Procedures.hs:487-492}).
 *
 * <p>bean read the account as a bare byte string. A short or empty one named no credential, so the
 * registration rule ({@code ProposalReturnAccountDoesNotExist}, {@code
 * Conway/Rules/Gov.hs:505-508}) had nothing to look up and stayed silent, conservation still priced
 * the deposit, and the fold tracked no refund for it: the deposit left the UTxO and reached no
 * account and no pot.
 */
final class Regression_c11_proposal_return_account_is_an_account_address {

  private static final int MAINNET = 1;
  private static final int TESTNET = 0;
  private static final long SLOT = 500L * 86_400 + 17;
  private static final long FUNDED = 10_000_000L;
  private static final long GOV_ACTION_DEPOSIT = 3_000_000L;

  private static final Transaction.Input SPENT = input(0x01);
  private static final Transaction.Input COLLATERAL = input(0x02);
  private static final byte[] RETURN_HASH = filled(28, 0x33);

  /** {@code header ‖ RETURN_HASH}, cut or padded to {@code length} bytes. */
  private static byte[] account(int header, int length) {
    byte[] account = new byte[length];
    if (length > 0) {
      Arrays.fill(account, (byte) 0x33);
      account[0] = (byte) header;
    }
    return account;
  }

  /** What upstream's decoder refuses, on a mainnet validator (network nibble 1 where it fits). */
  private static List<byte[]> refusedOnMainnet() {
    return List.of(
        account(0, 0), // empty
        account(0xE1, 1), // the header alone
        account(0xE1, 5), // short
        account(0xE1, 28), // one byte short
        account(0xE1, 30), // one byte long
        account(0x61, 29), // an enterprise address: 29 bytes, the hash is a registered credential
        account(0x01, 29), // a base-address header on 29 bytes
        account(0xE3, 29), // an unused header bit set (0b1110_0011)
        account(0xE9, 29)); // another one (0b1110_1001)
  }

  // ---- the defect ---------------------------------------------------------------------------

  /** (−) Admission: the proposal is refused and nothing is spent. */
  @Test
  void admissionRefusesAProposalWhoseReturnAccountIsNotAnAccountAddress() {
    for (byte[] account : refusedOnMainnet()) {
      LedgerValidator validator = validator(MAINNET);
      assertThrows(
          ValidationException.class,
          () -> validator.applyTransaction(tx(MAINNET, account, false), new WitnessSet(List.of())),
          "return account " + hex(account));
      assertTrue(validator.contains(SPENT), "the deposit stays in the UTxO: " + hex(account));
    }
  }

  /** (−) A followed, phase-2-valid transaction: refused, and its inputs stay unspent. */
  @Test
  void aChainValidProposalWithSuchAReturnAccountIsRefused() {
    for (byte[] account : refusedOnMainnet()) {
      LedgerValidator validator = validator(MAINNET);
      assertThrows(
          ValidationException.class,
          () -> validator.applyBlockTransaction(blockTx(MAINNET, account, true), SLOT),
          "return account " + hex(account));
      assertTrue(validator.contains(SPENT), "the deposit stays in the UTxO: " + hex(account));
    }
  }

  /**
   * (−) A followed, phase-2-invalid transaction: upstream cannot decode it either, so the block is
   * refused before its collateral is taken.
   */
  @Test
  void aChainInvalidProposalWithSuchAReturnAccountIsRefused() {
    for (byte[] account : refusedOnMainnet()) {
      LedgerValidator validator = validator(MAINNET);
      assertThrows(
          ValidationException.class,
          () -> validator.applyBlockTransaction(blockTx(MAINNET, account, false), SLOT),
          "return account " + hex(account));
      assertTrue(validator.contains(COLLATERAL), "no collateral is taken: " + hex(account));
    }
  }

  /** (−) The shape is the decoder's, so it is judged without an expected network too. */
  @Test
  void theShapeIsJudgedWithoutAnExpectedNetwork() {
    for (byte[] account : List.of(account(0, 0), account(0xE1, 5), account(0x61, 29))) {
      LedgerValidator validator = validator(-1);
      assertThrows(
          ValidationException.class,
          () -> validator.applyTransaction(tx(MAINNET, account, false), new WitnessSet(List.of())),
          "return account " + hex(account));
    }
  }

  // ---- the valid neighbours -----------------------------------------------------------------

  /** (+) A registered key or script account of the node's network is accepted on both paths. */
  @Test
  void aProposalReturningToARegisteredAccountAddressIsAccepted() {
    for (int[] c :
        new int[][] {{MAINNET, 0xE1}, {MAINNET, 0xF1}, {TESTNET, 0xE0}, {TESTNET, 0xF0}}) {
      String what = "network " + c[0] + ", account header " + Integer.toHexString(c[1]);

      LedgerValidator admitting = validator(c[0]);
      assertDoesNotThrow(
          () ->
              admitting.applyTransaction(
                  tx(c[0], account(c[1], 29), false), new WitnessSet(List.of())),
          what);
      assertFalse(admitting.contains(SPENT), "the proposal is admitted: " + what);

      LedgerValidator followed = validator(c[0]);
      assertDoesNotThrow(
          () -> followed.applyBlockTransaction(blockTx(c[0], account(c[1], 29), true), SLOT), what);
      assertFalse(followed.contains(SPENT), "the proposal is applied: " + what);
    }
  }

  /** (+) A chain-invalid transaction with a well-formed proposal still takes its collateral. */
  @Test
  void aChainInvalidProposalWithAnAccountAddressTakesItsCollateral() {
    LedgerValidator validator = validator(MAINNET);
    assertDoesNotThrow(
        () -> validator.applyBlockTransaction(blockTx(MAINNET, account(0xE1, 29), false), SLOT));
    assertTrue(validator.contains(SPENT), "a chain-invalid transaction spends its collateral only");
    assertFalse(validator.contains(COLLATERAL));
  }

  // ---- fixtures --------------------------------------------------------------------------------

  /** Both credentials the 28 bytes of {@link #RETURN_HASH} can name are registered. */
  private static LedgerValidator validator(int networkId) {
    Map<Transaction.Input, UtxoEntry> utxo = new HashMap<>();
    utxo.put(SPENT, UtxoEntry.ofCoin(FUNDED));
    utxo.put(COLLATERAL, UtxoEntry.ofCoin(5_000_000L));
    LedgerValidator validator =
        new LedgerValidator(
            utxo,
            new ProtocolParams(
                0,
                0,
                0,
                0,
                0,
                0,
                Ratio.ZERO,
                0,
                0,
                0,
                0,
                0,
                GOV_ACTION_DEPOSIT,
                null,
                Ratio.ZERO,
                Ratio.ZERO,
                0,
                0,
                0,
                0,
                18),
            networkId);
    validator.setCertState(
        CertState.EMPTY
            .registerStakeKey(Credential.keyHash(RETURN_HASH), 2_000_000L)
            .registerStakeKey(Credential.scriptHash(RETURN_HASH), 2_000_000L));
    validator.setEpochOfSlot(slot -> slot / 86_400);
    return validator;
  }

  /** A balanced transaction tabling one info action whose deposit returns to {@code account}. */
  private static Transaction tx(int network, byte[] account, boolean withCollateral) {
    byte[] address = com.zw3rk.bean.testkit.TestAddresses.enterprise(0x55);
    address[0] = (byte) (0x60 | network); // enterprise, key payment
    return new Transaction(
        filled(32, 0x5A),
        List.of(SPENT),
        List.of(
            new Transaction.Output(address, Transaction.Value.ada(FUNDED - GOV_ACTION_DEPOSIT))),
        0,
        0,
        0,
        Certificates.NONE,
        withCollateral
            ? new Transaction.Collateral(List.of(COLLATERAL), null, 0)
            : Transaction.Collateral.NONE,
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
            List.of(
                new Governance.ProposalProcedure(
                    GOV_ACTION_DEPOSIT, account, new Governance.GovAction.InfoAction())),
            Map.of()));
  }

  private static ConwayBlockBody.BlockTransaction blockTx(
      int network, byte[] account, boolean valid) {
    return new ConwayBlockBody.BlockTransaction(
        tx(network, account, true),
        filled(20, 0),
        new WitnessSet(List.of()),
        filled(10, 0),
        null,
        valid);
  }

  private static Transaction.Input input(int fill) {
    return new Transaction.Input(filled(32, fill), 0);
  }

  private static byte[] filled(int n, int b) {
    byte[] a = new byte[n];
    Arrays.fill(a, (byte) b);
    return a;
  }

  private static String hex(byte[] bytes) {
    return bytes.length == 0 ? "(empty)" : java.util.HexFormat.of().formatHex(bytes);
  }
}
