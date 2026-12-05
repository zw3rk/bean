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
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.consensus.leios.LeiosParams;
import com.zw3rk.bean.consensus.leios.PoolStake;
import com.zw3rk.bean.ledger.conway.Mempool;
import com.zw3rk.bean.network.protocols.leios.EndorserBlock;
import com.zw3rk.bean.network.protocols.leios.LeiosAnnounce;
import com.zw3rk.bean.network.protocols.leios.LeiosProducerStore;
import com.zw3rk.bean.network.protocols.leios.demo.DemoLeiosNotify;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CopyOnWriteArrayList;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * <b>The batch-position experiment ({@code -Dcardano.bean.leios.vote.splitBatches}): publish this
 * bean's own votes as one batch per vote instead of one batch for all of them.</b>
 *
 * <p>Why it exists: on 2026-09-01 this bean's six seats signed epoch-103 certificates at 78.4 /
 * 54.1 / 32.4 / 27.0 / 18.9 / 16.2 percent — strictly monotone in the order the votes are cast
 * (rank correlation −1.0 across 141 batches, every one complete and identically ordered), and it is
 * position rather than stake (the cast order is not weight order; the highest-stake seat sits
 * second and signs 24 points below the one ahead of it).
 *
 * <p><b>The honest prediction is that splitting changes nothing.</b> Every per-batch cap has been
 * ruled out: the relay store appends the whole list atomically with no bound; six votes are ~840
 * bytes against a 131072-byte carry budget; and neither the tally nor {@code EbCertifier} refuses a
 * post-quorum vote. What actually closes is certificate finalization at quorum, and splitting does
 * not get any vote verified earlier. The experiment is worth running because it is cheap and
 * falsifiable: if the gradient flattens in production, the cause is per-batch handling somewhere
 * not yet found and that conclusion is wrong.
 *
 * <p>These tests pin the MECHANICS — that the split emits one batch per vote, that every vote is
 * still cast exactly once, and that the placement instrumentation counts what it claims. They
 * cannot and do not predict the production outcome.
 */
final class LeiosVoteBatchSplitTest {

  private static final LeiosParams PARAMS =
      new LeiosParams(1, 4, 40, 90_000, 65_536, 10_000_000, 1, 1, 3, 4);

  private static byte[] pool(int n) {
    byte[] b = new byte[28];
    for (int i = 0; i < 28; i++) {
      b[i] = (byte) (n + i);
    }
    return b;
  }

  private static byte[] rb(int seed) {
    byte[] b = new byte[32];
    for (int i = 0; i < 32; i++) {
      b[i] = (byte) (seed * 3 + i);
    }
    return b;
  }

  /** Four local pools plus a large remote, so a cast produces a batch of four. */
  private static final class Harness {
    final List<byte[]> locals = List.of(pool(0), pool(40), pool(80), pool(120));
    final byte[] remote = pool(200);
    final LeiosProducerService svc;
    /** One entry per PUBLISHED BATCH — its size. This is what the split changes. */
    final List<Integer> batchSizes = new CopyOnWriteArrayList<>();

    final List<DemoLeiosNotify.Vote> all = new CopyOnWriteArrayList<>();
    Optional<byte[]> tip = Optional.empty();

    Harness() {
      List<PoolStake> dist = new ArrayList<>();
      for (byte[] p : locals) {
        dist.add(new PoolStake(p, 100));
      }
      dist.add(new PoolStake(remote, 600));
      svc =
          LeiosProducerService.build(
                  0,
                  LeiosTestStake.DEVNET_EPOCHS,
                  LeiosTestStake.keyed(dist),
                  LeiosTestStake.operators(locals),
                  locals,
                  PARAMS,
                  new Mempool(new HashMap<>(), null, -1, 1 << 20),
                  new LeiosProducerStore())
              .orElseThrow();
      svc.setSelectedTipSupplier(() -> tip);
      svc.enableDemoWire()
          .setVoteObserver(
              votes -> {
                batchSizes.add(votes.size());
                all.addAll(votes);
              });
    }

    void announceWithClosure(byte[] rbHash, long slot) {
      EndorserBlock eb = new EndorserBlock(List.of(new EndorserBlock.TxRef(rb(90), 48)));
      svc.onRbAnnouncement(rbHash, slot, eb.id());
      svc.sink().announced(new LeiosAnnounce.BlockAnnouncement(slot, eb.id(), 0));
      svc.sink().ebFetched(eb, List.of(new byte[48]));
    }

    /** Announce at slot 100 and drive the vote pulse inside [announce+3, announce+7]. */
    void announceAndVote(byte[] rbHash) {
      announceWithClosure(rbHash, 100);
      tip = Optional.of(rbHash);
      svc.onVoteTick(104);
    }
  }

