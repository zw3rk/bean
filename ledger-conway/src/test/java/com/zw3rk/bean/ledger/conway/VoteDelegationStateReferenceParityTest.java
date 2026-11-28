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
package com.zw3rk.bean.ledger.conway;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.ledger.conway.DelegationCerts.CertificateStep;
import com.zw3rk.bean.ledger.conway.DelegationCerts.CommitteeCert;
import com.zw3rk.bean.ledger.conway.DelegationCerts.DRep;
import com.zw3rk.bean.ledger.conway.DelegationCerts.TxDelegations;
import com.zw3rk.bean.ledger.conway.DelegationCerts.VoteDelegation;
import com.zw3rk.bean.ledger.conway.governance.GovStateCheckpointCodec;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Random;
import java.util.Set;
import org.junit.jupiter.api.Test;

/**
 * {@link VoteDelegationState} holds its three collections in persistent maps. This drives generated
 * sequences of DRep registration, unregistration, stake deregistration and vote-delegation
 * certificates through it and through the algorithm it replaced ({@link
 * ReferenceVoteDelegationState}, that commit's code kept as a test-only reference) and requires the
 * same state after every step: at protocol major 9 (the bootstrap insert), at major 10 (the move),
 * across the major-10 migration, and when the fold goes back to an earlier state and continues from
 * there on another branch, as a rollback does.
 *
 * <p>The credential pool is small, so certificates meet each other, and it holds two pairs of
 * credentials with equal hash codes, so the collision path of the persistent map is part of every
 * sequence.
 */
final class VoteDelegationStateReferenceParityTest {

  private static final int SEQUENCES = 150;
  private static final int STEPS = 70;

  private static final List<Credential> STAKERS = credentials(0x10, 14);
  private static final List<Credential> DREPS = credentials(0x60, 7);

  /** The reference and the production state after the same steps. */
  private record Pair(ReferenceVoteDelegationState reference, VoteDelegationState state) {}

  /** What a reader can see of a state, copied out, to check later that it did not change. */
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

  // ── the generated sequences ─────────────────────────────────────────────────────────────────

  @Test
  void atMajor9TheStateIsTheReferencesAfterEveryStep() {
    for (long seed = 1; seed <= SEQUENCES; seed++) {
      Random random = new Random(seed);
      Pair pair = start(random);
      for (int step = 0; step < STEPS; step++) {
        pair = fold(pair, block(random), 9);
        assertSameState(pair, "major 9, seed " + seed + " step " + step);
      }
    }
  }

  @Test
  void atMajor10TheStateIsTheReferencesAfterEveryStep() {
    for (long seed = 1; seed <= SEQUENCES; seed++) {
      Random random = new Random(1_000 + seed);
      Pair pair = start(random);
      pair = withMajor(pair, 10);
      for (int step = 0; step < STEPS; step++) {
        pair = fold(pair, block(random), 10);
        assertSameState(pair, "major 10, seed " + seed + " step " + step);
      }
    }
  }

  @Test
  void acrossTheMajor10MigrationTheStateIsTheReferencesAfterEveryStep() {
    for (long seed = 1; seed <= SEQUENCES; seed++) {
      Random random = new Random(2_000 + seed);
      Pair pair = start(random);
      int migrateAt = 5 + random.nextInt(STEPS - 10);
      int major = 9;
      for (int step = 0; step < STEPS; step++) {
        if (step == migrateAt) {
          // GovernanceTracker.setProtocolMajor: the migration, then the new major on the state.
          pair =
              new Pair(
                  pair.reference().migrateIntoProtocolVersion10(),
                  pair.state().migrateIntoProtocolVersion10());
          assertSameState(pair, "migration, seed " + seed);
          pair = withMajor(pair, 10);
          major = 10;
        }
        pair = fold(pair, block(random), major);
        assertSameState(pair, "migrating at " + migrateAt + ", seed " + seed + " step " + step);
      }
    }
  }

