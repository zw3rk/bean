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
package com.zw3rk.bean.ledger.conway.governance;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.ledger.conway.Credential;
import com.zw3rk.bean.ledger.conway.DelegationCerts.DRep;
import com.zw3rk.bean.ledger.conway.DelegationCerts.TxDelegations;
import com.zw3rk.bean.ledger.conway.DelegationCerts.VoteDelegation;
import com.zw3rk.bean.ledger.conway.GovState;
import com.zw3rk.bean.ledger.conway.VoteDelegationState;
import java.util.Arrays;
import java.util.List;
import org.junit.jupiter.api.Test;

/** Format 2 stores the enacted major and the PV9 {@code drepDelegs}. Format 1 still decodes. */
final class GovCheckpointFormat2Test {

  @Test
  void formatTwoRoundTripsAPv9MultiSetAndTheMajor() {
    Credential staker = key(0x11);
    Credential d1 = key(0x21);
    Credential d2 = key(0x22);
    VoteDelegationState state =
        VoteDelegationState.EMPTY
            .applyAll(
                List.of(
                    new TxDelegations(List.of(), List.of(d1, d2), List.of()),
                    new TxDelegations(
                        List.of(new VoteDelegation(staker, new DRep.Credentialed(d1))),
                        List.of(),
                        List.of())),
                9)
            .applyAll(
                List.of(
                    new TxDelegations(
                        List.of(new VoteDelegation(staker, new DRep.Credentialed(d2))),
                        List.of(),
                        List.of())),
                9);
    assertTrue(state.delegatorsOf(d1).contains(staker));
    assertTrue(state.delegatorsOf(d2).contains(staker));
    assertEquals(9, state.enactedMajor());

    byte[] cbor = GovStateCheckpointCodec.encode(GovState.EMPTY, state);
    GovStateCheckpointCodec.GovStateCheckpoint decoded = GovStateCheckpointCodec.decode(cbor);
    assertFalse(decoded.legacyWithoutMajor());
    // owner approval 2026-10-02 (WS87: governance checkpoint v3); batch b003, 2026-10-13: v4, which
    // appends the DRep expiries and the dormant-epoch counter (null for a state that tracks none).
    assertEquals(4, GovStateCheckpointCodec.FORMAT_VERSION);
    VoteDelegationState restored = decoded.voteDelegation();
    assertEquals(9, restored.enactedMajor());
    assertTrue(restored.delegatorsOf(d1).contains(staker), "format 2 keeps the stale set");
    assertTrue(restored.delegatorsOf(d2).contains(staker));
    assertEquals(state.delegations(), restored.delegations());
    assertArrayEquals(cbor, GovStateCheckpointCodec.encode(decoded.gov(), restored));
  }

  @Test
  void formatOneStillDecodesAndIsMarkedLegacy() {
    CborWriter w = new CborWriter();
    w.writeArrayHeader(7).writeText("bean-gov-checkpoint").writeUInt(1);
    w.writeMapHeader(0);
    w.writeMapHeader(0);
    w.writeMapHeader(0);
    w.writeMapHeader(0);
    w.writeArrayHeader(0);
    GovStateCheckpointCodec.GovStateCheckpoint decoded =
        GovStateCheckpointCodec.decode(w.toByteArray());
    assertTrue(decoded.legacyWithoutMajor(), "format 1 has no enacted major");
    assertTrue(decoded.voteDelegation().delegations().isEmpty());
    assertTrue(decoded.gov().tabledProposals().isEmpty());
  }

  private static Credential key(int b) {
    byte[] hash = new byte[28];
    Arrays.fill(hash, (byte) b);
    return Credential.keyHash(hash);
  }
}
