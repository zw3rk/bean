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
import java.util.OptionalLong;
import org.junit.jupiter.api.Test;

/**
 * GOV23-2: an {@code update_committee} action that adds a member whose term-end epoch is at or
 * before the current epoch is rejected with {@code ExpirationEpochTooSmall}.
 *
 * <p>Upstream cardano-ledger {@code Gov.hs:555-556} fails on {@code Map.filter (<= currentEpoch)
 * membersToAdd}. The member epoch is an unsigned {@code Word64} (N13), so the bound is an unsigned
 * comparison: a term at or above 2<sup>63</sup> arrives as a negative {@code long} and must still
 * compare above any realistic current epoch. The ({@code -}) tests wire {@code epochOfSlot} with
 * {@code currentEpoch = 10} and arm a validation slot, then table members expiring at 10 (equal)
 * and 9 (smaller) and assert the rejection names {@code ExpirationEpochTooSmall} — through the GOV
 * path and through the pool-retirement revalidation path. The ({@code +}) tests accept a member
 * expiring at 11 and at {@code 1L << 63}, and accept anything while no epoch context is wired
 * (fail-open).
 */
final class Regression_gov23_2_committee_member_expiration_epoch_too_small {

  private static final byte[] SEED = filled(32, 0x42);
  private static final long CURRENT_EPOCH = 10L;
  private static final long SLOT = 500L;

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

  private static Governance.GovAction.UpdateCommittee updateCommittee(long... epochs) {
    List<Governance.CommitteeMember> added = new java.util.ArrayList<>();
    int tag = 0x0B;
    for (long epoch : epochs) {
      added.add(new Governance.CommitteeMember(Credential.keyHash(filled(28, tag++)), epoch));
    }
    return new Governance.GovAction.UpdateCommittee(
        Optional.empty(),
        List.of(),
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
        new Governance.TxGovernance(List.of(proposal), Map.of()),
        false);
  }

  /** An admission validator with the epoch map wired (currentEpoch 10). */
  private static LedgerValidator validator(Transaction.Input spent) {
    LedgerValidator v = new LedgerValidator(utxoWith(spent, 1_000_000));
    v.setEpochOfSlot(slot -> CURRENT_EPOCH);
    return v;
  }

  /**
   * Arm the recorded validation slot through the public validity-interval entry point, then run
   * admission.
   */
  private static void applyAtSlot(LedgerValidator v, Transaction tx, WitnessSet witness) {
    v.requireValidityInterval(tx, SLOT);
    v.applyTransaction(tx, witness);
  }

  private static ValidationException refusedAtSlot(
      LedgerValidator v, Transaction tx, WitnessSet witness) {
    v.requireValidityInterval(tx, SLOT);
    return assertThrows(ValidationException.class, () -> v.applyTransaction(tx, witness));
  }

  // ---- (-) -------------------------------------------------------------------------------

  /** (−) A member expiring at the current epoch is rejected through the GOV path. */
  @Test
  void memberExpiringAtCurrentEpochIsRejected() {
    Transaction.Input spent = new Transaction.Input(filled(32, 0x01), 0);
    byte[] txId = Blake2b.hash256(new byte[] {0x23, 0x11});
    Transaction tx = txWithProposal(txId, spent, updateCommittee(CURRENT_EPOCH));

    ValidationException ex = refusedAtSlot(validator(spent), tx, witnessFor(txId));
    assertTrue(
        ex.getMessage().contains("ExpirationEpochTooSmall"),
        "the rejection names the failure, was: " + ex.getMessage());
  }

