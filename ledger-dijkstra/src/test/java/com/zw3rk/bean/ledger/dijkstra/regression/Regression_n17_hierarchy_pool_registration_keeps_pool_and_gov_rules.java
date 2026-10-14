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
import static com.zw3rk.bean.ledger.dijkstra.regression.HierarchyWire.PARENT_IN;
import static com.zw3rk.bean.ledger.dijkstra.regression.HierarchyWire.SUB_COIN;
import static com.zw3rk.bean.ledger.dijkstra.regression.HierarchyWire.SUB_IN;
import static com.zw3rk.bean.ledger.dijkstra.regression.HierarchyWire.body;
import static com.zw3rk.bean.ledger.dijkstra.regression.HierarchyWire.fee;
import static com.zw3rk.bean.ledger.dijkstra.regression.HierarchyWire.filled;
import static com.zw3rk.bean.ledger.dijkstra.regression.HierarchyWire.inputs;
import static com.zw3rk.bean.ledger.dijkstra.regression.HierarchyWire.keyHash;
import static com.zw3rk.bean.ledger.dijkstra.regression.HierarchyWire.outputs;
import static com.zw3rk.bean.ledger.dijkstra.regression.HierarchyWire.set;
import static com.zw3rk.bean.ledger.dijkstra.regression.HierarchyWire.signed;
import static com.zw3rk.bean.ledger.dijkstra.regression.HierarchyWire.subBody;
import static com.zw3rk.bean.ledger.dijkstra.regression.HierarchyWire.subTransactions;
import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.ledger.conway.ConwayApplyTxErr;
import com.zw3rk.bean.ledger.conway.CostModels;
import com.zw3rk.bean.ledger.conway.Credential;
import com.zw3rk.bean.ledger.conway.MultiAsset;
import com.zw3rk.bean.ledger.conway.ProtocolParams;
import com.zw3rk.bean.ledger.conway.Ratio;
import com.zw3rk.bean.ledger.conway.Transaction;
import com.zw3rk.bean.ledger.conway.UtxoEntry;
import com.zw3rk.bean.ledger.conway.ValidationException;
import com.zw3rk.bean.ledger.dijkstra.DijkstraLedgerValidator;
import com.zw3rk.bean.ledger.dijkstra.DijkstraTx;
import com.zw3rk.bean.ledger.dijkstra.regression.HierarchyWire.Field;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.Test;

/**
 * N17: the parent of a hierarchy that registers a pool is still held to the pool's VRF-key rule and
 * to the proposal rules.
 *
 * <p>The rules, cardano-ledger {@code a8202cd7f3}. The top-level LEDGER runs CERTS (inside
 * ENTITIES) and GOV on the top transaction whether or not it carries sub-transactions ({@code
 * eras/dijkstra/impl/src/Cardano/Ledger/Dijkstra/Rules/Ledger.hs:430-461}):
 *
 * <ul>
 *   <li>POOL refuses a registration whose VRF key hash another pool holds, {@code
 *       VRFKeyHashAlreadyRegistered} ({@code
 *       eras/shelley/impl/src/Cardano/Ledger/Shelley/Rules/Pool.hs:265-267}, from protocol major
 *       11);
 *   <li>GOV refuses a proposal whose deposit is not {@code govActionDeposit}, {@code
 *       ProposalDepositIncorrect} ({@code
 *       eras/conway/impl/src/Cardano/Ledger/Conway/Rules/Gov.hs:523-526}), and a treasury
 *       withdrawal that sums to zero, {@code ZeroTreasuryWithdrawals} ({@code :550}).
 * </ul>
 *
 * The relays' {@code cardano-ledger-conway-1.22.1.0} runs Conway's LEDGER on the top transaction
 * after its sub-transactions ({@code Dijkstra/Rules/Ledger.hs:421-424}), with the same three rules
 * ({@code Shelley/Rules/Pool.hs:269-271}, {@code Conway/Rules/Gov.hs:534-537}, {@code :562}).
 *
 * <p>bean ran these rules for a level without a pool registration and skipped all of them for a
 * level with one, because the seam that runs them also conserves value for that single level.
 *
 * <p>The validator has no registered-pool set, so the hierarchy's value is held to the lower bound
 * ({@code consumed >= produced}) and the parent simply leaves the pool deposit unspent.
 */
