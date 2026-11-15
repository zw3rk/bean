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
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.crypto.Blake2b;
import com.zw3rk.bean.ledger.conway.Cert;
import com.zw3rk.bean.ledger.conway.CertState;
import com.zw3rk.bean.ledger.conway.Certificates;
import com.zw3rk.bean.ledger.conway.ConwayBlockBody;
import com.zw3rk.bean.ledger.conway.ConwayTx;
import com.zw3rk.bean.ledger.conway.CostModels;
import com.zw3rk.bean.ledger.conway.Credential;
import com.zw3rk.bean.ledger.conway.LedgerValidator;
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
import java.util.Optional;
import java.util.OptionalLong;
import org.junit.jupiter.api.Test;

/**
 * A3: a deregistration is judged against what the earlier certificates of the same transaction
 * left, so one deposit is refunded once.
 *
 * <p>CERTS applies a transaction's certificates in order. cardano-ledger {@code a8202cd7f3}, {@code
 * eras/conway/impl/src/Cardano/Ledger/Conway/Rules/Deleg.hs:243-275} (the relays' {@code
 * cardano-ledger-conway-1.22.1.0}: the same lines, the same text):
 *
 * <pre>{@code
 * ConwayUnRegCert stakeCred sMayRefund -> do                                   -- :243
 *   let (mAccountState, newAccounts) = unregisterConwayAccount stakeCred accounts
 *   ...
 *   case mAccountState of
 *     Nothing -> failBecause $ injectFailure (StakeKeyNotRegisteredDELEG stakeCred)  -- :272-275
 *     Just accountState -> pure $ certState & certDStateL . accountsL .~ newAccounts
 * }</pre>
 *
 * The first deregistration removes the account, so a second one of the same credential finds none
 * and fails, whatever refund it declares and whichever tag spells it. Every earlier era has the
 * same rule ({@code eras/shelley/impl/src/Cardano/Ledger/Shelley/Rules/Deleg.hs:309-321}; the
 * relays: {@code :274-286}). GOVCERT is the same for a DRep ({@code
 * eras/conway/impl/src/Cardano/Ledger/Conway/Rules/GovCert.hs:234-245}; the relays: {@code
 * :237-248}): {@code isJust mDRepState ?! ConwayDRepNotRegistered}, then {@code Map.delete cred}.
 *
 * <p>Two <em>equal</em> certificates do not get that far in Conway: the certificates are an {@code
 * OSet} ({@code eras/conway/impl/src/Cardano/Ledger/Conway/TxBody.hs:130, :197-202}), whose decoder
 * fails on a repeated element ({@code libs/cardano-data/src/Data/OSet/Strict.hs:109-116}, {@code
 * libs/cardano-ledger-binary/src/Cardano/Ledger/Binary/Decoding/Decoder.hs:1043-1076}; the relays:
 * the same lines of {@code TxBody.hs} and {@code Strict.hs}, {@code Decoder.hs:1018-1051}). That
 * comparison is of decoded values, so it also covers two spellings of one certificate.
 *
 * <p>The defect: {@code LedgerValidator.requireCertificateDeposits} judged each deregistration
 * against the record from before the transaction and never noted that an earlier certificate had
 * used it. A second deregistration of the same credential passed the same refund test, the decoder
 * had summed both refunds, and value conservation counted the sum as consumed.
 */
final class Regression_a3_repeated_deregistration_refunds_once {

  private static final long KEY_DEPOSIT = 2_000_000L;
  private static final long DREP_DEPOSIT = 500_000_000L;
  private static final long FEE = 1_000_000L;
  private static final long INPUT = 11_000_000L;

  /** keyDeposit set, drepDeposit unset: the stake arm alone. */
  private static final ProtocolParams PP_KEY = new ProtocolParams(0, 0, KEY_DEPOSIT, 0, 0, 0);

