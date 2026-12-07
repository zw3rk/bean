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
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.ledger.conway.Credential;
import com.zw3rk.bean.ledger.conway.LedgerPoint;
import com.zw3rk.bean.ledger.conway.VoteDelegationState;
import com.zw3rk.bean.network.protocols.blockfetch.BlockView;
import java.util.Arrays;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;

/**
 * CN18. Upstream runs HARDFORK in the epoch tick, before the crossing block's body (cardano-ledger
 * {@code Conway/Rules/Epoch.hs:371-375}). The governance tracker used to learn the enacted major
 * only after the block folded, so the block's certificates folded at the previous major.
 *
 * <p>The discriminating fixture: a staker delegated, at major 9, to a DRep that is not registered
 * (the bootstrap rule records the pointer). The crossing block registers that DRep. HARDFORK drops
 * a delegation to a DRep that is not registered at the tick, so with the major adopted before the
 * fold the delegation is gone; folded at major 9 first, the registration made it survive.
 */
final class Regression_cn18_crossing_block_folds_at_the_enacted_major {

  private static final byte[] STAKER = filled(28, 0x11);
  private static final byte[] D3 = filled(28, 0x23);
  private static final LedgerPoint P10 = point(10);
  private static final LedgerPoint P20 = point(20);

  /** Block 10: the staker delegates (bootstrap rule) to a not-yet-registered DRep. */
  private static GovernanceTracker afterBlock10() {
    GovernanceTracker t = new GovernanceTracker();
    t.applyBlock(P10, block(body(voteDeleg(STAKER, D3))));
    assertEquals(
        VoteDelegationState.CONWAY_GENESIS_MAJOR,
        t.delegationState().enactedMajor(),
        "fixture: major 9");
    assertTrue(t.delegationState().delegationOf(key(STAKER)).isPresent(), "fixture: pointer set");
    return t;
  }

  /** (+) The tick adopts major 10: HARDFORK runs before the block's own registration. */
  @Test
  void aMajorAdoptedAtTheTickAppliesBeforeTheCrossingBlocksCertificates() {
    GovernanceTracker t = afterBlock10();
    AtomicInteger told = new AtomicInteger();
    t.onDRepProtocolMajor(m -> told.incrementAndGet());

    foldCrossing(t, true);

    assertEquals(10, t.delegationState().enactedMajor());
    assertTrue(
        t.delegationState().delegationOf(key(STAKER)).isEmpty(),
        "HARDFORK dropped the delegation to a DRep unregistered at the tick, before reg_drep");
    assertTrue(t.delegationState().registeredDReps().contains(key(D3)), "the block registered D3");
    assertEquals(0, told.get(), "the tick does not call the listener: σ pulls it in its frame");
    var tick = t.tickMajorFor(P20).orElseThrow();
    assertEquals(10, tick.major());
    assertFalse(tick.registeredDReps().contains(key(D3)), "the set is the tick's, pre-block");
    assertTrue(t.tickMajorFor(P10).isEmpty(), "only the crossing block's point answers");
  }

  /** (-) A tick that adopts nothing leaves the bootstrap fold (the pointer survives). */
  @Test
  void aTickWithoutAMajorFoldsAtTheOldMajor() {
    GovernanceTracker t = afterBlock10();

    foldCrossing(t, false);

    assertEquals(VoteDelegationState.CONWAY_GENESIS_MAJOR, t.delegationState().enactedMajor());
    assertTrue(t.delegationState().delegationOf(key(STAKER)).isPresent());
    assertTrue(t.tickMajorFor(P20).isEmpty());
  }

  /** Regression, rollback: the crossing block's rollback puts major and delegation back. */
  @Test
  void rollingBackTheCrossingBlockRestoresTheMajorAndTheMigration() {
    GovernanceTracker t = afterBlock10();
    foldCrossing(t, true);

    t.rollbackTo(P10);

    assertEquals(
        VoteDelegationState.CONWAY_GENESIS_MAJOR,
        t.delegationState().enactedMajor(),
        "the major belongs to the crossing block, not to its parent");
    assertTrue(
        t.delegationState().delegationOf(key(STAKER)).isPresent(),
        "the migration's dropped pointer is back");
    assertFalse(t.delegationState().registeredDReps().contains(key(D3)));

    // The same block, folded again, crosses again; a rollback TO it keeps the major.
    foldCrossing(t, true);
    t.applyBlock(point(30), block(body()));
    t.rollbackTo(P20);
    assertEquals(10, t.delegationState().enactedMajor());
  }

