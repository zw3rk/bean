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

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.ledger.conway.Credential;
import com.zw3rk.bean.ledger.conway.LedgerPoint;
import com.zw3rk.bean.ledger.conway.LedgerState;
import com.zw3rk.bean.ledger.conway.VoteDelegationState;
import com.zw3rk.bean.network.protocols.blockfetch.BlockView;
import java.util.Arrays;
import org.junit.jupiter.api.Test;

/**
 * CN18, σ half. The governance tick adopts the enacted major before the crossing block folds; σ's
 * DRep-delegation index takes it at its own tick, inside the crossing block's undo frame, so a
 * rollback of that block puts it back (a call from the governance tick would land in σ's parent
 * frame, and survive the rollback).
 */
final class Regression_cn18_sigma_applies_the_tick_major_in_the_crossing_frame {

  private static final byte[] D3 = filled(28, 0x23);
  private static final LedgerPoint P10 = point(10);
  private static final LedgerPoint P20 = point(20);

  private static void foldBothAtTheCrossing(
      GovernanceTracker gov, LedgerStateTracker sigma, boolean adoptMajor) {
    byte[] block = block(body(regDRep(D3)));
    gov.foldAtTick(
        () -> {
          if (adoptMajor) {
            gov.setProtocolMajor(VoteDelegationState.POST_BOOTSTRAP_MAJOR);
          }
        },
        () -> gov.applyBlock(P20, block));
    sigma.applyBlock(P20, block);
  }

  private static LedgerStateTracker wiredSigma(GovernanceTracker gov) {
    LedgerStateTracker sigma =
        new LedgerStateTracker(new LedgerState(), EpochSchedule.forNetwork("preview"));
    GovernanceBoot_followDRepMajor(gov, sigma);
    sigma.applyBlock(P10, block(body()));
    gov.applyBlock(P10, block(body()));
    return sigma;
  }

  /** The two registrations of {@code GovernanceBoot.followDRepMajor}, which lives in node-app. */
  private static void GovernanceBoot_followDRepMajor(
      GovernanceTracker gov, LedgerStateTracker sigma) {
    gov.onDRepProtocolMajor(
        major ->
            sigma.setDRepDelegationProtocolMajor(
                major, gov.delegationState().registeredDReps()));
    sigma.followDRepMajorAtTick(gov::tickMajorFor);
  }

  /** (+) σ takes the major the tick adopted, with the crossing block. */
  @Test
  void sigmaTakesTheMajorTheGovernanceTickAdopted() {
    GovernanceTracker gov = new GovernanceTracker();
    LedgerStateTracker sigma = wiredSigma(gov);

    foldBothAtTheCrossing(gov, sigma, true);

    assertEquals(10, sigma.ledgerState().drepDelegationProtocolMajor());
  }

  /** (-) No major at the tick, none for σ. */
  @Test
  void sigmaKeepsItsMajorWhenTheTickAdoptedNone() {
    GovernanceTracker gov = new GovernanceTracker();
    LedgerStateTracker sigma = wiredSigma(gov);

    foldBothAtTheCrossing(gov, sigma, false);

    assertEquals(
        VoteDelegationState.CONWAY_GENESIS_MAJOR, sigma.ledgerState().drepDelegationProtocolMajor());
  }

  /** Regression, rollback: rolling the crossing block back puts σ's major back. */
  @Test
  void rollingBackTheCrossingBlockRestoresSigmasMajor() {
    GovernanceTracker gov = new GovernanceTracker();
    LedgerStateTracker sigma = wiredSigma(gov);
    foldBothAtTheCrossing(gov, sigma, true);

    sigma.rollbackTo(P10);
    gov.rollbackTo(P10);

    assertEquals(
        VoteDelegationState.CONWAY_GENESIS_MAJOR, sigma.ledgerState().drepDelegationProtocolMajor());
    assertEquals(VoteDelegationState.CONWAY_GENESIS_MAJOR, gov.delegationState().enactedMajor());
  }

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
