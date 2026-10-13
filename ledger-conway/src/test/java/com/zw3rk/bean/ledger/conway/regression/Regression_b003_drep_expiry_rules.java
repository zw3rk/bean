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

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborReader;
import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.ledger.conway.Credential;
import com.zw3rk.bean.ledger.conway.DRepActivity;
import com.zw3rk.bean.ledger.conway.DRepActivity.Step;
import com.zw3rk.bean.ledger.conway.DRepActivity.TxActivity;
import com.zw3rk.bean.ledger.conway.DelegationCerts;
import java.lang.foreign.MemorySegment;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.OptionalLong;
import java.util.Set;
import org.junit.jupiter.api.Test;

/**
 * The rules that move a DRep's expiry, one test per rule, on hand-built transactions (remediation
 * batch b003; defects P5 and T7 name the same rules in the accounting projection).
 *
 * <p>Upstream is cardano-ledger {@code a8202cd7f3}, under {@code
 * eras/conway/impl/src/Cardano/Ledger/Conway}:
 *
 * <ul>
 *   <li>a vote sets the expiry of a registered DRep to {@code epoch + dRepActivity - dormant
 *       epochs}: {@code Rules/Certs.hs:281-300}, {@code Rules/GovCert.hs:294-306};
 *   <li>{@code reg_drep} sets the same value from protocol version 10 on and {@code epoch +
 *       dRepActivity} in version 9, {@code update_drep} the first in every version, {@code
 *       unreg_drep} removes the DRep: {@code Rules/GovCert.hs:210-306};
 *   <li>a transaction that tables a proposal adds the dormant-epoch counter to every expiry the sum
 *       keeps at or above the current epoch and resets the counter: {@code Rules/Certs.hs:266-277},
 *       {@code :317-338};
 *   <li>both run before the transaction's certificates: {@code Rules/Certs.hs:232-249} to version
 *       10, {@code Rules/Ledger.hs:399-407} from 11;
 *   <li>a boundary that keeps no proposal with {@code enteredEpoch <= gasExpiresAfter} counts a
 *       dormant epoch: {@code Rules/Epoch.hs:199-205};
 *   <li>RATIFY leaves a DRep out when {@code reCurrentEpoch > drepExpiry} or it is not registered:
 *       {@code Rules/Ratify.hs:264-267}.
 * </ul>
 */
final class Regression_b003_drep_expiry_rules {

  private static final long ACTIVITY = 20L;
  private static final Credential A = key(0xA0);
  private static final Credential B = key(0xB0);
  private static final Credential SCRIPT = Credential.scriptHash(hash(0x5C));

  private static byte[] hash(int b) {
    byte[] h = new byte[28];
    Arrays.fill(h, (byte) b);
    return h;
  }

  private static Credential key(int b) {
    return Credential.keyHash(hash(b));
  }

  private static TxActivity votes(Credential... voters) {
    return new TxActivity(false, Set.of(voters), List.of());
  }

  private static TxActivity certs(Step... steps) {
    return new TxActivity(false, Set.of(), List.of(steps));
  }

  private static TxActivity proposal() {
    return new TxActivity(true, Set.of(), List.of());
  }

  // ---- registration, update, unregistration ----------------------------------------------------

  @Test
  void aRegistrationInProtocolVersionTenSubtractsTheDormantEpochs() {
    DRepActivity s =
        DRepActivity.of(Map.of(), 3).applyTx(certs(new Step.Register(A)), 100, ACTIVITY, 10);
    assertEquals(OptionalLong.of(100 + ACTIVITY - 3), s.expiryOf(A), "GovCert.hs:286-292");
    assertEquals(3, s.numDormantEpochs(), "a registration does not reset the counter");
  }

  @Test
  void aRegistrationInTheBootstrapPhaseDoesNotSubtractThem() {
    DRepActivity s =
        DRepActivity.of(Map.of(), 3).applyTx(certs(new Step.Register(A)), 100, ACTIVITY, 9);
    assertEquals(OptionalLong.of(100 + ACTIVITY), s.expiryOf(A), "GovCert.hs:289-290, version 9");
  }

  @Test
  void anUpdateRenewsARegisteredDRepInEveryVersion() {
    DRepActivity start = DRepActivity.of(Map.of(A, 50L), 2);
    for (int major : new int[] {9, 10, 11}) {
      assertEquals(
          OptionalLong.of(100 + ACTIVITY - 2),
          start.applyTx(certs(new Step.Update(A)), 100, ACTIVITY, major).expiryOf(A),
          "GovCert.hs:256-270 has no version test (major " + major + ")");
    }
    assertEquals(
        OptionalLong.empty(),
        start.applyTx(certs(new Step.Update(B)), 100, ACTIVITY, 10).expiryOf(B),
        "an update of an unregistered DRep registers nothing");
  }

