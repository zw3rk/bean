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
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.ledger.conway.Credential;
import com.zw3rk.bean.ledger.conway.DelegationCerts.DRep;
import com.zw3rk.bean.ledger.conway.LedgerPoint;
import java.util.Arrays;
import org.junit.jupiter.api.Test;

/** WS22 High 3. A reorg across unreg_drep puts the cleared account delegation back. */
final class Regression_ws22_drep_unreg_reorg {

  @Test
  void rollbackRestoresTheDelegationUnregCleared() {
    GovernanceTracker tracker = new GovernanceTracker();
    tracker.setProtocolMajor(10);
    byte[] staker = filled(0x11);
    byte[] drep = filled(0x21);
    tracker.applyTxBody(delegationBody(staker, drep));
    tracker.commitCheckpoint(new LedgerPoint(10, filled(0x01)));
    assertTrue(tracker.delegationState().delegationOf(Credential.keyHash(staker)).isPresent());

    tracker.applyTxBody(unregBody(drep));
    tracker.commitCheckpoint(new LedgerPoint(20, filled(0x02)));
    assertTrue(tracker.delegationState().delegationOf(Credential.keyHash(staker)).isEmpty());

    tracker.rollbackTo(new LedgerPoint(10, filled(0x01)));
    assertEquals(
        new DRep.Credentialed(Credential.keyHash(drep)),
        tracker.delegationState().delegationOf(Credential.keyHash(staker)).orElseThrow(),
        "undo restores the delegation unreg cleared");
  }

  private static byte[] delegationBody(byte[] staker, byte[] drep) {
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
        .writeUInt(0)
        .toByteArray();
  }

  private static byte[] filled(int b) {
    byte[] a = new byte[28];
    Arrays.fill(a, (byte) b);
    return a;
  }
}
