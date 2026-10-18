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

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.crypto.Blake2b;
import com.zw3rk.bean.ledger.conway.Addresses;
import com.zw3rk.bean.ledger.conway.AssetId;
import com.zw3rk.bean.ledger.conway.CertState;
import com.zw3rk.bean.ledger.conway.Certificates;
import com.zw3rk.bean.ledger.conway.ConwayApplyTxErr;
import com.zw3rk.bean.ledger.conway.Credential;
import com.zw3rk.bean.ledger.conway.Governance;
import com.zw3rk.bean.ledger.conway.LedgerValidator;
import com.zw3rk.bean.ledger.conway.MultiAsset;
import com.zw3rk.bean.ledger.conway.NativeScript;
import com.zw3rk.bean.ledger.conway.ProtocolParams;
import com.zw3rk.bean.ledger.conway.Ratio;
import com.zw3rk.bean.ledger.conway.RewardAccountView;
import com.zw3rk.bean.ledger.conway.Transaction;
import com.zw3rk.bean.ledger.conway.UtxoEntry;
import com.zw3rk.bean.ledger.conway.ValidationException;
import com.zw3rk.bean.ledger.conway.WitnessSet;
import java.math.BigInteger;
import java.util.Arrays;
import java.util.Collection;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * NDC-5 (g): rejections that were text only now carry the structured failure a stock node answers,
 * each at the site that already rejected (the verdict is unchanged, the reason text is byte-equal):
 *
 * <ul>
 *   <li>{@code WrongNetworkInTxBody} (UTXO Sum 16, {@code [16, expected, supplied]}; Dijkstra Sum
 *       15) from {@code requireBodyNetworkId};
 *   <li>{@code WrongNetworkWithdrawal} (UTXO Sum 8) from {@code requireNetwork}, below the Dijkstra
 *       major only: the Dijkstra UTXO sum has no such constructor;
 *   <li>{@code ProposalReturnAccountDoesNotExist} (GOV Sum 16) from {@code
 *       requireGovernanceProposals};
 *   <li>{@code ValueNotConservedUTxO} (UTXO Sum 6) for a native-asset imbalance, carrying both
 *       whole Values (Mary {@code getConsumedMaryValue}: inputs plus the positive mint; {@code
 *       getProducedMaryValue}: outputs plus the burn) and the coin sides.
 * </ul>
 *
 * <p>cardano-ledger {@code a8202cd7f3} and {@code cardano-ledger-conway-1.22.1.0}: {@code
 * Conway/Rules/Utxo.hs} (the sum, :333-342 and :324-334), {@code Conway/Rules/Gov.hs} :294/:299,
 * {@code Mary/UTxO.hs} :55-85; Dijkstra {@code d93c6546} {@code Dijkstra/Rules/Utxo.hs} :490-514.
 */
final class Regression_ndc5_structured_text_rejects {

  private static final long GOV_DEPOSIT = 100_000_000_000L;
  private static final ProtocolParams PP =
      new ProtocolParams(0, 0, 0, 0, 0, 0, Ratio.ZERO, 0, 0, 0, 0, 0, GOV_DEPOSIT);
  private static final Transaction.Input SPENT = new Transaction.Input(filled(32, 0x01), 0);
  private static final byte[] POLICY = filled(28, 0x5A);
  private static final AssetId ASSET = new AssetId(POLICY, new byte[] {0x41});

  private static byte[] filled(int n, int b) {
    byte[] a = new byte[n];
    Arrays.fill(a, (byte) b);
    return a;
  }

  private static Transaction.Output output(long coin) {
    return new Transaction.Output(filled(29, 0x60), Transaction.Value.ada(coin));
  }

  private static Transaction.Output output(long coin, long assetQuantity) {
    return new Transaction.Output(
        filled(29, 0x60),
        new Transaction.Value(
            coin, new MultiAsset(Map.of(ASSET, BigInteger.valueOf(assetQuantity)))));
  }

  private static Map<Transaction.Input, UtxoEntry> utxo(UtxoEntry entry) {
    Map<Transaction.Input, UtxoEntry> utxo = new HashMap<>();
    utxo.put(SPENT, entry);
    return utxo;
  }

  private static ConwayApplyTxErr structured(ValidationException e) {
    return e.structuredError().orElseThrow(() -> new AssertionError("no structured error: " + e));
  }