  @Test
  void goingBackToAnEarlierStateAndFoldingAnotherBranchGivesTheReferencesState() {
    for (long seed = 1; seed <= SEQUENCES; seed++) {
      Random random = new Random(3_000 + seed);
      List<Pair> history = new ArrayList<>();
      List<Contents> seen = new ArrayList<>();
      List<Integer> majors = new ArrayList<>();
      Pair pair = start(random);
      int major = 9;
      for (int step = 0; step < STEPS; step++) {
        history.add(pair);
        seen.add(Contents.of(pair.state()));
        majors.add(major);
        int roll = random.nextInt(12);
        if (roll == 0 && major == 9) {
          pair =
              withMajor(
                  new Pair(
                      pair.reference().migrateIntoProtocolVersion10(),
                      pair.state().migrateIntoProtocolVersion10()),
                  10);
          major = 10;
        } else if (roll == 1) {
          // A rollback: the state at an earlier point, which may lie before the migration.
          int back = random.nextInt(history.size());
          pair = history.get(back);
          major = majors.get(back);
          assertSameState(pair, "after going back to " + back + ", seed " + seed);
        } else {
          pair = fold(pair, block(random), major);
        }
        assertSameState(pair, "seed " + seed + " step " + step);
      }
      // No fold, on any branch, changed a state that was taken before it.
      for (int i = 0; i < history.size(); i++) {
        assertEquals(seen.get(i), Contents.of(history.get(i).state()), "seed " + seed + " at " + i);
        assertSameState(history.get(i), "history " + i + ", seed " + seed);
      }
    }
  }

  // ── the constructors ────────────────────────────────────────────────────────────────────────

  @Test
  void theRestoreAndSeedConstructorsBuildTheReferencesState() {
    for (long seed = 1; seed <= 60; seed++) {
      Random random = new Random(4_000 + seed);
      Map<Credential, DRep> delegations = new LinkedHashMap<>();
      for (Credential staker : STAKERS) {
        if (random.nextInt(3) != 0) {
          delegations.put(staker, target(random));
        }
      }
      Set<Credential> registered = new HashSet<>();
      for (Credential drep : DREPS) {
        if (random.nextBoolean()) {
          registered.add(drep);
        }
      }
      // A PV9 shape: sets that do not follow from the account map, with an empty one among them.
      Map<Credential, Set<Credential>> sets = new HashMap<>();
      for (Credential drep : DREPS) {
        Set<Credential> members = new HashSet<>();
        for (Credential staker : STAKERS) {
          if (random.nextInt(4) == 0) {
            members.add(staker);
          }
        }
        if (random.nextInt(5) != 0) {
          sets.put(drep, members);
        }
      }
      sets.put(DREPS.get(0), new HashSet<>());
      int major = 9 + random.nextInt(2);

      String at = "seed " + seed;
      assertSameState(
          new Pair(
              ReferenceVoteDelegationState.ofDelegations(delegations),
              VoteDelegationState.ofDelegations(delegations)),
          "ofDelegations, " + at);
      assertSameState(
          new Pair(
              ReferenceVoteDelegationState.restore(delegations, registered),
              VoteDelegationState.restore(delegations, registered)),
          "restore, " + at);
      Pair restored =
          new Pair(
              ReferenceVoteDelegationState.restore(delegations, registered, sets, major),
              VoteDelegationState.restore(delegations, registered, sets, major));
      assertSameState(restored, "format-2 restore, " + at);
      assertSameState(
          new Pair(
              ReferenceVoteDelegationState.restore(delegations, registered, null, major),
              VoteDelegationState.restore(delegations, registered, null, major)),
          "format-2 restore without sets, " + at);

      // The state is a copy: changing what it was built from does not reach it.
      Contents before = Contents.of(restored.state());
      delegations.clear();
      registered.clear();
      sets.values().forEach(Set::clear);
      sets.clear();
      assertEquals(before, Contents.of(restored.state()), at);
    }
  }

