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
package com.zw3rk.bean.ledger.dijkstra.regression;

import static com.zw3rk.bean.ledger.dijkstra.regression.HierarchyWire.FEE;
import static com.zw3rk.bean.ledger.dijkstra.regression.HierarchyWire.PARENT_COIN;
import static com.zw3rk.bean.ledger.dijkstra.regression.HierarchyWire.PARENT_IN;
import static com.zw3rk.bean.ledger.dijkstra.regression.HierarchyWire.SUB_COIN;
import static com.zw3rk.bean.ledger.dijkstra.regression.HierarchyWire.SUB_IN;
import static com.zw3rk.bean.ledger.dijkstra.regression.HierarchyWire.body;
import static com.zw3rk.bean.ledger.dijkstra.regression.HierarchyWire.fee;
import static com.zw3rk.bean.ledger.dijkstra.regression.HierarchyWire.inputs;
import static com.zw3rk.bean.ledger.dijkstra.regression.HierarchyWire.outputs;
import static com.zw3rk.bean.ledger.dijkstra.regression.HierarchyWire.set;
import static com.zw3rk.bean.ledger.dijkstra.regression.HierarchyWire.signed;
import static com.zw3rk.bean.ledger.dijkstra.regression.HierarchyWire.subTransactions;
import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.ledger.conway.Cert;
import com.zw3rk.bean.ledger.conway.CertState;
import com.zw3rk.bean.ledger.conway.Credential;
import com.zw3rk.bean.ledger.conway.GovState;
import com.zw3rk.bean.ledger.conway.LedgerValidator;
import com.zw3rk.bean.ledger.conway.LeiosPrototype;
import com.zw3rk.bean.ledger.conway.MultiAsset;
import com.zw3rk.bean.ledger.conway.ProtocolParams;
import com.zw3rk.bean.ledger.conway.RewardAccountView;
import com.zw3rk.bean.ledger.conway.Transaction;
import com.zw3rk.bean.ledger.conway.TxLevelProjection;
import com.zw3rk.bean.ledger.conway.UtxoEntry;
import com.zw3rk.bean.ledger.conway.ValidationException;
import com.zw3rk.bean.ledger.dijkstra.DijkstraLedgerValidator;
import com.zw3rk.bean.ledger.dijkstra.DijkstraTx;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import org.junit.jupiter.api.Test;

/**
 * T15: from {@code prototype-2026w36} on, a sub-transaction's certificates and governance are
 * applied before the next level and the parent are judged, and they stay applied.
 *
 * <p>The rule, cardano-ledger {@code d93c6546} (the revision the Leios testnet runs) and the pin
 * {@code a8202cd7f3}, which have the same lines:
 *
 * <ul>
 *   <li>{@code eras/dijkstra/impl/src/Cardano/Ledger/Dijkstra/Rules/Ledger.hs:401-467}: SUBLEDGERS
 *       runs first; the parent's ENTITIES (its CERTS) starts from {@code certStateAfterSubLedgers}
 *       ({@code :431-439}) and its GOV from the proposals SUBLEDGERS leaves ({@code :422-425},
 *       {@code :450}); the result is {@code certStateAfterENTITIES};
 *   <li>{@code Rules/SubLedgers.hs:138-140}: the sub levels are a sequential {@code foldM};
 *   <li>{@code Rules/SubLedger.hs:261-301}: each runs SUBENTITIES — withdrawals, then SUBCERTS (one
 *       SUBCERT per certificate, a DELEG, POOL or GOVCERT, {@code Rules/SubCert.hs:186-204}), then
 *       direct deposits ({@code Rules/SubEntities.hs:262-277}) — and SUBGOV under its own id.
 * </ul>
 *
 * {@code cardano-ledger-conway-1.22.1.0}, the relays, runs the parent's Conway LEDGER on the state
 * after SUBLEDGERS ({@code Rules/Ledger.hs:421-424}), whose sub levels run SUBCERTS and SUBGOV in
 * turn ({@code Rules/SubLedger.hs:266-306}): the same application. The w35 ledger {@code f3104f00}
 * discards a valid parent's sub-level certificate state ({@code Rules/Ledger.hs:390}, {@code :414},
 * {@code :455}), which bean does not fold, so a w35 hierarchy keeps being refused.
 *
 * <p>bean refused every hierarchy whose sub-transaction carried a certificate or governance ({@code
 * conwayLevels}), after {@code validate} had admitted it, and judged every level against the state
 * before the transaction.
 */
final class Regression_t15_sub_level_certificates_are_applied {

  private static final long KEY_DEPOSIT = 2_000_000L;
  private static final long DREP_DEPOSIT = 500_000L;
  private static final long GOV_DEPOSIT = 100_000L;
  private static final long DEPOSIT = 700_000L;