  /** (−) A member expiring before the current epoch is rejected through the GOV path. */
  @Test
  void memberExpiringBeforeCurrentEpochIsRejected() {
    Transaction.Input spent = new Transaction.Input(filled(32, 0x02), 0);
    byte[] txId = Blake2b.hash256(new byte[] {0x23, 0x12});
    Transaction tx = txWithProposal(txId, spent, updateCommittee(CURRENT_EPOCH - 1));

    ValidationException ex = refusedAtSlot(validator(spent), tx, witnessFor(txId));
    assertTrue(
        ex.getMessage().contains("ExpirationEpochTooSmall"),
        "the rejection names the failure, was: " + ex.getMessage());
  }

  /**
   * (−) The pool-retirement revalidation path drops the same proposal: with a certificate present
   * (so the retirement rule runs) and the epoch context wired, a member at the current epoch is
   * rejected there too.
   */
  @Test
  void memberExpiringAtCurrentEpochIsRejectedOnPoolRetirementRevalidation() {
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
            CostModels.EMPTY,
            Ratio.ZERO,
            Ratio.ZERO,
            0,
            0,
            0,
            0,
            18);
    Transaction.Input spent = new Transaction.Input(filled(32, 0x03), 0);
    LedgerValidator v = new LedgerValidator(utxoWith(spent, 1_000_000), pp);
    v.setEpochOfSlot(slot -> CURRENT_EPOCH);
    byte[] txId = Blake2b.hash256(new byte[] {0x23, 0x13});
    Transaction bare = txWithProposal(txId, spent, updateCommittee(CURRENT_EPOCH));
    Certificates certs =
        new Certificates(
            1,
            0,
            false,
            0,
            0,
            List.of(
                new Cert.RegStaking(Credential.keyHash(filled(28, 0x31)), OptionalLong.empty())));
    Governance.ProposalProcedure proposal = bare.governanceProposals().get(0);
    Transaction tx =
        new Transaction(
            txId,
            List.of(spent),
            List.of(output(1_000_000)),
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
            new Governance.TxGovernance(List.of(proposal), Map.of()),
            false);

    ValidationException ex =
        assertThrows(ValidationException.class, () -> v.requirePoolRetirementEpoch(tx, SLOT));
    assertTrue(
        ex.getMessage().contains("ExpirationEpochTooSmall"),
        "the rejection names the failure, was: " + ex.getMessage());
  }

  // ---- (+) -------------------------------------------------------------------------------

  /** (+) A member expiring after the current epoch is accepted. */
  @Test
  void memberExpiringAfterCurrentEpochIsAccepted() {
    Transaction.Input spent = new Transaction.Input(filled(32, 0x04), 0);
    byte[] txId = Blake2b.hash256(new byte[] {0x23, 0x14});
    Transaction tx = txWithProposal(txId, spent, updateCommittee(CURRENT_EPOCH + 1));

    assertDoesNotThrow(() -> applyAtSlot(validator(spent), tx, witnessFor(txId)));
  }

  /**
   * (+) A member epoch at 2<sup>63</sup> is a negative {@code long} but an unsigned giant: the
   * unsigned comparison still accepts it.
   */
  @Test
  void unsignedHugeMemberEpochIsAccepted() {
    Transaction.Input spent = new Transaction.Input(filled(32, 0x05), 0);
    byte[] txId = Blake2b.hash256(new byte[] {0x23, 0x15});
    Transaction tx = txWithProposal(txId, spent, updateCommittee(1L << 63));

    assertDoesNotThrow(() -> applyAtSlot(validator(spent), tx, witnessFor(txId)));
  }

  /** (+) With no epoch context wired the check stays fail-open. */
  @Test
  void noEpochContextDisablesTheCheck() {
    Transaction.Input spent = new Transaction.Input(filled(32, 0x06), 0);
    byte[] txId = Blake2b.hash256(new byte[] {0x23, 0x16});
    Transaction tx = txWithProposal(txId, spent, updateCommittee(CURRENT_EPOCH - 1));
    LedgerValidator v = new LedgerValidator(utxoWith(spent, 1_000_000));

    assertDoesNotThrow(() -> v.applyTransaction(tx, witnessFor(txId)));
  }
}