  @Test
  void anUnregistrationRemovesTheDRep() {
    DRepActivity s =
        DRepActivity.of(Map.of(A, 50L, B, 60L), 0)
            .applyTx(certs(new Step.Unregister(A)), 40, ACTIVITY, 10);
    assertEquals(OptionalLong.empty(), s.expiryOf(A));
    assertEquals(OptionalLong.of(60L), s.expiryOf(B));
    assertTrue(s.expiredAt(A, 0), "an unregistered DRep is not in the ratio (Ratify.hs:265)");
  }

  // ---- votes -----------------------------------------------------------------------------------

  /**
   * Defect P5's case on the shared rules: registered in 10 with activity 20 (expiry 30), a vote in
   * 25 moves the expiry to 45, so the DRep still counts when RATIFY runs at 31.
   */
  @Test
  void aVoteRenewsTheVotersExpiry() {
    DRepActivity registered =
        DRepActivity.EMPTY.applyTx(certs(new Step.Register(A)), 10, ACTIVITY, 10);
    assertTrue(registered.expiredAt(A, 31), "without the vote the DRep is out at 31");

    DRepActivity voted = registered.applyTx(votes(A), 25, ACTIVITY, 10);
    assertEquals(OptionalLong.of(45L), voted.expiryOf(A), "Certs.hs:287-300");
    assertFalse(voted.expiredAt(A, 31), "its No or its silence stays in the denominator");
    assertFalse(voted.expiredAt(A, 45), "reCurrentEpoch == expiry is not expired (Ratify.hs:267)");
    assertTrue(voted.expiredAt(A, 46));
  }

  /** The valid neighbour: a DRep that never votes expires exactly at registration + activity. */
  @Test
  void aDRepThatNeverVotesExpiresAfterItsRegistrationWindow() {
    DRepActivity s = DRepActivity.EMPTY.applyTx(certs(new Step.Register(A)), 10, ACTIVITY, 10);
    assertFalse(s.expiredAt(A, 30));
    assertTrue(s.expiredAt(A, 31));
  }

  @Test
  void aVoteOfAnUnregisteredDRepMovesNothing() {
    DRepActivity start = DRepActivity.of(Map.of(A, 50L), 0);
    assertSame(start, start.applyTx(votes(B), 40, ACTIVITY, 10), "Map.adjust, Certs.hs:293");
  }

  @Test
  void aScriptDRepIsItsOwnCredential() {
    DRepActivity s =
        DRepActivity.of(Map.of(A, 50L, SCRIPT, 50L), 0).applyTx(votes(SCRIPT), 60, ACTIVITY, 10);
    assertEquals(OptionalLong.of(80L), s.expiryOf(SCRIPT));
    assertEquals(OptionalLong.of(50L), s.expiryOf(A));
  }

  // ---- dormant epochs --------------------------------------------------------------------------

  /** Defect T7's case: two dormant epochs, then a proposal; an earlier DRep's expiry grows by 2. */
  @Test
  void aProposalAddsTheDormantEpochsToEveryLiveExpiryAndResetsTheCounter() {
    DRepActivity quiet =
        DRepActivity.of(Map.of(A, 30L, B, 9L), 0).afterDormantEpoch().afterDormantEpoch();
    assertEquals(2, quiet.numDormantEpochs());

    DRepActivity s = quiet.applyTx(proposal(), 12, ACTIVITY, 10);
    assertEquals(OptionalLong.of(32L), s.expiryOf(A), "30 + 2 (Certs.hs:329-338)");
    assertEquals(
        OptionalLong.of(9L),
        s.expiryOf(B),
        "9 + 2 = 11 is still below the current epoch 12: that expiry stays (Certs.hs:335-337)");
    assertEquals(0, s.numDormantEpochs(), "the counter is reset (Certs.hs:327)");
  }

  @Test
  void anExpiryTheBumpBringsUpToTheCurrentEpochIsKept() {
    DRepActivity s = DRepActivity.of(Map.of(A, 10L), 2).applyTx(proposal(), 12, ACTIVITY, 10);
    assertEquals(OptionalLong.of(12L), s.expiryOf(A), "12 < 12 is false: the bump applies");
  }

  /** The valid neighbour: with no dormant epoch a proposal moves no expiry. */
  @Test
  void aProposalWithoutDormantEpochsMovesNothing() {
    DRepActivity start = DRepActivity.of(Map.of(A, 30L), 0);
    assertSame(start, start.applyTx(proposal(), 12, ACTIVITY, 10), "Certs.hs:323-324");
  }

  @Test
  void aTransactionWithoutAProposalLeavesTheCounter() {
    DRepActivity s = DRepActivity.of(Map.of(A, 30L), 2).applyTx(votes(A), 12, ACTIVITY, 10);
    assertEquals(2, s.numDormantEpochs());
    assertEquals(
        OptionalLong.of(12 + ACTIVITY - 2), s.expiryOf(A), "the vote subtracts the counter");
  }