  private static final byte[] OTHER_IN = HierarchyWire.filled(32, 0xC3);
  private static final long OTHER_COIN = 4_000_000L;

  /** Deposits priced, every limit off: {@code maxTxSize} 0 is unchecked. */
  private static final ProtocolParams PP = new ProtocolParams(0, 0, KEY_DEPOSIT, 0);

  /** {@code 0xE0 || key hash}: the testnet reward account of the key that signs every level. */
  private static byte[] rewardAccount() {
    byte[] account = new byte[29];
    account[0] = (byte) 0xE0;
    System.arraycopy(HierarchyWire.keyHash(), 0, account, 1, 28);
    return account;
  }

  private static Credential account() {
    return Credential.keyHash(HierarchyWire.keyHash());
  }

  // ---- certificates and governance --------------------------------------------------------------

  /** Key 4 holding {@code certs}. */
  private static HierarchyWire.Field certificates(byte[]... certs) {
    return new HierarchyWire.Field(4, set(certs));
  }

  /** {@code reg_cert} {@code [7, [0, key hash], coin]} of the signing key's account. */
  private static byte[] registration(long deposit) {
    return new CborWriter()
        .writeArrayHeader(3)
        .writeUInt(7)
        .writeEncoded(HierarchyWire.keyHashCredential())
        .writeUInt(deposit)
        .toByteArray();
  }

  /** {@code unreg_cert} {@code [8, [0, key hash], coin]} of the signing key's account. */
  private static byte[] deregistration(long refund) {
    return new CborWriter()
        .writeArrayHeader(3)
        .writeUInt(8)
        .writeEncoded(HierarchyWire.keyHashCredential())
        .writeUInt(refund)
        .toByteArray();
  }

  /** {@code reg_drep_cert} {@code [16, [0, key hash], coin, nil]}: the signing key as a DRep. */
  private static byte[] drepRegistration() {
    return new CborWriter()
        .writeArrayHeader(4)
        .writeUInt(16)
        .writeEncoded(HierarchyWire.keyHashCredential())
        .writeUInt(DREP_DEPOSIT)
        .writeNull()
        .toByteArray();
  }

  /** Key 20: one {@code info_action} proposal returning its deposit to the signing key. */
  private static HierarchyWire.Field infoProposal() {
    byte[] proposal =
        new CborWriter()
            .writeArrayHeader(4)
            .writeUInt(GOV_DEPOSIT)
            .writeBytes(rewardAccount())
            .writeArrayHeader(1)
            .writeUInt(6) // info_action
            .writeArrayHeader(2)
            .writeText("u")
            .writeBytes(HierarchyWire.filled(32, 0x07))
            .toByteArray();
    return new HierarchyWire.Field(
        20, new CborWriter().writeArrayHeader(1).writeEncoded(proposal).toByteArray());
  }

  /** Key 19: the signing key, as a DRep, votes yes on {@code (txId, 0)}. */
  private static HierarchyWire.Field drepVoteOn(byte[] txId) {
    return new HierarchyWire.Field(
        19,
        new CborWriter()
            .writeMapHeader(1)
            .writeArrayHeader(2)
            .writeUInt(2) // drep key hash voter
            .writeBytes(HierarchyWire.keyHash())
            .writeMapHeader(1)
            .writeArrayHeader(2)
            .writeBytes(txId)
            .writeUInt(0)
            .writeArrayHeader(2)
            .writeUInt(1) // yes
            .writeNull()
            .toByteArray());
  }

  /** Key 25: {@code {reward_account => coin}}. */
  private static HierarchyWire.Field directDeposit(long coin) {
    return new HierarchyWire.Field(
        25,
        new CborWriter()
            .writeMapHeader(1)
            .writeBytes(rewardAccount())
            .writeUInt(coin)
            .toByteArray());
  }

  /** Key 5: a withdrawal of {@code coin} from the signing key's account. */
  private static HierarchyWire.Field withdrawal(long coin) {
    return new HierarchyWire.Field(
        5,
        new CborWriter()
            .writeMapHeader(1)
            .writeBytes(rewardAccount())
            .writeUInt(coin)
            .toByteArray());
  }

  // ---- transactions -----------------------------------------------------------------------------

  /** A sub-transaction that registers the signing key's account. */
  private static byte[] subRegistering() {
    return signed(
        body(
            inputs(SUB_IN),
            outputs(SUB_COIN - KEY_DEPOSIT),
            certificates(registration(KEY_DEPOSIT))));
  }