  /** A transaction spending {@link #SPENT} with the given network id and withdrawal accounts. */
  private static Transaction tx(
      int seed,
      List<Transaction.Output> outputs,
      long fee,
      long withdrawalCoin,
      int networkId,
      List<Transaction.Withdrawal> withdrawals,
      MultiAsset mint,
      Governance.TxGovernance governance) {
    return new Transaction(
        Blake2b.hash256(new byte[] {(byte) 0xB5, (byte) seed}),
        List.of(SPENT),
        outputs,
        fee,
        withdrawalCoin,
        0,
        Certificates.NONE,
        Transaction.Collateral.NONE,
        List.of(),
        Transaction.ValidityInterval.ALWAYS,
        mint,
        List.of(),
        networkId,
        -1,
        List.of(),
        withdrawals,
        List.of(),
        governance != null,
        governance == null ? Governance.TxGovernance.EMPTY : governance);
  }

  // ---- WrongNetworkInTxBody --------------------------------------------------------------------

  @Test
  @DisplayName("(+) a body network id of 1 on a network 0 node: WrongNetworkInTxBody(0, 1)")
  void bodyNetworkIdMismatchIsStructured() {
    Transaction tx = tx(1, List.of(output(1_000_000)), 0, 0, 1, List.of(), MultiAsset.EMPTY, null);
    ValidationException e =
        assertThrows(
            ValidationException.class,
            () ->
                new LedgerValidator(utxo(UtxoEntry.ofCoin(1_000_000)), PP, 0)
                    .applyTransaction(tx, new WitnessSet(List.of())));
    assertTrue(
        e.getMessage().startsWith("tx body on wrong network (1 != 0) in tx "), e.getMessage());
    assertEquals(new ConwayApplyTxErr.WrongNetworkInTxBody(0, 1), structured(e));
  }

  @Test
  @DisplayName("(-) a matching or absent body network id is accepted")
  void matchingBodyNetworkIdApplies() {
    for (int declared : new int[] {0, -1}) {
      Transaction tx =
          tx(2, List.of(output(1_000_000)), 0, 0, declared, List.of(), MultiAsset.EMPTY, null);
      assertDoesNotThrow(
          () ->
              new LedgerValidator(utxo(UtxoEntry.ofCoin(1_000_000)), PP, 0)
                  .applyTransaction(tx, new WitnessSet(List.of())));
    }
  }

  // ---- WrongNetworkWithdrawal ------------------------------------------------------------------

  private static byte[] account(int header, int fill) {
    byte[] a = filled(29, fill);
    a[0] = (byte) header;
    return a;
  }

  private static Transaction withdrawalTx(int seed, List<Transaction.Withdrawal> withdrawals) {
    long total = withdrawals.stream().mapToLong(Transaction.Withdrawal::coin).sum();
    return tx(
        seed,
        List.of(output(1_000_000 + total)),
        0,
        total,
        -1,
        withdrawals,
        MultiAsset.EMPTY,
        null);
  }

  /** Every given account registered and holding exactly its withdrawal, so the drain rule holds. */
  private static RewardAccountView drained(List<Transaction.Withdrawal> withdrawals) {
    Map<Credential, Long> balances = new HashMap<>();
    for (Transaction.Withdrawal w : withdrawals) {
      balances.put(Addresses.rewardAccountCredential(w.rewardAccount()), w.coin());
    }
    return new RewardAccountView() {
      @Override
      public Accounts lookup(Collection<Credential> credentials) {
        Map<Credential, Long> resolved = new HashMap<>();
        for (Credential c : credentials) {
          if (balances.containsKey(c)) {
            resolved.put(c, balances.get(c));
          }
        }
        return new Accounts(Set.copyOf(credentials), resolved, 1L);
      }

      @Override
      public long accountsVersion() {
        return 1L;
      }
    };
  }

  private static LedgerValidator withdrawalValidator(
      List<Transaction.Withdrawal> withdrawals, int major) {
    LedgerValidator validator = new LedgerValidator(utxo(UtxoEntry.ofCoin(1_000_000)), PP, 0);
    validator.setRewardAccounts(drained(withdrawals));
    validator.setProtocolMajor(major);
    return validator;
  }

  @Test
  @DisplayName("(+) mainnet withdrawal accounts on a testnet node: every one, in Set order")
  void wrongNetworkWithdrawalCarriesEveryOffenderInSetOrder() {
    byte[] keyAccount = account(0xE1, 0x22);
    byte[] scriptAccount = account(0xF1, 0x33);
    List<Transaction.Withdrawal> withdrawals =
        List.of(
            new Transaction.Withdrawal(keyAccount, 1_000),
            new Transaction.Withdrawal(scriptAccount, 2_000));
    Transaction tx = withdrawalTx(3, withdrawals);
    LedgerValidator validator = withdrawalValidator(withdrawals, 9);
    // The script account's native script is supplied, so the witnesses hold and the network rule
    // is the one that speaks.
    WitnessSet witnesses =
        new WitnessSet(
            List.of(),
            List.of(
                new WitnessSet.NativeScriptWitness(
                    Arrays.copyOfRange(scriptAccount, 1, 29), new NativeScript.All(List.of()))));
    ValidationException e =
        assertThrows(ValidationException.class, () -> validator.applyTransaction(tx, witnesses));
    assertTrue(
        e.getMessage().startsWith("withdrawal reward account on wrong network ("), e.getMessage());
    ConwayApplyTxErr.WrongNetworkWithdrawal err =
        assertInstanceOf(ConwayApplyTxErr.WrongNetworkWithdrawal.class, structured(e));
    assertEquals(0, err.network());
    assertEquals(2, err.rewardAccounts().size());
    // Credential's Ord: ScriptHashObj before KeyHashObj.
    assertArrayEquals(scriptAccount, err.rewardAccounts().get(0));
    assertArrayEquals(keyAccount, err.rewardAccounts().get(1));
  }

