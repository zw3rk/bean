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

import static com.zw3rk.bean.ledger.conway.regression.NdcGovFixtures.admissionValidator;
import static com.zw3rk.bean.ledger.conway.regression.NdcGovFixtures.blockValidator;
import static com.zw3rk.bean.ledger.conway.regression.NdcGovFixtures.filled;
import static com.zw3rk.bean.ledger.conway.regression.NdcGovFixtures.id;
import static com.zw3rk.bean.ledger.conway.regression.NdcGovFixtures.input;
import static com.zw3rk.bean.ledger.conway.regression.NdcGovFixtures.noWits;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;

import com.zw3rk.bean.crypto.Blake2b;
import com.zw3rk.bean.crypto.Ed25519;
import com.zw3rk.bean.ledger.conway.Certificates;
import com.zw3rk.bean.ledger.conway.ConwayApplyTxErr;
import com.zw3rk.bean.ledger.conway.ConwayBlockBody;
import com.zw3rk.bean.ledger.conway.GovState;
import com.zw3rk.bean.ledger.conway.Governance;
import com.zw3rk.bean.ledger.conway.LedgerValidator;
import com.zw3rk.bean.ledger.conway.MultiAsset;
import com.zw3rk.bean.ledger.conway.Transaction;
import com.zw3rk.bean.ledger.conway.UtxoEntry;
import com.zw3rk.bean.ledger.conway.ValidationException;
import com.zw3rk.bean.ledger.conway.WitnessSet;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/**
 * RV1: a voting-procedure author with a key credential must sign the transaction.
 *
 * <p>cardano-ledger {@code a8202cd7f3}, {@code eras/conway/impl/src/Cardano/Ledger/Conway/UTxO.hs}:
 * Conway's (and Dijkstra's, {@code Dijkstra/UTxO.hs:160}) {@code getWitsVKeyNeeded} is {@code
 * getConwayWitsVKeyNeeded} ({@code :132}), the union of the Shelley need set, the required signers
 * and {@code voterWitnesses} ({@code :172-180}). {@code voterWitnesses} ({@code :182-195}) inserts
 * the key hash of every key-credential {@code CommitteeVoter} and {@code DRepVoter} ({@code
 * credKeyHashWitness}, nothing for a script credential) and, unconditionally, the pool id of every
 * {@code StakePoolVoter}. UTXOW enforces the set ({@code Babbage/Rules/Utxow.hs:384}, {@code
 * validateNeededWitnesses}), and the failure is {@code MissingVKeyWitnessesUTXOW} ({@code
 * Conway/Rules/Utxow.hs:240}, UTXOW Sum 2). UTXOW runs ahead of the is_valid split, so the need
 * binds at admission and on both arms of the block path.
 *
 * <p>Bean added only the script voters (as scripts needed) and admitted and applied an unsigned
 * committee-hot-key, DRep-key or stake-pool vote.
 */
final class Regression_rv1_voter_key_witnesses {

  private static final byte[] CC_SEED = filled(32, 0x11);
  private static final byte[] DREP_SEED = filled(32, 0x22);
  private static final byte[] POOL_SEED = filled(32, 0x33);

  private static final Governance.GovActionId ACTION = new Governance.GovActionId(id(0x71), 0);

  private static byte[] keyHash(byte[] seed) {
    return Blake2b.hash224(Ed25519.derivePublicKey(seed));
  }

  private static Governance.Voter voter(Governance.Role role, byte[] seed) {
    return new Governance.Voter(role, keyHash(seed));
  }

  private static WitnessSet signedBy(byte[] txId, byte[]... seeds) {
    List<WitnessSet.VkeyWitness> witnesses =
        java.util.Arrays.stream(seeds)
            .map(s -> new WitnessSet.VkeyWitness(Ed25519.derivePublicKey(s), Ed25519.sign(s, txId)))
            .toList();
    return new WitnessSet(witnesses);
  }

  private static GovState tabledInfo() {
    return GovState.seeded(
        Map.of(
            ACTION,
            new Governance.ProposalProcedure(
                0, NdcGovFixtures.account(0x61), new Governance.GovAction.InfoAction())),
        Map.of());
  }