  /** A parent over {@code sub} that moves its own input and carries {@code extra}. */
  private static byte[] parentOver(byte[] sub, long outputDelta, HierarchyWire.Field... extra) {
    List<HierarchyWire.Field> fields = new ArrayList<>();
    fields.add(inputs(PARENT_IN));
    fields.add(outputs(PARENT_COIN - FEE + outputDelta));
    fields.add(fee(FEE));
    fields.addAll(List.of(extra));
    fields.add(subTransactions(sub));
    return signed(body(fields.toArray(HierarchyWire.Field[]::new)));
  }

  /**
   * A hierarchy whose sub-transaction registers the signing key as a DRep and tables an info
   * action, and whose parent votes on that action as that DRep.
   */
  private static byte[] parentVotesOnTheSubLevelsProposal() {
    byte[] subBody =
        body(
            inputs(SUB_IN),
            outputs(SUB_COIN - DREP_DEPOSIT - GOV_DEPOSIT),
            certificates(drepRegistration()),
            infoProposal());
    return parentOver(
        signed(subBody), 0, drepVoteOn(com.zw3rk.bean.crypto.Blake2b.hash256(subBody)));
  }

  /** A hierarchy whose sub level registers the account and whose parent deregisters it. */
  private static byte[] registeredThenDeregistered(long refund) {
    return parentOver(subRegistering(), refund, certificates(deregistration(refund)));
  }

  /** A single-level transaction that pays {@link #DEPOSIT} into the account. */
  private static byte[] depositing() {
    return signed(
        body(
            inputs(OTHER_IN),
            outputs(OTHER_COIN - FEE - DEPOSIT),
            fee(FEE),
            directDeposit(DEPOSIT)));
  }

  private static DijkstraTx.DecodedTransaction w36(byte[] tx) {
    return DijkstraTx.decodeTransaction(tx, LeiosPrototype.W42);
  }

  // ---- state ------------------------------------------------------------------------------------

  private static Map<Transaction.Input, UtxoEntry> utxo() {
    Map<Transaction.Input, UtxoEntry> utxo = HierarchyWire.utxo();
    utxo.put(
        new Transaction.Input(OTHER_IN, 0), new UtxoEntry(OTHER_COIN, account(), MultiAsset.EMPTY));
    return utxo;
  }

  /** The live accounts: the signing key's account holds 0 when {@code registered}. */
  private static RewardAccountView accounts(boolean registered) {
    return new RewardAccountView() {
      @Override
      public Accounts lookup(Collection<Credential> credentials) {
        Set<Credential> queried = new LinkedHashSet<>(credentials);
        Map<Credential, Long> resolved = new HashMap<>();
        if (registered && queried.contains(account())) {
          resolved.put(account(), 0L);
        }
        return new Accounts(queried, resolved, 1L);
      }

      @Override
      public long accountsVersion() {
        return 1L;
      }
    };
  }

  /** A validator with deposits priced and an empty certificate state. */
  private static DijkstraLedgerValidator pricedValidator() {
    DijkstraLedgerValidator validator =
        new DijkstraLedgerValidator(input -> Optional.ofNullable(utxo().get(input)), PP);
    validator.setCertState(CertState.EMPTY);
    return validator;
  }

  /** A validator that requires every voted action to be tabled, with no action tabled. */
  private static DijkstraLedgerValidator governedValidator() {
    DijkstraLedgerValidator validator = HierarchyWire.validator(utxo());
    validator.setGovState(GovState.seeded(Map.of(), Map.of()));
    validator.requireGovState();
    return validator;
  }

  /** {@code txs} in order as one closure pass, as {@code LedgerHandleTxApplier} drives it. */
  private static void pass(RewardAccountView view, DijkstraTx.DecodedTransaction... txs) {
    List<Transaction> projected = new ArrayList<>();
    for (DijkstraTx.DecodedTransaction tx : txs) {
      projected.addAll(DijkstraLedgerValidator.levelProjections(tx));
    }
    RewardAccountView.Overlay overlay = LedgerValidator.openAccountsPass(view, projected);
    overlay.setWithdrawalPrototype(LeiosPrototype.W42);
    for (DijkstraTx.DecodedTransaction tx : txs) {
      DijkstraLedgerValidator validator = HierarchyWire.validator(utxo());
      validator.pinAccounts(overlay);
      validator.validate(tx);
    }
  }

  // ---- the defect: a sub level's certificates and governance are applied ------------------------

  /** (+) The level projection folds a w36 sub level that registers an account, with its cert. */
  @Test
  void aW36SubLevelCertificateIsProjectedAsALevel() {
    List<TxLevelProjection.TxLevel> levels =
        DijkstraLedgerValidator.conwayLevels(w36(parentOver(subRegistering(), 0)));

    assertEquals(2, levels.size(), "the sub level, then the parent");
    assertInstanceOf(
        Cert.RegStaking.class,
        levels.get(0).tx().certificates().certs().get(0),
        "the sub level carries its registration into the fold");
  }

