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
import static com.zw3rk.bean.ledger.dijkstra.regression.HierarchyWire.signed;
import static com.zw3rk.bean.ledger.dijkstra.regression.HierarchyWire.subTransactions;
import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.ledger.conway.LeiosPrototype;
import com.zw3rk.bean.ledger.conway.ValidationException;
import com.zw3rk.bean.ledger.dijkstra.DijkstraLedgerValidator;
import com.zw3rk.bean.ledger.dijkstra.DijkstraTx;
import com.zw3rk.bean.ledger.dijkstra.regression.HierarchyWire.Field;
import java.util.Optional;
import org.junit.jupiter.api.Test;

/**
 * Q21: a {@code prototype-2026w36} {@code account_balance_intervals} (body key 26) or {@code
 * starting_account_balance_intervals} (key 27) entry whose reward account is on another network is
 * refused.
 *
 * <p>The rule, the Leios testnet's cardano-ledger {@code d93c6546}: ENTITIES runs {@code
 * validateAccountBalanceIntervals network accounts txBody} and {@code
 * validateStartingAccountBalanceIntervals network originalAccounts txBody} on the top transaction
 * ({@code eras/dijkstra/impl/src/Cardano/Ledger/Dijkstra/Rules/Entities.hs:283-284}), and
 * SUBENTITIES runs the first on every sub-transaction ({@code Rules/SubEntities.hs:260}). Each
 * fails with {@code WrongNetworkInAccountBalanceIntervals} / {@code
 * WrongNetworkInStartingAccountBalanceIntervals} for every account whose {@code aaNetworkId} is not
 * the ledger's network ({@code Entities.hs:467-471}, {@code :481-496}, {@code :498-513}). The pin
 * {@code a8202cd7f3} is the same ({@code Entities.hs:286-287}, {@code :418}, {@code :428-460};
 * {@code SubEntities.hs:259}). The w35 ledger {@code f3104f00} keys the map by credential, which
 * names no network, and the relays' {@code cardano-ledger-conway-1.22.1.0} has no such rule; the
 * owner ruled on 2026-10-14 that the Dijkstra era follows {@code d93c6546}.
 *
 * <p>bean decoded the map and discarded it, so the wrong-network account was never looked at.
 */
final class Regression_q21_account_balance_intervals_wrong_network {

  /** A testnet enterprise address, so a network-checking validator accepts the outputs. */
  private static final byte[] ADDRESS = enterpriseAddress();

  private static byte[] enterpriseAddress() {
    byte[] address = new byte[29];
    address[0] = 0x60;
    System.arraycopy(HierarchyWire.keyHash(), 0, address, 1, 28);
    return address;
  }

  /** Key 1: one output of {@code coin} to {@link #ADDRESS}. */
  private static Field outputs(long coin) {
    return new Field(
        1,
        new CborWriter()
            .writeArrayHeader(1)
            .writeMapHeader(2)
            .writeUInt(0)
            .writeBytes(ADDRESS)
            .writeUInt(1)
            .writeUInt(coin)
            .toByteArray());
  }

  /** A reward account {@code 0xE<network> || 28-byte hash}. */
  private static byte[] rewardAccount(int network) {
    byte[] account = HierarchyWire.filled(29, 0x2A);
    account[0] = (byte) (0xE0 | network);
    return account;
  }

  /** Key 26 or 27 keyed by reward account (w36): {@code {account => [1, nil]}}. */
  private static Field intervals(int key, byte[] account) {
    return new Field(
        key,
        new CborWriter()
            .writeMapHeader(1)
            .writeBytes(account)
            .writeArrayHeader(2)
            .writeUInt(1)
            .writeNull()
            .toByteArray());
  }

  /** Key 26 keyed by credential (w35): {@code {[0, hash] => [1, nil]}}. */
  private static Field credentialIntervals() {
    return new Field(
        26,
        new CborWriter()
            .writeMapHeader(1)
            .writeArrayHeader(2)
            .writeUInt(0)
            .writeBytes(HierarchyWire.filled(28, 0x2A))
            .writeArrayHeader(2)
            .writeUInt(1)
            .writeNull()
            .toByteArray());
  }

