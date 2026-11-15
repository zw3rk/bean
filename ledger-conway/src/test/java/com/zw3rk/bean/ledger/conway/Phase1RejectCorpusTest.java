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
package com.zw3rk.bean.ledger.conway;

import com.zw3rk.bean.crypto.Blake2b;
import com.zw3rk.bean.crypto.Ed25519;
import com.zw3rk.bean.testkit.RejectCorpus;
import java.math.BigInteger;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.Test;

/**
 * Phase-1 ledger reject corpus (HE-D / HE-D3). Every vector is a transaction bean's phase-1 must
 * reject; {@link LedgerValidator#applyTransaction} throws {@link ValidationException} for each. Run
 * by {@code make verify-rejects}; gates the phase-1 enforce-flip (HE-B6).
 *
 * <p>One vector per rule class that is enforced stateless-ly today. The state-dependent classes —
 * governance vote semantics (DisallowedVoters, GovActionsDoNotExist, …) and pool-registration
 * conservation — are gated on the authoritative CertState (HE-B2/B3/B4); their vectors land with
 * those steps. The patterns mirror {@link LedgerValidatorTest} so a vector breaks exactly one rule.
 */
final class Phase1RejectCorpusTest {

  private static final byte[] SEED = filled(32, 0x42);

  private static byte[] filled(int n, int b) {
    byte[] a = new byte[n];
    Arrays.fill(a, (byte) b);
    return a;
  }

  private static Transaction.Output output(long coin) {
    return new Transaction.Output(com.zw3rk.bean.testkit.TestAddresses.enterprise(0x00), Transaction.Value.ada(coin));
  }

  private static WitnessSet witnessFor(byte[] txId) {
    byte[] vkey = Ed25519.derivePublicKey(SEED);
    return new WitnessSet(List.of(new WitnessSet.VkeyWitness(vkey, Ed25519.sign(SEED, txId))));
  }

  private static Map<Transaction.Input, UtxoEntry> utxoWith(Transaction.Input input, long coin) {
    Map<Transaction.Input, UtxoEntry> utxo = new HashMap<>();
    utxo.put(input, UtxoEntry.ofCoin(coin));
    return utxo;
  }

  @Test
  void rejectsSpendingAnInputNotInTheUtxo() {
    Transaction.Input missing = new Transaction.Input(filled(32, 0x0A), 0);
    Transaction tx = new Transaction(new byte[32], List.of(missing), List.of(output(1_000_000)), 0);
    LedgerValidator validator = new LedgerValidator(Map.of());
    RejectCorpus.expectThrows(
        "phase1/BadInputsUTxO",
        ValidationException.class,
        "",
        () -> validator.applyTransaction(tx, new WitnessSet(List.of())));
  }

  @Test
  void rejectsAnEmptyInputSet() {
    // TX-13: the node rejects an empty input set (InputSetEmptyUTxO); bean must too.
    byte[] txId = Blake2b.hash256(new byte[] {13});
    Transaction tx = new Transaction(txId, List.of(), List.of(output(1)), 0);
    LedgerValidator validator = new LedgerValidator(new HashMap<>());
    RejectCorpus.expectThrows(
        "phase1/InputSetEmptyUTxO",
        ValidationException.class,
        "",
        () -> validator.applyTransaction(tx, new WitnessSet(List.of())));
  }

  @Test
  void rejectsValueNotConserved() {
    // TX-11: outputs (+ fee) must equal inputs. Valid witness, broken balance: input 1.17 ADA,
    // output 5 ADA — the surplus is conjured, so the network rejects (ValueNotConservedUTxO).
    Transaction.Input spent = new Transaction.Input(filled(32, 0x01), 0);
    byte[] txId = Blake2b.hash256(new byte[] {7});
    Transaction tx = new Transaction(txId, List.of(spent), List.of(output(5_000_000)), 170_000);
    LedgerValidator validator = new LedgerValidator(utxoWith(spent, 1_170_000));
    RejectCorpus.expectThrows(
        "phase1/ValueNotConservedUTxO",
        ValidationException.class,
        "",
        () -> validator.applyTransaction(tx, witnessFor(txId)));
  }

  @Test
  void rejectsAnInvalidVkeyWitness() {
    // TX-9 / UTXOW: the vkey signature must be over THIS tx's id. A signature over a different id
    // is a forged/replayed witness the node rejects (MissingVKeyWitnessesUTXOW / bad signature).
    Transaction.Input spent = new Transaction.Input(filled(32, 0x01), 0);
    byte[] txId = Blake2b.hash256(new byte[] {8});
    Transaction tx = new Transaction(txId, List.of(spent), List.of(output(1_000)), 0);
    byte[] wrongSig = Ed25519.sign(SEED, Blake2b.hash256(new byte[] {99})); // signs a different id
    WitnessSet ws =
        new WitnessSet(
            List.of(new WitnessSet.VkeyWitness(Ed25519.derivePublicKey(SEED), wrongSig)));
    LedgerValidator validator = new LedgerValidator(utxoWith(spent, 1_000));
    RejectCorpus.expectThrows(
        "phase1/BadVkeyWitness",
        ValidationException.class,
        "",
        () -> validator.applyTransaction(tx, ws));
  }

  @Test
  void rejectsADisallowedVoter() {
    // HE-B3 / GOV DisallowedVoters: the constitutional committee may not vote on an UpdateCommittee
    // action (cardano-ledger NoVotingAllowed). With a resolver that resolves the voted action's
    // type, this is enforced. Balanced + correctly witnessed, so DisallowedVoters is the sole
    // failure. (The state-dependent vote checks — GovActionsDoNotExist etc. — run monitor-only on
    // the live follow; see GovStateChecks / BlockValidator.governanceDivergences.)
    Transaction.Input spent = new Transaction.Input(filled(32, 0x01), 0);
    byte[] txId = Blake2b.hash256(new byte[] {20});
    Governance.GovActionId actionId = new Governance.GovActionId(filled(32, 0x0C), 0);
    Governance.GovAction update =
        new Governance.GovAction.UpdateCommittee(
            Optional.empty(),
            List.of(),
            List.of(),
            new Governance.UnitInterval(BigInteger.ONE, BigInteger.TWO));
    Governance.Voter cc = new Governance.Voter(Governance.Role.CC_HOT_KEY, filled(28, 0x07));
    Transaction tx =
        new Transaction(
            txId,
            List.of(spent),
            List.of(output(1_000_000)),
            0,
            0,
            0,
            Certificates.NONE,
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
            new Governance.TxGovernance(
                List.of(), Map.of(cc, Map.of(actionId, Governance.Vote.YES))));
    LedgerValidator validator =
        new LedgerValidator(
            utxoWith(spent, 1_000_000),
            null,
            -1,
            id -> id.equals(actionId) ? Optional.of(update) : Optional.empty());
    RejectCorpus.expectThrows(
        "phase1/DisallowedVoters",
        ValidationException.class,
        "DisallowedVoters",
        () -> validator.applyTransaction(tx, witnessFor(txId)));
  }
}
