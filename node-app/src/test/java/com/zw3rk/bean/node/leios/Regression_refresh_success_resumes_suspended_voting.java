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
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.consensus.leios.LeiosParams;
import com.zw3rk.bean.consensus.leios.PoolStake;
import com.zw3rk.bean.ledger.conway.Mempool;
import com.zw3rk.bean.network.protocols.leios.EndorserBlock;
import com.zw3rk.bean.network.protocols.leios.LeiosAnnounce;
import com.zw3rk.bean.network.protocols.leios.LeiosProducerStore;
import com.zw3rk.bean.network.protocols.leios.demo.DemoLeiosNotify;
import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * A SUCCESSFUL committee refresh must lift a voting suspension that an earlier failed one imposed —
 * whoever the caller is.
 *
 * <p>{@code refreshCommittee} suspends voting when the distribution yields no committee ("NOT VOTING
 * until a refresh succeeds", {@code BEAN-ADR-20260817-10}), but nothing on that side lifted it again:
 * the only {@code resumeVoting} call lived in {@link LeiosCommitteeRefresher}. A caller that drives
 * the producer directly — every test harness, and any future non-polling wiring — therefore
 * recovered its committee and stayed silently non-voting <em>forever</em>. Suspending in one class
 * and resuming in another is the defect; both halves belong to whoever knows the refresh succeeded.
 *
 * <p><b>The no-op path is half the fix.</b> A re-derivation that happens to yield the identical
 * committee proves exactly what the suspension was waiting for — that the seat table can be derived
 * again. Lifting only on the swap path would make recovery wait for the stake to move, which on a
 * stable distribution is an unbounded wait for an unrelated event.
 */
final class Regression_refresh_success_resumes_suspended_voting {

  /** The respin params the live magic-164 path uses: vote window [announce+3, announce+7], τ=3/4. */
  private static final LeiosParams PARAMS =
      new LeiosParams(1, 4, 40, 90_000, 65_536, 10_000_000, 1, 1, 3, 4);

  private static byte[] pool(int n) {
    byte[] b = new byte[28];
    for (int i = 0; i < 28; i++) {
      b[i] = (byte) (n * 7 + i + 1);
    }
    return b;
  }

  private static byte[] rb(int seed) {
    byte[] b = new byte[32];
    for (int i = 0; i < 32; i++) {
      b[i] = (byte) (seed * 11 + i);
    }
    return b;
  }

  private static final byte[] P0 = pool(0);
  private static final byte[] P1 = pool(1);

  /** This epoch's stake: the local pool P0 plus one remote. */
  private static List<PoolStake> epochN() {
    return List.of(new PoolStake(P0, 100), new PoolStake(P1, 300));
  }

  /** The next epoch's: a third pool joins, so a landed refresh is visible as a size change. */
  private static List<PoolStake> epochNext() {
    return List.of(new PoolStake(P0, 100), new PoolStake(P1, 300), new PoolStake(pool(2), 600));
  }

  private final List<DemoLeiosNotify.Vote> diffused = new CopyOnWriteArrayList<>();
  private final AtomicReference<byte[]> tip = new AtomicReference<>();

  private LeiosProducerService producer() {
    LeiosProducerService svc =
        LeiosProducerService.build(
                0,
                LeiosTestStake.DEVNET_EPOCHS,
                LeiosTestStake.keyed(epochN()),
                LeiosTestStake.operators(List.of(P0)),
                List.of(P0),
                PARAMS,
                new Mempool(new HashMap<>(), null, -1, 1 << 20),
                new LeiosProducerStore())
            .orElseThrow();
    svc.setSelectedTipSupplier(() -> Optional.ofNullable(tip.get()));
    svc.enableDemoWire().setVoteObserver(diffused::addAll);
    return svc;
  }

  /** Announce {@code rbHash} at {@code slot}, hold its closure, make it the tip, and tick. */
  private int announceAndTick(LeiosProducerService svc, int seed, long slot) {
    EndorserBlock eb =
        new EndorserBlock(List.of(new EndorserBlock.TxRef(rb(90 + (int) (slot % 40)), 48)));
    svc.onRbAnnouncement(rb(seed), slot, eb.id());
    svc.sink().announced(new LeiosAnnounce.BlockAnnouncement(slot, eb.id(), 0));
    svc.sink().ebFetched(eb, List.of(new byte[48]));
    tip.set(rb(seed));
    svc.onVoteTick(slot + 3);
    return diffused.size();
  }

  /** Suspend voting the way production does: a refresh whose join produced nothing. */
  private void suspendViaEmptyRefresh(LeiosProducerService svc) {
    assertFalse(
        svc.refreshCommittee(0, LeiosTestStake.keyed(List.of())), "an empty refresh swaps nothing");
    assertTrue(svc.votingSuspended(), "precondition: the empty refresh suspended voting");
  }

  /**
   * (-) THE DEFECT, swap path. A later refresh that lands a new committee must resume voting on its
   * own — before the fix only {@link LeiosCommitteeRefresher} could, so a direct caller that
   * recovered its seat table stayed non-voting for the life of the process.
   */
  @Test
  @DisplayName("(-) a successful refresh lifts a suspension imposed by an earlier empty one")
  void aSuccessfulRefreshResumesVoting() {
    LeiosProducerService svc = producer();
    assertEquals(1, announceAndTick(svc, 1, 1000), "baseline: the local pool votes");
    suspendViaEmptyRefresh(svc);
    assertEquals(1, announceAndTick(svc, 2, 2000), "precondition: casting stopped");

    assertTrue(svc.refreshCommittee(0, LeiosTestStake.keyed(epochNext())), "the committee changed");

    assertFalse(
        svc.votingSuspended(),
        "the seat table was re-derived, so the reason for the suspension is gone");
    assertFalse(svc.status().contains("voting=SUSPENDED"), svc.status());
    assertEquals(2, announceAndTick(svc, 3, 3000), "and bean votes again — no restart needed");
  }

  /**
   * (-) THE DEFECT, no-op path. The stake did not move, so the refresh swaps nothing and returns
   * {@code false} — but it re-derived the committee successfully, which is the whole condition the
   * suspension was waiting on. Recovery must not additionally require the distribution to change.
   */
  @Test
  @DisplayName("(-) an effective no-op refresh lifts the suspension too")
  void anEffectiveNoOpRefreshAlsoResumesVoting() {
    LeiosProducerService svc = producer();
    suspendViaEmptyRefresh(svc);

    assertFalse(
        svc.refreshCommittee(0, LeiosTestStake.keyed(epochN())),
        "same stake, same keys ⇒ nothing to swap — the refresh still SUCCEEDED");

    assertFalse(
        svc.votingSuspended(),
        "a successful re-derivation is the recovery condition; waiting for the stake to move as"
            + " well would keep a healthy node silent for as long as its distribution is stable");
    assertEquals(1, announceAndTick(svc, 4, 4000), "and bean votes again");
  }

  /**
   * (+) The recovery is announced exactly once, however many refreshes follow. {@code resumeVoting}
   * reports whether it was the call that lifted the suspension, so the transition is logged by
   * whichever caller won and by nobody else.
   */
  @Test
  @DisplayName("(+) the recovery is logged once, not on every later refresh")
  void theRecoveryIsLoggedExactlyOnce() {
    LeiosProducerService svc = producer();
    suspendViaEmptyRefresh(svc);

    PrintStream saved = System.err;
    ByteArrayOutputStream buf = new ByteArrayOutputStream();
    try {
      System.setErr(new PrintStream(buf, true, StandardCharsets.UTF_8));
      svc.refreshCommittee(0, LeiosTestStake.keyed(epochNext()));
      svc.refreshCommittee(0, LeiosTestStake.keyed(epochNext())); // no-op, already voting
    } finally {
      System.setErr(saved);
    }
    String log = buf.toString(StandardCharsets.UTF_8);
    assertEquals(
        1,
        log.split("voting RESUMES", -1).length - 1,
        "the transition is logged once, not re-asserted every poll: " + log);
    assertTrue(log.contains("BEAN-ADR-20260817-10"), "and names the finding it closes: " + log);
  }

  /**
   * (+) Idempotent with {@link LeiosCommitteeRefresher}, which still calls {@code resumeVoting}
   * after a refresh it drove. Only one of the two lifts the suspension, so the recovery is never
   * announced twice.
   */
  @Test
  @DisplayName("(+) the refresher's own resumeVoting stays idempotent")
  void theRefresherStaysIdempotent() {
    LeiosProducerService svc = producer();
    LeiosCommitteeRefresher refresher = new LeiosCommitteeRefresher(svc);
    suspendViaEmptyRefresh(svc);

    PrintStream saved = System.err;
    ByteArrayOutputStream buf = new ByteArrayOutputStream();
    try {
      System.setErr(new PrintStream(buf, true, StandardCharsets.UTF_8));
      refresher.onEpoch(700, () -> Optional.of(LeiosTestStake.keyed(epochNext())));
    } finally {
      System.setErr(saved);
    }

    assertFalse(svc.votingSuspended(), "the refresher's successful epoch resumed voting");
    assertEquals(700, refresher.lastRefreshedEpoch(), "and the epoch is marked handled");
    assertFalse(svc.resumeVoting(), "nothing left to lift — the recovery happened exactly once");
    String log = buf.toString(StandardCharsets.UTF_8);
    assertEquals(
        1,
        (log.split("voting RESUMES", -1).length - 1) + (log.split("RESUMING voting", -1).length - 1),
        "exactly one of the two recovery lines is emitted: " + log);
  }
}