final class Regression_n17_hierarchy_pool_registration_keeps_pool_and_gov_rules {

  private static final long PARENT_COIN = 2_000_000_000L;
  private static final long POOL_DEPOSIT = 500_000_000L;
  private static final long GOV_ACTION_DEPOSIT = 100_000_000L;
  private static final byte[] VRF_KEY_HASH = filled(32, 0x72);

  /** {@code poolDeposit} and {@code govActionDeposit} set; no fee or size rule engaged. */
  private static final ProtocolParams PP =
      new ProtocolParams(
          0,
          0,
          2_000_000L,
          POOL_DEPOSIT,
          0,
          0,
          Ratio.ZERO,
          0,
          0,
          0,
          0,
          0,
          GOV_ACTION_DEPOSIT,
          CostModels.EMPTY,
          Ratio.ZERO,
          Ratio.ZERO);

  /** {@code 0xE0 || keyHash}: the reward account of the key that signs every level. */
  private static byte[] rewardAccount() {
    byte[] account = new byte[29];
    account[0] = (byte) 0xE0;
    System.arraycopy(keyHash(), 0, account, 1, 28);
    return account;
  }

  /** {@code pool_registration} (tag 3) of the pool the signing key operates. */
  private static byte[] poolRegistration() {
    return new CborWriter()
        .writeArrayHeader(10)
        .writeUInt(3)
        .writeBytes(keyHash()) // operator
        .writeBytes(VRF_KEY_HASH)
        .writeUInt(0) // pledge
        .writeUInt(0) // cost
        .writeTag(30)
        .writeArrayHeader(2)
        .writeUInt(1)
        .writeUInt(1) // margin 1/1
        .writeBytes(rewardAccount())
        .writeTag(258)
        .writeArrayHeader(0) // owners
        .writeArrayHeader(0) // relays
        .writeNull() // metadata
        .toByteArray();
  }

  /** {@code [deposit, reward_account, gov_action, anchor]}. */
  private static byte[] proposal(long deposit, byte[] govAction) {
    return new CborWriter()
        .writeArrayHeader(4)
        .writeUInt(deposit)
        .writeBytes(rewardAccount())
        .writeEncoded(govAction)
        .writeArrayHeader(2)
        .writeText("u")
        .writeBytes(filled(32, 0x07))
        .toByteArray();
  }

  /** {@code info_action = [6]}. */
  private static byte[] infoAction() {
    return new CborWriter().writeArrayHeader(1).writeUInt(6).toByteArray();
  }

  /** {@code treasury_withdrawals_action = [2, {reward_account => 0}, nil]}. */
  private static byte[] zeroTreasuryWithdrawal() {
    return new CborWriter()
        .writeArrayHeader(3)
        .writeUInt(2)
        .writeMapHeader(1)
        .writeBytes(rewardAccount())
        .writeUInt(0)
        .writeNull()
        .toByteArray();
  }

  /**
   * A hierarchy whose parent carries a pool registration when {@code registersPool}, and {@code
   * proposal} when it is not null. The parent pays out its input less the fee, the deposit the
   * proposal declares and, when it registers the pool, the pool deposit.
   */
  private static byte[] hierarchy(boolean registersPool, long proposalDeposit, byte[] proposal) {
    long out =
        PARENT_COIN
            - FEE
            - (registersPool ? POOL_DEPOSIT : 0)
            - (proposal == null ? 0 : proposalDeposit);
    List<Field> fields = new ArrayList<>(List.of(inputs(PARENT_IN), outputs(out), fee(FEE)));
    if (registersPool) {
      fields.add(new Field(4, set(poolRegistration())));
    }
    if (proposal != null) {
      fields.add(
          new Field(20, new CborWriter().writeArrayHeader(1).writeEncoded(proposal).toByteArray()));
    }
    fields.add(subTransactions(signed(subBody())));
    return signed(body(fields.toArray(Field[]::new)));
  }

