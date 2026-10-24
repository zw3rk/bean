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
import static com.zw3rk.bean.ledger.dijkstra.regression.HierarchyWire.filled;
import static com.zw3rk.bean.ledger.dijkstra.regression.HierarchyWire.inputs;
import static com.zw3rk.bean.ledger.dijkstra.regression.HierarchyWire.keyHash;
import static com.zw3rk.bean.ledger.dijkstra.regression.HierarchyWire.keyHashCredential;
import static com.zw3rk.bean.ledger.dijkstra.regression.HierarchyWire.nil;
import static com.zw3rk.bean.ledger.dijkstra.regression.HierarchyWire.outputs;
import static com.zw3rk.bean.ledger.dijkstra.regression.HierarchyWire.requiredTopLevelGuards;
import static com.zw3rk.bean.ledger.dijkstra.regression.HierarchyWire.set;
import static com.zw3rk.bean.ledger.dijkstra.regression.HierarchyWire.signed;
import static com.zw3rk.bean.ledger.dijkstra.regression.HierarchyWire.subBody;
import static com.zw3rk.bean.ledger.dijkstra.regression.HierarchyWire.subTransactions;
import static com.zw3rk.bean.ledger.dijkstra.regression.HierarchyWire.utxo;
import static com.zw3rk.bean.ledger.dijkstra.regression.HierarchyWire.validator;
import static com.zw3rk.bean.ledger.dijkstra.regression.HierarchyWire.witnessSet;
import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.ledger.conway.ConwayApplyTxErr;
import com.zw3rk.bean.ledger.conway.CostModels;
import com.zw3rk.bean.ledger.conway.Credential;
import com.zw3rk.bean.ledger.conway.LedgerValidator;
import com.zw3rk.bean.ledger.conway.LeiosPrototype;
import com.zw3rk.bean.ledger.conway.MultiAsset;
import com.zw3rk.bean.ledger.conway.ProtocolParams;
import com.zw3rk.bean.ledger.conway.Ratio;
import com.zw3rk.bean.ledger.conway.RewardAccountView;
import com.zw3rk.bean.ledger.conway.ScriptIntegrity;
import com.zw3rk.bean.ledger.conway.Transaction;
import com.zw3rk.bean.ledger.conway.UtxoEntry;
import com.zw3rk.bean.ledger.conway.ValidationException;
import com.zw3rk.bean.ledger.conway.WitnessSet;
import com.zw3rk.bean.ledger.dijkstra.DijkstraLedgerValidator;
import com.zw3rk.bean.ledger.dijkstra.DijkstraTx;
import com.zw3rk.bean.ledger.dijkstra.regression.HierarchyWire.Field;
import com.zw3rk.bean.plutus.uplc.UplcAst;
import com.zw3rk.bean.plutus.uplc.UplcFlatEncoder;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalLong;
import java.util.Set;
import org.junit.jupiter.api.Test;

/**
 * Z-DJINVALID: in cardano-ledger ({@code
 * eras/dijkstra/impl/src/Cardano/Ledger/Dijkstra/Rules/Ledger.hs:400-467} and {@code
 * SubLedger.hs:256-306}), {@code ENTITIES} / {@code SUBENTITIES} (withdrawals, certificates, direct
 * deposits, BLS key registrations, pool BLS proof-of-possession), {@code GOV} / {@code SUBGOV}
 * (votes, proposals), {@code validateAllRefScriptSize}, and account-overlay mutation are gated on
 * {@code tx ^. isPhase2ValidTxL == Phase2Valid}. Only {@code UTXOW} / {@code SUBUTXOW} (which
 * transition through {@code UTXO} / {@code SUBUTXO} and {@code UTXOS}) run unconditionally. A W42
 * decode is the exception for the declared treasury and {@code validateAllRefScriptSize} (W42-6):
 * those run on the invalid arm too. {@code W42InvalidArmTest} keeps the W36 skip.
 *
 * <p>{@link DijkstraLedgerValidator#validate(DijkstraTx.DecodedTransaction, long, boolean)} must
 * skip those {@code Phase2Valid}-gated rules and account-effect folding when {@code phase2Valid ==
 * false}, on both single-level and multi-level transactions, while still enforcing {@code UTXO} /
 * {@code UTXOW} rules.
 */
final class Regression_z_djinvalid_phase2_invalid_skips_entities_gov_treasury {

  private static final long DEPOSIT = 700_000L;
  private static final long WITHDRAWAL = 500_000L;
  private static final long KEY_DEPOSIT = 2_000_000L;
  private static final long DREP_DEPOSIT = 500_000_000L;
  private static final byte[] VRF_KEY_HASH = filled(32, 0x72);
  private static final byte[] BLS_VK = filled(96, 0xBB);
  private static final byte[] GOOD_POP = filled(48, 0xCC);
  private static final byte[] BAD_POP = filled(48, 0xDD);
  private static final byte[] UNKNOWN_GOV_TX = filled(32, 0xEE);
  private static final byte[] REF_IN = filled(32, 0xC3);

  private static final ProtocolParams PP_DEPOSITS =
      new ProtocolParams(
          0,
          0,
          KEY_DEPOSIT,
          0,
          0,
          0,
          Ratio.ZERO,
          0,
          0,
          3,
          14_000_000L,
          10_000_000_000L,
          0,
          CostModels.EMPTY,
          Ratio.ZERO,
          Ratio.ZERO,
          0,
          0,
          0,
          DREP_DEPOSIT,
          18);

  private static byte[] rewardAccount() {
    byte[] account = new byte[29];
    account[0] = (byte) 0xE0;
    System.arraycopy(keyHash(), 0, account, 1, 28);
    return account;
  }

  private static byte[] accountAddress(int networkId) {
    byte[] account = new byte[29];
    account[0] = (byte) (0xE0 | (networkId & 0x01));
    System.arraycopy(keyHash(), 0, account, 1, 28);
    return account;
  }

  private static byte[] paymentAddress(int networkId) {
    byte[] addr = new byte[29];
    addr[0] = (byte) (0x60 | (networkId & 0x01));
    System.arraycopy(keyHash(), 0, addr, 1, 28);
    return addr;
  }

  private static Field outputsTo(int networkId, long coin) {
    return new Field(
        1,
        new CborWriter()
            .writeArrayHeader(1)
            .writeMapHeader(2)
            .writeUInt(0)
            .writeBytes(paymentAddress(networkId))
            .writeUInt(1)
            .writeUInt(coin)
            .toByteArray());
  }

  private static byte[] proposalWithReturnAccount(byte[] returnAccount, long deposit) {
    return new CborWriter()
        .writeArrayHeader(4)
        .writeUInt(deposit)
        .writeBytes(returnAccount)
        .writeArrayHeader(1)
        .writeUInt(6) // info_action = [6]
        .writeArrayHeader(2)
        .writeText("u")
        .writeBytes(filled(32, 0x07))
        .toByteArray();
  }

  private static Credential account() {
    return Credential.keyHash(keyHash());
  }

  private static RewardAccountView accounts(boolean registered, long balance) {
    return new RewardAccountView() {
      @Override
      public Accounts lookup(Collection<Credential> credentials) {
        Set<Credential> queried = new LinkedHashSet<>(credentials);
        Map<Credential, Long> resolved = new HashMap<>();
        if (registered && queried.contains(account())) {
          resolved.put(account(), balance);
        }
        return new Accounts(queried, resolved, 1L);
      }

      @Override
      public long accountsVersion() {
        return 1L;
      }
    };
  }

  private static Field withdrawal(long coin) {
    return new Field(
        5,
        new CborWriter()
            .writeMapHeader(1)
            .writeBytes(rewardAccount())
            .writeUInt(coin)
            .toByteArray());
  }