  private static byte[] singleLevel(Field extra) {
    return signed(body(inputs(PARENT_IN), outputs(PARENT_COIN - FEE), fee(FEE), extra));
  }

  private static byte[] hierarchyWithSubLevel(Field subExtra) {
    byte[] sub = signed(body(inputs(SUB_IN), outputs(SUB_COIN), subExtra));
    return signed(
        body(inputs(PARENT_IN), outputs(PARENT_COIN - FEE), fee(FEE), subTransactions(sub)));
  }

  /** A validator over the hierarchy's UTxO, judging the network {@code network} (-1: none). */
  private static DijkstraLedgerValidator validator(int network) {
    var utxo = HierarchyWire.utxo();
    return new DijkstraLedgerValidator(
        input -> Optional.ofNullable(utxo.get(input)), null, network);
  }

  private static void assertRefused(byte[] tx, String failure) {
    ValidationException refused =
        assertThrows(
            ValidationException.class,
            () -> validator(0).validate(DijkstraTx.decodeTransaction(tx, LeiosPrototype.W42)));
    assertTrue(refused.getMessage().contains(failure), refused.getMessage());
  }

  // ---- the defect -------------------------------------------------------------------------------

  /** (−) Key 26 names a mainnet reward account on a testnet ledger. */
  @Test
  void aWrongNetworkBalanceIntervalIsRefused() {
    assertRefused(
        singleLevel(intervals(26, rewardAccount(1))), "WrongNetworkInAccountBalanceIntervals");
  }

  /** (−) Key 27 names a mainnet reward account on a testnet ledger. */
  @Test
  void aWrongNetworkStartingBalanceIntervalIsRefused() {
    assertRefused(
        singleLevel(intervals(27, rewardAccount(1))),
        "WrongNetworkInStartingAccountBalanceIntervals");
  }

  /** (−) A sub-transaction's key 26 names a mainnet reward account. */
  @Test
  void aSubTransactionsWrongNetworkBalanceIntervalIsRefused() {
    assertRefused(
        hierarchyWithSubLevel(intervals(26, rewardAccount(1))),
        "WrongNetworkInAccountBalanceIntervals");
  }

  // ---- the valid neighbours ---------------------------------------------------------------------

  /** (+) The same intervals on the ledger's own network. */
  @Test
  void anIntervalOnTheLedgersNetworkIsAccepted() {
    assertDoesNotThrow(
        () ->
            validator(0)
                .validate(
                    DijkstraTx.decodeTransaction(
                        singleLevel(intervals(26, rewardAccount(0))), LeiosPrototype.W42)));
    assertDoesNotThrow(
        () ->
            validator(0)
                .validate(
                    DijkstraTx.decodeTransaction(
                        singleLevel(intervals(27, rewardAccount(0))), LeiosPrototype.W42)));
    assertDoesNotThrow(
        () ->
            validator(0)
                .validate(
                    DijkstraTx.decodeTransaction(
                        hierarchyWithSubLevel(intervals(26, rewardAccount(0))),
                        LeiosPrototype.W42)));
  }

  /** (+) With no network configured nothing is compared, as for every other network rule. */
  @Test
  void noConfiguredNetworkComparesNothing() {
    assertDoesNotThrow(
        () ->
            validator(-1)
                .validate(
                    DijkstraTx.decodeTransaction(
                        singleLevel(intervals(26, rewardAccount(1))), LeiosPrototype.W42)));
  }

  /** (+) A w35 interval is keyed by credential, which names no network. */
  @Test
  void aW35CredentialKeyedIntervalIsAccepted() {
    assertDoesNotThrow(
        () ->
            validator(0)
                .validate(
                    DijkstraTx.decodeTransaction(
                        singleLevel(credentialIntervals()), LeiosPrototype.NONE)));
  }
}
