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
import java.util.OptionalLong;
import org.junit.jupiter.api.Test;

/**
 * C1: the bound on a deregistration refund compares coins as the unsigned 64-bit values they are.
 *
 * <p>A coin is a {@code Word64} on the wire. cardano-ledger {@code a8202cd7f3} decodes it with
 * {@code decodeWord64} ({@code libs/cardano-ledger-core/src/Cardano/Ledger/Coin.hs:108-113}; the
 * relays' {@code cardano-ledger-conway-1.22.1.0}: {@code :106-109}), so a refund of 2^63 reaches
 * the rule as 2^63, and the rule refuses it. {@code
 * eras/conway/impl/src/Cardano/Ledger/Conway/Rules/Deleg.hs:243-275} (the relays: the same lines,
 * the same text):
 *
 * <pre>{@code
 * ConwayUnRegCert stakeCred sMayRefund -> do
 *   let checkInvalidRefund = do                                                -- :245-262
 *         SJust suppliedRefund <- Just sMayRefund
 *         accountState <- mAccountState
 *         let expectedRefund = fromCompact $ accountState ^. depositAccountStateL
 *         guard (suppliedRefund /= expectedRefund)
 *         Just $ ... RefundIncorrectDELEG ...
 *   failOnJust checkInvalidRefund id                                           -- :268
 *   case mAccountState of
 *     Nothing -> failBecause $ injectFailure (StakeKeyNotRegisteredDELEG stakeCred)  -- :272-275
 * }</pre>
 *
 * The recorded deposit is {@code ppKeyDeposit} at registration ({@code :239-242}), so no refund the
 * chain pays exceeds a value that parameter has had. {@code unreg_drep_cert} is the same against
 * {@code drepDeposit} ({@code eras/conway/impl/src/Cardano/Ledger/Conway/Rules/GovCert.hs:234-242};
 * the relays: {@code :237-245}).
 *
 * <p>bean holds a coin in a {@code long}. Where it has no record of the deposit it falls back to
 * {@code refund <= parameter}, and that comparison was signed: a refund in [2^63, 2^64) reads as a
 * negative {@code long} and passed, while value conservation counted its unsigned magnitude as
 * consumed.
 */
final class Regression_c1_refund_bound_is_unsigned {

  private static final long KEY_DEPOSIT = 2_000_000L;
  private static final long DREP_DEPOSIT = 500_000_000L;
  private static final long INPUT = 11_000_000L;

  /** 2^63 as the {@code long} that carries it. */
  private static final long TWO_POW_63 = Long.MIN_VALUE;

  private static final long TWO_POW_62 = 1L << 62;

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

  /**
   * A validator over one funded input and an empty certificate state: it has no record of any
   * credential's deposit, so every refund is judged by the parameter bound.
   */
  private static LedgerValidator validator(Transaction.Input spent, ProtocolParams pparams) {
    Map<Transaction.Input, UtxoEntry> utxo = new HashMap<>();
    utxo.put(spent, UtxoEntry.ofCoin(INPUT));
    LedgerValidator v = new LedgerValidator(utxo, pparams);
    v.setCertState(CertState.EMPTY);
    return v;
  }

  private static Transaction.Output output(long coin) {
    return new Transaction.Output(com.zw3rk.bean.testkit.TestAddresses.enterprise(0x00), Transaction.Value.ada(coin));
  }

  private static Transaction tx(
      int seed,
      Transaction.Input spent,
      List<Transaction.Output> outputs,
      long fee,
      Certificates c) {
    return new Transaction(
        Blake2b.hash256(new byte[] {0x1C, (byte) seed}), List.of(spent), outputs, fee, 0, 0, c);
  }

  /**
   * The certificates of a Conway body whose key 4 holds the one certificate {@code (tag, [0,
   * keyhash], refund)}, as {@code ConwayTx} decodes them. {@code tag} is 8 or 17.
   */
  private static Certificates decodedUnreg(int tag, byte[] keyHash, long refund) {
    byte[] body =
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
            .writeArrayHeader(1)
            .writeArrayHeader(3)
            .writeUInt(tag)
            .writeArrayHeader(2)
            .writeUInt(0)
            .writeBytes(keyHash)
            .writeUInt(refund) // the full unsigned argument: 2^63 is 1b 80 00 00 00 00 00 00 00
            .toByteArray();
    return ConwayTx.decodeBody(body, false).certificates();
  }

  // ---------------------------------------------------------------------------------------------
  // (−) a refund of 2^63 and above
  // ---------------------------------------------------------------------------------------------

  /**
   * (−) The finding's shape: {@code (8, cred, 2^63)} for a credential the state has no record of,
   * two outputs of 2^62 and a fee equal to the input. Consumed and produced are both {@code input +
   * 2^63}, so conservation cannot refuse it. {@code Deleg.hs:245-262, :272-275}.
   */
  @Test
  void aStakeRefundOfTwoToThe63IsRefusedAtAdmission() {
    Certificates certs = decodedUnreg(8, filled(28, 0x31), TWO_POW_63);
    assertEquals(
        List.of(
            new Cert.UnRegStaking(
                Credential.keyHash(filled(28, 0x31)), OptionalLong.of(TWO_POW_63))),
        certs.certs(),
        "the decoder keeps the coin's 64 bits");
    Transaction.Input spent = new Transaction.Input(filled(32, 0x01), 0);
    Transaction t = tx(1, spent, List.of(output(TWO_POW_62), output(TWO_POW_62)), INPUT, certs);

    ValidationException refused =
        assertThrows(
            ValidationException.class,
            () -> validator(spent, PP_KEY).applyTransaction(t, new WitnessSet(List.of())),
            "2^63 is above every keyDeposit a registration can have recorded");
    assertTrue(
        refused.getMessage().contains("refund"),
        "the refusal names the refund: " + refused.getMessage());
  }