  private static Field directDeposit(long coin) {
    return new Field(
        25,
        new CborWriter()
            .writeMapHeader(1)
            .writeBytes(rewardAccount())
            .writeUInt(coin)
            .toByteArray());
  }

  private static Field drepVoteOn(byte[] txId) {
    return new Field(
        19,
        new CborWriter()
            .writeMapHeader(1)
            .writeArrayHeader(2)
            .writeUInt(2) // drep key hash voter
            .writeBytes(keyHash())
            .writeMapHeader(1)
            .writeArrayHeader(2)
            .writeBytes(txId)
            .writeUInt(0)
            .writeArrayHeader(2)
            .writeUInt(1) // yes
            .writeNull()
            .toByteArray());
  }

  private static byte[] poolRegistration(byte[] pop) {
    return new CborWriter()
        .writeArrayHeader(11)
        .writeUInt(3)
        .writeBytes(keyHash()) // operator
        .writeBytes(VRF_KEY_HASH)
        .writeArrayHeader(2)
        .writeBytes(BLS_VK)
        .writeBytes(pop)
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

  private static byte[] leiosKeyRegistration(byte[] pop) {
    return new CborWriter()
        .writeArrayHeader(4)
        .writeUInt(19) // bls_key_registration_cert
        .writeBytes(keyHash())
        .writeBytes(BLS_VK)
        .writeBytes(pop)
        .toByteArray();
  }

  @Test
  void phase2InvalidSkipsUnregisteredWithdrawalOnSingleAndMultiLevel() {
    byte[] single =
        signed(
            body(
                inputs(PARENT_IN),
                outputs(PARENT_COIN - FEE + WITHDRAWAL),
                fee(FEE),
                withdrawal(WITHDRAWAL)));
    byte[] sub =
        signed(body(inputs(SUB_IN), outputs(SUB_COIN + WITHDRAWAL), withdrawal(WITHDRAWAL)));
    byte[] hierarchy =
        signed(body(inputs(PARENT_IN), outputs(PARENT_COIN - FEE), fee(FEE), subTransactions(sub)));

    DijkstraTx.DecodedTransaction decodedSingle =
        DijkstraTx.decodeTransaction(single, LeiosPrototype.W42);
    DijkstraTx.DecodedTransaction decodedHierarchy =
        DijkstraTx.decodeTransaction(hierarchy, LeiosPrototype.W42);

    DijkstraLedgerValidator v1 = validator(utxo());
    v1.setRewardAccounts(accounts(false, 0L));
    assertThrows(ValidationException.class, () -> v1.validate(decodedSingle, -1L, true));
    assertDoesNotThrow(() -> v1.validate(decodedSingle, -1L, false));

    DijkstraLedgerValidator v2 = validator(utxo());
    v2.setRewardAccounts(accounts(false, 0L));
    assertThrows(ValidationException.class, () -> v2.validate(decodedHierarchy, -1L, true));
    assertDoesNotThrow(() -> v2.validate(decodedHierarchy, -1L, false));
  }

  @Test
  void phase2InvalidSkipsUnregisteredDirectDepositAndDoesNotMutatePinnedOverlay() {
    byte[] single =
        signed(
            body(
                inputs(PARENT_IN),
                outputs(PARENT_COIN - FEE - DEPOSIT),
                fee(FEE),
                directDeposit(DEPOSIT)));
    byte[] sub = signed(body(inputs(SUB_IN), outputs(SUB_COIN - DEPOSIT), directDeposit(DEPOSIT)));
    byte[] hierarchy =
        signed(body(inputs(PARENT_IN), outputs(PARENT_COIN - FEE), fee(FEE), subTransactions(sub)));

    DijkstraTx.DecodedTransaction decodedSingle =
        DijkstraTx.decodeTransaction(single, LeiosPrototype.NONE);
    DijkstraTx.DecodedTransaction decodedHierarchy =
        DijkstraTx.decodeTransaction(hierarchy, LeiosPrototype.NONE);

    DijkstraLedgerValidator v1 = validator(utxo());
    v1.setRewardAccounts(accounts(false, 0L));
    assertThrows(ValidationException.class, () -> v1.validate(decodedSingle, -1L, true));
    assertDoesNotThrow(() -> v1.validate(decodedSingle, -1L, false));

    DijkstraLedgerValidator v2 = validator(utxo());
    v2.setRewardAccounts(accounts(false, 0L));
    assertThrows(ValidationException.class, () -> v2.validate(decodedHierarchy, -1L, true));
    assertDoesNotThrow(() -> v2.validate(decodedHierarchy, -1L, false));

    // Also verify that when the account IS registered and pinned in a pass overlay, a phase2Invalid
    // transaction does NOT credit/drain the pinned overlay.
    RewardAccountView registeredView = accounts(true, 1_000_000L);
    List<Transaction> projected = new ArrayList<>();
    projected.addAll(DijkstraLedgerValidator.levelProjections(decodedSingle));
    projected.addAll(DijkstraLedgerValidator.levelProjections(decodedHierarchy));
    RewardAccountView.Overlay overlay = LedgerValidator.openAccountsPass(registeredView, projected);
    overlay.setWithdrawalPrototype(LeiosPrototype.NONE);

    DijkstraLedgerValidator passValidator = validator(utxo());
    passValidator.pinAccounts(overlay);
    assertDoesNotThrow(() -> passValidator.validate(decodedSingle, -1L, false));
    assertDoesNotThrow(() -> passValidator.validate(decodedHierarchy, -1L, false));
    assertEquals(
        1_000_000L,
        overlay.balanceOf(account()),
        "phase2Valid == false must not mutate pinnedAccounts overlay");
  }

  @Test
  void phase2InvalidSkipsPoolBlsAndLeiosKeyPossessionOnSingleAndMultiLevel() {
    byte[] singlePool =
        signed(
            body(
                inputs(PARENT_IN),
                outputs(PARENT_COIN - FEE),
                fee(FEE),
                new Field(4, set(poolRegistration(BAD_POP)))));
    byte[] subPool = signed(subBody(new Field(4, set(poolRegistration(BAD_POP)))));
    byte[] hierarchyPool =
        signed(
            body(
                inputs(PARENT_IN), outputs(PARENT_COIN - FEE), fee(FEE), subTransactions(subPool)));

    byte[] singleLeiosCert =
        signed(
            body(
                inputs(PARENT_IN),
                outputs(PARENT_COIN - FEE),
                fee(FEE),
                new Field(4, set(leiosKeyRegistration(BAD_POP)))));
    byte[] subLeiosCert = signed(subBody(new Field(4, set(leiosKeyRegistration(BAD_POP)))));
    byte[] hierarchyLeiosCert =
        signed(
            body(
                inputs(PARENT_IN),
                outputs(PARENT_COIN - FEE),
                fee(FEE),
                subTransactions(subLeiosCert)));

    for (byte[] raw :
        new byte[][] {singlePool, hierarchyPool, singleLeiosCert, hierarchyLeiosCert}) {
      DijkstraTx.DecodedTransaction decoded = DijkstraTx.decodeTransaction(raw, LeiosPrototype.W42);
      DijkstraLedgerValidator v = validator(utxo());
      v.setLeiosPossessionProofVerifier(
          (vk, pop) -> Arrays.equals(vk, BLS_VK) && Arrays.equals(pop, GOOD_POP));
      assertThrows(ValidationException.class, () -> v.validate(decoded, -1L, true));
      assertDoesNotThrow(() -> v.validate(decoded, -1L, false));
    }
  }

  @Test
  void phase2InvalidSkipsGovernanceRulesOnSingleAndMultiLevel() {
    byte[] singleVote =
        signed(
            body(
                inputs(PARENT_IN),
                outputs(PARENT_COIN - FEE),
                fee(FEE),
                drepVoteOn(UNKNOWN_GOV_TX)));
    byte[] subVote = signed(subBody(drepVoteOn(UNKNOWN_GOV_TX)));
    byte[] hierarchyVote =
        signed(
            body(
                inputs(PARENT_IN), outputs(PARENT_COIN - FEE), fee(FEE), subTransactions(subVote)));

    for (byte[] raw : new byte[][] {singleVote, hierarchyVote}) {
      DijkstraTx.DecodedTransaction decoded = DijkstraTx.decodeTransaction(raw, LeiosPrototype.W42);
      DijkstraLedgerValidator v = validator(utxo());
      v.requireGovState();
      assertThrows(ValidationException.class, () -> v.validate(decoded, -1L, true));
      assertDoesNotThrow(() -> v.validate(decoded, -1L, false));
    }

    // W4-C303-3: GOV proposal deposit mismatch (GovernanceProposalDepositMismatch) is enforced on
    // phase2Valid == true and skipped on phase2Valid == false, while pre-W41 conservation prices
    // proposal deposits from pparams.govActionDeposit().
    long govDeposit = 1_000_000L;
    ProtocolParams ppGovDeposit =
        new ProtocolParams(
            0,
            0,
            KEY_DEPOSIT,
            0,
            0,
            0,
            Ratio.ZERO,
            0,
            0,
            3,
            14_000_000L,
            10_000_000_000L,
            govDeposit,
            CostModels.EMPTY,
            Ratio.ZERO,
            Ratio.ZERO,
            0,
            0,
            0,
            DREP_DEPOSIT,
            18);
    byte[] badDepositProposal = proposalWithReturnAccount(accountAddress(0), govDeposit + 999L);
    Field badDepositProposalField =
        new Field(
            20,
            new CborWriter().writeArrayHeader(1).writeEncoded(badDepositProposal).toByteArray());
    byte[] singleBadGovDeposit =
        signed(
            body(
                inputs(PARENT_IN),
                outputs(PARENT_COIN - FEE - govDeposit),
                fee(FEE),
                badDepositProposalField));
    byte[] subBadGovDeposit =
        signed(body(inputs(SUB_IN), outputs(SUB_COIN - govDeposit), badDepositProposalField));
    byte[] hierarchyBadGovDeposit =
        signed(
            body(
                inputs(PARENT_IN),
                outputs(PARENT_COIN - FEE),
                fee(FEE),
                subTransactions(subBadGovDeposit)));

    byte[] singleBadGovDepositBalancedOnDeclared =
        signed(
            body(
                inputs(PARENT_IN),
                outputs(PARENT_COIN - FEE - (govDeposit + 999L)),
                fee(FEE),
                badDepositProposalField));
    DijkstraTx.DecodedTransaction decodedSingleBalancedDeclared =
        DijkstraTx.decodeTransaction(singleBadGovDepositBalancedOnDeclared, LeiosPrototype.W42);
    DijkstraLedgerValidator vSingleDeclared =
        new DijkstraLedgerValidator(input -> Optional.ofNullable(utxo().get(input)), ppGovDeposit);
    vSingleDeclared.setRewardAccounts(accounts(true, 0L));
    ValidationException singleGovErr =
        assertThrows(
            ValidationException.class,
            () -> vSingleDeclared.validate(decodedSingleBalancedDeclared, -1L, true));
    assertInstanceOf(
        ConwayApplyTxErr.GovernanceProposalDepositMismatch.class,
        singleGovErr.structuredError().orElse(null),
        singleGovErr.getMessage());
    assertDoesNotThrow(() -> vSingleDeclared.validate(decodedSingleBalancedDeclared, -1L, false));

    for (LeiosPrototype proto : List.of(LeiosPrototype.NONE, LeiosPrototype.W42)) {
      for (byte[] raw : new byte[][] {singleBadGovDeposit, hierarchyBadGovDeposit}) {
        DijkstraTx.DecodedTransaction decoded = DijkstraTx.decodeTransaction(raw, proto);
        DijkstraLedgerValidator v =
            new DijkstraLedgerValidator(
                input -> Optional.ofNullable(utxo().get(input)), ppGovDeposit);
        v.setRewardAccounts(accounts(true, 0L));
        ValidationException govErr =
            assertThrows(ValidationException.class, () -> v.validate(decoded, -1L, true));
        if (raw == hierarchyBadGovDeposit) {
          assertInstanceOf(
              ConwayApplyTxErr.GovernanceProposalDepositMismatch.class,
              govErr.structuredError().orElse(null),
              govErr.getMessage());
        }
        assertDoesNotThrow(() -> v.validate(decoded, -1L, false));
      }
    }
  }

  @Test
  void phase2InvalidSkipsBatchRefScriptCapOnMultiLevel() {
    long governedCap = 100_000L;
    ProtocolParams pp =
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
            null,
            Ratio.ZERO,
            Ratio.ZERO,
            0,
            0,
            0,
            0,
            0,
            governedCap);
    Map<Transaction.Input, UtxoEntry> map = new HashMap<>();
    Credential pay = account();
    // Parent ref script (60_000) fits under governedCap (100_000), sub ref script (60_000) pushes
    // the batch to 120_000. This fixture is decoded as W42, so the invalid arm refuses that batch.
    // W36 still accepts it (W42InvalidArmTest).
    map.put(
        new Transaction.Input(PARENT_IN, 0),
        new UtxoEntry(PARENT_COIN, pay, MultiAsset.EMPTY, 60_000));
    map.put(
        new Transaction.Input(SUB_IN, 0), new UtxoEntry(SUB_COIN, pay, MultiAsset.EMPTY, 60_000));

    byte[] hierarchy =
        signed(
            body(
                inputs(PARENT_IN),
                outputs(PARENT_COIN - FEE),
                fee(FEE),
                subTransactions(signed(subBody()))));
    DijkstraTx.DecodedTransaction decoded =
        DijkstraTx.decodeTransaction(hierarchy, LeiosPrototype.W42);

    DijkstraLedgerValidator v =
        new DijkstraLedgerValidator(input -> Optional.ofNullable(map.get(input)), pp);
    assertThrows(ValidationException.class, () -> v.validate(decoded, -1L, true));
    ValidationException invalidArm =
        assertThrows(ValidationException.class, () -> v.validate(decoded, -1L, false));
    assertEquals(
        new ConwayApplyTxErr.RefScriptsSizeTooBig(120_000, governedCap),
        invalidArm.structuredError().orElse(null),
        invalidArm.getMessage());
  }

