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

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.consensus.runtime.GovernanceTracker.FoldTimer;
import com.zw3rk.bean.ledger.conway.Credential;
import com.zw3rk.bean.ledger.conway.LedgerPoint;
import com.zw3rk.bean.ledger.conway.governance.GovStateCheckpointCodec;
import com.zw3rk.bean.network.protocols.blockfetch.BlockView;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * The fold timer of {@link GovernanceTracker} (fast-sync plan W0, {@code
 * -Dcardano.bean.sync.timers}): off by default, and a timed fold is the same fold. It reports the
 * undo capture, {@code GovState.applyAll} and {@code VoteDelegationState.applyAll} once per fold.
 */
final class GovernanceTrackerFoldTimerTest {

  /** Records the calls a fold makes. */
  private static final class Recording implements FoldTimer {
    final List<String> calls = new ArrayList<>();

    @Override
    public void mark() {
      calls.add("mark");
    }

    @Override
    public void lap(Part part) {
      calls.add(part.name());
    }
  }

  @Test
  void aTrackerIsNotTimedUnlessATimerIsInstalled() {
    GovernanceTracker tracker = new GovernanceTracker();
    assertFalse(tracker.foldTimed(), "the default: no timer, a fold reads no clock");

    tracker.setFoldTimer(new Recording());
    assertTrue(tracker.foldTimed());

    tracker.setFoldTimer(null);
    assertFalse(tracker.foldTimed());
  }

  @Test
  void aTimedFoldReportsItsPartsOncePerFoldInOrder() {
    GovernanceTracker tracker = new GovernanceTracker();
    Recording timer = new Recording();
    tracker.setFoldTimer(timer);

    tracker.applyBlock(
        point(10), conwayBlock(registerDRep(fill(28, 0x21)), voteDelegation(0x11, 0x21)));
    assertEquals(
        List.of("mark", "UNDO_CAPTURE", "GOV_STATE_APPLY", "VOTE_DELEGATION_APPLY"),
        timer.calls,
        "one fold: the mark, then each part once, in the order the fold runs them");

    timer.calls.clear();
    tracker.applyBlock(point(20), conwayBlock(plainBody()));
    assertEquals(
        List.of("mark", "UNDO_CAPTURE", "GOV_STATE_APPLY", "VOTE_DELEGATION_APPLY"),
        timer.calls,
        "a block without governance content is still one fold");

    timer.calls.clear();
    tracker.applyBlock(point(20), conwayBlock(plainBody()));
    assertEquals(List.of(), timer.calls, "a block delivered again is skipped before the fold");
  }

  @Test
  void aTimedFoldLeavesTheSameStateAsAnUntimedOne() {
    GovernanceTracker plain = new GovernanceTracker();
    GovernanceTracker timed = new GovernanceTracker();
    timed.setFoldTimer(new Recording());

    List<byte[]> chain =
        List.of(
            conwayBlock(registerDRep(fill(28, 0x21)), registerDRep(fill(28, 0x22))),
            conwayBlock(voteDelegation(0x11, 0x21), voteDelegation(0x12, 0x21)),
            conwayBlock(plainBody()),
            conwayBlock(voteDelegation(0x11, 0x22), unregisterDRep(fill(28, 0x21))),
            conwayBlock(voteDelegation(0x13, 0x22)));
    for (int i = 0; i < chain.size(); i++) {
      plain.applyBlock(point(10 + i), chain.get(i));
      timed.applyBlock(point(10 + i), chain.get(i));
      assertArrayEquals(
          GovStateCheckpointCodec.encode(plain.govState(), plain.delegationState()),
          GovStateCheckpointCodec.encode(timed.govState(), timed.delegationState()),
          "the governance checkpoint bytes after block " + i);
    }
    // Not vacuous: the chain moved the state, and the undo delta is the same too.
    assertTrue(
        timed.delegationState().delegationOf(Credential.keyHash(fill(28, 0x13))).isPresent());
    assertEquals(plain.retainedDeltaEntryCount(), timed.retainedDeltaEntryCount());

    plain.rollbackTo(point(11));
    timed.rollbackTo(point(11));
    assertArrayEquals(
        GovStateCheckpointCodec.encode(plain.govState(), plain.delegationState()),
        GovStateCheckpointCodec.encode(timed.govState(), timed.delegationState()),
        "and after a rollback into the timed span");
  }