  /**
   * The order inside one transaction: the dormant bump, then the votes, then the certificates
   * (Certs.hs:247-249 inside the base case, before any certificate). The vote and the registration
   * therefore see the counter already reset.
   */
  @Test
  void theBumpRunsBeforeTheVotesAndTheVotesBeforeTheCertificates() {
    DRepActivity s =
        DRepActivity.of(Map.of(A, 30L), 4)
            .applyTx(
                new TxActivity(true, Set.of(A, B), List.of(new Step.Register(B))),
                20,
                ACTIVITY,
                10);
    assertEquals(0, s.numDormantEpochs());
    assertEquals(
        OptionalLong.of(40L), s.expiryOf(A), "the vote replaces the bumped 34 by 20 + 20 - 0");
    assertEquals(
        OptionalLong.of(40L),
        s.expiryOf(B),
        "B's vote came before its registration and moved nothing; the registration set 20 + 20 -"
            + " 0");
  }

  @Test
  void anUnregistrationAfterAVoteInTheSameTransactionWins() {
    DRepActivity s =
        DRepActivity.of(Map.of(A, 30L), 0)
            .applyTx(
                new TxActivity(false, Set.of(A), List.of(new Step.Unregister(A))),
                20,
                ACTIVITY,
                10);
    assertEquals(OptionalLong.empty(), s.expiryOf(A));
  }

  @Test
  void aBoundaryIsDormantWhenNoKeptProposalCanStillBeVotedOn() {
    assertTrue(DRepActivity.boundaryIsDormant(7, List.of()), "no proposal at all");
    assertTrue(
        DRepActivity.boundaryIsDormant(7, List.of(6L, 5L)),
        "7 <= 6 is false: a proposal in its last tally epoch is not one to vote on");
    assertFalse(DRepActivity.boundaryIsDormant(7, List.of(6L, 7L)), "7 <= 7 (Epoch.hs:203)");
  }

  // ---- a state that tracks nothing
  // ---------------------------------------------------------------

  @Test
  void anUntrackedStateStaysUntrackedAndRefusesToJudge() {
    DRepActivity s = DRepActivity.UNTRACKED;
    assertFalse(s.tracked());
    assertSame(s, s.applyTx(certs(new Step.Register(A)), 10, ACTIVITY, 10));
    assertSame(s, s.afterDormantEpoch());
    assertThrows(IllegalStateException.class, () -> s.expiredAt(A, 10));
  }

  @Test
  void twoStatesBuiltDifferentlyAreEqualAndIterateAlike() {
    DRepActivity one =
        DRepActivity.EMPTY
            .applyTx(certs(new Step.Register(A)), 5, ACTIVITY, 10)
            .applyTx(certs(new Step.Register(B)), 5, ACTIVITY, 10);
    DRepActivity other = DRepActivity.of(Map.of(B, 25L, A, 25L), 0);
    assertEquals(one, other);
    assertEquals(List.copyOf(one.expiries().keySet()), List.copyOf(other.expiries().keySet()));
  }

  // ---- update_drep off the wire
  // ------------------------------------------------------------------

  /**
   * {@code update_drep = (18, drep_credential, anchor / nil)} is decoded as a DRep step, in its
   * place among the registrations and unregistrations of the same transaction.
   */
  @Test
  void theCertificateDecoderKeepsUpdateDRepInCertificateOrder() {
    CborWriter w = new CborWriter().writeArrayHeader(3);
    w.writeArrayHeader(4).writeUInt(16);
    credential(w, A).writeUInt(500_000_000L).writeNull(); // reg_drep A
    w.writeArrayHeader(3).writeUInt(18);
    credential(w, B).writeNull(); // update_drep B
    w.writeArrayHeader(3).writeUInt(17);
    credential(w, A).writeUInt(500_000_000L); // unreg_drep A
    DelegationCerts.TxDelegations d =
        DelegationCerts.decodeCertificates(new CborReader(MemorySegment.ofArray(w.toByteArray())));
    assertEquals(
        List.of(new Step.Register(A), new Step.Update(B), new Step.Unregister(A)), d.dRepSteps());
    assertEquals(List.of(A), d.dRepRegistrations(), "the registration buckets are unchanged");
    assertEquals(List.of(A), d.dRepUnregistrations());
  }

  /** The valid neighbour: a transaction with only an update changes no delegation. */
  @Test
  void anUpdateAloneChangesNoDelegation() {
    CborWriter w = new CborWriter().writeArrayHeader(1);
    w.writeArrayHeader(3).writeUInt(18);
    credential(w, B).writeNull();
    DelegationCerts.TxDelegations d =
        DelegationCerts.decodeCertificates(new CborReader(MemorySegment.ofArray(w.toByteArray())));
    assertTrue(d.isEmpty(), "no delegation, registration or committee change");
    assertEquals(List.of(new Step.Update(B)), d.dRepSteps());
  }

  private static CborWriter credential(CborWriter w, Credential c) {
    return w.writeArrayHeader(2).writeUInt(c.isScript() ? 1 : 0).writeBytes(c.hash());
  }
}