  @Test
  void phase2InvalidStillEnforcesUtxowAndPreW41Conservation() {
    // MissingRequiredGuards (UTXOW) still fails on phase2Valid == false
    byte[] missingGuardSingle =
        signed(
            body(
                inputs(PARENT_IN),
                outputs(PARENT_COIN - FEE),
                fee(FEE),
                requiredTopLevelGuards(keyHashCredential(), nil())));
    DijkstraTx.DecodedTransaction decodedGuard =
        DijkstraTx.decodeTransaction(missingGuardSingle, LeiosPrototype.NONE);
    assertThrows(
        ValidationException.class, () -> validator(utxo()).validate(decodedGuard, -1L, false));

    // Pre-W41 single-level conservation still fails on phase2Valid == false
    byte[] unbalancedSingle =
        signed(body(inputs(PARENT_IN), outputs(PARENT_COIN - FEE + 1), fee(FEE)));
    DijkstraTx.DecodedTransaction decodedUnbalancedW36 =
        DijkstraTx.decodeTransaction(unbalancedSingle, LeiosPrototype.NONE);
    assertThrows(
        ValidationException.class,
        () -> validator(utxo()).validate(decodedUnbalancedW36, -1L, false));

    // W41 single-level conservation is skipped on phase2Valid == false
    DijkstraTx.DecodedTransaction decodedUnbalancedW41 =
        DijkstraTx.decodeTransaction(unbalancedSingle, LeiosPrototype.W42);
    assertDoesNotThrow(() -> validator(utxo()).validate(decodedUnbalancedW41, -1L, false));

    // W4-C303-4: cross-level double-spend (parent and sub spending the same input PARENT_IN) is
    // rejected on phase2Valid == true and skipped on phase2Valid == false (where regular inputs are
    // not consumed across levels).
    byte[] doubleSpendSub = signed(body(inputs(PARENT_IN), outputs(PARENT_COIN)));
    byte[] doubleSpendHierarchy =
        signed(
            body(
                inputs(PARENT_IN),
                outputs(PARENT_COIN - FEE),
                fee(FEE),
                subTransactions(doubleSpendSub)));
    for (LeiosPrototype proto : List.of(LeiosPrototype.NONE, LeiosPrototype.W42)) {
      DijkstraTx.DecodedTransaction decodedDoubleSpend =
          DijkstraTx.decodeTransaction(doubleSpendHierarchy, proto);
      DijkstraLedgerValidator vDoubleSpend = validator(utxo());
      assertThrows(
          ValidationException.class, () -> vDoubleSpend.validate(decodedDoubleSpend, -1L, true));
      assertDoesNotThrow(() -> vDoubleSpend.validate(decodedDoubleSpend, -1L, false));
    }
  }