  @Test
  void anEmptyFoldReturnsTheSameStateAndANonEmptyOneANewOne() {
    VoteDelegationState state =
        VoteDelegationState.EMPTY.applyAll(
            List.of(new TxDelegations(List.of(), List.of(DREPS.get(0)), List.of())), 10);
    assertSame(state, state.applyAll(List.of(), 10));
    assertSame(state, state.applyAll(List.of(TxDelegations.EMPTY, TxDelegations.EMPTY), 10));
    assertSame(state, state.applyTx(TxDelegations.EMPTY));
    assertSame(state, state.withEnactedMajor(state.enactedMajor()));
    // A transaction that only carries a committee certificate is not empty: a new state object,
    // as before, with the same contents.
    TxDelegations committeeOnly =
        new TxDelegations(
            List.of(),
            List.of(),
            List.of(),
            List.of(new CommitteeCert(STAKERS.get(0), Optional.of(STAKERS.get(1)), Optional.empty())));
    VoteDelegationState folded = state.applyAll(List.of(committeeOnly), 10);
    assertNotSame(state, folded);
    assertEquals(Contents.of(state), Contents.of(folded));
  }

  // ── generators ──────────────────────────────────────────────────────────────────────────────

  /**
   * {@code count} key credentials, then two pairs whose hash codes are equal, one of them scripts.
   */
  private static List<Credential> credentials(int first, int count) {
    List<Credential> out = new ArrayList<>();
    for (int i = 0; i < count; i++) {
      byte[] hash = new byte[28];
      java.util.Arrays.fill(hash, (byte) (first + i));
      out.add(i % 5 == 4 ? Credential.scriptHash(hash) : Credential.keyHash(hash));
    }
    // Arrays.hashCode is 31 * h + b per byte: the tails (0, 31) and (1, 0) hash alike.
    for (boolean script : new boolean[] {false, true}) {
      byte[] a = new byte[28];
      byte[] b = new byte[28];
      java.util.Arrays.fill(a, 0, 26, (byte) (first + 40));
      java.util.Arrays.fill(b, 0, 26, (byte) (first + 40));
      a[26] = 0;
      a[27] = 31;
      b[26] = 1;
      b[27] = 0;
      out.add(new Credential(script, a));
      out.add(new Credential(script, b));
    }
    return List.copyOf(out);
  }

  @Test
  void thePoolHoldsCredentialsWithEqualHashCodes() {
    for (List<Credential> pool : List.of(STAKERS, DREPS)) {
      int n = pool.size();
      for (int i = n - 4; i < n; i += 2) {
        assertNotEquals(pool.get(i), pool.get(i + 1));
        assertEquals(pool.get(i).hashCode(), pool.get(i + 1).hashCode());
      }
    }
  }

  /** A start state: sometimes empty, sometimes restored from generated maps. */
  private static Pair start(Random random) {
    if (random.nextInt(3) == 0) {
      return new Pair(ReferenceVoteDelegationState.EMPTY, VoteDelegationState.EMPTY);
    }
    Map<Credential, DRep> delegations = new LinkedHashMap<>();
    for (Credential staker : STAKERS) {
      if (random.nextBoolean()) {
        delegations.put(staker, target(random));
      }
    }
    Set<Credential> registered = new HashSet<>();
    for (Credential drep : DREPS) {
      if (random.nextInt(3) != 0) {
        registered.add(drep);
      }
    }
    return new Pair(
        ReferenceVoteDelegationState.restore(delegations, registered),
        VoteDelegationState.restore(delegations, registered));
  }

  private static DRep target(Random random) {
    int roll = random.nextInt(10);
    if (roll == 0) {
      return new DRep.Abstain();
    }
    if (roll == 1) {
      return new DRep.NoConfidence();
    }
    return new DRep.Credentialed(pick(DREPS, random));
  }

  private static Credential pick(List<Credential> pool, Random random) {
    return pool.get(random.nextInt(pool.size()));
  }

  /** The transactions of one block: zero to three, each with zero to five certificates. */
  private static List<TxDelegations> block(Random random) {
    List<TxDelegations> txs = new ArrayList<>();
    int n = random.nextInt(4);
    for (int i = 0; i < n; i++) {
      txs.add(transaction(random));
    }
    return txs;
  }