  /** (−) The same transaction in a block: the chain-valid arm runs the same bound. */
  @Test
  void aStakeRefundOfTwoToThe63IsRefusedAtBlockApply() {
    Transaction.Input spent = new Transaction.Input(filled(32, 0x02), 0);
    Transaction t =
        tx(
            2,
            spent,
            List.of(output(TWO_POW_62), output(TWO_POW_62)),
            INPUT,
            decodedUnreg(8, filled(28, 0x32), TWO_POW_63));
    ConwayBlockBody.BlockTransaction bt =
        new ConwayBlockBody.BlockTransaction(
            t, filled(10, 0), new WitnessSet(List.of()), filled(10, 0), null, true);

    LedgerValidator v = validator(spent, PP_KEY);
    v.beginBlock();
    assertThrows(ValidationException.class, () -> v.applyBlockTransaction(bt));
  }

  /** (−) The top of the range: {@code 2^64 - 1}, the {@code long} −1. */
  @Test
  void aStakeRefundOfTheLargestCoinIsRefused() {
    Transaction.Input spent = new Transaction.Input(filled(32, 0x03), 0);
    // consumed = 11 ADA + (2^64 - 1); produced = 3 * 2^62 + (2^62 - 1) + fee 11 ADA.
    Transaction t =
        tx(
            3,
            spent,
            List.of(
                output(TWO_POW_62), output(TWO_POW_62), output(TWO_POW_62), output(TWO_POW_62 - 1)),
            INPUT,
            decodedUnreg(8, filled(28, 0x33), -1L));

    assertThrows(
        ValidationException.class,
        () -> validator(spent, PP_KEY).applyTransaction(t, new WitnessSet(List.of())));
  }

  /**
   * (−) The DRep twin: {@code (17, drep, 2^63)} for a DRep the state has no record of. {@code
   * GovCert.hs:234-242}.
   */
  @Test
  void aDRepRefundOfTwoToThe63IsRefused() {
    Transaction.Input spent = new Transaction.Input(filled(32, 0x04), 0);
    Transaction t =
        tx(
            4,
            spent,
            List.of(output(TWO_POW_62), output(TWO_POW_62)),
            INPUT,
            decodedUnreg(17, filled(28, 0x34), TWO_POW_63));

    ValidationException refused =
        assertThrows(
            ValidationException.class,
            () -> validator(spent, PP_DREP).applyTransaction(t, new WitnessSet(List.of())));
    assertTrue(
        refused.getMessage().contains("refund"),
        "the refusal names the refund: " + refused.getMessage());
  }

  // ---------------------------------------------------------------------------------------------
  // (+) the valid neighbours: the bound stays inclusive and one-sided
  // ---------------------------------------------------------------------------------------------

  /** (+) {@code refund == keyDeposit}, the ordinary deregistration, with no record to compare. */
  @Test
  void aStakeRefundEqualToTheKeyDepositStillApplies() {
    Transaction.Input spent = new Transaction.Input(filled(32, 0x05), 0);
    // in 11 + refund 2 == out 12 + fee 1.
    Transaction t =
        tx(
            5,
            spent,
            List.of(output(INPUT + KEY_DEPOSIT - 1_000_000)),
            1_000_000,
            decodedUnreg(8, filled(28, 0x35), KEY_DEPOSIT));

    assertDoesNotThrow(
        () -> validator(spent, PP_KEY).applyTransaction(t, new WitnessSet(List.of())));
  }

  /** (+) A refund below the parameter: the deposit was raised since the registration. */
  @Test
  void aStakeRefundBelowTheKeyDepositStillApplies() {
    Transaction.Input spent = new Transaction.Input(filled(32, 0x06), 0);
    // in 11 + refund 1 == out 11 + fee 1.
    Transaction t =
        tx(
            6,
            spent,
            List.of(output(INPUT)),
            1_000_000,
            decodedUnreg(8, filled(28, 0x36), KEY_DEPOSIT / 2));

    assertDoesNotThrow(
        () -> validator(spent, PP_KEY).applyTransaction(t, new WitnessSet(List.of())));
  }

  /** (+) {@code refund == drepDeposit} for a DRep with no record. */
  @Test
  void aDRepRefundEqualToTheDRepDepositStillApplies() {
    Transaction.Input spent = new Transaction.Input(filled(32, 0x07), 0);
    // in 11 + refund 500 == out 510 + fee 1.
    Transaction t =
        tx(
            7,
            spent,
            List.of(output(INPUT + DREP_DEPOSIT - 1_000_000)),
            1_000_000,
            decodedUnreg(17, filled(28, 0x37), DREP_DEPOSIT));

    assertDoesNotThrow(
        () -> validator(spent, PP_DREP).applyTransaction(t, new WitnessSet(List.of())));
  }
}
