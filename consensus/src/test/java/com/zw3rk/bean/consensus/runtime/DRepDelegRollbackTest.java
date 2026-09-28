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
import com.zw3rk.bean.ledger.conway.LedgerPoint;
import com.zw3rk.bean.ledger.conway.VoteDelegationState;
import java.util.Arrays;
import org.junit.jupiter.api.Test;

/**
 * PV9 {@code drepDelegs} is not a function of the account map. A rollback must put the reverse
 * sets back from the undo record. Rebuilding them with {@code reverseFrom(account map)} drops the
 * stale membership {@code unreg_drep} of the old DRep still has to clear.
 */
final class DRepDelegRollbackTest {

  @Test
  void rollbackKeepsTheStalePv9Membership() {
    GovernanceTracker tracker = new GovernanceTracker();
    byte[] s = filled(0x11);
    byte[] other = filled(0x12);
    byte[] d1 = filled(0x21);
    byte[] d2 = filled(0x22);
    Credential staker = Credential.keyHash(s);
    Credential drep1 = Credential.keyHash(d1);
    Credential drep2 = Credential.keyHash(d2);

    tracker.applyTxBody(regBody(d1));
    tracker.applyTxBody(regBody(d2));
    tracker.applyTxBody(voteBody(s, d1));
    tracker.commitCheckpoint(new LedgerPoint(10, filled(0x01)));

    tracker.applyTxBody(voteBody(s, d2));
    tracker.commitCheckpoint(new LedgerPoint(20, filled(0x02)));
    VoteDelegationState mid = tracker.delegationState();
    assertEquals(new DRep.Credentialed(drep2), mid.delegationOf(staker).orElseThrow());
    assertTrue(mid.delegatorsOf(drep1).contains(staker), "PV9 re-delegation leaves D1");
    assertTrue(mid.delegatorsOf(drep2).contains(staker));

    tracker.applyTxBody(voteBody(other, d2));
    tracker.commitCheckpoint(new LedgerPoint(30, filled(0x03)));

    tracker.rollbackTo(new LedgerPoint(20, filled(0x02)));
    VoteDelegationState restored = tracker.delegationState();
    assertEquals(new DRep.Credentialed(drep2), restored.delegationOf(staker).orElseThrow());
    assertTrue(restored.delegatorsOf(drep1).contains(staker), "undo keeps S in D1");
    assertTrue(restored.delegatorsOf(drep2).contains(staker), "undo keeps S in D2");
    assertFalse(restored.delegatorsOf(drep2).contains(Credential.keyHash(other)));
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
        .writeUInt(1)
        .writeNull()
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
