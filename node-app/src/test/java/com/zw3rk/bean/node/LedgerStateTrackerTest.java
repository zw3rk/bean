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
import java.util.HexFormat;
import java.util.Optional;
import org.junit.jupiter.api.Test;

/**
 * Plan 1b ({@code lode/plan/block-producer-readiness.md}): the {@link LedgerStateTracker} folds
 * each valid transaction body's stake-side certificates into the live {@code LedgerState}.
 * Exercises the per-transaction fold ({@code applyTxBody}); the block decode + valid-only +
 * idempotency guards in {@code applyBlock} are thin wrappers over the already-tested {@code
 * BlockView}/{@code ConwayBlockBody} decoders (cf. {@code GovernanceTrackerTest}).
 */
final class LedgerStateTrackerTest {

  private static byte[] filled(int n, int b) {
    byte[] a = new byte[n];
    Arrays.fill(a, (byte) b);
    return a;
  }

  /** transaction_body { 0: inputs, 4: certificates [ (2, [0, staker], poolId) ] }. */
  private static byte[] delegationBody(byte[] staker, byte[] poolId) {
    return new CborWriter()
        .writeMapHeader(2)
        .writeUInt(0)
        .writeArrayHeader(0) // inputs
        .writeUInt(4)
        .writeArrayHeader(1)
        .writeArrayHeader(3)
        .writeUInt(2) // stake_delegation
        .writeArrayHeader(2)
        .writeUInt(0)
        .writeBytes(staker) // stake_credential = [0, key-hash]
        .writeBytes(poolId)
        .toByteArray();
  }

  /** A body with no certificates (just inputs). */
  private static byte[] plainBody() {
    return new CborWriter().writeMapHeader(1).writeUInt(0).writeArrayHeader(0).toByteArray();
  }

  @Test
  void foldsPoolDelegationFromTransactions() {
    LedgerStateTracker t = new LedgerStateTracker();
    byte[] staker = filled(28, 0xB1);
    byte[] poolId = filled(28, 0xAA);
    t.applyTxBody(delegationBody(staker, poolId));
    assertEquals(
        Optional.of(HexFormat.of().formatHex(poolId)),
        t.ledgerState().delegatedPool(Credential.keyHash(staker)));
  }

  @Test
  void ignoresTransactionsWithoutCertificates() {
    LedgerStateTracker t = new LedgerStateTracker();
    t.applyTxBody(plainBody());
    assertEquals(0, t.ledgerState().delegationCount());
  }

  @Test
  void malformedBodyIsSkippedNotThrown() {
    // A body that is not a valid tx-body map must be skipped (never propagate out and stall the
    // follow loop), and must not accumulate anything.
    LedgerStateTracker t = new LedgerStateTracker();
    t.applyTxBody(new byte[] {0x01}); // a bare uint, not a map → fromTxBody throws → caught
    assertEquals(0, t.ledgerState().delegationCount());
  }

  @Test
  void poolDistributionEmptyUntilStakeWeightingLands() {
    assertTrue(new LedgerStateTracker().poolDistributionForEpoch(300L).isEmpty());
  }
}