  private static Transaction voting(int seed, Governance.Voter... voters) {
    Map<Governance.Voter, Map<Governance.GovActionId, Governance.Vote>> votes = new HashMap<>();
    for (Governance.Voter v : voters) {
      votes.put(v, Map.of(ACTION, Governance.Vote.YES));
    }
    return NdcGovFixtures.tx(
        seed, input(1), Certificates.NONE, new Governance.TxGovernance(List.of(), votes));
  }

  /** The same votes, claimed chain-invalid, with one vkey-free collateral input. */
  private static Transaction votingInvalid(int seed, Governance.Voter... voters) {
    Transaction t = voting(seed, voters);
    return new Transaction(
        t.txId(),
        t.inputs(),
        t.outputs(),
        t.fee(),
        0,
        0,
        Certificates.NONE,
        new Transaction.Collateral(List.of(input(2)), null, 0),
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
        t.governance());
  }

  private static LedgerValidator admission() {
    LedgerValidator v = admissionValidator(input(1));
    v.setGovState(tabledInfo());
    return v;
  }

  private static LedgerValidator block() {
    LedgerValidator v = blockValidator(input(1));
    v.setGovState(tabledInfo());
    v.beginBlock();
    return v;
  }

  private static LedgerValidator blockWithCollateral() {
    Map<Transaction.Input, UtxoEntry> utxo = NdcGovFixtures.utxo(input(1), input(2));
    LedgerValidator v =
        new LedgerValidator(utxo, new com.zw3rk.bean.ledger.conway.ProtocolParams(0, 0));
    v.setEpochOfSlot(slot -> slot / NdcGovFixtures.EPOCH_SLOTS);
    v.setGovState(tabledInfo());
    v.beginBlock();
    return v;
  }

  private static ConwayBlockBody.BlockTransaction inBlock(
      Transaction tx, WitnessSet ws, boolean valid) {
    return new ConwayBlockBody.BlockTransaction(tx, filled(10, 0), ws, filled(10, 0), null, valid);
  }

  private static void assertMissing(ValidationException refused, byte[] keyHash) {
    ConwayApplyTxErr.MissingSignatories err =
        assertInstanceOf(
            ConwayApplyTxErr.MissingSignatories.class, refused.structuredError().orElseThrow());
    assertEquals(1, err.keyHashes().size(), refused.getMessage());
    assertArrayEquals(keyHash, err.keyHashes().get(0));
  }

  // ---- (-) admission -----------------------------------------------------------------------

  @Test
  void anUnsignedCommitteeHotKeyVoteIsRefusedAtAdmission() {
    Transaction tx = voting(1, voter(Governance.Role.CC_HOT_KEY, CC_SEED));
    ValidationException refused =
        assertThrows(ValidationException.class, () -> admission().applyTransaction(tx, noWits()));
    assertMissing(refused, keyHash(CC_SEED));
  }

  @Test
  void anUnsignedDRepKeyVoteIsRefusedAtAdmission() {
    Transaction tx = voting(2, voter(Governance.Role.DREP_KEY, DREP_SEED));
    ValidationException refused =
        assertThrows(ValidationException.class, () -> admission().applyTransaction(tx, noWits()));
    assertMissing(refused, keyHash(DREP_SEED));
  }

  @Test
  void anUnsignedStakePoolVoteIsRefusedAtAdmission() {
    Transaction tx = voting(3, voter(Governance.Role.POOL_KEY, POOL_SEED));
    ValidationException refused =
        assertThrows(ValidationException.class, () -> admission().applyTransaction(tx, noWits()));
    assertMissing(refused, keyHash(POOL_SEED));
  }

  /** One signer of three: the two unsigned voters are both reported. */
  @Test
  void everyUnsignedVoterIsReported() {
    Transaction tx =
        voting(
            4,
            voter(Governance.Role.CC_HOT_KEY, CC_SEED),
            voter(Governance.Role.DREP_KEY, DREP_SEED),
            voter(Governance.Role.POOL_KEY, POOL_SEED));
    ValidationException refused =
        assertThrows(
            ValidationException.class,
            () -> admission().applyTransaction(tx, signedBy(tx.txId(), DREP_SEED)));
    ConwayApplyTxErr.MissingSignatories err =
        assertInstanceOf(
            ConwayApplyTxErr.MissingSignatories.class, refused.structuredError().orElseThrow());
    assertEquals(2, err.keyHashes().size(), refused.getMessage());
  }

