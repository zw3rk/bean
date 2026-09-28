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
package com.zw3rk.bean.consensus.runtime;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.ledger.conway.Credential;
import com.zw3rk.bean.ledger.conway.DelegationCerts.DRep;
import com.zw3rk.bean.ledger.conway.LedgerState;
import com.zw3rk.bean.ledger.conway.StakeDelegationCerts;
import com.zw3rk.bean.ledger.conway.VoteDelegationState;
import java.util.Arrays;
import org.junit.jupiter.api.Test;

/**
 * A from-genesis fold never calls {@link GovernanceTracker#setProtocolMajor} before the first
 * block. Conway entry is major 9 ({@code Deleg.hs} {@code preserveIncorrectDelegation}, issue
 * #4772). {@code updateDRepDelegations} runs once, when the enacted major becomes 10 ({@code
 * Epoch.hs:367-374}, {@code HardFork.hs:75-105}), and a later update to the same major does not
 * run it again.
 */
final class FromGenesisDRepMajorTest {

  @Test
  void fromGenesisMajorNineClearsOnOldUnregThenMigratesOnceAtTen() {
    GovernanceTracker tracker = new GovernanceTracker();
    LedgerState ledger = new LedgerState();
    tracker.onDRepProtocolMajor(
        major ->
            ledger.setDRepDelegationProtocolMajor(
                major, tracker.delegationState().registeredDReps()));

    byte[] s = filled(0x11);
    byte[] t = filled(0x12);
    byte[] u = filled(0x13);
    byte[] d1 = filled(0x21);
    byte[] d2 = filled(0x22);
    byte[] d3 = filled(0x23);
    byte[] d4 = filled(0x24);
    Credential staker = Credential.keyHash(s);
    Credential dangling = Credential.keyHash(t);
    Credential later = Credential.keyHash(u);
    Credential oldDrep = Credential.keyHash(d1);
    Credential newDrep = Credential.keyHash(d2);
    Credential missing = Credential.keyHash(d3);
    Credential unregistered = Credential.keyHash(d4);

    fold(tracker, ledger, regBody(d1));
    fold(tracker, ledger, regBody(d2));
    fold(tracker, ledger, voteBody(s, d1));
    fold(tracker, ledger, voteBody(s, d2));
    fold(tracker, ledger, voteBody(t, d3));
    fold(tracker, ledger, unregBody(d1));

    VoteDelegationState vote = tracker.delegationState();
    assertTrue(vote.delegationOf(staker).isEmpty(), "unreg of D1 clears S");
    assertTrue(vote.delegatorsOf(newDrep).contains(staker), "D2 keeps the stale PV9 membership");
    assertEquals(new DRep.Credentialed(missing), vote.delegationOf(dangling).orElseThrow());
    assertTrue(ledger.drepDelegationCleared(staker), "ledger index clears S too");
    assertTrue(ledger.delegatorsOf(newDrep).contains(staker));
    assertEquals(vote.delegatorsOf(newDrep), ledger.delegatorsOf(newDrep));

    tracker.setProtocolMajor(VoteDelegationState.POST_BOOTSTRAP_MAJOR);
    vote = tracker.delegationState();
    assertTrue(vote.delegationOf(staker).isEmpty(), "migration leaves a cleared account cleared");
    assertTrue(vote.delegationOf(dangling).isEmpty(), "dangling pointer to an unregistered DRep drops");
    assertFalse(vote.delegatorsOf(newDrep).contains(staker), "sets are rebuilt from the account map");
    assertTrue(ledger.drepDelegationCleared(staker));
    assertTrue(ledger.drepDelegationCleared(dangling), "ledger migration drops the dangling pointer");
    assertFalse(ledger.delegatorsOf(newDrep).contains(staker));
    assertEquals(vote.delegatorsOf(oldDrep), ledger.delegatorsOf(oldDrep));

    fold(tracker, ledger, voteBody(u, d4));
    tracker.setProtocolMajor(VoteDelegationState.POST_BOOTSTRAP_MAJOR);
    vote = tracker.delegationState();
    assertEquals(
        new DRep.Credentialed(unregistered),
        vote.delegationOf(later).orElseThrow(),
        "the same major again does not migrate");
    assertTrue(vote.delegatorsOf(unregistered).contains(later));
    assertTrue(ledger.delegatorsOf(unregistered).contains(later));
    assertFalse(ledger.drepDelegationCleared(later));
  }

  private static void fold(GovernanceTracker tracker, LedgerState ledger, byte[] body) {
    tracker.applyTxBody(body);
    ledger.applyStakeCerts(StakeDelegationCerts.fromTxBody(body));
  }

  private static byte[] regBody(byte[] drep) {
    return new CborWriter()
        .writeMapHeader(2)
        .writeUInt(0)
        .writeArrayHeader(0)
        .writeUInt(4)
        .writeArrayHeader(1)
        .writeArrayHeader(4)
        .writeUInt(16)
        .writeArrayHeader(2)
        .writeUInt(0)
        .writeBytes(drep)
        .writeUInt(500_000_000L)
        .writeNull()
        .toByteArray();
  }

  private static byte[] unregBody(byte[] drep) {
    return new CborWriter()
        .writeMapHeader(2)
        .writeUInt(0)
        .writeArrayHeader(0)
        .writeUInt(4)
        .writeArrayHeader(1)
        .writeArrayHeader(3)
        .writeUInt(17)
        .writeArrayHeader(2)
        .writeUInt(0)
        .writeBytes(drep)
        .writeUInt(500_000_000L)
        .toByteArray();
  }

  private static byte[] voteBody(byte[] staker, byte[] drep) {
    return new CborWriter()
        .writeMapHeader(2)
        .writeUInt(0)
        .writeArrayHeader(0)
        .writeUInt(4)
        .writeArrayHeader(1)
        .writeArrayHeader(3)
        .writeUInt(9)
        .writeArrayHeader(2)
        .writeUInt(0)
        .writeBytes(staker)
        .writeArrayHeader(2)
        .writeUInt(0)
        .writeBytes(drep)
        .toByteArray();
  }

  private static byte[] filled(int b) {
    byte[] hash = new byte[28];
    Arrays.fill(hash, (byte) b);
    return hash;
  }
}
