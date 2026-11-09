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
import com.zw3rk.bean.ledger.conway.Credential;
import com.zw3rk.bean.ledger.conway.DelegationCerts.DRep;
import com.zw3rk.bean.ledger.conway.GovState;
import com.zw3rk.bean.ledger.conway.LedgerPoint;
import com.zw3rk.bean.ledger.conway.VoteDelegationState;
import com.zw3rk.bean.ledger.conway.governance.GovStateCheckpointCodec;
import com.zw3rk.bean.network.protocols.blockfetch.BlockView;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.Set;
import org.junit.jupiter.api.Test;

/**
 * The vote-delegation state under the tracker's rollback, on generated chains of DRep registration,
 * unregistration, stake deregistration and vote-delegation certificates, at protocol major 9, at
 * major 10 and across the major-10 migration.
 *
 * <p>The state is held in persistent maps and a rollback puts the undo record back onto it ({@code
 * VoteDelegationState.withRestored}) instead of copying it. Three things must hold, and each is
 * checked after every step: a rollback leaves exactly the state the forward fold had at that block,
 * checkpoint bytes included; a tracker that folds the surviving chain straight through, with no
 * rollback, reaches the same state; and no state a reader took earlier, on the kept branch or on an
 * abandoned one, is changed by anything that happens later. That the forward fold itself is the
 * fold of the algorithm it replaced is pinned in ledger-conway ({@code
 * VoteDelegationStateReferenceParityTest}).
 */
final class GovernanceTrackerDelegationRollbackParityTest {

  private static final List<Credential> STAKERS = credentials(0x10, 10);
  private static final List<Credential> DREPS = credentials(0x60, 5);

  /** What a reader can see of a state, copied out. */
  private record Contents(
      Map<Credential, DRep> delegations,
      Set<Credential> registered,
      Map<Credential, Set<Credential>> drepDelegs,
      int major) {
    static Contents of(VoteDelegationState state) {
      Map<Credential, Set<Credential>> sets = new HashMap<>();
      state.drepDelegs().forEach((drep, members) -> sets.put(drep, new HashSet<>(members)));
      return new Contents(
          new HashMap<>(state.delegations()),
          new HashSet<>(state.registeredDReps()),
          sets,
          state.enactedMajor());
    }
  }

  /** One block of the kept chain and the state the tracker had after it. */
  private record Step(
      LedgerPoint point,
      byte[] block,
      boolean migratedAfter,
      VoteDelegationState state,
      Contents contents,
      byte[] checkpoint) {}

  @Test
  void aRollbackLeavesTheStateOfThatBlockAndAStraightFoldAgrees() {
    for (long seed = 1; seed <= 120; seed++) {
      Random random = new Random(seed);
      VoteDelegationState seedState = seedState(random);
      int startMajor = seed % 3 == 0 ? 10 : 9;
      // A deep history on most seeds, a short one on the rest so the window's edge is exercised.
      int history = seed % 4 == 0 ? 6 : 2160;
      GovernanceTracker tracker = tracker(seedState, startMajor, history);

      List<Step> chain = new ArrayList<>();
      List<Step> abandoned = new ArrayList<>();
      int major = startMajor;
      long slot = 100;
      int retained = 0; // undo records the tracker still holds: one per block, at most `history`
      for (int step = 0; step < 60; step++) {
        String at = "seed " + seed + " step " + step;
        int roll = random.nextInt(10);
        if (roll == 0 && retained > 1) {
          // Roll back up to four blocks, staying inside the retained window: the target's own
          // record must survive, or the tracker restores its seed (the next test).
          int depth = 1 + random.nextInt(Math.min(4, retained - 1));
          int target = chain.size() - 1 - depth;
          retained -= depth;
          tracker.rollbackTo(chain.get(target).point());
          while (chain.size() > target + 1) {
            abandoned.add(chain.remove(chain.size() - 1));
          }
          Step kept = chain.get(target);
          assertEquals(kept.contents(), Contents.of(tracker.delegationState()), at);
          assertArrayEquals(kept.checkpoint(), checkpoint(tracker), at);
          major = kept.contents().major();
          assertSameAsStraightFold(seedState, startMajor, history, chain, tracker, at);
        } else if (roll == 1 && major == 9 && !chain.isEmpty()) {
          // The boundary sink tells the tracker the enacted major after the block is committed:
          // the migration becomes part of that block.
          tracker.setProtocolMajor(10);
          major = 10;
          Step last = chain.remove(chain.size() - 1);
          abandoned.add(last); // the pre-migration state of that block: must stay what it was
          chain.add(step(last.point(), last.block(), true, tracker));
          assertEquals(10, tracker.delegationState().enactedMajor(), at);
        } else {
          slot += 1 + random.nextInt(3);
          LedgerPoint point = point(slot);
          byte[] block = block(random);
          tracker.applyBlock(point, block);
          chain.add(step(point, block, false, tracker));
          retained = Math.min(history, retained + 1);
        }
      }
      String end = "seed " + seed;
      assertSameAsStraightFold(seedState, startMajor, history, chain, tracker, end);
      // Nothing that happened later changed a state taken earlier, on either branch.
      for (Step taken : chain) {
        assertEquals(taken.contents(), Contents.of(taken.state()), end);
      }
      for (Step taken : abandoned) {
        assertEquals(taken.contents(), Contents.of(taken.state()), end);
      }
    }
  }