  /** Regression, failed fold: a tick that adopted the major and then threw leaves nothing. */
  @Test
  void aTickThatThrowsAfterAdoptingTheMajorIsUnwound() {
    GovernanceTracker t = afterBlock10();
    RuntimeException boom = new RuntimeException("tick exploded");

    assertThrows(
        RuntimeException.class,
        () ->
            t.foldAtTick(
                () -> {
                  t.setProtocolMajor(VoteDelegationState.POST_BOOTSTRAP_MAJOR);
                  throw boom;
                },
                () -> t.applyBlock(P20, block(body(regDRep(D3))))));

    assertEquals(VoteDelegationState.CONWAY_GENESIS_MAJOR, t.delegationState().enactedMajor());
    assertTrue(t.delegationState().delegationOf(key(STAKER)).isPresent());
  }

  /** The post-fold RATIFY call with the same major changes nothing (the idempotent re-assert). */
  @Test
  void theLaterPostFoldCallWithTheSameMajorIsHarmless() {
    GovernanceTracker t = afterBlock10();
    foldCrossing(t, true);
    AtomicInteger told = new AtomicInteger();
    t.onDRepProtocolMajor(m -> told.incrementAndGet());

    t.setProtocolMajor(VoteDelegationState.POST_BOOTSTRAP_MAJOR);

    assertEquals(1, told.get(), "outside the tick σ is told, as before");
    assertTrue(t.delegationState().delegationOf(key(STAKER)).isEmpty());
    t.rollbackTo(P10);
    assertEquals(
        VoteDelegationState.CONWAY_GENESIS_MAJOR,
        t.delegationState().enactedMajor(),
        "the re-assert kept the undo of the pre-crossing major");
  }

  private static void foldCrossing(GovernanceTracker t, boolean adoptMajor) {
    t.foldAtTick(
        () -> {
          if (adoptMajor) {
            t.setProtocolMajor(VoteDelegationState.POST_BOOTSTRAP_MAJOR);
          }
        },
        () -> t.applyBlock(P20, block(body(regDRep(D3)))));
  }

  // ---- fixtures ------------------------------------------------------------------------------

  /** {@code transaction_body { 0: [], 1: [], 2: 0, 4: [certs] }}. */
  private static byte[] body(CborWriter... certs) {
    CborWriter w =
        new CborWriter()
            .writeMapHeader(certs.length == 0 ? 3 : 4)
            .writeUInt(0)
            .writeArrayHeader(0)
            .writeUInt(1)
            .writeArrayHeader(0)
            .writeUInt(2)
            .writeUInt(0);
    if (certs.length > 0) {
      w.writeUInt(4).writeArrayHeader(certs.length);
      for (CborWriter c : certs) {
        w.writeEncoded(c.toByteArray());
      }
    }
    return w.toByteArray();
  }

  /** {@code reg_drep_cert = (16, drep_credential, coin, anchor / nil)}. */
  private static CborWriter regDRep(byte[] drep) {
    CborWriter w = new CborWriter().writeArrayHeader(4).writeUInt(16);
    credential(w, drep);
    return w.writeUInt(2_000_000L).writeNull();
  }

  /** {@code vote_deleg_cert = (9, stake_credential, drep)}. */
  private static CborWriter voteDeleg(byte[] staker, byte[] drep) {
    CborWriter w = new CborWriter().writeArrayHeader(3).writeUInt(9);
    credential(w, staker);
    return credential(w, drep);
  }

  private static CborWriter credential(CborWriter w, byte[] keyHash) {
    return w.writeArrayHeader(2).writeUInt(0).writeBytes(keyHash);
  }

  private static Credential key(byte[] hash) {
    return Credential.keyHash(hash);
  }

  private static LedgerPoint point(long slot) {
    byte[] hash = new byte[32];
    hash[0] = (byte) slot;
    return new LedgerPoint(slot, hash);
  }

  private static byte[] filled(int n, int b) {
    byte[] a = new byte[n];
    Arrays.fill(a, (byte) b);
    return a;
  }

  /** A Conway block: {@code [7, [header, bodies, witness sets, auxiliary data, invalid]]}. */
  private static byte[] block(byte[]... txBodies) {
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