  @Test
  @DisplayName("(-) at the Dijkstra major the reason stays text: that sum has no such constructor")
  void dijkstraMajorKeepsTheTextReject() {
    List<Transaction.Withdrawal> withdrawals =
        List.of(new Transaction.Withdrawal(account(0xE1, 0x22), 1_000));
    Transaction tx = withdrawalTx(4, withdrawals);
    LedgerValidator validator = withdrawalValidator(withdrawals, 12);
    ValidationException e =
        assertThrows(
            ValidationException.class,
            () -> validator.applyTransaction(tx, new WitnessSet(List.of())));
    assertTrue(
        e.getMessage().startsWith("withdrawal reward account on wrong network ("), e.getMessage());
    assertTrue(e.structuredError().isEmpty(), e.structuredError().toString());
  }

  // ---- ProposalReturnAccountDoesNotExist -------------------------------------------------------

  private static Transaction proposalTx(int seed) {
    byte[] returnAccount = filled(29, 0x44);
    returnAccount[0] = (byte) 0xE0; // a key account, testnet
    Governance.ProposalProcedure proposal =
        new Governance.ProposalProcedure(
            GOV_DEPOSIT, returnAccount, new Governance.GovAction.InfoAction());
    return tx(
        seed,
        List.of(output(1_000_000)),
        0,
        0,
        -1,
        List.of(),
        MultiAsset.EMPTY,
        new Governance.TxGovernance(List.of(proposal), Map.of()));
  }

  @Test
  @DisplayName("(+) an unregistered return account: ProposalReturnAccountDoesNotExist(account)")
  void unregisteredReturnAccountIsStructured() {
    Transaction tx = proposalTx(5);
    LedgerValidator validator =
        new LedgerValidator(utxo(UtxoEntry.ofCoin(1_000_000 + GOV_DEPOSIT)), PP, 0);
    validator.setCertState(CertState.EMPTY);
    ValidationException e =
        assertThrows(
            ValidationException.class,
            () -> validator.applyTransaction(tx, new WitnessSet(List.of())));
    assertTrue(e.getMessage().contains("(ProposalReturnAccountDoesNotExist)"), e.getMessage());
    ConwayApplyTxErr.ProposalReturnAccountDoesNotExist err =
        assertInstanceOf(ConwayApplyTxErr.ProposalReturnAccountDoesNotExist.class, structured(e));
    assertArrayEquals(tx.governanceProposals().get(0).rewardAccount(), err.rewardAccount());
  }

  @Test
  @DisplayName("(-) in the bootstrap phase (major 9) the return account is not judged")
  void bootstrapPhaseDoesNotJudgeTheReturnAccount() {
    Transaction tx = proposalTx(6);
    LedgerValidator validator =
        new LedgerValidator(utxo(UtxoEntry.ofCoin(1_000_000 + GOV_DEPOSIT)), PP, 0);
    validator.setCertState(CertState.EMPTY);
    validator.setProtocolMajor(9);
    try {
      validator.applyTransaction(tx, new WitnessSet(List.of()));
    } catch (ValidationException e) {
      assertTrue(
          e.structuredError()
              .map(s -> !(s instanceof ConwayApplyTxErr.ProposalReturnAccountDoesNotExist))
              .orElse(true),
          e.getMessage());
    }
  }

  // ---- multi-asset ValueNotConserved -----------------------------------------------------------

  private static WitnessSet policyWitness() {
    return new WitnessSet(
        List.of(),
        List.of(new WitnessSet.NativeScriptWitness(POLICY, new NativeScript.All(List.of()))));
  }