  @Test
  void aRollbackBelowTheRetainedHistoryRestoresTheSeed() {
    Random random = new Random(7);
    VoteDelegationState seedState = seedState(random);
    Contents seed = Contents.of(seedState);
    GovernanceTracker tracker = tracker(seedState, 9, 3);
    for (int i = 1; i <= 10; i++) {
      tracker.applyBlock(point(100 + i), block(random));
    }
    tracker.rollbackTo(point(101)); // seven blocks back: more than the three retained
    assertEquals(seed, Contents.of(tracker.delegationState()));
    assertEquals(seed, Contents.of(seedState), "and the seed itself was never written to");
  }

  @Test
  void aStateAReaderHoldsIsNotChangedByLaterBlocksARollbackOrTheMigration() {
    Credential staker = STAKERS.get(0);
    Credential other = STAKERS.get(1);
    Credential drep1 = DREPS.get(0);
    Credential drep2 = DREPS.get(1);
    GovernanceTracker tracker = tracker(VoteDelegationState.EMPTY, 9, 2160);
    tracker.applyBlock(
        point(10),
        conwayBlock(
            body(registerDRep(drep1), registerDRep(drep2)),
            body(voteDelegation(staker, drep1), voteDelegation(other, drep1))));

    // What a reader takes: the state, and the views it hands out.
    VoteDelegationState taken = tracker.delegationState();
    Map<Credential, DRep> delegations = taken.delegations();
    Set<Credential> registered = taken.registeredDReps();
    Set<Credential> members = taken.delegatorsOf(drep1);
    Map<Credential, Set<Credential>> sets = taken.drepDelegs();
    Contents before = Contents.of(taken);
    assertEquals(Set.of(staker, other), members);

    // Later blocks touch every key the reader holds: a move, an unregistration that clears the
    // accounts of the DRep's set, a stake deregistration.
    tracker.applyBlock(point(20), conwayBlock(body(voteDelegation(staker, drep2))));
    tracker.applyBlock(point(30), conwayBlock(body(unregisterDRep(drep1))));
    tracker.applyBlock(point(40), conwayBlock(body(deregisterStake(staker))));
    assertFalse(tracker.delegationState().isRegistered(drep1));
    assertTrue(tracker.delegationState().delegationOf(other).isEmpty(), "cleared by unreg_drep");
    assertReaderUnchanged(before, taken, delegations, registered, members, sets, drep1);

    tracker.rollbackTo(point(20));
    assertReaderUnchanged(before, taken, delegations, registered, members, sets, drep1);

    tracker.setProtocolMajor(10);
    tracker.applyBlock(point(50), conwayBlock(body(voteDelegation(other, drep2))));
    assertReaderUnchanged(before, taken, delegations, registered, members, sets, drep1);
    assertEquals(9, taken.enactedMajor(), "the reader's state keeps the major it was taken at");
  }

