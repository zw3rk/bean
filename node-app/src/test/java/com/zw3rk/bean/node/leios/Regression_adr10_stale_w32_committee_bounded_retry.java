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

import com.zw3rk.bean.consensus.leios.LeiosBlsStake;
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
import java.util.function.Supplier;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * {@code BEAN-ADR-20260817-10}, the <b>epoch-boundary</b> half: a persistent {@code leios_key} join
 * failure must not leave bean voting forever under the previous epoch's w32 committee.
 *
 * <p>The boot half was closed first — {@code FullNodeMain.leiosW32ProducerInput} makes an enforced
 * gate plus a failed join mean "do not vote", and {@code buildLeiosProducerService} then declines to
 * build the producer at all. The refresher did <em>not</em> follow that discipline: on a failed join
 * it logged a SKIP and kept the committee in force, unbounded. Seats are ordered by descending stake
 * and stake moves at <em>every</em> epoch boundary, so keeping last epoch's committee is voting under
 * a superseded seat table by the finding's own argument — "a vote names its seat by index alone …
 * every vote then resolves to the wrong key" — merely with real keys instead of derived ones.
 *
 * <p>The pre-merge review also faulted the testing: the four tests in {@code
 * LeiosW32JoinFailureTest} exercise only the pure {@code leiosW32ProducerInput} helper, one level
 * <em>above</em> where the fail-open lives, so neither {@code -10} decision point was driven. These
 * tests drive the refresher's own skip/give-up/resume decisions through a real {@link
 * LeiosProducerService}, with real announcements and real cast votes as the observable.
 */
final class Regression_adr10_stale_w32_committee_bounded_retry {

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

  private static Mempool emptyMempool() {
    return new Mempool(new HashMap<>(), null, -1, 1 << 20);
  }

  /** A join FAILURE, exactly as {@code FullNodeMain.leiosW32ProducerInput} reports one. */
  private static final Supplier<Optional<List<LeiosBlsStake>>> JOIN_FAILED = Optional::empty;

  /**
   * A real producer plus the refresher that drives it, and the votes it diffuses. One local pool
   * {@code p0} (stake 100) that always holds a seat, one remote {@code p1} (stake 300); {@code p2}
   * joins only in the epoch-N+1 distribution, so a refresh that actually lands is observable as a
   * committee-size change and one that was skipped is observable as the absence of it.
   */
  private static final class Harness {
    final byte[] p0 = pool(0);
    final byte[] p1 = pool(1);
    final byte[] p2 = pool(2);
    final LeiosProducerService svc;
    final LeiosCommitteeRefresher refresher;
    final List<DemoLeiosNotify.Vote> diffused = new CopyOnWriteArrayList<>();
    final AtomicReference<byte[]> tip = new AtomicReference<>();

    Harness() {
      svc =
          LeiosProducerService.build(
                  epochN(), List.of(p0), PARAMS, emptyMempool(), new LeiosProducerStore())
              .orElseThrow();
      svc.setSelectedTipSupplier(() -> Optional.ofNullable(tip.get()));
      svc.enableDemoWire().setVoteObserver(diffused::addAll);
      refresher = new LeiosCommitteeRefresher(svc);
    }

    List<PoolStake> epochN() {
      return List.of(new PoolStake(p0, 100), new PoolStake(p1, 300));
    }

    /** The next epoch's stake: p2 joins, so a landed refresh changes the committee. */
    List<PoolStake> epochNext() {
      return List.of(new PoolStake(p0, 100), new PoolStake(p1, 300), new PoolStake(p2, 600));
    }

    /** The join outcome for {@code stakes} when the join SUCCEEDS (one entry per pool). */
    Supplier<Optional<List<LeiosBlsStake>>> joinOk(List<PoolStake> stakes) {
      return () -> {
        List<LeiosBlsStake> joined = new java.util.ArrayList<>(stakes.size());
        for (PoolStake p : stakes) {
          joined.add(LeiosBlsStake.keyless(p.poolId(), p.stakeNumerator(), p.stakeDenominator()));
        }
        return Optional.of(List.copyOf(joined));
      };
    }

