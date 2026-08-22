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

import com.zw3rk.bean.consensus.leios.LeiosBlsStakeDistribution;
import com.zw3rk.bean.consensus.leios.LeiosParams;
import com.zw3rk.bean.consensus.leios.LeiosVoteTally;
import com.zw3rk.bean.consensus.leios.PoolStake;
import com.zw3rk.bean.crypto.BlsVote;
import com.zw3rk.bean.ledger.conway.LedgerPoint;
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
 * <b>A producer that knowably lacks certified state must not vote on it.</b>
 *
 * <p>When a certified EB's closure is <b>UNOBTAINABLE</b> — no announcing parent known, or every
 * targeted fetch failed — there is nothing to fold, so the certifying RB applies body-only and
 * bean's UTxO/σ is knowably incomplete for that EB ({@code EbFoldingBlockSink
 * .applyBodyOnlyUnobtainable}). The fold behaviour is deliberately unchanged; what was missing is
 * that <em>nothing acted on it</em>. The live incident is the proof: one body-only-folded closure
 * carried two stake deregistrations, so two pools kept a ~1.01e12 delegator the network had
 * removed, bean's seat indices shifted by two, and every vote it cast was unusable.
 *
 * <p>Seats are ordered by descending σ, so a σ that is wrong <em>is</em> a superseded seat table —
 * the same failure {@code BEAN-ADR-20260817-10} suspends voting for, arrived at from the ledger
 * side instead of the committee side. Bean therefore stops casting votes and stops embedding
 * certificates while the gap is latched.
 *
 * <p><b>The boundary is the whole point.</b> {@link LeiosClosureDivergence.Kind#DISAGREEMENT} must
 * NOT suspend anything. After the certificate-wins fix bean FOLDS a disagreed-with closure on the
 * certificate's authority, so on that path its state MATCHES the network — the count is soak
 * evidence about bean's phase-1, not a statement about bean's ledger. Suspending on it would take a
 * correct producer off the committee for a reason that does not exist.
 */
final class Regression_unobtainable_closure_suspends_leios_voting {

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

  /**
   * A slot inside {@code epoch}, under the harness's {@link LeiosTestStake#DEVNET_EPOCHS} schedule.
   *
   * <p>The committee is bound to the epoch it was DERIVED for, and both the vote path and {@code
   * certifyFor} refuse to act on a slot outside it. A test that refreshes to epoch N and then votes
   * at a bare slot number is therefore asserting nothing about the gate it names: the epoch
   * invariant alone decides. Deriving the slot from the epoch keeps each assertion about its own
   * subject.
   */
  private static long slotIn(long epoch, long offset) {
    return epoch * 86_400L + offset;
  }

  private static Mempool emptyMempool() {
    return new Mempool(new HashMap<>(), null, -1, 1 << 20);
  }

  /**
   * A real producer with the shared closure-fault record wired exactly as {@code FullNodeMain}
   * wires it, plus the committee refresher that drives the OTHER suspension cause. One local pool
   * {@code p0} (stake 100) always seated, one remote {@code p1} (stake 300) whose vote alone
   * carries τ=3/4, and {@code p2} joining only at the next epoch so a landed refresh is observable.
   */
  private static final class Harness {
    final byte[] p0 = pool(0);
    final byte[] p1 = pool(1);
    final byte[] p2 = pool(2);
    final LeiosProducerService svc;
    final LeiosCommitteeRefresher refresher;
    final LeiosClosureDivergence closures = new LeiosClosureDivergence();
    final List<DemoLeiosNotify.Vote> diffused = new CopyOnWriteArrayList<>();
    final AtomicReference<byte[]> tip = new AtomicReference<>();

    Harness() {
      svc =
          LeiosProducerService.build(
                  // Epoch-bound committee (the lifecycle change): every certify slot this suite
                  // uses (3011..7012) is inside epoch 0, so the epoch invariant is satisfied and
                  // the gate under test is the one that decides.
                  0L,
                  LeiosTestStake.DEVNET_EPOCHS,
                  LeiosTestStake.keyed(epochN()),
                  LeiosTestStake.operators(List.of(p0)),
                  List.of(p0),
                  PARAMS,
                  emptyMempool(),
                  new LeiosProducerStore())
              .orElseThrow();
      svc.setSelectedTipSupplier(() -> Optional.ofNullable(tip.get()));
      svc.enableDemoWire().setVoteObserver(diffused::addAll);
      svc.setClosureDivergence(closures);
      refresher = new LeiosCommitteeRefresher(svc);
    }

    List<PoolStake> epochN() {
      return List.of(new PoolStake(p0, 100), new PoolStake(p1, 300));
    }

    /** The next epoch's stake: p2 joins, so a landed refresh changes the committee. */
    List<PoolStake> epochNext() {
      return List.of(new PoolStake(p0, 100), new PoolStake(p1, 300), new PoolStake(p2, 600));
    }

    Supplier<Optional<LeiosBlsStakeDistribution>> joinOk(List<PoolStake> stakes) {
      return () -> Optional.of(LeiosTestStake.keyed(stakes));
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

    /** The remote 300-stake seat's vote — on its own it carries exactly τ=3/4 of the committee. */
    DemoLeiosNotify.Vote remoteVote(byte[] rbHash) {
      byte[] sig =
          BlsVote.signDemoVote(LeiosTestStake.secretFor(p1), LeiosVoteTally.preimage(rbHash));
      return new DemoLeiosNotify.Vote(rbHash, 0, sig); // w32 seats by DESCENDING σ: p1 (300) → 0
    }

    /** Record one closure fault of {@code kind} against a certifying RB at {@code certSlot}. */
    void recordClosureFault(LeiosClosureDivergence.Kind kind, long certSlot) {
      closures.record(
          kind,
          new LedgerPoint(certSlot, rb((int) certSlot % 50)),
          rb(77),
          kind == LeiosClosureDivergence.Kind.UNOBTAINABLE
              ? "no announcing parent known"
              : "EB tx 0 fails phase-1: input not found in UTxO");
    }
  }

  // ---- (-) the finding: a knowably incomplete ledger keeps voting ------------------------------

  /**
   * (−) THE DEFECT. One UNOBTAINABLE closure means bean's UTxO/σ does not describe the chain for
   * that EB. σ orders the seats, so bean's seat table may already be the network's shifted by one
   * or more — exactly the live incident. It must stop casting votes.
   *
   * <p>Before the fix the gap was counted and nothing read the counter: bean carried on voting from
   * the incomplete state indefinitely.
   */
  @Test
  @DisplayName("(-) an UNOBTAINABLE closure stops the producer voting")
  void anUnobtainableClosureStopsVoting() {
    Harness h = new Harness();
    assertEquals(1, h.announceAndTick(1, 1000), "baseline: bean's local pool votes");

    h.recordClosureFault(LeiosClosureDivergence.Kind.UNOBTAINABLE, 1500);

    assertEquals(
        1,
        h.announceAndTick(2, 2000),
        "the ledger is knowably incomplete — no further vote may be cast");
    assertTrue(
        h.svc.votingSuspended(),
        "a producer that knowably lacks certified state is voting against a wrong ledger");
    assertTrue(
        h.svc.status().contains("voting=SUSPENDED"),
        "and it must be visible on the live status line: " + h.svc.status());
  }

  /**
   * (−) Certification too. A certificate is bean asserting a quorum to the CHAIN, permanently, and
   * the τ test that decides whether the quorum was reached is weighed against the same σ the gap
   * corrupts — so an incomplete ledger can embed an under-weight certificate that every correct
   * peer then rejects. Suppressing it costs nothing structurally: an empty certify decision is the
   * ordinary case ({@code ForgeLoop.LeiosCertifySource} — "the cert slot is nil and the block
   * carries mempool txs as usual"), so the RB is still forged.
   */
  @Test
  @DisplayName("(-) an UNOBTAINABLE closure stops the producer certifying")
  void anUnobtainableClosureStopsCertifying() {
    Harness h = new Harness();
    byte[] rbHash = rb(3);
    h.announceAtTip(rbHash, 3000);
    h.svc.onVoteTick(3003); // bean's own vote
    h.svc.onDemoVotes(List.of(h.remoteVote(rbHash))); // the quorum completes
    assertTrue(
        h.svc.certifyFor(3011, rbHash, 3000).isPresent(), "baseline: the assembled cert is embedded");

    h.recordClosureFault(LeiosClosureDivergence.Kind.UNOBTAINABLE, 3500);

    assertTrue(
        h.svc.certifyFor(3012, rbHash, 3000).isEmpty(),
        "an incomplete ledger must not put a certificate on the chain");
  }

  /** (−) The suspension must be loud once and name what bean stopped doing. */
  @Test
  @DisplayName("(-) the suspension is loud on stderr and names the fault")
  void theSuspensionIsLoudOnStderr() {
    Harness h = new Harness();
    h.recordClosureFault(LeiosClosureDivergence.Kind.UNOBTAINABLE, 4500);
    PrintStream saved = System.err;
    ByteArrayOutputStream buf = new ByteArrayOutputStream();
    try {
      System.setErr(new PrintStream(buf, true, StandardCharsets.UTF_8));
      h.svc.onVoteTick(4600);
      h.svc.onVoteTick(4601); // re-ticks must not re-announce it
    } finally {
      System.setErr(saved);
    }
    String log = buf.toString(StandardCharsets.UTF_8);
    assertTrue(log.contains("NOT VOTING"), "say what bean stopped doing: " + log);
    assertTrue(log.contains("UNOBTAINABLE"), "and name the fault class: " + log);
    assertEquals(
        1,
        log.split("NOT VOTING", -1).length - 1,
        "the transition is announced exactly once, not every tick: " + log);
  }

  // ---- (+) the boundary: a DISAGREEMENT is not a gap -------------------------------------------

  /**
   * (+) THE BOUNDARY, and the easy thing to get backwards. After the certificate-wins fix a Gate-B
   * DISAGREEMENT is FOLDED on the certificate's authority — bean's state matches the network on
   * that path. The count is evidence about bean's phase-1, not about bean's ledger, so there is
   * nothing to suspend on; suspending would take a correct producer off the committee.
   */
  @Test
  @DisplayName("(+) a DISAGREEMENT must NOT stop the producer voting")
  void aDisagreementMustNotStopVoting() {
    Harness h = new Harness();
    assertEquals(1, h.announceAndTick(5, 5000), "baseline: bean's local pool votes");

    h.recordClosureFault(LeiosClosureDivergence.Kind.DISAGREEMENT, 5500);

    assertEquals(
        2,
        h.announceAndTick(6, 6000),
        "the closure WAS folded on the certificate's authority — bean's state matches the network");
    assertFalse(h.svc.votingSuspended(), "a folded disagreement is not a ledger gap");
    assertFalse(h.svc.status().contains("voting=SUSPENDED"), h.svc.status());
    assertTrue(
        h.svc.status().contains("folded-on-cert=1"),
        "it is still REPORTED — that is the soak evidence: " + h.svc.status());
  }

  /** (+) And it must not stop certification either, for exactly the same reason. */
  @Test
  @DisplayName("(+) a DISAGREEMENT must NOT stop the producer certifying")
  void aDisagreementMustNotStopCertifying() {
    Harness h = new Harness();
    byte[] rbHash = rb(7);
    h.announceAtTip(rbHash, 7000);
    h.svc.onVoteTick(7003);
    h.svc.onDemoVotes(List.of(h.remoteVote(rbHash)));
    assertTrue(h.svc.certifyFor(7011, rbHash, 7000).isPresent(), "baseline: the cert is embedded");

    h.recordClosureFault(LeiosClosureDivergence.Kind.DISAGREEMENT, 7500);

    assertTrue(
        h.svc.certifyFor(7012, rbHash, 7000).isPresent(),
        "a folded disagreement leaves the ledger correct — the quorum's cert still belongs on chain");
  }

  /** (+) With no fault recorded at all, nothing changes. */
  @Test
  @DisplayName("(+) a clean closure record never suspends anything")
  void aCleanRecordNeverSuspends() {
    Harness h = new Harness();
    assertEquals(1, h.announceAndTick(8, 8000), "bean votes");
    assertEquals(2, h.announceAndTick(9, 9000), "and keeps voting");
    assertFalse(h.svc.votingSuspended(), h.svc.status());
  }

  // ---- (+) the two suspension causes must not lift each other ----------------------------------

  /**
   * (+) CROSS-TALK. {@code suspendVoting}/{@code resumeVoting} is a single latch shared with {@code
   * BEAN-ADR-20260817-10}, whose recovery path lifts it on any successful committee refresh. A
   * committee refresh proves the seat table can be re-derived; it says nothing whatever about a
   * closure bean never obtained. If it lifted this suspension, bean would resume voting from the
   * same incomplete ledger at the very next epoch boundary — the fail-open, moved one level up.
   */
  @Test
  @DisplayName("(+) a successful committee refresh must NOT lift a closure-gap suspension")
  void aCommitteeRefreshMustNotLiftAClosureGap() {
    Harness h = new Harness();
    h.recordClosureFault(LeiosClosureDivergence.Kind.UNOBTAINABLE, 10_500);
    h.svc.onVoteTick(10_600);
    assertTrue(h.svc.votingSuspended(), "precondition: the gap suspended voting");
    int committeeBefore = h.svc.committeeSize();

    h.refresher.onEpoch(500, h.joinOk(h.epochNext()));

    assertTrue(
        h.svc.committeeSize() > committeeBefore, "precondition: the refresh actually landed");
    assertTrue(
        h.svc.votingSuspended(),
        "the committee recovered; the ledger gap did not — voting must stay suspended");
    assertTrue(h.svc.status().contains("voting=SUSPENDED"), h.svc.status());
    assertEquals(
        0,
        h.announceAndTick(11, slotIn(500, 11_000)),
        "and still no vote is cast from the incomplete ledger");
  }

  /**
   * (+) The other direction: a committee-staleness suspension is still recoverable. The ledger-gap
   * guard must not make {@code BEAN-ADR-20260817-10}'s automatic recovery terminal — it applies
   * only while a gap actually holds.
   */
  @Test
  @DisplayName("(+) with no gap, a committee-staleness suspension still recovers")
  void withNoGapACommitteeSuspensionStillRecovers() {
    Harness h = new Harness();
    for (int i = 1; i <= LeiosCommitteeRefresher.MAX_CONSECUTIVE_SKIPPED_REFRESHES; i++) {
      h.refresher.onEpoch(600 + i, Optional::empty);
    }
    assertTrue(h.svc.votingSuspended(), "precondition: the join failure suspended voting");

    h.refresher.onEpoch(700, h.joinOk(h.epochNext()));

    assertFalse(
        h.svc.votingSuspended(), "no closure gap holds, so the committee recovery still applies");
    assertEquals(1, h.announceAndTick(12, slotIn(700, 12_000)), "and bean votes again");
  }
}