  private static void assertReaderUnchanged(
      Contents before,
      VoteDelegationState taken,
      Map<Credential, DRep> delegations,
      Set<Credential> registered,
      Set<Credential> members,
      Map<Credential, Set<Credential>> sets,
      Credential drep) {
    assertEquals(before, Contents.of(taken));
    // The views taken at the time, walked again now.
    assertEquals(before.delegations(), new HashMap<>(delegations));
    assertEquals(before.registered(), new HashSet<>(registered));
    assertEquals(before.drepDelegs().get(drep), new HashSet<>(members));
    assertEquals(before.drepDelegs().keySet(), new HashSet<>(sets.keySet()));
  }

  // ── the model ───────────────────────────────────────────────────────────────────────────────

  private static GovernanceTracker tracker(VoteDelegationState seed, int major, int history) {
    GovernanceTracker tracker = new GovernanceTracker(GovState.EMPTY, seed, history);
    if (major != 9) {
      tracker.seedProtocolMajor(major);
    }
    return tracker;
  }

  private static Step step(
      LedgerPoint point, byte[] block, boolean migratedAfter, GovernanceTracker tracker) {
    VoteDelegationState state = tracker.delegationState();
    return new Step(point, block, migratedAfter, state, Contents.of(state), checkpoint(tracker));
  }

  private static byte[] checkpoint(GovernanceTracker tracker) {
    return GovStateCheckpointCodec.encode(tracker.govState(), tracker.delegationState());
  }

  /** A fresh tracker folds {@code chain} with no rollback; {@code live} must be where it ends. */
  private static void assertSameAsStraightFold(
      VoteDelegationState seedState,
      int startMajor,
      int history,
      List<Step> chain,
      GovernanceTracker live,
      String at) {
    GovernanceTracker straight = tracker(seedState, startMajor, history);
    for (Step step : chain) {
      straight.applyBlock(step.point(), step.block());
      if (step.migratedAfter()) {
        straight.setProtocolMajor(10);
      }
      assertEquals(step.contents(), Contents.of(straight.delegationState()), at);
      assertArrayEquals(step.checkpoint(), checkpoint(straight), at);
    }
    assertEquals(Contents.of(straight.delegationState()), Contents.of(live.delegationState()), at);
    assertArrayEquals(checkpoint(straight), checkpoint(live), at);
  }

  // ── generators ──────────────────────────────────────────────────────────────────────────────

  /** {@code count} credentials, then two with equal hash codes (the tails (0, 31) and (1, 0)). */
  private static List<Credential> credentials(int first, int count) {
    List<Credential> out = new ArrayList<>();
    for (int i = 0; i < count; i++) {
      byte[] hash = new byte[28];
      Arrays.fill(hash, (byte) (first + i));
      out.add(i % 4 == 3 ? Credential.scriptHash(hash) : Credential.keyHash(hash));
    }
    byte[] a = new byte[28];
    byte[] b = new byte[28];
    Arrays.fill(a, 0, 26, (byte) (first + 40));
    Arrays.fill(b, 0, 26, (byte) (first + 40));
    a[27] = 31;
    b[26] = 1;
    out.add(Credential.keyHash(a));
    out.add(Credential.keyHash(b));
    return List.copyOf(out);
  }

  private static VoteDelegationState seedState(Random random) {
    if (random.nextInt(3) == 0) {
      return VoteDelegationState.EMPTY;
    }
    Map<Credential, DRep> delegations = new LinkedHashMap<>();
    for (Credential staker : STAKERS) {
      if (random.nextBoolean()) {
        delegations.put(staker, new DRep.Credentialed(pick(DREPS, random)));
      }
    }
    Set<Credential> registered = new HashSet<>();
    for (Credential drep : DREPS) {
      if (random.nextInt(3) != 0) {
        registered.add(drep);
      }
    }
    return VoteDelegationState.restore(delegations, registered);
  }

  private static Credential pick(List<Credential> pool, Random random) {
    return pool.get(random.nextInt(pool.size()));
  }