  @Test
  @DisplayName("(-) default: all own votes go out as ONE published batch")
  void defaultPublishesOneBatch() {
    Harness h = new Harness();
    h.announceAndVote(rb(1));

    assertEquals(1, h.batchSizes.size(), "exactly one batch is published by default");
    assertEquals(4, h.batchSizes.get(0), "and it carries every local pool's vote");
    assertEquals(4, h.all.size(), "four votes cast");
  }

  @Test
  @DisplayName("(+) armed: the same votes go out as ONE BATCH PER VOTE")
  void armedPublishesOneBatchPerVote() {
    Harness h = new Harness();
    h.svc.setSplitVoteBatches(true);
    h.announceAndVote(rb(2));

    assertEquals(4, h.batchSizes.size(), "one published batch per vote");
    assertTrue(h.batchSizes.stream().allMatch(n -> n == 1), "each batch carries exactly one vote");
    assertEquals(4, h.all.size(), "the same four votes, no more and no fewer");
    assertEquals(
        4,
        h.all.stream().map(DemoLeiosNotify.Vote::voterId).distinct().count(),
        "four DISTINCT seats — the split must not duplicate or drop a seat");
  }

  @Test
  @DisplayName("(+) W49 wire: one batch per vote without the flag, as upstream sends them")
  void w49PublishesOneBatchPerVote() {
    // Upstream's server sends one vote per MsgLeiosVotes (leiosNotifyServer, "One vote per
    // message", ouroboros-consensus a65b396b NodeToNode/LeiosNotify.hs:217-219), and the frozen
    // wire caps a batch at 16 (leiosNotify.cddl: [7, [1*16 vote]]): a producer with more local
    // seats than that could not encode its one batch for a W49 peer.
    Harness h = new Harness();
    h.svc.setDemoWireGeneration(
        com.zw3rk.bean.network.protocols.leios.LeiosResourceLimits.WireGeneration.W49);
    h.announceAndVote(rb(5));

    assertEquals(4, h.batchSizes.size(), "one published batch per vote");
    assertTrue(h.batchSizes.stream().allMatch(n -> n == 1), "each batch carries exactly one vote");
    assertEquals(
        4,
        h.all.stream().map(DemoLeiosNotify.Vote::voterId).distinct().count(),
        "every seat once");
  }

  @Test
  @DisplayName("(-) W42 wire (magic 164): still ONE batch without the flag")
  void w42StillPublishesOneBatch() {
    Harness h = new Harness();
    h.svc.setDemoWireGeneration(
        com.zw3rk.bean.network.protocols.leios.LeiosResourceLimits.WireGeneration.W42);
    h.announceAndVote(rb(6));

    assertEquals(List.of(4), h.batchSizes, "one batch carrying every local pool's vote");
  }

  @Test
  @DisplayName("(+) split still honours at-most-once per (pool, RB): a second tick casts nothing")
  void splitKeepsTheAtMostOnceGuard() {
    Harness h = new Harness();
    h.svc.setSplitVoteBatches(true);
    h.announceAndVote(rb(3));
    int after = h.all.size();
    h.svc.onVoteTick(105); // still inside the window
    h.svc.onVoteTick(106);

    assertEquals(after, h.all.size(), "no pool votes twice for the same RB under the split");
  }

  @Test
  @DisplayName("(+) placement instrumentation counts every applied own vote, per seat")
  void placementCountsEveryAppliedOwnVote() {
    Harness h = new Harness();
    h.announceAndVote(rb(4));

    String placement = h.svc.ownVotePlacement();
    assertTrue(placement.contains(":"), "placement reports per-seat counts, got: " + placement);
    long seatsReported = placement.chars().filter(c -> c == ':').count();
    assertEquals(4, seatsReported, "one entry per local seat, got: " + placement);
    // Every entry is before/total with before <= total and total >= 1.
    for (String entry : placement.split(" ")) {
      String[] kv = entry.split(":");
      String[] frac = kv[1].split("/");
      long before = Long.parseLong(frac[0]);
      long total = Long.parseLong(frac[1]);
      assertTrue(total >= 1, "seat " + kv[0] + " applied at least one vote");
      assertTrue(before <= total, "before <= total for seat " + kv[0]);
    }
  }

  @Test
  @DisplayName("(+) placement is identical in shape whether or not the split is armed")
  void placementUnaffectedByTheSplit() {
    Harness a = new Harness();
    a.announceAndVote(rb(5));
    Harness b = new Harness();
    b.svc.setSplitVoteBatches(true);
    b.announceAndVote(rb(5));

    assertEquals(
        a.svc.ownVotePlacement(),
        b.svc.ownVotePlacement(),
        "the split changes HOW votes are published, not whether they reach our own tally");
  }
}