  /** A validator in which {@code vrfOwner}, when present, is another pool holding the VRF key. */
  private static DijkstraLedgerValidator validator(Optional<String> vrfOwner) {
    Credential payment = Credential.keyHash(keyHash());
    Map<Transaction.Input, UtxoEntry> utxo = new HashMap<>();
    utxo.put(
        new Transaction.Input(PARENT_IN, 0), new UtxoEntry(PARENT_COIN, payment, MultiAsset.EMPTY));
    utxo.put(new Transaction.Input(SUB_IN, 0), new UtxoEntry(SUB_COIN, payment, MultiAsset.EMPTY));
    DijkstraLedgerValidator validator =
        new DijkstraLedgerValidator(input -> Optional.ofNullable(utxo.get(input)), PP);
    validator.setPoolVrfKeyHashSource((vrfKeyHash, excludedPool) -> vrfOwner);
    return validator;
  }

  private static <T> void assertRefusedAs(Class<T> failure, Optional<String> vrfOwner, byte[] tx) {
    ValidationException refused =
        assertThrows(
            ValidationException.class,
            () -> validator(vrfOwner).validate(DijkstraTx.decodeTransaction(tx)));
    assertInstanceOf(failure, refused.structuredError().orElse(null), refused.getMessage());
  }

  // ---- the defect -------------------------------------------------------------------------------

  /** (−) The VRF key hash is another pool's. */
  @Test
  void aParentPoolRegistrationWithAnotherPoolsVrfKeyIsRefused() {
    assertRefusedAs(
        ConwayApplyTxErr.StakePoolVrfKeyAlreadyRegistered.class,
        Optional.of("ab".repeat(28)),
        hierarchy(true, 0, null));
  }

  /** (−) A proposal one lovelace short of {@code govActionDeposit}, beside the registration. */
  @Test
  void aProposalOfTheWrongDepositBesideAParentPoolRegistrationIsRefused() {
    long deposit = GOV_ACTION_DEPOSIT - 1;
    assertRefusedAs(
        ConwayApplyTxErr.GovernanceProposalDepositMismatch.class,
        Optional.empty(),
        hierarchy(true, deposit, proposal(deposit, infoAction())));
  }

  /** (−) A treasury withdrawal of nothing, beside the registration. */
  @Test
  void aZeroTreasuryWithdrawalBesideAParentPoolRegistrationIsRefused() {
    assertRefusedAs(
        ConwayApplyTxErr.ZeroTreasuryWithdrawals.class,
        Optional.empty(),
        hierarchy(
            true, GOV_ACTION_DEPOSIT, proposal(GOV_ACTION_DEPOSIT, zeroTreasuryWithdrawal())));
  }

  // ---- the valid neighbours ---------------------------------------------------------------------

  /** (+) A VRF key hash no other pool holds, and a proposal of the protocol's deposit. */
  @Test
  void aParentPoolRegistrationWithAFreshVrfKeyAndAProperProposalIsAccepted() {
    byte[] tx = hierarchy(true, GOV_ACTION_DEPOSIT, proposal(GOV_ACTION_DEPOSIT, infoAction()));
    assertDoesNotThrow(
        () -> validator(Optional.empty()).validate(DijkstraTx.decodeTransaction(tx)));
  }

  /** (+) A registration alone, with a fresh VRF key hash. */
  @Test
  void aParentPoolRegistrationWithAFreshVrfKeyIsAccepted() {
    byte[] tx = hierarchy(true, 0, null);
    assertDoesNotThrow(
        () -> validator(Optional.empty()).validate(DijkstraTx.decodeTransaction(tx)));
  }

  /** (=) Without the registration the same proposal was refused before, and still is. */
  @Test
  void theSameProposalWithoutAPoolRegistrationIsRefusedAsBefore() {
    long deposit = GOV_ACTION_DEPOSIT - 1;
    assertRefusedAs(
        ConwayApplyTxErr.GovernanceProposalDepositMismatch.class,
        Optional.empty(),
        hierarchy(false, deposit, proposal(deposit, infoAction())));
  }
}