  private static TxDelegations transaction(Random random) {
    List<VoteDelegation> votes = new ArrayList<>();
    List<Credential> registrations = new ArrayList<>();
    List<Credential> unregistrations = new ArrayList<>();
    List<Credential> stakeDeregistrations = new ArrayList<>();
    List<CertificateStep> order = new ArrayList<>();
    int certs = random.nextInt(6);
    for (int i = 0; i < certs; i++) {
      switch (random.nextInt(8)) {
        case 0 -> {
          Credential drep = pick(DREPS, random);
          registrations.add(drep);
          order.add(new CertificateStep.RegisterDRep(drep));
        }
        case 1 -> {
          Credential drep = pick(DREPS, random);
          unregistrations.add(drep);
          order.add(new CertificateStep.UnregisterDRep(drep));
        }
        case 2 -> {
          Credential staker = pick(STAKERS, random);
          stakeDeregistrations.add(staker);
          order.add(new CertificateStep.DeregisterStake(staker));
        }
        default -> {
          VoteDelegation vote = new VoteDelegation(pick(STAKERS, random), target(random));
          votes.add(vote);
          order.add(new CertificateStep.Delegate(vote));
        }
      }
    }
    List<CommitteeCert> committee =
        random.nextInt(6) == 0
            ? List.of(new CommitteeCert(pick(STAKERS, random), Optional.empty(), Optional.empty()))
            : List.of();
    // Half in the wire order the decoder passes, half through the bucket constructor, whose fold
    // order is the grouped one.
    return random.nextBoolean()
        ? new TxDelegations(
            votes, registrations, unregistrations, committee, stakeDeregistrations, order)
        : new TxDelegations(votes, registrations, unregistrations, committee, stakeDeregistrations);
  }

  // ── the comparison ──────────────────────────────────────────────────────────────────────────

  private static Pair fold(Pair pair, List<TxDelegations> block, int major) {
    Pair next =
        new Pair(pair.reference().applyAll(block, major), pair.state().applyAll(block, major));
    // The reference returns itself exactly when the block is empty; so must the state.
    assertEquals(next.reference() == pair.reference(), next.state() == pair.state());
    return next;
  }

  private static Pair withMajor(Pair pair, int major) {
    return new Pair(pair.reference().withEnactedMajor(major), pair.state().withEnactedMajor(major));
  }

  private static void assertSameState(Pair pair, String at) {
    ReferenceVoteDelegationState reference = pair.reference();
    VoteDelegationState state = pair.state();
    assertEquals(reference.enactedMajor(), state.enactedMajor(), at);
    // Both directions: the first reads the state through get and size, the second walks it.
    assertEquals(reference.delegations(), state.delegations(), at);
    assertEquals(state.delegations(), reference.delegations(), at);
    assertEquals(reference.registeredDReps(), state.registeredDReps(), at);
    assertEquals(state.registeredDReps(), reference.registeredDReps(), at);
    assertEquals(reference.drepDelegs(), state.drepDelegs(), at);
    assertEquals(state.drepDelegs(), reference.drepDelegs(), at);
    assertEquals(reference.delegations().size(), state.delegations().size(), at);
    for (Credential staker : STAKERS) {
      assertEquals(reference.delegationOf(staker), state.delegationOf(staker), at);
    }
    for (Credential drep : DREPS) {
      assertEquals(reference.isRegistered(drep), state.isRegistered(drep), at);
      assertEquals(reference.delegatorsOf(drep), state.delegatorsOf(drep), at);
    }
    for (Set<Credential> members : state.drepDelegs().values()) {
      assertTrue(!members.isEmpty(), "no empty set is held: " + at);
    }
    // The gov checkpoint bytes: the reference's fields, restored, encode to the state's bytes.
    assertArrayEquals(
        GovStateCheckpointCodec.encode(
            GovState.EMPTY,
            VoteDelegationState.restore(
                reference.delegations(),
                reference.registeredDReps(),
                reference.drepDelegs(),
                reference.enactedMajor())),
        GovStateCheckpointCodec.encode(GovState.EMPTY, state),
        at);
    // The DRep stake distribution a boundary computes from the state.
    Map<DRep, Long> expected = new HashMap<>();
    reference
        .delegations()
        .forEach(
            (staker, drep) -> {
              if (drep instanceof DRep.Credentialed c && !reference.isRegistered(c.credential())) {
                return;
              }
              expected.merge(drep, stakeOf(staker), Long::sum);
            });
    assertEquals(
        expected,
        DRepStakeDistribution.from(state, VoteDelegationStateReferenceParityTest::stakeOf)
            .perDRep(),
        at);
  }

  private static long stakeOf(Credential staker) {
    return 1_000L + (staker.hashCode() & 0xFF);
  }
}
