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

import com.zw3rk.bean.crypto.Blake2b;
import com.zw3rk.bean.ledger.conway.Certificates;
import com.zw3rk.bean.ledger.conway.ConwayBlockBody;
import com.zw3rk.bean.ledger.conway.Credential;
import com.zw3rk.bean.ledger.conway.GovState;
import com.zw3rk.bean.ledger.conway.Governance;
import com.zw3rk.bean.ledger.conway.LedgerValidator;
import com.zw3rk.bean.ledger.conway.Mempool;
import com.zw3rk.bean.ledger.conway.MempoolTxs;
import com.zw3rk.bean.ledger.conway.MultiAsset;
import com.zw3rk.bean.ledger.conway.ProtocolParams;
import com.zw3rk.bean.ledger.conway.RewardAccountView;
import com.zw3rk.bean.ledger.conway.Transaction;
import com.zw3rk.bean.ledger.conway.UtxoEntry;
import com.zw3rk.bean.ledger.conway.WitnessSet;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * Shared builders of the NDC-3 / NDC-4 GOV regressions: a transaction that spends one input, pays
 * it back whole, and carries the governance and certificates under test. Nothing here judges
 * anything; every verdict a test reads comes from the production validator or mempool.
 */
final class NdcGovFixtures {

  /** The epoch length of the slot map the fixtures use: epoch {@code slot / 100}. */
  static final long EPOCH_SLOTS = 100;

  /** A key account address on the testnet, as {@code seed}. */
  static byte[] account(int seed) {
    byte[] account = filled(29, seed);
    account[0] = (byte) 0xE0;
    return account;
  }

  /** The same account as a script account. */
  static byte[] scriptAccount(int seed) {
    byte[] account = account(seed);
    account[0] = (byte) 0xF0;
    return account;
  }

  private NdcGovFixtures() {}

  static Transaction.Input input(int tag) {
    return new Transaction.Input(filled(32, tag), 0);
  }

  static byte[] id(int tag) {
    return Blake2b.hash256(new byte[] {0x4D, 0x43, (byte) tag});
  }

  static byte[] filled(int n, int value) {
    byte[] out = new byte[n];
    Arrays.fill(out, (byte) value);
    return out;
  }

  static WitnessSet noWits() {
    return new WitnessSet(List.of());
  }

  static Transaction tx(
      int seed, Transaction.Input in, Certificates certs, Governance.TxGovernance governance) {
    return new Transaction(
        id(seed),
        List.of(in),
        List.of(new Transaction.Output(com.zw3rk.bean.testkit.TestAddresses.noCredential(), Transaction.Value.ada(1_000))),
        0,
        0,
        0,
        certs,
        Transaction.Collateral.NONE,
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
        governance);
  }

  /** A transaction that tables {@code proposals} and casts nothing. */
  static Transaction proposing(
      int seed, Transaction.Input in, Governance.ProposalProcedure... proposals) {
    return tx(
        seed, in, Certificates.NONE, new Governance.TxGovernance(List.of(proposals), Map.of()));
  }

  /** A transaction that casts {@code votes} and tables nothing. */
  static Transaction voting(
      int seed, Transaction.Input in, Governance.Voter voter, Governance.GovActionId action) {
    return tx(
        seed,
        in,
        Certificates.NONE,
        new Governance.TxGovernance(List.of(), Map.of(voter, Map.of(action, Governance.Vote.YES))));
  }

  static Governance.ProposalProcedure proposal(byte[] returnAccount, Governance.GovAction action) {
    return new Governance.ProposalProcedure(0, returnAccount, action);
  }

  static Governance.ProposalProcedure proposalWithAnchor(
      byte[] returnAccount, Governance.GovAction action) {
    return new Governance.ProposalProcedure(
        0,
        returnAccount,
        action,
        Optional.of(new com.zw3rk.bean.ledger.conway.Cert.Anchor("https://a.example", id(9))));
  }

