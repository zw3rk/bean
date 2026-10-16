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
import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.ledger.conway.Credential;
import com.zw3rk.bean.ledger.conway.LedgerValidator;
import com.zw3rk.bean.ledger.conway.LeiosPrototype;
import com.zw3rk.bean.ledger.conway.MultiAsset;
import com.zw3rk.bean.ledger.conway.ProtocolParams;
import com.zw3rk.bean.ledger.conway.Ratio;
import com.zw3rk.bean.ledger.conway.RewardAccountView;
import com.zw3rk.bean.ledger.conway.Transaction;
import com.zw3rk.bean.ledger.conway.UtxoEntry;
import com.zw3rk.bean.ledger.conway.ValidationException;
import com.zw3rk.bean.ledger.dijkstra.DijkstraLedgerValidator;
import com.zw3rk.bean.ledger.dijkstra.DijkstraTx;
import com.zw3rk.bean.ledger.dijkstra.regression.HierarchyWire.Field;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import org.junit.jupiter.api.Test;

/**
 * Z-DJINVALID: in cardano-ledger ({@code
 * eras/dijkstra/impl/src/Cardano/Ledger/Dijkstra/Rules/Ledger.hs:400-467} and {@code
 * SubLedger.hs:256-306}), {@code ENTITIES} / {@code SUBENTITIES} (withdrawals, certificates, direct
 * deposits, BLS key registrations, pool BLS proof-of-possession), {@code GOV} / {@code SUBGOV}
 * (votes, proposals), {@code validateAllRefScriptSize}, and account-overlay mutation are gated on
 * {@code tx ^. isPhase2ValidTxL == Phase2Valid}. Only {@code UTXOW} / {@code SUBUTXOW} (which
 * transition through {@code UTXO} / {@code SUBUTXO} and {@code UTXOS}) run unconditionally.
 *
 * <p>{@link DijkstraLedgerValidator#validate(DijkstraTx.DecodedTransaction, long, boolean)} must
 * skip those {@code Phase2Valid}-gated rules and account-effect folding when {@code phase2Valid ==
 * false}, on both single-level and multi-level transactions, while still enforcing {@code UTXO} /
 * {@code UTXOW} rules.
 */
final class Regression_z_djinvalid_phase2_invalid_skips_entities_gov_treasury {

  private static final long DEPOSIT = 700_000L;
  private static final long WITHDRAWAL = 500_000L;
  private static final byte[] VRF_KEY_HASH = filled(32, 0x72);
  private static final byte[] BLS_VK = filled(96, 0xBB);
  private static final byte[] GOOD_POP = filled(48, 0xCC);
  private static final byte[] BAD_POP = filled(48, 0xDD);
  private static final byte[] UNKNOWN_GOV_TX = filled(32, 0xEE);

  private static byte[] rewardAccount() {
    byte[] account = new byte[29];
    account[0] = (byte) 0xE0;
    System.arraycopy(keyHash(), 0, account, 1, 28);
    return account;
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
        DijkstraTx.decodeTransaction(single, LeiosPrototype.W41);
    DijkstraTx.DecodedTransaction decodedHierarchy =
        DijkstraTx.decodeTransaction(hierarchy, LeiosPrototype.W41);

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
        DijkstraTx.decodeTransaction(single, LeiosPrototype.W36);
    DijkstraTx.DecodedTransaction decodedHierarchy =
        DijkstraTx.decodeTransaction(hierarchy, LeiosPrototype.W36);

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
    overlay.setWithdrawalPrototype(LeiosPrototype.W36);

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
      DijkstraTx.DecodedTransaction decoded = DijkstraTx.decodeTransaction(raw, LeiosPrototype.W41);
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
      DijkstraTx.DecodedTransaction decoded = DijkstraTx.decodeTransaction(raw, LeiosPrototype.W41);
      DijkstraLedgerValidator v = validator(utxo());
      v.requireGovState();
      assertThrows(ValidationException.class, () -> v.validate(decoded, -1L, true));
      assertDoesNotThrow(() -> v.validate(decoded, -1L, false));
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
    // batch total to 120_000 > governedCap.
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
        DijkstraTx.decodeTransaction(hierarchy, LeiosPrototype.W41);

    DijkstraLedgerValidator v =
        new DijkstraLedgerValidator(input -> Optional.ofNullable(map.get(input)), pp);
    assertThrows(ValidationException.class, () -> v.validate(decoded, -1L, true));
    assertDoesNotThrow(() -> v.validate(decoded, -1L, false));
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
        DijkstraTx.decodeTransaction(missingGuardSingle, LeiosPrototype.W36);
    assertThrows(
        ValidationException.class, () -> validator(utxo()).validate(decodedGuard, -1L, false));

    // Pre-W41 single-level conservation still fails on phase2Valid == false
    byte[] unbalancedSingle =
        signed(body(inputs(PARENT_IN), outputs(PARENT_COIN - FEE + 1), fee(FEE)));
    DijkstraTx.DecodedTransaction decodedUnbalancedW36 =
        DijkstraTx.decodeTransaction(unbalancedSingle, LeiosPrototype.W36);
    assertThrows(
        ValidationException.class,
        () -> validator(utxo()).validate(decodedUnbalancedW36, -1L, false));

    // W41 single-level conservation is skipped on phase2Valid == false
    DijkstraTx.DecodedTransaction decodedUnbalancedW41 =
        DijkstraTx.decodeTransaction(unbalancedSingle, LeiosPrototype.W41);
    assertDoesNotThrow(() -> validator(utxo()).validate(decodedUnbalancedW41, -1L, false));
  }
}