  @Test
  void phase2InvalidSkipsPerTxRefScriptSizeCapOnSingleAndMultiLevelWhileKeepingUtxoCaps() {
    Map<Transaction.Input, UtxoEntry> map = new HashMap<>(utxo());
    Credential pay = account();
    // 250_000 bytes > the 204_800 cap (Dijkstra/Rules/Ledger.hs:425). This fixture is decoded as
    // W42, so the invalid arm refuses it. W36 still accepts it (W42InvalidArmTest).
    map.put(
        new Transaction.Input(REF_IN, 0),
        new UtxoEntry(1_000_000L, pay, MultiAsset.EMPTY, 250_000));

    Field refInputs = new Field(18, set(HierarchyWire.input(REF_IN)));
    byte[] single =
        signed(body(inputs(PARENT_IN), outputs(PARENT_COIN - FEE), fee(FEE), refInputs));
    byte[] hierarchy =
        signed(
            body(
                inputs(PARENT_IN),
                outputs(PARENT_COIN - FEE),
                fee(FEE),
                refInputs,
                subTransactions(signed(subBody()))));

    for (byte[] raw : new byte[][] {single, hierarchy}) {
      DijkstraTx.DecodedTransaction decoded = DijkstraTx.decodeTransaction(raw, LeiosPrototype.W42);
      DijkstraLedgerValidator v =
          new DijkstraLedgerValidator(input -> Optional.ofNullable(map.get(input)), PP_DEPOSITS);
      ValidationException err =
          assertThrows(ValidationException.class, () -> v.validate(decoded, -1L, true));
      assertInstanceOf(
          ConwayApplyTxErr.RefScriptsSizeTooBig.class,
          err.structuredError().orElse(null),
          err.getMessage());
      ValidationException invalidArm =
          assertThrows(ValidationException.class, () -> v.validate(decoded, -1L, false));
      assertEquals(
          new ConwayApplyTxErr.RefScriptsSizeTooBig(250_000, 204_800),
          invalidArm.structuredError().orElse(null),
          invalidArm.getMessage());
    }

    // UTXO caps (TooManyCollateralInputs) still reject on phase2Valid == false
    byte[] c1 = HierarchyWire.input(filled(32, 0xD1));
    byte[] c2 = HierarchyWire.input(filled(32, 0xD2));
    byte[] c3 = HierarchyWire.input(filled(32, 0xD3));
    byte[] c4 = HierarchyWire.input(filled(32, 0xD4));
    for (byte b : new byte[] {(byte) 0xD1, (byte) 0xD2, (byte) 0xD3, (byte) 0xD4}) {
      map.put(
          new Transaction.Input(filled(32, b), 0),
          new UtxoEntry(1_000_000L, pay, MultiAsset.EMPTY));
    }
    byte[] tooManyCollateral =
        signed(
            body(
                inputs(PARENT_IN),
                outputs(PARENT_COIN - FEE),
                fee(FEE),
                new Field(13, set(c1, c2, c3, c4))));
    DijkstraTx.DecodedTransaction decodedColl =
        DijkstraTx.decodeTransaction(tooManyCollateral, LeiosPrototype.W42);
    DijkstraLedgerValidator vColl =
        new DijkstraLedgerValidator(input -> Optional.ofNullable(map.get(input)), PP_DEPOSITS);
    ValidationException collErr =
        assertThrows(ValidationException.class, () -> vColl.validate(decodedColl, -1L, false));
    assertInstanceOf(
        ConwayApplyTxErr.TooManyCollateralInputs.class,
        collErr.structuredError().orElse(null),
        collErr.getMessage());
  }