  /** keyDeposit unset, drepDeposit set: the DRep arm alone. */
  private static final ProtocolParams PP_DREP =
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
          0,
          CostModels.EMPTY,
          Ratio.ZERO,
          Ratio.ZERO,
          0,
          0,
          0,
          DREP_DEPOSIT);

  private static byte[] filled(int n, int b) {
    byte[] a = new byte[n];
    Arrays.fill(a, (byte) b);
    return a;
  }

  private static Credential cred(int b) {
    return Credential.keyHash(filled(28, b));
  }

  /** A validator over one funded input and the given certificate state, with no rule armed. */
  private static LedgerValidator validator(
      Transaction.Input spent, ProtocolParams pparams, CertState certState) {
    Map<Transaction.Input, UtxoEntry> utxo = new HashMap<>();
    utxo.put(spent, UtxoEntry.ofCoin(INPUT));
    LedgerValidator v = new LedgerValidator(utxo, pparams);
    v.setCertState(certState);
    return v;
  }

  private static Transaction tx(int seed, Transaction.Input spent, long out, Certificates certs) {
    return new Transaction(
        Blake2b.hash256(new byte[] {0x3A, (byte) seed}),
        List.of(spent),
        List.of(new Transaction.Output(com.zw3rk.bean.testkit.TestAddresses.enterprise(0x00), Transaction.Value.ada(out))),
        FEE,
        0,
        0,
        certs);
  }

  /**
   * The certificates of a Conway body whose key 4 holds {@code copies} copies of {@code (8, [0,
   * keyhash], refund)}, as {@code ConwayTx} decodes them.
   */
  private static Certificates decodedUnregs(byte[] keyHash, long refund, int copies) {
    CborWriter body =
        new CborWriter()
            .writeMapHeader(4)
            .writeUInt(0) // inputs
            .writeArrayHeader(1)
            .writeArrayHeader(2)
            .writeBytes(filled(32, 0x0A))
            .writeUInt(0)
            .writeUInt(1) // outputs
            .writeArrayHeader(1)
            .writeArrayHeader(2)
            .writeBytes(com.zw3rk.bean.testkit.TestAddresses.enterprise(0x10))
            .writeUInt(1_000_000)
            .writeUInt(2) // fee
            .writeUInt(0)
            .writeUInt(4) // certificates
            .writeArrayHeader(copies);
    for (int i = 0; i < copies; i++) {
      body.writeArrayHeader(3)
          .writeUInt(8)
          .writeArrayHeader(2)
          .writeUInt(0)
          .writeBytes(keyHash)
          .writeUInt(refund);
    }
    return ConwayTx.decodeBody(body.toByteArray(), false).certificates();
  }

  private static ConwayBlockBody.BlockTransaction inBlock(Transaction t) {
    return new ConwayBlockBody.BlockTransaction(
        t, filled(10, 0), new WitnessSet(List.of()), filled(10, 0), null, true);
  }

  // ---------------------------------------------------------------------------------------------
  // (−) the second deregistration
  // ---------------------------------------------------------------------------------------------

  /**
   * (−) The finding's shape: two equal {@code (8, cred, 2 ADA)} for a credential whose registration
   * recorded 2 ADA, and an output that takes the refund twice. {@code Deleg.hs:272-275}.
   */
  @Test
  void aRepeatedDeregistrationIsRefusedAtAdmission() {
    Credential c = cred(0x21);
    Certificates certs = decodedUnregs(filled(28, 0x21), KEY_DEPOSIT, 2);
    assertEquals(2, certs.certs().size(), "the decoder keeps both certificates");
    assertEquals(2 * KEY_DEPOSIT, certs.explicitRefunds(), "and sums both refunds");

    Transaction.Input spent = new Transaction.Input(filled(32, 0x01), 0);
    // in 11 + refunds 2 + 2 == out 14 + fee 1: it balances, so conservation cannot refuse it.
    Transaction t = tx(1, spent, INPUT + 2 * KEY_DEPOSIT - FEE, certs);

    ValidationException refused =
        assertThrows(
            ValidationException.class,
            () ->
                validator(spent, PP_KEY, CertState.EMPTY.registerStakeKey(c, KEY_DEPOSIT))
                    .applyTransaction(t, new WitnessSet(List.of())),
            "the first certificate deregistered the credential; the second has no account left");
    assertTrue(
        refused.getMessage().contains("StakeKeyNotRegisteredDELEG"),
        "the refusal names the rule: " + refused.getMessage());
  }

  /** (−) The same transaction in a block: the chain-valid arm runs the same rule. */
  @Test
  void aRepeatedDeregistrationIsRefusedAtBlockApply() {
    Credential c = cred(0x22);
    Transaction.Input spent = new Transaction.Input(filled(32, 0x02), 0);
    Transaction t =
        tx(
            2,
            spent,
            INPUT + 2 * KEY_DEPOSIT - FEE,
            decodedUnregs(filled(28, 0x22), KEY_DEPOSIT, 2));

    LedgerValidator v = validator(spent, PP_KEY, CertState.EMPTY.registerStakeKey(c, KEY_DEPOSIT));
    v.beginBlock();
    assertThrows(ValidationException.class, () -> v.applyBlockTransaction(inBlock(t)));
  }

  /**
   * (−) The rule is about the credential, not about equal certificates: {@code (8, cred, 2 ADA)}
   * then {@code (1, cred)} are two different certificates, and the second is refused the same way.
   * Conservation prices the tag-1 refund at {@code keyDeposit}, so this pair also took the deposit
   * twice.
   */
  @Test
  void aDeregistrationSpelledWithTheOtherTagIsStillTheSecondOne() {
    Credential c = cred(0x23);
    Certificates certs =
        new Certificates(
            0,
            1,
            false,
            0,
            KEY_DEPOSIT,
            List.of(
                new Cert.UnRegStaking(c, OptionalLong.of(KEY_DEPOSIT)),
                new Cert.UnRegStaking(c, OptionalLong.empty())));
    Transaction.Input spent = new Transaction.Input(filled(32, 0x03), 0);
    Transaction t = tx(3, spent, INPUT + 2 * KEY_DEPOSIT - FEE, certs);

    assertThrows(
        ValidationException.class,
        () ->
            validator(spent, PP_KEY, CertState.EMPTY.registerStakeKey(c, KEY_DEPOSIT))
                .applyTransaction(t, new WitnessSet(List.of())));
  }

  /**
   * (−) The DRep twin: two {@code (17, drep, 500 ADA)} for a DRep whose registration recorded 500
   * ADA. {@code GovCert.hs:241} ({@code ConwayDRepNotRegistered}) after the {@code Map.delete} of
   * {@code :245}.
   */
  @Test
  void aRepeatedDRepDeregistrationIsRefused() {
    Credential d = cred(0x24);
    Certificates certs =
        new Certificates(
            0,
            0,
            false,
            0,
            2 * DREP_DEPOSIT,
            List.of(new Cert.UnRegDRep(d, DREP_DEPOSIT), new Cert.UnRegDRep(d, DREP_DEPOSIT)));
    Transaction.Input spent = new Transaction.Input(filled(32, 0x04), 0);
    // in 11 + refunds 500 + 500 == out 1010 + fee 1.
    Transaction t = tx(4, spent, INPUT + 2 * DREP_DEPOSIT - FEE, certs);

    ValidationException refused =
        assertThrows(
            ValidationException.class,
            () ->
                validator(spent, PP_DREP, CertState.EMPTY.registerDRep(d, DREP_DEPOSIT))
                    .applyTransaction(t, new WitnessSet(List.of())));
    assertTrue(
        refused.getMessage().contains("ConwayDRepNotRegistered"),
        "the refusal names the rule: " + refused.getMessage());
  }

  // ---------------------------------------------------------------------------------------------
  // (+) the valid neighbours
  // ---------------------------------------------------------------------------------------------

  /** (+) One deregistration refunding what the registration recorded. */
  @Test
  void aSingleDeregistrationStillApplies() {
    Credential c = cred(0x25);
    Transaction.Input spent = new Transaction.Input(filled(32, 0x05), 0);
    // in 11 + refund 2 == out 12 + fee 1.
    Transaction t =
        tx(5, spent, INPUT + KEY_DEPOSIT - FEE, decodedUnregs(filled(28, 0x25), KEY_DEPOSIT, 1));

    assertDoesNotThrow(
        () ->
            validator(spent, PP_KEY, CertState.EMPTY.registerStakeKey(c, KEY_DEPOSIT))
                .applyTransaction(t, new WitnessSet(List.of())));
  }

  /**
   * (+) Deregister, register again, deregister again, in one transaction. The account exists at
   * each deregistration, so both stand: the first refunds the 4 ADA its old registration recorded,
   * the second the 2 ADA this transaction's registration paid ({@code Deleg.hs:236-242}).
   */
  @Test
  void aDeregistrationAfterARegistrationInBetweenStillApplies() {
    Credential c = cred(0x26);
    long recorded = 2 * KEY_DEPOSIT; // registered before a decrease of the parameter
    Certificates certs =
        new Certificates(
            0,
            0,
            false,
            KEY_DEPOSIT,
            recorded + KEY_DEPOSIT,
            List.of(
                new Cert.UnRegStaking(c, OptionalLong.of(recorded)),
                new Cert.RegStaking(c, OptionalLong.of(KEY_DEPOSIT)),
                new Cert.UnRegStaking(c, OptionalLong.of(KEY_DEPOSIT))));
    Transaction.Input spent = new Transaction.Input(filled(32, 0x06), 0);
    // in 11 + refunds 4 + 2 == out 14 + fee 1 + deposit 2.
    Transaction t = tx(6, spent, INPUT + recorded - FEE, certs);

    assertDoesNotThrow(
        () ->
            validator(spent, PP_KEY, CertState.EMPTY.registerStakeKey(c, recorded))
                .applyTransaction(t, new WitnessSet(List.of())));
  }

  /** (+) The same round trip for a DRep ({@code GovCert.hs:210-233} registers it again). */
  @Test
  void aDRepDeregistrationAfterARegistrationInBetweenStillApplies() {
    Credential d = cred(0x27);
    long recorded = 2 * DREP_DEPOSIT;
    Certificates certs =
        new Certificates(
            0,
            0,
            false,
            DREP_DEPOSIT,
            recorded + DREP_DEPOSIT,
            List.of(
                new Cert.UnRegDRep(d, recorded),
                new Cert.RegDRep(d, DREP_DEPOSIT, Optional.empty()),
                new Cert.UnRegDRep(d, DREP_DEPOSIT)));
    Transaction.Input spent = new Transaction.Input(filled(32, 0x07), 0);
    // in 11 + refunds 1000 + 500 == out 1010 + fee 1 + deposit 500.
    Transaction t = tx(7, spent, INPUT + recorded - FEE, certs);

    assertDoesNotThrow(
        () ->
            validator(spent, PP_DREP, CertState.EMPTY.registerDRep(d, recorded))
                .applyTransaction(t, new WitnessSet(List.of())));
  }
}
