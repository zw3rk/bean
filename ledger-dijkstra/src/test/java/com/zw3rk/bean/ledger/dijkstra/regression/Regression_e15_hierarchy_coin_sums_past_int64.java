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
import static com.zw3rk.bean.ledger.dijkstra.regression.HierarchyWire.body;
import static com.zw3rk.bean.ledger.dijkstra.regression.HierarchyWire.fee;
import static com.zw3rk.bean.ledger.dijkstra.regression.HierarchyWire.inputs;
import static com.zw3rk.bean.ledger.dijkstra.regression.HierarchyWire.keyHash;
import static com.zw3rk.bean.ledger.dijkstra.regression.HierarchyWire.outputs;
import static com.zw3rk.bean.ledger.dijkstra.regression.HierarchyWire.set;
import static com.zw3rk.bean.ledger.dijkstra.regression.HierarchyWire.signed;
import static com.zw3rk.bean.ledger.dijkstra.regression.HierarchyWire.subBody;
import static com.zw3rk.bean.ledger.dijkstra.regression.HierarchyWire.subTransactions;
import static com.zw3rk.bean.ledger.dijkstra.regression.HierarchyWire.transaction;
import static com.zw3rk.bean.ledger.dijkstra.regression.HierarchyWire.witnessSet;
import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.crypto.Blake2b;
import com.zw3rk.bean.ledger.conway.ConwayApplyTxErr;
import com.zw3rk.bean.ledger.conway.Credential;
import com.zw3rk.bean.ledger.conway.LeiosPrototype;
import com.zw3rk.bean.ledger.conway.ValidationException;
import com.zw3rk.bean.ledger.dijkstra.DijkstraLedgerValidator;
import com.zw3rk.bean.ledger.dijkstra.DijkstraTx;
import com.zw3rk.bean.ledger.dijkstra.regression.HierarchyWire.Field;
import java.util.Map;
import org.junit.jupiter.api.Test;

/**
 * E15: a hierarchy whose withdrawals, or whose refunds, sum to {@code 2^64} is refused, although
 * the sum of the two coins held as {@code long} is 0 and the rest of the hierarchy balances.
 *
 * <p>The rule, cardano-ledger {@code a8202cd7f3}: the consumed side adds the withdrawals and the
 * refunds as {@code Coin}, an unbounded {@code Integer} ({@code
 * eras/mary/impl/src/Cardano/Ledger/Mary/UTxO.hs:76-81}, summed over the levels by {@code
 * eras/dijkstra/impl/src/Cardano/Ledger/Dijkstra/UTxO.hs:90-103}; {@code
 * libs/cardano-ledger-core/src/Cardano/Ledger/Coin.hs:93}), so two coins of {@code 2^63} are {@code
 * 2^64} and cannot balance. The relays' {@code cardano-ledger-conway-1.22.1.0} sums the same way
 * ({@code Mary/UTxO.hs:81-86}, {@code Dijkstra/UTxO.hs:60-73}, {@code Coin.hs:91}).
 *
 * <p>bean's conservation adds the already summed {@code long}, so it does not see {@code 2^64}.
 * What refuses these hierarchies is the rule on each coin, which runs before conservation: a w36
 * withdrawal is compared with its account balance as the unsigned value it is (Q1, {@code
 * Entities.hs:345-351}), and every level's certificates declare the recorded deposit, or at most
 * the protocol's (E3, N9, {@code Conway/Rules/Deleg.hs:245-259}, {@code
 * Conway/Rules/GovCert.hs:234-242}). This test holds those two rules to the sums they guard.
 */
final class Regression_e15_hierarchy_coin_sums_past_int64 {

  private static final long TWO_TO_THE_63 = Long.MIN_VALUE;
  private static final long BALANCE = 250_000L;

  /** {@code [0, addr_keyhash]}: a native script the signing key satisfies. */
  private static final byte[] NATIVE =
      new CborWriter().writeArrayHeader(2).writeUInt(0).writeBytes(keyHash()).toByteArray();

  private static final byte[] NATIVE_HASH = nativeHash();

  private static byte[] nativeHash() {
    byte[] tagged = new byte[NATIVE.length + 1];
    System.arraycopy(NATIVE, 0, tagged, 1, NATIVE.length);
    return Blake2b.hash224(tagged);
  }

  private static byte[] rewardAccount(int header, byte[] hash) {
    byte[] account = new byte[29];
    account[0] = (byte) header;
    System.arraycopy(hash, 0, account, 1, 28);
    return account;
  }

  /**
   * A hierarchy whose parent withdraws {@code coin} from the signing key's reward account and
   * {@code coin} from the native script's, and pays out its input less the fee plus {@code
   * paidOut}.
   */
  private static byte[] withdrawingTwice(long coin, long paidOut) {
    byte[] withdrawals =
        new CborWriter()
            .writeMapHeader(2)
            .writeBytes(rewardAccount(0xE0, keyHash()))
            .writeUInt(coin)
            .writeBytes(rewardAccount(0xF0, NATIVE_HASH))
            .writeUInt(coin)
            .toByteArray();
    byte[] rawBody =
        body(
            inputs(PARENT_IN),
            outputs(PARENT_COIN - FEE + paidOut),
            fee(FEE),
            new Field(5, withdrawals),
            subTransactions(signed(subBody())));
    return transaction(rawBody, witnessSet(rawBody, new Field(1, set(NATIVE))), null);
  }

  private static DijkstraLedgerValidator w36Validator() {
    DijkstraLedgerValidator validator = HierarchyWire.validator(HierarchyWire.utxo());
    validator.setRewardAccounts(
        W36WithdrawalFixtures.registeredAccounts(
            Map.of(
                Credential.keyHash(keyHash()), BALANCE,
                Credential.scriptHash(NATIVE_HASH), BALANCE)));
    return validator;
  }

  /** (−) Two withdrawals of {@code 2^63}; outputs and fee equal the inputs. */
  @Test
  void twoWithdrawalsThatSumToTwoToThe64AreRefused() {
    byte[] tx = withdrawingTwice(TWO_TO_THE_63, 0);
    ValidationException refused =
        assertThrows(
            ValidationException.class,
            () -> w36Validator().validate(DijkstraTx.decodeTransaction(tx, LeiosPrototype.W42)));
    assertInstanceOf(
        ConwayApplyTxErr.ExceededBalancesInWithdrawals.class,
        refused.structuredError().orElse(null),
        refused.getMessage());
  }

  /** (−) Two refunds of {@code 2^63}; outputs and fee equal the inputs. */
  @Test
  void twoRefundsThatSumToTwoToThe64AreRefused() {
    byte[] tx =
        HierarchyCertificateFixtures.hierarchy(
            0,
            HierarchyCertificateFixtures.unregStake(TWO_TO_THE_63),
            HierarchyCertificateFixtures.unregDRep(TWO_TO_THE_63));
    ValidationException refused =
        assertThrows(
            ValidationException.class,
            () ->
                HierarchyCertificateFixtures.validator()
                    .validate(DijkstraTx.decodeTransaction(tx)));
    assertTrue(refused.getMessage().contains("RefundIncorrectDELEG"), refused.getMessage());
  }

  /** (+) Two withdrawals within their balances, paid out by the parent. */
  @Test
  void twoWithdrawalsWithinTheirBalancesAreAccepted() {
    long coin = BALANCE - 40_000L;
    byte[] tx = withdrawingTwice(coin, 2 * coin);
    assertDoesNotThrow(
        () -> w36Validator().validate(DijkstraTx.decodeTransaction(tx, LeiosPrototype.W42)));
  }
}