  /**
   * (+) The parent's GOV starts from the proposals SUBLEDGERS leaves ({@code Rules/Ledger.hs:422},
   * {@code :450}): the parent may vote on the action its sub-transaction tables, as the DRep the
   * sub-transaction registers.
   */
  @Test
  void aParentMayVoteOnTheActionItsSubTransactionTables() {
    assertDoesNotThrow(
        () -> governedValidator().validate(w36(parentVotesOnTheSubLevelsProposal())));
  }

  /**
   * (+) An account a sub level registers is registered for the next transaction of the pass: a
   * deposit into it is accepted ({@code certStateAfterENTITIES} is the LEDGER result, {@code
   * Rules/Ledger.hs:439}, {@code :483}).
   */
  @Test
  void aLaterTransactionOfThePassMayPayIntoAnAccountASubLevelRegistered() {
    assertDoesNotThrow(
        () -> pass(accounts(false), w36(parentOver(subRegistering(), 0)), w36(depositing())));
  }

  /**
   * (−) The parent's CERTS sees the account the sub level registered, with the deposit it recorded:
   * a deregistration must refund exactly that ({@code RefundIncorrectDELEG}, Conway {@code
   * Rules/Deleg.hs:242-259}, which SUBDELEG and DELEG both run).
   */
  @Test
  void aParentRefundingLessThanTheSubLevelRecordedIsRefused() {
    ValidationException refused =
        assertThrows(
            ValidationException.class,
            () -> pricedValidator().validate(w36(registeredThenDeregistered(KEY_DEPOSIT - 1))));
    assertTrue(refused.getMessage().contains("RefundIncorrectDELEG"), refused.getMessage());
  }

  /**
   * (−) The parent's ENTITIES judges its withdrawals against the accounts after SUBLEDGERS ({@code
   * validateWithdrawalsAgainstCurrentAccounts}, {@code Rules/Entities.hs:387-406}): an account its
   * sub-transaction deregistered is missing.
   */
  @Test
  void aParentWithdrawingFromAnAccountItsSubLevelDeregisteredIsRefused() {
    byte[] sub = signed(body(inputs(SUB_IN), outputs(SUB_COIN), certificates(deregistration(0))));
    DijkstraLedgerValidator validator = HierarchyWire.validator(utxo());
    validator.setRewardAccounts(accounts(true));
    assertThrows(
        ValidationException.class,
        () -> validator.validate(w36(parentOver(sub, 0, withdrawal(0)))));
  }

  // ---- the valid neighbours ---------------------------------------------------------------------

  /** (+) The deregistration that refunds what the sub level recorded is accepted. */
  @Test
  void aParentRefundingWhatTheSubLevelRecordedIsAccepted() {
    assertDoesNotThrow(
        () -> pricedValidator().validate(w36(registeredThenDeregistered(KEY_DEPOSIT))));
  }

  /** (−) A vote on an action no level tables is still refused. */
  @Test
  void aVoteOnAnActionNoLevelTablesIsStillRefused() {
    byte[] subBody = body(inputs(SUB_IN), outputs(SUB_COIN));
    byte[] tx = parentOver(signed(subBody), 0, drepVoteOn(HierarchyWire.filled(32, 0x99)));
    ValidationException refused =
        assertThrows(ValidationException.class, () -> governedValidator().validate(w36(tx)));
    assertTrue(refused.getMessage().contains("does not exist"), refused.getMessage());
  }

  /** (−) Without the sub level's registration the deposit is still refused. */
  @Test
  void aDepositIntoAnAccountNobodyRegisteredIsStillRefused() {
    byte[] plainSub = signed(body(inputs(SUB_IN), outputs(SUB_COIN)));
    ValidationException refused =
        assertThrows(
            ValidationException.class,
            () -> pass(accounts(false), w36(parentOver(plainSub, 0)), w36(depositing())));
    assertTrue(refused.getMessage().contains("DirectDepositAccountsMissing"), refused.getMessage());
  }

  /** (−) {@code prototype-2026w35} still refuses to project a sub level's certificate. */
  @Test
  void theW35GenerationStillRefusesASubLevelCertificate() {
    RuntimeException refused =
        assertThrows(
            RuntimeException.class,
            () ->
                DijkstraLedgerValidator.conwayLevels(
                    DijkstraTx.decodeTransaction(
                        parentOver(subRegistering(), 0), LeiosPrototype.NONE)));
    assertTrue(refused.getMessage().contains("certificates/governance"), refused.getMessage());
  }
}