  @Test
  void phase2InvalidSkipsCertificateDepositCoinRulesAndPricesPreW41ConservationFromPParams() {
    byte[] badRegCert = HierarchyCertificateFixtures.regStake(KEY_DEPOSIT + 999L);
    byte[] badUnregCert = HierarchyCertificateFixtures.unregStake(KEY_DEPOSIT + 999L);

    byte[] singleReg =
        signed(
            body(
                inputs(PARENT_IN),
                outputs(PARENT_COIN - FEE - KEY_DEPOSIT),
                fee(FEE),
                new Field(4, set(badRegCert))));
    byte[] subReg =
        signed(
            body(inputs(SUB_IN), outputs(SUB_COIN - KEY_DEPOSIT), new Field(4, set(badRegCert))));
    byte[] hierarchyReg =
        signed(
            body(inputs(PARENT_IN), outputs(PARENT_COIN - FEE), fee(FEE), subTransactions(subReg)));

    for (LeiosPrototype proto : List.of(LeiosPrototype.NONE, LeiosPrototype.W42)) {
      for (byte[] raw : new byte[][] {singleReg, hierarchyReg}) {
        DijkstraTx.DecodedTransaction decoded = DijkstraTx.decodeTransaction(raw, proto);
        DijkstraLedgerValidator v =
            new DijkstraLedgerValidator(
                input -> Optional.ofNullable(utxo().get(input)), PP_DEPOSITS);
        assertThrows(ValidationException.class, () -> v.validate(decoded, -1L, true));
        assertDoesNotThrow(() -> v.validate(decoded, -1L, false));
      }
    }

    // Same-tx double unregistration (A3 / CertState) is also skipped on phase2Valid == false
    byte[] doubleUnreg =
        signed(
            body(
                inputs(PARENT_IN),
                outputs(PARENT_COIN - FEE),
                fee(FEE),
                new Field(4, set(badUnregCert, HierarchyCertificateFixtures.unregStake(123L)))));
    DijkstraTx.DecodedTransaction decodedDoubleUnreg =
        DijkstraTx.decodeTransaction(doubleUnreg, LeiosPrototype.W42);
    DijkstraLedgerValidator vUnreg =
        new DijkstraLedgerValidator(input -> Optional.ofNullable(utxo().get(input)), PP_DEPOSITS);
    assertThrows(ValidationException.class, () -> vUnreg.validate(decodedDoubleUnreg, -1L, true));
    assertDoesNotThrow(() -> vUnreg.validate(decodedDoubleUnreg, -1L, false));

    // W4-C303-1: on the invalid arm, refunds use the declared amount (dijkstraTotalRefundsTxCerts)
    // with no CertState lookup:
    // (1) Unregistered C with unreg(C, KEY_DEPOSIT) balanced on KEY_DEPOSIT is rejected on the
    //     valid arm (StakeKeyNotRegistered) and accepted on the invalid arm.
    // (2) C registered at D = KEY_DEPOSIT with unreg(C, D + 999) balanced on D + 999 is rejected
    //     on the valid arm (deposit mismatch) and accepted on the invalid arm, while balancing on
    //     the recorded deposit D is rejected on the pre-W41 invalid arm (ValueNotConserved).
    byte[] unregAtKeyDeposit = HierarchyCertificateFixtures.unregStake(KEY_DEPOSIT);
    byte[] singleUnregMissing =
        signed(
            body(
                inputs(PARENT_IN),
                outputs(PARENT_COIN - FEE + KEY_DEPOSIT),
                fee(FEE),
                new Field(4, set(unregAtKeyDeposit))));
    byte[] subUnregMissing =
        signed(
            body(
                inputs(SUB_IN),
                outputs(SUB_COIN + KEY_DEPOSIT),
                new Field(4, set(unregAtKeyDeposit))));
    byte[] hierarchyUnregMissing =
        signed(
            body(
                inputs(PARENT_IN),
                outputs(PARENT_COIN - FEE),
                fee(FEE),
                subTransactions(subUnregMissing)));

    long declaredRefund = KEY_DEPOSIT + 999L;
    byte[] singleUnregBadRefund =
        signed(
            body(
                inputs(PARENT_IN),
                outputs(PARENT_COIN - FEE + declaredRefund),
                fee(FEE),
                new Field(4, set(badUnregCert))));
    byte[] subUnregBadRefund =
        signed(
            body(
                inputs(SUB_IN),
                outputs(SUB_COIN + declaredRefund),
                new Field(4, set(badUnregCert))));
    byte[] hierarchyUnregBadRefund =
        signed(
            body(
                inputs(PARENT_IN),
                outputs(PARENT_COIN - FEE),
                fee(FEE),
                subTransactions(subUnregBadRefund)));

    byte[] singleUnregBalancedOnRecorded =
        signed(
            body(
                inputs(PARENT_IN),
                outputs(PARENT_COIN - FEE + KEY_DEPOSIT),
                fee(FEE),
                new Field(4, set(badUnregCert))));
    byte[] subUnregBalancedOnRecorded =
        signed(
            body(inputs(SUB_IN), outputs(SUB_COIN + KEY_DEPOSIT), new Field(4, set(badUnregCert))));
    byte[] hierarchyUnregBalancedOnRecorded =
        signed(
            body(
                inputs(PARENT_IN),
                outputs(PARENT_COIN - FEE),
                fee(FEE),
                subTransactions(subUnregBalancedOnRecorded)));

    com.zw3rk.bean.ledger.conway.CertState registeredCertState =
        new com.zw3rk.bean.ledger.conway.CertState(
            Map.of(account(), KEY_DEPOSIT), Map.of(), Map.of(), Map.of(), Map.of());

    for (LeiosPrototype proto : List.of(LeiosPrototype.NONE, LeiosPrototype.W42)) {
      for (byte[] raw : new byte[][] {singleUnregMissing, hierarchyUnregMissing}) {
        DijkstraTx.DecodedTransaction decoded = DijkstraTx.decodeTransaction(raw, proto);
        DijkstraLedgerValidator v =
            new DijkstraLedgerValidator(
                input -> Optional.ofNullable(utxo().get(input)), PP_DEPOSITS);
        v.setCertState(com.zw3rk.bean.ledger.conway.CertState.EMPTY);
        v.setRewardAccounts(accounts(false, 0L));
        v.enforceRegistrationRules();
        ValidationException unregErr =
            assertThrows(ValidationException.class, () -> v.validate(decoded, -1L, true));
        assertInstanceOf(
            ConwayApplyTxErr.StakeKeyNotRegistered.class,
            unregErr.structuredError().orElse(null),
            unregErr.getMessage());
        assertDoesNotThrow(() -> v.validate(decoded, -1L, false));
      }
      for (byte[] raw : new byte[][] {singleUnregBadRefund, hierarchyUnregBadRefund}) {
        DijkstraTx.DecodedTransaction decoded = DijkstraTx.decodeTransaction(raw, proto);
        DijkstraLedgerValidator v =
            new DijkstraLedgerValidator(
                input -> Optional.ofNullable(utxo().get(input)), PP_DEPOSITS);
        v.setCertState(registeredCertState);
        assertThrows(ValidationException.class, () -> v.validate(decoded, -1L, true));
        assertDoesNotThrow(() -> v.validate(decoded, -1L, false));
      }
    }
    for (byte[] raw :
        new byte[][] {singleUnregBalancedOnRecorded, hierarchyUnregBalancedOnRecorded}) {
      DijkstraTx.DecodedTransaction decoded =
          DijkstraTx.decodeTransaction(raw, LeiosPrototype.NONE);
      DijkstraLedgerValidator v =
          new DijkstraLedgerValidator(input -> Optional.ofNullable(utxo().get(input)), PP_DEPOSITS);
      v.setCertState(registeredCertState);
      assertThrows(ValidationException.class, () -> v.validate(decoded, -1L, false));
    }

    // W4-C303-8: when setScriptPlanEnforce(true) is wired, stripping certificate deposit checks on
    // phase2Valid == false must preserve certificate script credentials so certificate script
    // witnesses and CERT redeemers are not rejected as extraneous.
    WitnessSet.PlutusScript certV3Script = wellFormedV3(0x03);
    byte[] scriptUnregBadRefund =
        new CborWriter()
            .writeArrayHeader(3)
            .writeUInt(8)
            .writeArrayHeader(2)
            .writeUInt(1)
            .writeBytes(certV3Script.scriptHash())
            .writeUInt(KEY_DEPOSIT + 999L)
            .toByteArray();
    byte[] certRedeemerMap =
        new CborWriter()
            .writeMapHeader(1)
            .writeArrayHeader(2)
            .writeUInt(2) // CERT tag = 2
            .writeUInt(0)
            .writeArrayHeader(2)
            .writeUInt(0)
            .writeArrayHeader(2)
            .writeUInt(0)
            .writeUInt(0)
            .toByteArray();
    byte[] certV3ScriptSet = set(new CborWriter().writeBytes(certV3Script.cbor()).toByteArray());
    byte[] scriptCertSingleBody =
        body(
            inputs(PARENT_IN),
            outputs(PARENT_COIN - FEE + declaredRefund),
            fee(FEE),
            new Field(4, set(scriptUnregBadRefund)),
            new Field(13, set(HierarchyWire.input(PARENT_IN))));
    byte[] scriptCertSingle =
        HierarchyWire.transaction(
            scriptCertSingleBody,
            witnessSet(
                scriptCertSingleBody, new Field(5, certRedeemerMap), new Field(7, certV3ScriptSet)),
            null);
    byte[] scriptCertHierarchyBody =
        body(
            inputs(PARENT_IN),
            outputs(PARENT_COIN - FEE + declaredRefund),
            fee(FEE),
            new Field(4, set(scriptUnregBadRefund)),
            new Field(13, set(HierarchyWire.input(PARENT_IN))),
            subTransactions(signed(subBody())));
    byte[] scriptCertHierarchy =
        HierarchyWire.transaction(
            scriptCertHierarchyBody,
            witnessSet(
                scriptCertHierarchyBody,
                new Field(5, certRedeemerMap),
                new Field(7, certV3ScriptSet)),
            null);

    String prevEnforce =
        System.setProperty(
            com.zw3rk.bean.ledger.conway.ScriptPurposePlan.ENFORCE_PROPERTY, "true");
    try {
      for (LeiosPrototype proto : List.of(LeiosPrototype.NONE, LeiosPrototype.W42)) {
        for (byte[] raw : new byte[][] {scriptCertSingle, scriptCertHierarchy}) {
          DijkstraTx.DecodedTransaction decoded = DijkstraTx.decodeTransaction(raw, proto);
          DijkstraLedgerValidator v =
              new DijkstraLedgerValidator(
                  input -> Optional.ofNullable(utxo().get(input)), PP_DEPOSITS);
          v.setCertState(com.zw3rk.bean.ledger.conway.CertState.EMPTY);
          assertThrows(ValidationException.class, () -> v.validate(decoded, -1L, true));
          assertDoesNotThrow(() -> v.validate(decoded, -1L, false));
        }
      }
    } finally {
      if (prevEnforce == null) {
        System.clearProperty(com.zw3rk.bean.ledger.conway.ScriptPurposePlan.ENFORCE_PROPERTY);
      } else {
        System.setProperty(
            com.zw3rk.bean.ledger.conway.ScriptPurposePlan.ENFORCE_PROPERTY, prevEnforce);
      }
    }
  }