  @Test
  @DisplayName("(+) 10 of an asset in, 7 out: ValueNotConserved with both Values")
  void assetImbalanceCarriesBothValues() {
    UtxoEntry in = new UtxoEntry(2_000_000, null, new MultiAsset(Map.of(ASSET, BigInteger.TEN)));
    Transaction tx =
        tx(7, List.of(output(1_000_000, 7)), 1_000_000, 0, -1, List.of(), MultiAsset.EMPTY, null);
    ValidationException e =
        assertThrows(
            ValidationException.class,
            () ->
                new LedgerValidator(utxo(in), PP, 0)
                    .applyTransaction(tx, new WitnessSet(List.of())));
    assertTrue(e.getMessage().startsWith("multi-asset not conserved for "), e.getMessage());
    ConwayApplyTxErr.ValueNotConserved err =
        assertInstanceOf(ConwayApplyTxErr.ValueNotConserved.class, structured(e));
    assertEquals(2_000_000L, err.consumedCoin());
    assertEquals(2_000_000L, err.producedCoin());
    assertEquals(Map.of(ASSET, BigInteger.TEN), err.consumed().quantities());
    assertEquals(Map.of(ASSET, BigInteger.valueOf(7)), err.produced().quantities());
  }

  @Test
  @DisplayName("(+) a burn is on the produced side, a mint on the consumed side")
  void mintAndBurnAreOnTheirMarySides() {
    UtxoEntry in = new UtxoEntry(2_000_000, null, new MultiAsset(Map.of(ASSET, BigInteger.TEN)));
    // burn 2: consumed 10, produced 7 + 2 = 9
    Transaction burn =
        tx(
            8,
            List.of(output(1_000_000, 7)),
            1_000_000,
            0,
            -1,
            List.of(),
            new MultiAsset(Map.of(ASSET, BigInteger.valueOf(-2))),
            null);
    ConwayApplyTxErr.ValueNotConserved err =
        assertInstanceOf(
            ConwayApplyTxErr.ValueNotConserved.class,
            structured(
                assertThrows(
                    ValidationException.class,
                    () ->
                        new LedgerValidator(utxo(in), PP, 0)
                            .applyTransaction(burn, policyWitness()))));
    assertEquals(Map.of(ASSET, BigInteger.TEN), err.consumed().quantities());
    assertEquals(Map.of(ASSET, BigInteger.valueOf(9)), err.produced().quantities());
    // mint 2: consumed 10 + 2 = 12, produced 7
    Transaction mint =
        tx(
            9,
            List.of(output(1_000_000, 7)),
            1_000_000,
            0,
            -1,
            List.of(),
            new MultiAsset(Map.of(ASSET, BigInteger.TWO)),
            null);
    ConwayApplyTxErr.ValueNotConserved err2 =
        assertInstanceOf(
            ConwayApplyTxErr.ValueNotConserved.class,
            structured(
                assertThrows(
                    ValidationException.class,
                    () ->
                        new LedgerValidator(utxo(in), PP, 0)
                            .applyTransaction(mint, policyWitness()))));
    assertEquals(Map.of(ASSET, BigInteger.valueOf(12)), err2.consumed().quantities());
    assertEquals(Map.of(ASSET, BigInteger.valueOf(7)), err2.produced().quantities());
  }

  @Test
  @DisplayName("(-) balanced assets, including a balanced burn, still apply")
  void balancedAssetsApply() {
    UtxoEntry in = new UtxoEntry(2_000_000, null, new MultiAsset(Map.of(ASSET, BigInteger.TEN)));
    Transaction transfer =
        tx(10, List.of(output(1_000_000, 10)), 1_000_000, 0, -1, List.of(), MultiAsset.EMPTY, null);
    assertDoesNotThrow(
        () ->
            new LedgerValidator(utxo(in), PP, 0)
                .applyTransaction(transfer, new WitnessSet(List.of())));
    Transaction burn =
        tx(
            11,
            List.of(output(1_000_000, 8)),
            1_000_000,
            0,
            -1,
            List.of(),
            new MultiAsset(Map.of(ASSET, BigInteger.valueOf(-2))),
            null);
    assertDoesNotThrow(
        () -> new LedgerValidator(utxo(in), PP, 0).applyTransaction(burn, policyWitness()));
  }

  @Test
  @DisplayName("(-) a coin-only imbalance keeps the coin-only Value")
  void coinOnlyImbalanceKeepsEmptyBundles() {
    Transaction tx = tx(12, List.of(output(500_000)), 0, 0, -1, List.of(), MultiAsset.EMPTY, null);
    ConwayApplyTxErr.ValueNotConserved err =
        assertInstanceOf(
            ConwayApplyTxErr.ValueNotConserved.class,
            structured(
                assertThrows(
                    ValidationException.class,
                    () ->
                        new LedgerValidator(utxo(UtxoEntry.ofCoin(1_000_000)), PP, 0)
                            .applyTransaction(tx, new WitnessSet(List.of())))));
    assertEquals(1_000_000L, err.consumedCoin());
    assertEquals(500_000L, err.producedCoin());
    assertTrue(err.consumed().isEmpty() && err.produced().isEmpty());
  }
}