  // ── fixtures ────────────────────────────────────────────────────────────────────────────────

  private static LedgerPoint point(long slot) {
    byte[] hash = new byte[32];
    hash[0] = (byte) slot;
    return new LedgerPoint(slot, hash);
  }

  private static byte[] fill(int n, int b) {
    byte[] a = new byte[n];
    Arrays.fill(a, (byte) b);
    return a;
  }

  /** transaction_body { 0: [], 1: [], 2: 0 }. */
  private static byte[] plainBody() {
    return bodyWithCertificate(null);
  }

  /** reg_drep_cert = (16, drep_credential, coin, anchor / nil). */
  private static byte[] registerDRep(byte[] drep) {
    return bodyWithCertificate(
        new CborWriter()
            .writeArrayHeader(4)
            .writeUInt(16)
            .writeArrayHeader(2)
            .writeUInt(0)
            .writeBytes(drep)
            .writeUInt(1)
            .writeNull()
            .toByteArray());
  }

  /** unreg_drep_cert = (17, drep_credential, coin). */
  private static byte[] unregisterDRep(byte[] drep) {
    return bodyWithCertificate(
        new CborWriter()
            .writeArrayHeader(3)
            .writeUInt(17)
            .writeArrayHeader(2)
            .writeUInt(0)
            .writeBytes(drep)
            .writeUInt(1)
            .toByteArray());
  }

  /** vote_deleg_cert = (9, stake_credential, drep). */
  private static byte[] voteDelegation(int staker, int drep) {
    return bodyWithCertificate(
        new CborWriter()
            .writeArrayHeader(3)
            .writeUInt(9)
            .writeArrayHeader(2)
            .writeUInt(0)
            .writeBytes(fill(28, staker))
            .writeArrayHeader(2)
            .writeUInt(0)
            .writeBytes(fill(28, drep))
            .toByteArray());
  }

  private static byte[] bodyWithCertificate(byte[] certificate) {
    CborWriter w =
        new CborWriter()
            .writeMapHeader(certificate == null ? 3 : 4)
            .writeUInt(0)
            .writeArrayHeader(0)
            .writeUInt(1)
            .writeArrayHeader(0)
            .writeUInt(2)
            .writeUInt(0);
    if (certificate != null) {
      w.writeUInt(4).writeArrayHeader(1).writeEncoded(certificate);
    }
    return w.toByteArray();
  }

  /** A Conway block: [7, [header, bodies, witness sets, auxiliary data, invalid]]. */
  private static byte[] conwayBlock(byte[]... txBodies) {
    CborWriter b =
        new CborWriter()
            .writeArrayHeader(2)
            .writeUInt(BlockView.CONWAY_BLOCK)
            .writeArrayHeader(5)
            .writeEncoded(header())
            .writeArrayHeader(txBodies.length);
    for (byte[] body : txBodies) {
      b.writeEncoded(body);
    }
    b.writeArrayHeader(txBodies.length);
    for (int i = 0; i < txBodies.length; i++) {
      b.writeMapHeader(0);
    }
    return b.writeMapHeader(0).writeArrayHeader(0).toByteArray();
  }

  private static byte[] header() {
    return new CborWriter()
        .writeArrayHeader(2)
        .writeArrayHeader(10)
        .writeUInt(1)
        .writeUInt(1)
        .writeBytes(new byte[32])
        .writeBytes(new byte[32])
        .writeBytes(new byte[32])
        .writeArrayHeader(2)
        .writeBytes(new byte[64])
        .writeBytes(new byte[80])
        .writeUInt(1)
        .writeBytes(new byte[32])
        .writeArrayHeader(4)
        .writeBytes(new byte[32])
        .writeUInt(0)
        .writeUInt(0)
        .writeBytes(new byte[64])
        .writeArrayHeader(2)
        .writeUInt(9)
        .writeUInt(0)
        .writeBytes(new byte[448])
        .toByteArray();
  }
}
