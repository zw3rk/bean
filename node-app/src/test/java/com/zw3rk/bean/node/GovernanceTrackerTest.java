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
package com.zw3rk.bean.node;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.ledger.conway.Credential;
import java.util.Arrays;
import org.junit.jupiter.api.Test;

/**
 * Increment 6a: the {@link GovernanceTracker} folds each valid transaction body's governance +
 * vote-delegations into the running {@code GovState}/{@code VoteDelegationState}. Exercises the
 * per-transaction fold ({@code applyTxBody}); the block decode + valid-only + idempotency guards in
 * {@code applyBlock} are thin wrappers over the already-tested {@code BlockView}/{@code
 * ConwayBlockBody} decoders.
 */
final class GovernanceTrackerTest {

  private static byte[] filled(int n, int b) {
    byte[] a = new byte[n];
    Arrays.fill(a, (byte) b);
    return a;
  }

  /** transaction_body { 0: inputs, 20: proposal_procedures [ [deposit, reward, [6], anchor] ] }. */
  private static byte[] proposalBody() {
    CborWriter w =
        new CborWriter()
            .writeMapHeader(2)
            .writeUInt(0)
            .writeArrayHeader(0) // inputs
            .writeUInt(20)
            .writeArrayHeader(1)
            .writeArrayHeader(4)
            .writeUInt(1_000_000L)
            .writeBytes(filled(29, 0xE0))
            .writeArrayHeader(1)
            .writeUInt(6); // gov_action InfoAction
    w.writeArrayHeader(2).writeBytes(filled(8, 1)).writeBytes(filled(32, 2)); // anchor
    return w.toByteArray();
  }

  /** transaction_body { 0: inputs, 4: certificates [ (9, stake_credential, drep) ] }. */
  private static byte[] delegationBody(byte[] staker, byte[] dRep) {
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
        .writeBytes(staker) // stake_credential = [0, key-hash]
        .writeArrayHeader(2)
        .writeUInt(0)
        .writeBytes(dRep) // drep = [0, key-hash]
        .toByteArray();
  }

  /** A body with no governance (just inputs). */
  private static byte[] plainBody() {
    return new CborWriter().writeMapHeader(1).writeUInt(0).writeArrayHeader(0).toByteArray();
  }

  @Test
  void tablesProposalsFromTransactions() {
    GovernanceTracker t = new GovernanceTracker();
    t.applyTxBody(proposalBody());
    assertEquals(1, t.govState().tabledCount());
  }

  @Test
  void recordsVoteDelegationsFromTransactions() {
    GovernanceTracker t = new GovernanceTracker();
    byte[] staker = filled(28, 0xB1);
    byte[] dRep = filled(28, 0xB2);
    t.applyTxBody(delegationBody(staker, dRep));
    assertTrue(t.delegationState().delegationOf(Credential.keyHash(staker)).isPresent());
  }

  @Test
  void ignoresTransactionsWithoutGovernance() {
    GovernanceTracker t = new GovernanceTracker();
    t.applyTxBody(plainBody());
    assertEquals(0, t.govState().tabledCount());
    assertTrue(t.delegationState().delegations().isEmpty());
  }

  @Test
  void malformedBodyIsSkippedNotThrown() {
    // A body that is not a valid tx-body map must be skipped (never propagate out and stall the
    // follow loop), and must not accumulate anything.
    GovernanceTracker t = new GovernanceTracker();
    t.applyTxBody(new byte[] {0x01}); // a bare uint, not a map → fromTxBody throws → caught
    assertEquals(0, t.govState().tabledCount());
    assertTrue(t.delegationState().delegations().isEmpty());
  }

  @Test
  void accumulatesAcrossTransactions() {
    GovernanceTracker t = new GovernanceTracker();
    t.applyTxBody(proposalBody());
    t.applyTxBody(delegationBody(filled(28, 0xC1), filled(28, 0xC2)));
    t.applyTxBody(plainBody());
    assertEquals(1, t.govState().tabledCount());
    assertEquals(1, t.delegationState().delegations().size());
  }
}
