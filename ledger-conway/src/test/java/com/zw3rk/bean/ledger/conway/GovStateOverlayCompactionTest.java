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

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.ledger.conway.Governance.GovAction;
import com.zw3rk.bean.ledger.conway.Governance.GovActionId;
import com.zw3rk.bean.ledger.conway.Governance.ProposalProcedure;
import com.zw3rk.bean.ledger.conway.Governance.Role;
import com.zw3rk.bean.ledger.conway.Governance.TxGovernance;
import com.zw3rk.bean.ledger.conway.Governance.Vote;
import com.zw3rk.bean.ledger.conway.Governance.Voter;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.Test;

/**
 * {@code OverlayVoteTable} gained one layer per voting block with no bound, and {@code
 * compactVotes()} had no production caller: folding block N walked N overlay layers in the
 * constructor's {@code base.get(voter)} size check, so replay cost grew quadratically in the vote
 * history of a hot action. The overlay now auto-flattens once its depth reaches {@code 64} (and
 * the depth exceeds the square root of the table size beyond that, so a very large table is not
 * re-copied every 64 blocks). This pins exact semantic equivalence with a flat reference table
 * across auto-flatten boundaries — contents, size, iteration order, overwrites, deletes and
 * earlier-snapshot immutability — and bounds the wall time of 5,000 sequential voting blocks.
 */
final class GovStateOverlayCompactionTest {

  private static ProposalProcedure info() {
    return new ProposalProcedure(
        1_000_000L, new byte[29], new GovAction.InfoAction(), Optional.empty());
  }

  private static byte[] txId(int i) {
    byte[] id = new byte[32];
    id[0] = (byte) (i >>> 24);
    id[1] = (byte) (i >>> 16);
    id[2] = (byte) (i >>> 8);
    id[3] = (byte) i;
    id[31] = 1;
    return id;
  }

  /** A distinct DRep-key voter per index (value-equal across instances). */
  private static Voter voter(int i) {
    byte[] hash = new byte[28];
    hash[0] = (byte) (i >>> 24);
    hash[1] = (byte) (i >>> 16);
    hash[2] = (byte) (i >>> 8);
    hash[3] = (byte) i;
    hash[27] = 0x5A;
    return new Voter(Role.DREP_KEY, hash);
  }

  private static Vote voteAt(int i) {
    return Vote.values()[i % 3];
  }

  private static void assertSameVotes(Map<Voter, Vote> expected, Map<Voter, Vote> actual) {
    assertEquals(expected.size(), actual.size(), "vote count");
    assertEquals(expected, actual, "vote contents (latest vote per voter)");
    assertEquals(expected.hashCode(), actual.hashCode(), "vote map hashCode");
    assertEquals(
        new ArrayList<>(expected.keySet()),
        new ArrayList<>(actual.keySet()),
        "voter iteration order");
    assertEquals(
        new ArrayList<>(expected.entrySet()),
        new ArrayList<>(actual.entrySet()),
        "vote iteration order");
  }

  @Test
  void semanticsMatchFlatReferenceAcrossAutoFlattenAndStaySnapshotStable() {
    GovActionId id = new GovActionId(txId(0), 0);
    GovState gs =
        GovState.EMPTY.applyTx(txId(0), new TxGovernance(List.of(info()), Map.of()));

    Map<Voter, Vote> reference = new LinkedHashMap<>();
    GovState snapshot = null;
    Map<Voter, Vote> snapshotReference = null;
    int blocks = 600; // > 9 auto-flatten boundaries at depth 64 for a small table
    for (int i = 0; i < blocks; i++) {
      Voter voter = voter(i % 97); // distinct voters plus constant overwrites
      Vote vote = voteAt(i);
      gs =
          gs.applyTx(
              txId(i + 1), new TxGovernance(List.of(), Map.of(voter, Map.of(id, vote))));
      reference.put(voter, vote);
      if (i == 250) {
        snapshot = gs;
        snapshotReference = new LinkedHashMap<>(reference);
      }
    }

    assertSameVotes(reference, gs.votesFor(id));
    assertEquals(Map.of(id, reference), gs.votes(), "outer votes() contents");
    assertEquals(
        new ArrayList<>(reference.keySet()),
        new ArrayList<>(gs.votes().get(id).keySet()),
        "outer votes() voter order");

    // The flat reference GovState (seeded tables are FlatVoteTables) agrees exactly.
    GovState flat = GovState.seeded(Map.of(id, info()), Map.of(id, reference));
    assertSameVotes(flat.votesFor(id), gs.votesFor(id));
    assertEquals(flat.votes(), gs.votes(), "overlay-built state equals flat-built state");
    assertEquals(flat.votes().hashCode(), gs.votes().hashCode());

    // Explicit compaction after auto-flattening is still a semantic no-op.
    assertSameVotes(reference, gs.compactVotes().votesFor(id));

    // Rollback/snapshot: the state captured mid-sequence is untouched by later folds,
    // including the folds that crossed auto-flatten boundaries after it.
    assertSameVotes(snapshotReference, snapshot.votesFor(id));

    // Delete path over an auto-flattened table: unregistering a DRep drops exactly its vote.
    Voter removed = voter(3);
    Map<Voter, Vote> afterDelete = new LinkedHashMap<>(reference);
    afterDelete.remove(removed);
    GovState without = gs.withoutDRepVotes(List.of(Credential.keyHash(removed.hash())));
    assertSameVotes(afterDelete, without.votesFor(id));
    assertSameVotes(reference, gs.votesFor(id));

    // removeProposals drops the action and its votes; the receiver is unchanged.
    GovState pruned = gs.removeProposals(List.of(id));
    assertTrue(pruned.votesFor(id).isEmpty());
    assertTrue(pruned.proposal(id).isEmpty());
    assertSameVotes(reference, gs.votesFor(id));
  }