  /** A key that is both a voter and a required signer is one entry of the set. */
  @Test
  void aVoterThatIsAlsoARequiredSignerIsReportedOnce() {
    Transaction t = voting(5, voter(Governance.Role.POOL_KEY, POOL_SEED));
    Transaction tx =
        new Transaction(
            t.txId(),
            t.inputs(),
            t.outputs(),
            0,
            0,
            0,
            Certificates.NONE,
            Transaction.Collateral.NONE,
            List.of(keyHash(POOL_SEED)),
            Transaction.ValidityInterval.ALWAYS,
            MultiAsset.EMPTY,
            List.of(),
            -1,
            -1,
            List.of(),
            List.of(),
            List.of(),
            true,
            t.governance());
    ValidationException refused =
        assertThrows(ValidationException.class, () -> admission().applyTransaction(tx, noWits()));
    assertMissing(refused, keyHash(POOL_SEED));
  }

  // ---- (+) admission -----------------------------------------------------------------------

  @Test
  void aSignedCommitteeHotKeyVoteIsAdmitted() {
    Transaction tx = voting(1, voter(Governance.Role.CC_HOT_KEY, CC_SEED));
    assertDoesNotThrow(() -> admission().applyTransaction(tx, signedBy(tx.txId(), CC_SEED)));
  }

  @Test
  void aSignedDRepKeyVoteIsAdmitted() {
    Transaction tx = voting(2, voter(Governance.Role.DREP_KEY, DREP_SEED));
    assertDoesNotThrow(() -> admission().applyTransaction(tx, signedBy(tx.txId(), DREP_SEED)));
  }

  @Test
  void aSignedStakePoolVoteIsAdmitted() {
    Transaction tx = voting(3, voter(Governance.Role.POOL_KEY, POOL_SEED));
    assertDoesNotThrow(() -> admission().applyTransaction(tx, signedBy(tx.txId(), POOL_SEED)));
  }

  /** Script voters need a script, not a key: {@code credKeyHashWitness} is Nothing for them. */
  @Test
  void scriptVotersNeedNoKeyWitness() {
    Transaction tx =
        voting(
            6,
            new Governance.Voter(Governance.Role.CC_HOT_SCRIPT, filled(28, 0x44)),
            new Governance.Voter(Governance.Role.DREP_SCRIPT, filled(28, 0x45)));
    assertDoesNotThrow(() -> admission().applyTransaction(tx, noWits()));
  }

  // ---- the block path, both arms -----------------------------------------------------------

  @Test
  void theBlockPathRefusesAnUnsignedVoteOnTheValidArm() {
    Transaction tx = voting(7, voter(Governance.Role.POOL_KEY, POOL_SEED));
    LedgerValidator v = block();
    ValidationException refused =
        assertThrows(
            ValidationException.class,
            () -> v.applyBlockTransaction(inBlock(tx, noWits(), true), 10));
    assertMissing(refused, keyHash(POOL_SEED));
  }

  @Test
  void theBlockPathAppliesASignedVoteOnTheValidArm() {
    Transaction tx = voting(7, voter(Governance.Role.POOL_KEY, POOL_SEED));
    LedgerValidator v = block();
    assertDoesNotThrow(
        () -> v.applyBlockTransaction(inBlock(tx, signedBy(tx.txId(), POOL_SEED), true), 10));
  }

  @Test
  void theBlockPathRefusesAnUnsignedVoteOnTheInvalidArm() {
    Transaction tx = votingInvalid(8, voter(Governance.Role.DREP_KEY, DREP_SEED));
    LedgerValidator v = blockWithCollateral();
    ValidationException refused =
        assertThrows(
            ValidationException.class,
            () -> v.applyBlockTransaction(inBlock(tx, noWits(), false), 10));
    assertMissing(refused, keyHash(DREP_SEED));
  }

  @Test
  void theBlockPathAppliesASignedVoteOnTheInvalidArm() {
    Transaction tx = votingInvalid(8, voter(Governance.Role.DREP_KEY, DREP_SEED));
    LedgerValidator v = blockWithCollateral();
    assertDoesNotThrow(
        () -> v.applyBlockTransaction(inBlock(tx, signedBy(tx.txId(), DREP_SEED), false), 10));
  }
}