  @Test
  void phase2InvalidSkipsEntitiesNetworkRulesOnWithdrawalsDirectDepositsAndIntervals() {
    byte[] wrongNetAcct = accountAddress(1);
    Field wrongNetWithdrawal =
        new Field(
            5,
            new CborWriter().writeMapHeader(1).writeBytes(wrongNetAcct).writeUInt(0).toByteArray());
    Field wrongNetDirectDeposit =
        new Field(
            25,
            new CborWriter()
                .writeMapHeader(1)
                .writeBytes(wrongNetAcct)
                .writeUInt(100L)
                .toByteArray());
    Field wrongNetInterval =
        new Field(
            26,
            new CborWriter()
                .writeMapHeader(1)
                .writeBytes(wrongNetAcct)
                .writeArrayHeader(2)
                .writeUInt(0)
                .writeNull()
                .toByteArray());

    byte[] single =
        signed(
            body(
                inputs(PARENT_IN),
                outputsTo(0, PARENT_COIN - FEE - 100L),
                fee(FEE),
                wrongNetWithdrawal,
                wrongNetDirectDeposit,
                wrongNetInterval));
    byte[] sub =
        signed(
            body(
                inputs(SUB_IN),
                outputsTo(0, SUB_COIN - 100L),
                wrongNetWithdrawal,
                wrongNetDirectDeposit,
                wrongNetInterval));
    byte[] hierarchy =
        signed(
            body(
                inputs(PARENT_IN),
                outputsTo(0, PARENT_COIN - FEE),
                fee(FEE),
                subTransactions(sub)));

    for (byte[] raw : new byte[][] {single, hierarchy}) {
      DijkstraTx.DecodedTransaction decoded = DijkstraTx.decodeTransaction(raw, LeiosPrototype.W42);
      DijkstraLedgerValidator v =
          new DijkstraLedgerValidator(
              input -> Optional.ofNullable(utxo().get(input)), PP_DEPOSITS, 0);
      assertThrows(ValidationException.class, () -> v.validate(decoded, -1L, true));
      assertDoesNotThrow(() -> v.validate(decoded, -1L, false));
    }

    // WrongNetwork on an output (UTXO rule) is still rejected on phase2Valid == false
    byte[] wrongNetOutputSingle =
        signed(body(inputs(PARENT_IN), outputsTo(1, PARENT_COIN - FEE), fee(FEE)));
    DijkstraTx.DecodedTransaction decodedWrongOut =
        DijkstraTx.decodeTransaction(wrongNetOutputSingle, LeiosPrototype.W42);
    DijkstraLedgerValidator vOut =
        new DijkstraLedgerValidator(
            input -> Optional.ofNullable(utxo().get(input)), PP_DEPOSITS, 0);
    assertThrows(ValidationException.class, () -> vOut.validate(decodedWrongOut, -1L, false));
  }

  @Test
  void c11ProposalReturnAccountShapeEnforcedOnInvalidArmWhileUnregisteredAccountIsSkipped() {
    // W4-S303-1: C11 is a decoder-shape check (29-byte reward account header e0/e1/f0/f1).
    // 1. A 29-byte payment address (header 0x60) in proposal return_account must be refused on
    //    both phase2Valid == true and phase2Valid == false, on single-level and multi-level.
    byte[] badShapeProposal = proposalWithReturnAccount(paymentAddress(0), 0L);
    Field badProposalsField =
        new Field(
            20, new CborWriter().writeArrayHeader(1).writeEncoded(badShapeProposal).toByteArray());
    byte[] singleBadShape =
        signed(body(inputs(PARENT_IN), outputs(PARENT_COIN - FEE), fee(FEE), badProposalsField));
    byte[] subBadShape = signed(subBody(badProposalsField));
    byte[] hierarchyBadShape =
        signed(
            body(
                inputs(PARENT_IN),
                outputs(PARENT_COIN - FEE),
                fee(FEE),
                subTransactions(subBadShape)));

    for (byte[] raw : new byte[][] {singleBadShape, hierarchyBadShape}) {
      DijkstraTx.DecodedTransaction decoded = DijkstraTx.decodeTransaction(raw, LeiosPrototype.W42);
      DijkstraLedgerValidator v = validator(utxo());
      for (boolean phase2Valid : new boolean[] {true, false}) {
        assertThrows(ValidationException.class, () -> v.validate(decoded, -1L, phase2Valid));
      }
    }

    // 2. A well-formed (0xE0) return_account that is unregistered in RewardAccountView is a GOV
    //    rule: rejected on phase2Valid == true, accepted on phase2Valid == false.
    byte[] wellFormedProposal = proposalWithReturnAccount(accountAddress(0), 0L);
    Field wellFormedProposalsField =
        new Field(
            20,
            new CborWriter().writeArrayHeader(1).writeEncoded(wellFormedProposal).toByteArray());
    byte[] singleUnreg =
        signed(
            body(
                inputs(PARENT_IN), outputs(PARENT_COIN - FEE), fee(FEE), wellFormedProposalsField));
    byte[] subUnreg = signed(subBody(wellFormedProposalsField));
    byte[] hierarchyUnreg =
        signed(
            body(
                inputs(PARENT_IN),
                outputs(PARENT_COIN - FEE),
                fee(FEE),
                subTransactions(subUnreg)));

    for (byte[] raw : new byte[][] {singleUnreg, hierarchyUnreg}) {
      DijkstraTx.DecodedTransaction decoded = DijkstraTx.decodeTransaction(raw, LeiosPrototype.W42);
      DijkstraLedgerValidator v =
          new DijkstraLedgerValidator(input -> Optional.ofNullable(utxo().get(input)), PP_DEPOSITS);
      v.setRewardAccounts(accounts(false, 0L));
      v.setCertState(com.zw3rk.bean.ledger.conway.CertState.EMPTY);
      assertThrows(ValidationException.class, () -> v.validate(decoded, -1L, true));
      assertDoesNotThrow(() -> v.validate(decoded, -1L, false));
    }
  }

