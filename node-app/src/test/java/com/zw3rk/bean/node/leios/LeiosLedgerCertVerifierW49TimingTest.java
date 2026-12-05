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
package com.zw3rk.bean.node.leios;

import static org.junit.jupiter.api.Assertions.assertEquals;

import com.zw3rk.bean.consensus.leios.LeiosParams;
import com.zw3rk.bean.ledger.conway.LeiosPrototype;
import com.zw3rk.bean.node.EbFoldingBlockSink;
import java.util.Optional;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

/**
 * The W49 certificate timing rules (upstream {@code Rules/LeiosCert.hs:108-123},
 * ouroboros-consensus {@code b7e5a9447}): a certificate announced in one epoch and carried in
 * another is {@code INVALID} ({@code LeiosCertAnnouncedInPreviousEpoch}), and a certificate
 * carried before the vote could have closed is {@code INVALID} ({@code LeiosCertTooEarly}).
 *
 * <p>The committee lookup is stubbed empty: the timing judgement runs first, so an {@code INVALID}
 * here proves the gate fired without needing keys, while a pass falls through to {@code
 * UNVERIFIABLE} (no committee).
 */
final class LeiosLedgerCertVerifierW49TimingTest {

  private static final long EPOCH_LENGTH = 21_600L;
  private static final long GAP = 100L;

  @AfterEach
  void reset() {
    LeiosPrototype.resetForTesting();
  }

  private static LeiosLedgerCertVerifier verifier() {
    LeiosParams params =
        new LeiosParams(
            2, 5, 4, 90_112, 10_485_760, 10_485_760, 60, 100, 3, 4, 200, GAP, 1_000, 10_485_760);
    return new LeiosLedgerCertVerifier(
        slot -> slot / EPOCH_LENGTH, epoch -> Optional.empty(), epoch -> params);
  }

  @Test
  void announcedInAPreviousEpochIsInvalid() {
    LeiosPrototype.arm(LeiosPrototype.W49);
    // Announced in epoch 0 (slot 100), carried in epoch 1 (slot 21_700).
    assertEquals(
        EbFoldingBlockSink.CertVerdict.INVALID,
        verifier().verify(new byte[] {1}, new byte[32], 100, 21_700));
  }

  @Test
  void carriedBeforeTheGapIsInvalid() {
    LeiosPrototype.arm(LeiosPrototype.W49);
    // Same epoch, but only 50 slots after the announcement with a gap of 100.
    assertEquals(
        EbFoldingBlockSink.CertVerdict.INVALID,
        verifier().verify(new byte[] {1}, new byte[32], 1_000, 1_050));
  }

  @Test
  void carriedAtTheGapPassesTheTimingGates() {
    LeiosPrototype.arm(LeiosPrototype.W49);
    // Exactly at announcement + gap: not too early, same epoch — the committee lookup (empty)
    // answers UNVERIFIABLE, proving the timing gates passed.
    assertEquals(
        EbFoldingBlockSink.CertVerdict.UNVERIFIABLE,
        verifier().verify(new byte[] {1}, new byte[32], 1_000, 1_100));
  }

  @Test
  void theGatesStayOffBeforeW49() {
    // Unarmed: the same too-early certificate takes the old path (no timing judgement).
    assertEquals(
        EbFoldingBlockSink.CertVerdict.UNVERIFIABLE,
        verifier().verify(new byte[] {1}, new byte[32], 1_000, 1_050));
  }

  @Test
  void aMissingScheduleEntryJudgesNothing() {
    LeiosPrototype.arm(LeiosPrototype.W49);
    // The schedule has no entry for the epoch: the TooEarly gate fails open (UNVERIFIABLE via
    // the empty committee) instead of throwing on the missing params.
    LeiosLedgerCertVerifier noSchedule =
        new LeiosLedgerCertVerifier(
            slot -> slot / EPOCH_LENGTH, epoch -> Optional.empty(), epoch -> null);
    assertEquals(
        EbFoldingBlockSink.CertVerdict.UNVERIFIABLE,
        noSchedule.verify(new byte[] {1}, new byte[32], 1_000, 1_050));
  }
}