  @Test
  void fiveThousandVotingBlocksOnOneActionAreLinear() {
    GovActionId id = new GovActionId(txId(0), 0);
    GovState gs =
        GovState.EMPTY.applyTx(txId(0), new TxGovernance(List.of(info()), Map.of()));

    int blocks = 5_000;
    Voter[] voters = new Voter[blocks];
    for (int i = 0; i < blocks; i++) {
      voters[i] = voter(i);
    }
    // One warmup fold past a flatten boundary so JIT cost is not timed as regression.
    GovState warm = gs;
    for (int i = 0; i < 200; i++) {
      warm =
          warm.applyTx(
              txId(i + 1), new TxGovernance(List.of(), Map.of(voters[i], Map.of(id, voteAt(i)))));
    }

    long start = System.nanoTime();
    for (int i = 0; i < blocks; i++) {
      // Every tenth block overwrites the previous block's voter; the rest are distinct voters.
      Voter voter = (i % 10 == 9) ? voters[i - 1] : voters[i];
      gs =
          gs.applyTx(
              txId(i + 1000),
              new TxGovernance(List.of(), Map.of(voter, Map.of(id, voteAt(i)))));
    }
    double elapsedMs = (System.nanoTime() - start) / 1_000_000.0;
    System.out.printf(
        "GovStateOverlayCompactionTest: 5000 voting blocks on one action took %.3f ms%n",
        elapsedMs);

    int size = gs.votesFor(id).size();
    assertEquals(4_500, size, "4500 distinct voters (500 overwrites)");
    assertEquals(voteAt(9), gs.votesFor(id).get(voters[8]), "overwrite kept the latest vote");
    int maxDepth = Math.max(64, (int) Math.ceil(Math.sqrt(size)));
    assertTrue(
        gs.voteDepthFor(id) < maxDepth,
        "auto-flatten must bound voter overlay depth (< " + maxDepth + "), got " + gs.voteDepthFor(id));
    assertTrue(
        gs.votesBackingDepth() < 64,
        "auto-flatten must bound single-action outer votes map (< 64), got "
            + gs.votesBackingDepth());
  }

  @Test
  void removingAllProposalsReleasesRetainedVoteOverlays() {
    byte[] proposingTx = txId(-2);
    GovActionId id = new GovActionId(proposingTx, 0);
    GovState gs = GovState.EMPTY.applyTx(proposingTx, new TxGovernance(List.of(info()), Map.of()));
    for (int i = 0; i < 10; i++) {
      gs =
          gs.applyTx(
              txId(i + 100), new TxGovernance(List.of(), Map.of(voter(i), Map.of(id, voteAt(i)))));
    }
    assertTrue(gs.voteDepthFor(id) > 0, "precondition: overlay accumulated");
    GovState emptied = gs.removeProposals(List.of(id));
    assertEquals(0, emptied.tabledCount());
    assertTrue(emptied.votesFor(id).isEmpty());
    assertEquals(0, emptied.votesBackingDepth(), "emptied votes map normalizes to empty flat root");
    assertEquals(0, emptied.compactVotes().votesBackingDepth());
    assertEquals(10, gs.votesFor(id).size(), "prior snapshot retains all 10 votes");
  }

  @Test
  void fiveThousandVotingBlocksOnDistinctActionsComplete() {
    int blocks = 5_000;
    byte[] proposingTx = txId(-1);
    GovActionId[] ids = new GovActionId[blocks];
    List<ProposalProcedure> proposals = new ArrayList<>(blocks);
    for (int i = 0; i < blocks; i++) {
      ids[i] = new GovActionId(proposingTx, i);
      proposals.add(info());
    }
    GovState gs = GovState.EMPTY.applyTx(proposingTx, new TxGovernance(proposals, Map.of()));

    long start = System.nanoTime();
    for (int i = 0; i < blocks; i++) {
      gs =
          gs.applyTx(
              txId(i + 1000),
              new TxGovernance(List.of(), Map.of(voter(i), Map.of(ids[i], voteAt(i)))));
    }
    double elapsedMs = (System.nanoTime() - start) / 1_000_000.0;
    System.out.printf(
        "GovStateOverlayCompactionTest: 5000 voting blocks on distinct actions took %.3f ms%n",
        elapsedMs);

    assertEquals(blocks, gs.tabledCount());
    for (int i = 0; i < blocks; i += 499) {
      assertEquals(voteAt(i), gs.votesFor(ids[i]).get(voter(i)), "action " + i);
    }
    int maxOuterDepth = Math.max(64, (int) Math.ceil(Math.sqrt(blocks)));
    assertTrue(
        gs.votesBackingDepth() < maxOuterDepth,
        "auto-flatten must bound outer votes overlay depth (< "
            + maxOuterDepth
            + "), got "
            + gs.votesBackingDepth());
  }
}