  @Test
  void seamHooksEnforcePoolRetirementTreasuryAndNeededOnlyScriptIntegrity() {
    // 1. SEAM-PRET: pool retirement epoch rule enforced on single and multi-level when epochOfSlot
    //    is wired, and skipped when phase2Valid == false.
    byte[] poolRetireEpoch50 =
        new CborWriter()
            .writeArrayHeader(3)
            .writeUInt(4) // pool_retirement
            .writeBytes(keyHash())
            .writeUInt(50) // retiring at epoch 50, while current epoch is 10 and eMax is 18
            .toByteArray();
    byte[] singleRetire =
        signed(
            body(
                inputs(PARENT_IN),
                outputs(PARENT_COIN - FEE),
                fee(FEE),
                new Field(4, set(poolRetireEpoch50))));
    byte[] subRetire = signed(subBody(new Field(4, set(poolRetireEpoch50))));
    byte[] hierarchyRetire =
        signed(
            body(
                inputs(PARENT_IN),
                outputs(PARENT_COIN - FEE),
                fee(FEE),
                subTransactions(subRetire)));

    for (byte[] raw : new byte[][] {singleRetire, hierarchyRetire}) {
      DijkstraTx.DecodedTransaction decoded = DijkstraTx.decodeTransaction(raw, LeiosPrototype.W42);
      DijkstraLedgerValidator v =
          new DijkstraLedgerValidator(input -> Optional.ofNullable(utxo().get(input)), PP_DEPOSITS);
      v.setEpochOfSlot(slot -> 10L);
      assertThrows(ValidationException.class, () -> v.validate(decoded, 100L, true));
      assertDoesNotThrow(() -> v.validate(decoded, 100L, false));
    }

    // 2. SEAM-ADMIT-GAPS / W42-6: under a W42 decode the declared treasury is checked on both
    //    arms, including a sub level. Below W42 the invalid arm still skips it
    //    (W42InvalidArmTest). Pool retirement above stays skipped on the invalid arm.
    byte[] singleTreasury =
        signed(
            body(
                inputs(PARENT_IN),
                outputs(PARENT_COIN - FEE),
                fee(FEE),
                new Field(21, new CborWriter().writeUInt(999L).toByteArray())));
    byte[] subTreasury =
        signed(subBody(new Field(21, new CborWriter().writeUInt(999L).toByteArray())));
    byte[] hierarchyTreasury =
        signed(
            body(
                inputs(PARENT_IN),
                outputs(PARENT_COIN - FEE),
                fee(FEE),
                subTransactions(subTreasury)));

    for (byte[] raw : new byte[][] {singleTreasury, hierarchyTreasury}) {
      DijkstraTx.DecodedTransaction decoded = DijkstraTx.decodeTransaction(raw, LeiosPrototype.W42);
      DijkstraLedgerValidator v =
          new DijkstraLedgerValidator(input -> Optional.ofNullable(utxo().get(input)), PP_DEPOSITS);
      v.setTreasury(epoch -> OptionalLong.of(1_000L));
      ValidationException ex =
          assertThrows(ValidationException.class, () -> v.validate(decoded, -1L, true));
      assertInstanceOf(
          ConwayApplyTxErr.TreasuryValueMismatch.class,
          ex.structuredError().orElse(null),
          ex.getMessage());
      ValidationException invalidArm =
          assertThrows(ValidationException.class, () -> v.validate(decoded, -1L, false));
      assertInstanceOf(
          ConwayApplyTxErr.TreasuryValueMismatch.class,
          invalidArm.structuredError().orElse(null),
          invalidArm.getMessage());
    }

    // 3. SEAM-SDH + W4-S303-2: script_data_hash is checked when setScriptIntegrityEnforce(true) is
    //    set, and an UNNEEDED reference input carrying a PlutusV4 scriptRef does NOT add V4 to the
    //    language views (only scripts both needed and provided contribute their language).
    WitnessSet.PlutusScript v4RefScript =
        new WitnessSet.PlutusScript(WitnessSet.PlutusScript.Language.V4, new byte[] {0x45, 0x01});
    Map<Transaction.Input, UtxoEntry> mapWithV4Ref = new HashMap<>(utxo());
    mapWithV4Ref.put(
        new Transaction.Input(REF_IN, 0),
        new UtxoEntry(1_000_000L, account(), MultiAsset.EMPTY, v4RefScript));

    byte[] datumList =
        new CborWriter().writeTag(258).writeArrayHeader(1).writeUInt(42).toByteArray();
    byte[] witnessProbe =
        new CborWriter().writeMapHeader(1).writeUInt(4).writeEncoded(datumList).toByteArray();
    byte[] expectedNoLangSdh =
        ScriptIntegrity.scriptDataHash(witnessProbe, Set.of(), CostModels.EMPTY, 12).orElseThrow();

    byte[] bodyWithGoodSdh =
        body(
            inputs(PARENT_IN),
            outputs(PARENT_COIN - FEE),
            fee(FEE),
            new Field(11, new CborWriter().writeBytes(expectedNoLangSdh).toByteArray()),
            new Field(18, set(HierarchyWire.input(REF_IN))));
    byte[] txGoodSdh =
        HierarchyWire.transaction(
            bodyWithGoodSdh, witnessSet(bodyWithGoodSdh, new Field(4, datumList)), null);

    byte[] bodyWithBadSdh =
        body(
            inputs(PARENT_IN),
            outputs(PARENT_COIN - FEE),
            fee(FEE),
            new Field(11, new CborWriter().writeBytes(filled(32, 0xEE)).toByteArray()),
            new Field(18, set(HierarchyWire.input(REF_IN))));
    byte[] txBadSdh =
        HierarchyWire.transaction(
            bodyWithBadSdh, witnessSet(bodyWithBadSdh, new Field(4, datumList)), null);

    ProtocolParams ppWithV4CostModel =
        new ProtocolParams(
            0,
            0,
            KEY_DEPOSIT,
            0,
            0,
            0,
            Ratio.ZERO,
            0,
            0,
            3,
            14_000_000L,
            10_000_000_000L,
            0,
            new CostModels(Map.of(CostModels.PLUTUS_V4, new long[] {1L, 2L})),
            Ratio.ZERO,
            Ratio.ZERO);

    DijkstraLedgerValidator vSdh =
        new DijkstraLedgerValidator(
            input -> Optional.ofNullable(mapWithV4Ref.get(input)), ppWithV4CostModel);
    vSdh.setScriptIntegrityEnforce(true);

    DijkstraTx.DecodedTransaction decodedGood =
        DijkstraTx.decodeTransaction(txGoodSdh, LeiosPrototype.W42);
    assertDoesNotThrow(() -> vSdh.validate(decodedGood, -1L, true));

    DijkstraTx.DecodedTransaction decodedBad =
        DijkstraTx.decodeTransaction(txBadSdh, LeiosPrototype.W42);
    for (boolean phase2Valid : new boolean[] {true, false}) {
      ValidationException sdhErr =
          assertThrows(
              ValidationException.class, () -> vSdh.validate(decodedBad, -1L, phase2Valid));
      assertInstanceOf(
          ConwayApplyTxErr.ScriptIntegrityHashMismatch.class,
          sdhErr.structuredError().orElse(null),
          sdhErr.getMessage());
    }

    // W4-C303-5 + W4-C303-8: with a non-empty [REWARD, 0] redeemer, two withdrawals (key credential
    // 0xE0 sorting first in raw 29-byte address order, PlutusV3 script credential 0xF0 sorting
    // first at REWARD index 0 in Cardano Ord RewardAccount), a needed PlutusV3 witness script, an
    // unneeded PlutusV4 reference script on REF_IN, and both V3 and V4 cost models in pparams,
    // script_data_hash hashes Set.of(Language.V3) and rejects Set.of(Language.V3, Language.V4) or
    // Set.of().
    WitnessSet.PlutusScript v3NeededScript = wellFormedV3(0x02);
    byte[] scriptRewardAccount = new byte[29];
    scriptRewardAccount[0] = (byte) 0xF0;
    System.arraycopy(v3NeededScript.scriptHash(), 0, scriptRewardAccount, 1, 28);
    Field twoWithdrawals =
        new Field(
            5,
            new CborWriter()
                .writeMapHeader(2)
                .writeBytes(rewardAccount())
                .writeUInt(0)
                .writeBytes(scriptRewardAccount)
                .writeUInt(0)
                .toByteArray());
    byte[] rewardRedeemerMap =
        new CborWriter()
            .writeMapHeader(1)
            .writeArrayHeader(2)
            .writeUInt(3) // REWARD tag = 3
            .writeUInt(0) // script credential is index 0 in Cardano Ord RewardAccount
            .writeArrayHeader(2)
            .writeUInt(0)
            .writeArrayHeader(2)
            .writeUInt(0)
            .writeUInt(0)
            .toByteArray();
    byte[] v3NeededScriptSet =
        set(new CborWriter().writeBytes(v3NeededScript.cbor()).toByteArray());
    CostModels costModelsV3AndV4 =
        new CostModels(
            Map.of(
                CostModels.PLUTUS_V3, new long[] {10L, 20L},
                CostModels.PLUTUS_V4, new long[] {1L, 2L}));
    ProtocolParams ppWithV3AndV4CostModels =
        new ProtocolParams(
            0,
            0,
            KEY_DEPOSIT,
            0,
            0,
            0,
            Ratio.ZERO,
            0,
            0,
            3,
            14_000_000L,
            10_000_000_000L,
            0,
            costModelsV3AndV4,
            Ratio.ZERO,
            Ratio.ZERO);
    byte[] redeemerWitnessProbe =
        new CborWriter()
            .writeMapHeader(1)
            .writeUInt(5)
            .writeEncoded(rewardRedeemerMap)
            .toByteArray();
    byte[] expectedV3OnlySdh =
        ScriptIntegrity.scriptDataHash(
                redeemerWitnessProbe,
                Set.of(WitnessSet.PlutusScript.Language.V3),
                costModelsV3AndV4,
                12)
            .orElseThrow();
    byte[] wrongV3AndV4Sdh =
        ScriptIntegrity.scriptDataHash(
                redeemerWitnessProbe,
                Set.of(WitnessSet.PlutusScript.Language.V3, WitnessSet.PlutusScript.Language.V4),
                costModelsV3AndV4,
                12)
            .orElseThrow();
    byte[] wrongEmptyLangSdh =
        ScriptIntegrity.scriptDataHash(redeemerWitnessProbe, Set.of(), costModelsV3AndV4, 12)
            .orElseThrow();

    Credential v3ScriptCred = Credential.scriptHash(v3NeededScript.scriptHash());
    RewardAccountView bothWithdrawalsRegistered =
        new RewardAccountView() {
          @Override
          public Accounts lookup(Collection<Credential> credentials) {
            Set<Credential> queried = new LinkedHashSet<>(credentials);
            Map<Credential, Long> resolved = new HashMap<>();
            if (queried.contains(account())) {
              resolved.put(account(), 0L);
            }
            if (queried.contains(v3ScriptCred)) {
              resolved.put(v3ScriptCred, 0L);
            }
            return new Accounts(queried, resolved, 1L);
          }

          @Override
          public long accountsVersion() {
            return 1L;
          }
        };

    String prevEnforce =
        System.setProperty(
            com.zw3rk.bean.ledger.conway.ScriptPurposePlan.ENFORCE_PROPERTY, "true");
    try {
      DijkstraLedgerValidator vV3Only =
          new DijkstraLedgerValidator(
              input -> Optional.ofNullable(mapWithV4Ref.get(input)), ppWithV3AndV4CostModels);
      vV3Only.setScriptIntegrityEnforce(true);
      vV3Only.setRewardAccounts(bothWithdrawalsRegistered);

      byte[] bodyV3OnlySdh =
          body(
              inputs(PARENT_IN),
              outputs(PARENT_COIN - FEE),
              fee(FEE),
              twoWithdrawals,
              new Field(11, new CborWriter().writeBytes(expectedV3OnlySdh).toByteArray()),
              new Field(13, set(HierarchyWire.input(PARENT_IN))),
              new Field(18, set(HierarchyWire.input(REF_IN))));
      byte[] txV3OnlySdh =
          HierarchyWire.transaction(
              bodyV3OnlySdh,
              witnessSet(
                  bodyV3OnlySdh, new Field(5, rewardRedeemerMap), new Field(7, v3NeededScriptSet)),
              null);
      DijkstraTx.DecodedTransaction decodedV3Only =
          DijkstraTx.decodeTransaction(txV3OnlySdh, LeiosPrototype.W42);
      for (boolean phase2Valid : new boolean[] {true, false}) {
        assertDoesNotThrow(() -> vV3Only.validate(decodedV3Only, -1L, phase2Valid));
      }

      for (byte[] wrongSdh : new byte[][] {wrongV3AndV4Sdh, wrongEmptyLangSdh}) {
        byte[] bodyWrongSdh =
            body(
                inputs(PARENT_IN),
                outputs(PARENT_COIN - FEE),
                fee(FEE),
                twoWithdrawals,
                new Field(11, new CborWriter().writeBytes(wrongSdh).toByteArray()),
                new Field(13, set(HierarchyWire.input(PARENT_IN))),
                new Field(18, set(HierarchyWire.input(REF_IN))));
        byte[] txWrongSdh =
            HierarchyWire.transaction(
                bodyWrongSdh,
                witnessSet(
                    bodyWrongSdh, new Field(5, rewardRedeemerMap), new Field(7, v3NeededScriptSet)),
                null);
        DijkstraTx.DecodedTransaction decodedWrongSdh =
            DijkstraTx.decodeTransaction(txWrongSdh, LeiosPrototype.W42);
        for (boolean phase2Valid : new boolean[] {true, false}) {
          ValidationException sdhErr =
              assertThrows(
                  ValidationException.class,
                  () -> vV3Only.validate(decodedWrongSdh, -1L, phase2Valid));
          assertInstanceOf(
              ConwayApplyTxErr.ScriptIntegrityHashMismatch.class,
              sdhErr.structuredError().orElse(null),
              sdhErr.getMessage());
        }
      }
    } finally {
      if (prevEnforce == null) {
        System.clearProperty(com.zw3rk.bean.ledger.conway.ScriptPurposePlan.ENFORCE_PROPERTY);
      } else {
        System.setProperty(
            com.zw3rk.bean.ledger.conway.ScriptPurposePlan.ENFORCE_PROPERTY, prevEnforce);
      }
    }
  }

  /**
   * NDC-2: a WELL-FORMED PlutusV3 script, distinct per {@code marker}. UTXOW's script
   * well-formedness ({@code validateScriptsWellFormed}, Babbage {@code Rules/Utxow.hs:249-290})
   * deserialises every witness script, so a placeholder byte string is no longer a script.
   */
  private static WitnessSet.PlutusScript wellFormedV3(int marker) {
    UplcAst.Program program =
        new UplcAst.Program(
            new UplcAst.Version(1, 0, 0),
            new UplcAst.Term.Constant(
                new UplcAst.Const.IntegerValue(java.math.BigInteger.valueOf(marker))));
    return new WitnessSet.PlutusScript(
        WitnessSet.PlutusScript.Language.V3,
        new CborWriter().writeBytes(UplcFlatEncoder.encode(program)).toByteArray());
  }
}
