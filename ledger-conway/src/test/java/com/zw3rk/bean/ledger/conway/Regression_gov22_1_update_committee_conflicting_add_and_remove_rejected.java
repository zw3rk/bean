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

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.crypto.Blake2b;
import com.zw3rk.bean.crypto.Ed25519;
import java.math.BigInteger;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.Test;

/**
 * GOV22-1: an {@code update_committee} action that both removes and adds the same cold credential
 * is rejected with {@code ConflictingCommitteeUpdate}.
 *
 * <p>Upstream cardano-ledger {@code Gov.hs:551-553} fails on the non-empty intersection of {@code
 * Map.keysSet membersToAdd} and {@code membersToRemove} ({@code GOV-34}, {@code GOV-69}), carrying
 * the conflicting credentials in ledger {@code Ord Credential} order ({@code ScriptHashObj} before
 * {@code KeyHashObj}, then the unsigned 28-byte hash). The ({@code -}) test tables an action whose
 * intersection holds both a script and a key credential — listed in the action in key-first order —
 * and asserts the rejection carries them script-first. The ({@code +}) test tables disjoint {@code
 * removed}/{@code added} sets and applies cleanly.
 */
final class Regression_gov22_1_update_committee_conflicting_add_and_remove_rejected {

  private static final byte[] SEED = filled(32, 0x42);

  private static byte[] filled(int n, int b) {
    byte[] a = new byte[n];
    Arrays.fill(a, (byte) b);
    return a;
  }

  private static Transaction.Output output(long coin) {
    return new Transaction.Output(filled(29, 0x60), Transaction.Value.ada(coin));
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

  /** A 29-byte account return address on testnet (header {@code e0}), so C11 passes. */
  private static byte[] returnAccount() {
    byte[] account = filled(29, 0x00);
    account[0] = (byte) 0xE0;
    return account;
  }

  private static Governance.GovAction.UpdateCommittee updateCommittee(
      List<Credential> removed, List<Governance.CommitteeMember> added) {
    return new Governance.GovAction.UpdateCommittee(
        Optional.empty(),
        removed,
        added,
        new Governance.UnitInterval(BigInteger.ZERO, BigInteger.ONE));
  }

  private static Transaction txWithProposal(
      byte[] txId, Transaction.Input spent, Governance.GovAction action) {
    Governance.ProposalProcedure proposal =
        new Governance.ProposalProcedure(0, returnAccount(), action);
    return new Transaction(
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
        new Governance.TxGovernance(List.of(proposal), Map.of()));
  }

  @Test
  void conflictingAddAndRemoveIsRejectedInCanonicalOrder() {
    // The key hash sorts below the script hash as raw bytes (0x00.. < 0xff..), so a hash-only
    // order would list the key first; the ledger Ord Credential puts ScriptHashObj first.
    Credential key = Credential.keyHash(filled(28, 0x00));
    Credential script = Credential.scriptHash(filled(28, 0xFF));
    Governance.GovAction.UpdateCommittee action =
        updateCommittee(
            List.of(key, script),
            List.of(
                new Governance.CommitteeMember(key, 100),
                new Governance.CommitteeMember(script, 200)));
    Transaction.Input spent = new Transaction.Input(filled(32, 0x01), 0);
    byte[] txId = Blake2b.hash256(new byte[] {0x22, 0x01});
    Transaction tx = txWithProposal(txId, spent, action);
    LedgerValidator validator = new LedgerValidator(utxoWith(spent, 1_000_000));

    ValidationException ex =
        assertThrows(
            ValidationException.class, () -> validator.applyTransaction(tx, witnessFor(txId)));
    assertTrue(
        ex.getMessage().contains("ConflictingCommitteeUpdate"),
        "rejection names the failure, was: " + ex.getMessage());
    ConwayApplyTxErr.ConflictingCommitteeUpdate ccu =
        assertInstanceOf(
            ConwayApplyTxErr.ConflictingCommitteeUpdate.class,
            ex.structuredError()
                .orElseThrow(() -> new AssertionError("rejection must carry a structured error")),
            "structured error type");
    assertEquals(2, ccu.members().size(), "both conflicting credentials are carried");
    // Canonical Ord Credential order: the script credential first, then the key credential.
    assertEquals(1, ccu.members().get(0).kind(), "script credential (kind 1) first");
    assertTrue(Arrays.equals(script.hash(), ccu.members().get(0).hash()), "script hash first");
    assertEquals(0, ccu.members().get(1).kind(), "key credential (kind 0) second");
    assertTrue(Arrays.equals(key.hash(), ccu.members().get(1).hash()), "key hash second");
  }

  @Test
  void disjointRemoveAndAddApplies() {
    Credential removed = Credential.keyHash(filled(28, 0x0A));
    Credential addedKey = Credential.keyHash(filled(28, 0x0B));
    Credential addedScript = Credential.scriptHash(filled(28, 0x0C));
    Governance.GovAction.UpdateCommittee action =
        updateCommittee(
            List.of(removed),
            List.of(
                new Governance.CommitteeMember(addedKey, 100),
                new Governance.CommitteeMember(addedScript, 200)));
    Transaction.Input spent = new Transaction.Input(filled(32, 0x01), 0);
    byte[] txId = Blake2b.hash256(new byte[] {0x22, 0x02});
    Transaction tx = txWithProposal(txId, spent, action);
    LedgerValidator validator = new LedgerValidator(utxoWith(spent, 1_000_000));

    assertDoesNotThrow(() -> validator.applyTransaction(tx, witnessFor(txId)));
  }
}