    /** Announce {@code rbHash} at {@code slot}, hold its closure, and make it bean's tip. */
    void announceAtTip(byte[] rbHash, long slot) {
      EndorserBlock eb =
          new EndorserBlock(List.of(new EndorserBlock.TxRef(rb(90 + (int) (slot % 40)), 48)));
      svc.onRbAnnouncement(rbHash, slot, eb.id());
      svc.sink().announced(new LeiosAnnounce.BlockAnnouncement(slot, eb.id(), 0));
      svc.sink().ebFetched(eb, List.of(new byte[48]));
      tip.set(rbHash);
    }

    /** Announce + tick inside the vote window; returns how many votes have been cast in total. */
    int announceAndTick(int seed, long slot) {
      announceAtTip(rb(seed), slot);
      svc.onVoteTick(slot + 3);
      return diffused.size();
    }
  }

  // ---- (-) the finding: an unbounded stale committee ---------------------------------------------

  /**
   * (-) THE DEFECT. After {@code MAX_CONSECUTIVE_SKIPPED_REFRESHES} consecutive skipped refreshes
   * the producer must stop voting — the same non-voting outcome the boot path already produces —
   * instead of continuing on a committee computed for an epoch that has passed.
   *
   * <p>Before the fix this asserted-on state was unreachable: the refresher logged a SKIP and
   * returned, so casting continued for as long as the join kept failing.
   */
  @Test
  @DisplayName("(-) N consecutive failed refreshes stop the producer voting")
  void nConsecutiveFailedRefreshesStopVoting() {
    Harness h = new Harness();
    assertEquals(1, h.announceAndTick(1, 1000), "baseline: bean's local pool votes");

    for (int i = 1; i <= LeiosCommitteeRefresher.MAX_CONSECUTIVE_SKIPPED_REFRESHES; i++) {
      h.refresher.onEpoch(100 + i, h::epochNext, JOIN_FAILED);
    }

    assertTrue(
        h.svc.votingSuspended(),
        "after the bound is reached the producer must be non-voting, not voting under a committee"
            + " computed for an epoch that has passed");
    assertEquals(
        1,
        h.announceAndTick(2, 2000),
        "and NO further vote may be cast — a stale seat table resolves every vote to the wrong key");
    assertTrue(
        h.svc.status().contains("voting=SUSPENDED"),
        "the give-up must be visible on the live status line: " + h.svc.status());
  }

  /**
   * (-) The give-up must be loud on stderr and name the finding, so an operator can tell a
   * deliberately non-voting producer from a silently broken one.
   */
  @Test
  @DisplayName("(-) the give-up is loud on stderr")
  void theGiveUpIsLoudOnStderr() {
    Harness h = new Harness();
    PrintStream saved = System.err;
    ByteArrayOutputStream buf = new ByteArrayOutputStream();
    try {
      System.setErr(new PrintStream(buf, true, StandardCharsets.UTF_8));
      for (int i = 1; i <= LeiosCommitteeRefresher.MAX_CONSECUTIVE_SKIPPED_REFRESHES; i++) {
        h.refresher.onEpoch(200 + i, h::epochNext, JOIN_FAILED);
      }
    } finally {
      System.setErr(saved);
    }
    String log = buf.toString(StandardCharsets.UTF_8);
    assertTrue(log.contains("NOT VOTING"), "the give-up must say what bean stopped doing: " + log);
    assertTrue(
        log.contains("BEAN-ADR-20260817-10"), "and name the finding it closes: " + log);
  }

  // ---- (+) the deliberate one-skip tolerance ----------------------------------------------------