  /**
   * A block of zero to three transactions with zero to three certificates each. A transaction's
   * certificates are distinct: Conway decodes them as an OSet and refuses a duplicate
   * (decodeSetLikeEnforceNoDuplicates), so a duplicate is redrawn.
   */
  private static byte[] block(Random random) {
    int txs = random.nextInt(4);
    byte[][] bodies = new byte[txs][];
    for (int t = 0; t < txs; t++) {
      int certs = random.nextInt(4);
      byte[][] certificates = new byte[certs][];
      for (int c = 0; c < certs; c++) {
        byte[] drawn;
        do {
          drawn = certificate(random);
        } while (containsCertificate(certificates, c, drawn));
        certificates[c] = drawn;
      }
      bodies[t] = body(certificates);
    }
    return conwayBlock(bodies);
  }

  private static boolean containsCertificate(byte[][] certificates, int count, byte[] drawn) {
    for (int i = 0; i < count; i++) {
      if (Arrays.equals(certificates[i], drawn)) {
        return true;
      }
    }
    return false;
  }

  private static byte[] certificate(Random random) {
    return switch (random.nextInt(9)) {
      case 0 -> registerDRep(pick(DREPS, random));
      case 1 -> unregisterDRep(pick(DREPS, random));
      case 2 -> deregisterStake(pick(STAKERS, random));
      case 3 -> voteDelegationTo(pick(STAKERS, random), 2 + random.nextInt(2)); // abstain / no-conf
      default -> voteDelegation(pick(STAKERS, random), pick(DREPS, random));
    };
  }

  // ── wire fixtures ───────────────────────────────────────────────────────────────────────────

  private static LedgerPoint point(long slot) {
    byte[] hash = new byte[32];
    for (int i = 0; i < 8; i++) {
      hash[i] = (byte) (slot >>> (8 * i));
    }
    return new LedgerPoint(slot, hash);
  }

  private static CborWriter credential(CborWriter w, Credential credential) {
    return w.writeArrayHeader(2)
        .writeUInt(credential.isScript() ? 1 : 0)
        .writeBytes(credential.hash());
  }

  /** reg_drep_cert = (16, drep_credential, coin, anchor / nil). */
  private static byte[] registerDRep(Credential drep) {
    return credential(new CborWriter().writeArrayHeader(4).writeUInt(16), drep)
        .writeUInt(1)
        .writeNull()
        .toByteArray();
  }

  /** unreg_drep_cert = (17, drep_credential, coin). */
  private static byte[] unregisterDRep(Credential drep) {
    return credential(new CborWriter().writeArrayHeader(3).writeUInt(17), drep)
        .writeUInt(1)
        .toByteArray();
  }

  /** unreg_cert = (8, stake_credential, coin). */
  private static byte[] deregisterStake(Credential staker) {
    return credential(new CborWriter().writeArrayHeader(3).writeUInt(8), staker)
        .writeUInt(1)
        .toByteArray();
  }

  /** vote_deleg_cert = (9, stake_credential, [0 / 1, hash]). */
  private static byte[] voteDelegation(Credential staker, Credential drep) {
    return credential(credential(new CborWriter().writeArrayHeader(3).writeUInt(9), staker), drep)
        .toByteArray();
  }

  /** vote_deleg_cert = (9, stake_credential, [2]) or (…, [3]): abstain, no confidence. */
  private static byte[] voteDelegationTo(Credential staker, int pseudoDRep) {
    return credential(new CborWriter().writeArrayHeader(3).writeUInt(9), staker)
        .writeArrayHeader(1)
        .writeUInt(pseudoDRep)
        .toByteArray();
  }

  /** transaction_body { 0: [], 1: [], 2: 0 [, 4: certificates] }. */
  private static byte[] body(byte[]... certificates) {
    CborWriter w =
        new CborWriter()
            .writeMapHeader(certificates.length == 0 ? 3 : 4)
            .writeUInt(0)
            .writeArrayHeader(0)
            .writeUInt(1)
            .writeArrayHeader(0)
            .writeUInt(2)
            .writeUInt(0);
    if (certificates.length > 0) {
      w.writeUInt(4).writeArrayHeader(certificates.length);
      for (byte[] certificate : certificates) {
        w.writeEncoded(certificate);
      }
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