  static Governance.GovAction.ParameterChange parameterChange(
      Optional<Governance.GovActionId> prev, Optional<byte[]> guardrail) {
    // A10 (GOV Sum 1): an empty protocol_param_update is malformed at major 11+, so the vehicle
    // carries a well-formed non-empty update ({2: 1000}, maxBlockBodySize). No rule under test
    // reads the update content.
    return new Governance.GovAction.ParameterChange(
        prev, new byte[] {(byte) 0xa1, 0x02, 0x19, 0x03, (byte) 0xe8}, guardrail);
  }

  static Governance.GovAction.TreasuryWithdrawals withdrawing(
      Optional<byte[]> guardrail, byte[]... accounts) {
    return new Governance.GovAction.TreasuryWithdrawals(
        List.of(accounts),
        java.util.Collections.nCopies(accounts.length, 1L),
        accounts.length,
        guardrail);
  }

  /** A validator over {@code in}, armed for the registration rules as the mempool arms its own. */
  static LedgerValidator admissionValidator(Transaction.Input... inputs) {
    LedgerValidator v = new LedgerValidator(utxo(inputs), new ProtocolParams(0, 0));
    v.enforceRegistrationRules();
    v.setEpochOfSlot(slot -> slot / EPOCH_SLOTS);
    return v;
  }

  /** A validator that follows the chain: the block path, with no rule armed. */
  static LedgerValidator blockValidator(Transaction.Input... inputs) {
    LedgerValidator v = new LedgerValidator(utxo(inputs), new ProtocolParams(0, 0));
    v.setEpochOfSlot(slot -> slot / EPOCH_SLOTS);
    return v;
  }

  static Map<Transaction.Input, UtxoEntry> utxo(Transaction.Input... inputs) {
    Map<Transaction.Input, UtxoEntry> utxo = new HashMap<>();
    for (Transaction.Input in : inputs) {
      utxo.put(in, UtxoEntry.ofCoin(1_000));
    }
    return utxo;
  }

  /** Reward accounts at a tip where no stake credential is registered. */
  static RewardAccountView noRegisteredAccounts() {
    return new RewardAccountView() {
      @Override
      public Accounts lookup(java.util.Collection<Credential> credentials) {
        return new Accounts(new java.util.HashSet<>(credentials), Map.of(), 1L);
      }

      @Override
      public long accountsVersion() {
        return 1L;
      }
    };
  }

  /**
   * {@code tx} in a block, with a ring signature for every key voter the ring owns (RV1: a
   * key-credential voter must sign, cardano-ledger {@code a8202cd7f3} {@code
   * Conway/UTxO.hs:182-195}).
   */
  static ConwayBlockBody.BlockTransaction inBlock(Transaction tx) {
    return new ConwayBlockBody.BlockTransaction(
        tx, filled(10, 0), MempoolTxs.voterSignatures(tx), filled(10, 0), null, true);
  }

  /**
   * The witnesses {@code tx}'s key voters owe (RV1), signed by the test key ring: {@link #noWits()}
   * plus a signature for every key voter the ring owns.
   */
  static WitnessSet voterWits(Transaction tx) {
    return MempoolTxs.voterSignatures(tx);
  }

  /** {@code v.applyTransaction(tx, voterWits(tx))}: admission with the voters' signatures. */
  static void applySigned(LedgerValidator v, Transaction tx) {
    v.applyTransaction(tx, voterWits(tx));
  }

  /**
   * A full-validation mempool over {@code inputs}, with an (empty) governance state: an admission
   * validator without one cannot place a proposal's parent and refuses it (G1 follow-up).
   */
  static Mempool mempool(Transaction.Input... inputs) {
    Mempool mempool = new Mempool(utxo(inputs), new ProtocolParams(0, 0), -1, 1 << 20);
    mempool.setEpochOfSlot(slot -> slot / EPOCH_SLOTS);
    mempool.setGovStateSource(() -> GovState.EMPTY);
    return mempool;
  }

  static Mempool.Tx held(Transaction tx) {
    return MempoolTxs.signedOf(tx);
  }
}