  /**
   * (+) Fewer than the bound: the tolerated transient. One failed read at a boundary must NOT take
   * the producer down — the committee in force is kept and casting continues — and the epoch must
   * stay unmarked so the next poll retries the join.
   */
  @Test
  @DisplayName("(+) fewer than N failed refreshes keep the current committee and keep voting")
  void fewerThanNFailedRefreshesKeepTheCurrentCommittee() {
    Harness h = new Harness();
    assertEquals(1, h.announceAndTick(3, 3000), "baseline: bean's local pool votes");
    int committeeBefore = h.svc.committeeSize();

    for (int i = 1; i < LeiosCommitteeRefresher.MAX_CONSECUTIVE_SKIPPED_REFRESHES; i++) {
      h.refresher.onEpoch(300, h::epochNext, JOIN_FAILED);
    }

    assertFalse(h.svc.votingSuspended(), "below the bound the producer keeps voting");
    assertEquals(
        committeeBefore,
        h.svc.committeeSize(),
        "and keeps the committee in force — it must NOT be re-seated to the legacy ordering");
    assertEquals(2, h.announceAndTick(4, 4000), "a fresh announcement is still voted");
    assertTrue(h.refresher.pending(300), "the skipped epoch stays pending so the join is retried");
    assertEquals(
        Long.MIN_VALUE,
        h.refresher.lastRefreshedEpoch(),
        "a skip must never mark the epoch handled");
  }

  // ---- (+) recovery ------------------------------------------------------------------------------

  /**
   * (+) Recoverable. A successful refresh after the give-up resets the counter, resumes voting, and
   * advances {@code lastRefreshedEpoch} — no restart, no operator action. Not voting is the
   * recoverable failure; this is what makes it so.
   */
  @Test
  @DisplayName("(+) a success after the give-up resets the counter and resumes voting")
  void aSuccessAfterFailuresResetsTheCounterAndResumesVoting() {
    Harness h = new Harness();
    assertEquals(1, h.announceAndTick(5, 5000), "baseline: bean's local pool votes");
    int committeeBefore = h.svc.committeeSize();

    for (int i = 1; i <= LeiosCommitteeRefresher.MAX_CONSECUTIVE_SKIPPED_REFRESHES; i++) {
      h.refresher.onEpoch(400 + i, h::epochNext, JOIN_FAILED);
    }
    assertTrue(h.svc.votingSuspended(), "precondition: the bound was reached");
    assertEquals(1, h.announceAndTick(6, 6000), "precondition: casting stopped");

    // The join heals on the next poll.
    h.refresher.onEpoch(500, h::epochNext, h.joinOk(h.epochNext()));

    assertFalse(h.svc.votingSuspended(), "a fresh committee means the seat table is current again");
    assertEquals(0, h.refresher.consecutiveSkips(), "the skip counter is reset");
    assertEquals(500, h.refresher.lastRefreshedEpoch(), "and the epoch is marked handled");
    assertFalse(h.refresher.pending(500), "so the next poll does not re-refresh it");
    assertTrue(
        h.svc.committeeSize() > committeeBefore,
        "the refresh actually landed (p2 joined the committee)");
    assertEquals(2, h.announceAndTick(7, 7000), "and bean votes again");
    assertFalse(h.svc.status().contains("voting=SUSPENDED"), h.svc.status());
  }

  /**
   * (+) The counter is CONSECUTIVE, not cumulative: skips separated by a success must not add up to
   * the bound. Otherwise a long-lived node accumulates unrelated transients and eventually stops
   * voting for no current reason.
   */
  @Test
  @DisplayName("(+) the bound counts CONSECUTIVE skips, not cumulative ones")
  void theBoundCountsConsecutiveSkipsOnly() {
    Harness h = new Harness();
    int bound = LeiosCommitteeRefresher.MAX_CONSECUTIVE_SKIPPED_REFRESHES;
    for (int round = 0; round < 3; round++) {
      for (int i = 0; i < bound - 1; i++) {
        h.refresher.onEpoch(600 + round, h::epochNext, JOIN_FAILED);
      }
      h.refresher.onEpoch(600 + round, h::epochNext, h.joinOk(h.epochNext()));
      assertFalse(
          h.svc.votingSuspended(),
          "round " + round + ": below-bound skips followed by a success must not accumulate");
      assertEquals(0, h.refresher.consecutiveSkips(), "round " + round + ": counter reset");
    }
  }

  /**
   * (+/-) The bound must stay SMALL. The refresher polls about every 15 s, so the bound is also the
   * wall-clock tolerance for a failing join; widening it to a large number is a de-facto revert of
   * this fix — bean would be back to voting under a committee it knows is stale. This guardrail
   * exists so that widening is a deliberate, visible decision.
   */
  @Test
  @DisplayName("(+/-) the bound is small — widening it silently would revert the fix")
  void theBoundIsSmall() {
    assertTrue(
        LeiosCommitteeRefresher.MAX_CONSECUTIVE_SKIPPED_REFRESHES >= 2,
        "one skipped refresh is a plausible transient read and must be tolerated");
    assertTrue(
        LeiosCommitteeRefresher.MAX_CONSECUTIVE_SKIPPED_REFRESHES <= 4,
        "the seat order is only as good as the epoch it was computed for — at a ~15 s poll cadence"
            + " anything larger stops being a bounded retry");
  }

  // ---- the second -10 decision point: buildCommitteeState's legacy branch ------------------------

  /**
   * (-) The legacy fallback inside {@code buildCommitteeState} is unreachable today <em>only</em>
   * because both callers pre-check with {@code FullNodeMain.leiosW32ProducerInput}. A future third
   * caller that hands it an empty w32 list under the gate would reintroduce {@code -10} verbatim, so
   * the branch must at least be impossible to take <b>silently</b>: it names the finding and the
   * required pre-check on stderr.
   *
   * <p>This pins the guard, not a behaviour change. The returned committee is unchanged — {@code
   * LeiosProducerServiceW32Test.gateOnWithoutW32DataFallsBackToLegacy} asserts that legacy result
   * for this same input, and weakening an existing assertion is out of scope here. See the report.
   */
  @Test
  @DisplayName("(-) buildCommitteeState cannot take the legacy branch under the gate silently")
  void theLegacyBranchUnderTheGateIsLoud() {
    List<PoolStake> distribution = List.of(new PoolStake(pool(0), 100), new PoolStake(pool(1), 300));
    PrintStream saved = System.err;
    ByteArrayOutputStream buf = new ByteArrayOutputStream();
    try {
      System.setErr(new PrintStream(buf, true, StandardCharsets.UTF_8));
      LeiosProducerService.buildCommitteeState(
          distribution, List.of(), java.util.Map.of(), List.of(), PARAMS, true);
    } finally {
      System.setErr(saved);
    }
    String log = buf.toString(StandardCharsets.UTF_8);
    assertTrue(
        log.contains("BEAN-ADR-20260817-10"),
        "the legacy branch under the gate must name the finding it can reintroduce: " + log);
    assertTrue(
        log.contains("leiosW32ProducerInput"),
        "and name the pre-check every caller owes it: " + log);
  }

  /**
   * (+) The safe half of the same branch, pinned at the decision point: with w32 data present under
   * the gate the legacy committee is never selected, and no warning is emitted. This is the state
   * every production caller is in.
   */
  @Test
  @DisplayName("(+) with w32 data present under the gate the legacy committee is never selected")
  void withW32DataTheLegacyBranchIsNotTaken() {
    List<PoolStake> distribution = List.of(new PoolStake(pool(0), 100), new PoolStake(pool(1), 300));
    List<LeiosBlsStake> w32 =
        List.of(LeiosBlsStake.keyless(pool(0), 100, 400), LeiosBlsStake.keyless(pool(1), 300, 400));
    PrintStream saved = System.err;
    ByteArrayOutputStream buf = new ByteArrayOutputStream();
    LeiosProducerService.CommitteeState state;
    try {
      System.setErr(new PrintStream(buf, true, StandardCharsets.UTF_8));
      state =
          LeiosProducerService.buildCommitteeState(
                  distribution, w32, java.util.Map.of(), List.of(), PARAMS, true)
              .orElseThrow();
    } finally {
      System.setErr(saved);
    }
    assertFalse(
        buf.toString(StandardCharsets.UTF_8).contains("BEAN-ADR-20260817-10"),
        "no warning when the caller supplied w32 data");
    // w32 order is DESCENDING σ (p1 at seat 0), the legacy order is ascending (p0 at seat 0).
    assertEquals(
        java.util.HexFormat.of().formatHex(pool(1)),
        java.util.HexFormat.of().formatHex(state.committee().members().get(0).poolId()),
        "descending-σ seat 0 ⇒ the w32 committee, not the legacy one");
  }
}
