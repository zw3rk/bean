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

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.consensus.leios.CastVote;
import com.zw3rk.bean.consensus.leios.LeiosBlsStakeDistribution;
import com.zw3rk.bean.consensus.leios.LeiosCommittee;
import com.zw3rk.bean.consensus.leios.LeiosParams;
import com.zw3rk.bean.consensus.leios.LeiosVoteTally;
import com.zw3rk.bean.consensus.leios.PoolStake;
import com.zw3rk.bean.crypto.BlsVote;
import com.zw3rk.bean.ledger.conway.Mempool;
import com.zw3rk.bean.network.protocols.leios.EndorserBlock;
import com.zw3rk.bean.network.protocols.leios.LeiosAnnounce;
import com.zw3rk.bean.network.protocols.leios.LeiosCert;
import com.zw3rk.bean.network.protocols.leios.LeiosProducerStore;
import com.zw3rk.bean.network.protocols.leios.demo.DemoLeiosNotify;
import com.zw3rk.bean.network.protocols.leios.demo.LeiosRelayStore;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * THE COMMITTEE-GENERATION LIFECYCLE of a {@code LeiosProducerService} respin context.
 *
 * <p>The invariant under test: <b>every mutable field of an announcing-RB context — its tally, its
 * ready certificate, and its local-vote guard — belongs to exactly one monotonically increasing
 * committee generation, and no operation may consume or publish it under another generation.</b>
 *
 * <p>Five defects fall out of the single design gap that the context had no notion of WHICH
 * committee its state belonged to. Each has a cost, and each has a case below:
 *
 * <ol>
 *   <li><b>Lazy rebinding.</b> A context was re-bound to the committee in force only from {@code
 *       offer(..)}, so a refresh with no subsequent vote left the previously-assembled certificate
 *       cached. {@code certifyFor} then embedded it, peers validated it against the CURRENT
 *       committee, and rejected the whole block.
 *   <li><b>Non-monotonic rebinding.</b> Callers passed a previously-captured {@code CommitteeState}
 *       and rebinding compared it by object identity, which detects difference but cannot ORDER —
 *       so a delayed thread dragged a context BACKWARDS onto an older committee, discarding a newer
 *       tally and admitting stale-seat votes.
 *   <li><b>An unassociated certificate.</b> The encoded cert carried no record of the state it was
 *       aggregated under, so nothing downstream could check the association.
 *   <li><b>A dead local-vote repair.</b> {@code localVoted} was consulted in {@code tryVoteRespin}
 *       BEFORE {@code offer(..)} ran, so any clearing inside the rebind was unreachable: after a
 *       reseat bean silently dropped its own vote and could miss a quorum its own signature would
 *       have carried.
 *   <li><b>A check-then-act certificate read.</b> {@code certifyFor} read {@code ctx.certificate}
 *       twice outside the context monitor. Latent while nothing cleared the field — and an NPE on
 *       the FORGE path (a lost leader slot) the moment clearing was introduced, which is exactly
 *       what fixing defect 1 requires.
 * </ol>
 *
 * <p><b>The fixtures.</b> Committee A = {P1:300, P0:100} of 400; committee B adds P2:400 for a
 * total of 800. σ_c = 99/100 seats every pool in both, descending σ, so the seat table is A = [P1,
 * P0] and B = [P2, P1, P0] — every one of bean's own seats renumbers across the refresh, which is
 * the live epoch-boundary shape. τ = 3/4, so P1 alone certifies under A (300/400) and nothing short
 * of P2+P1 certifies under B.
 */
final class Regression_leios_committee_generation_lifecycle {

  private static final LeiosParams PARAMS =
      new LeiosParams(1, 4, 40, 90_000, 65_536, 10_000_000, 1, 1, 3, 4);

  private static byte[] pool(int n) {
    byte[] b = new byte[28];
    for (int i = 0; i < 28; i++) {
      b[i] = (byte) (n * 11 + i + 1);
    }
    return b;
  }

  private static byte[] rb(int seed) {
    byte[] b = new byte[32];
    for (int i = 0; i < 32; i++) {
      b[i] = (byte) (seed * 17 + i);
    }
    return b;
  }

  private static final byte[] P0 = pool(0); // bean's own pool
  private static final byte[] P1 = pool(1);
  private static final byte[] P2 = pool(2);

  /**
   * The σ-drift fixture's pools: {@code WHALE} carries quorum alone, and {@code NEAR}'s stake sits
   * within the 1% recovery tolerance of {@code P0}'s — the only shape in which a stale seat is
   * RECOVERED rather than rejected, and therefore the only shape in which an obsolete bit can reach
   * a certificate. The tolerance is relative, so the stakes have to be large.
   */
  private static final byte[] WHALE = pool(7);

  private static final byte[] NEAR = pool(8);

  /** The load-bearing-own-vote fixture: {Q0:500, Q1:300 (ours), Q2:200} of 1000. */
  private static final byte[] Q0 = pool(4);

  private static final byte[] Q1 = pool(5);

  private static final byte[] Q2 = pool(6);

  /**
   * {@code WHALE} 10 000 000, {@code NEAR} 1 000 000, {@code P0} 999 000 — NEAR and P0 adjacent.
   */
  private static LeiosBlsStakeDistribution nearDist() {
    return LeiosTestStake.keyed(
        List.of(
            new PoolStake(WHALE, 10_000_000),
            new PoolStake(NEAR, 1_000_000),
            new PoolStake(P0, 999_000)));
  }

  /** Committee A: bean (100) + P1 (300). P1 alone is exactly τ = 3/4. */
  private static LeiosBlsStakeDistribution distA() {
    return LeiosTestStake.keyed(List.of(new PoolStake(P0, 100), new PoolStake(P1, 300)));
  }

  /** Committee B: A plus P2 (400). Every seat renumbers and P1 alone is only 300/800. */
  private static LeiosBlsStakeDistribution distB() {
    return LeiosTestStake.keyed(
        List.of(new PoolStake(P0, 100), new PoolStake(P1, 300), new PoolStake(P2, 400)));
  }

  /**
   * Committee A′: A with P1 one lovelace richer. SAME seat table, SAME keys — so a vote stamped
   * under A is a current-seat vote under A′ too — and P1 alone still clears τ (301·4 ≥ 3·401). It
   * is nonetheless an EFFECTIVE change, so refreshing between A and A′ advances the generation
   * every time. That is what lets the certify racer rebuild a certificate under every generation it
   * sees, instead of losing the only one to the first refresh and then racing an empty window.
   */
  private static LeiosBlsStakeDistribution distAprime() {
    return LeiosTestStake.keyed(List.of(new PoolStake(P0, 100), new PoolStake(P1, 301)));
  }

  private static Mempool emptyMempool() {
    return new Mempool(new HashMap<>(), null, -1, 1 << 20);
  }

  /** A producer seated under committee A, running bean's own pool P0. */
  private static LeiosProducerService serviceOnA() {
    return LeiosProducerService.build(
            0,
            LeiosTestStake.DEVNET_EPOCHS,
            distA(),
            LeiosTestStake.operators(List.of(P0)),
            List.of(P0),
            PARAMS,
            emptyMempool(),
            new LeiosProducerStore())
        .orElseThrow();
  }

  /** Register {@code rbHash} as an announcer at {@code slot} AND hold its EB closure. */
  private static void announceWithClosure(LeiosProducerService svc, byte[] rbHash, long slot) {
    EndorserBlock eb = new EndorserBlock(List.of(new EndorserBlock.TxRef(rb(90), 48)));
    svc.onRbAnnouncement(rbHash, slot, eb.id());
    svc.sink().announced(new LeiosAnnounce.BlockAnnouncement(slot, eb.id(), 0));
    svc.sink().ebFetched(eb, List.of(new byte[48]));
  }

  /** The committee state a distribution yields, from the same construction production uses. */
  private static LeiosProducerService.CommitteeState stateOf(LeiosBlsStakeDistribution dist) {
    return LeiosProducerService.buildCommitteeState(
            0, dist, LeiosTestStake.operators(List.of(P0)), List.of(P0))
        .orElseThrow();
  }

  /** The committee a distribution yields, from the same construction production uses. */
  private static LeiosCommittee committeeOf(LeiosBlsStakeDistribution dist) {
    return stateOf(dist).committee();
  }

  /** {@code pool}'s vote for {@code rbHash}, stamped with its seat on {@code committee}. */
  private static DemoLeiosNotify.Vote voteOf(
      byte[] poolId, byte[] rbHash, LeiosCommittee committee) {
    byte[] sig =
        BlsVote.signDemoVote(LeiosTestStake.secretFor(poolId), LeiosVoteTally.preimage(rbHash));
    return new DemoLeiosNotify.Vote(rbHash, committee.voterId(poolId).orElseThrow(), sig);
  }

  /**
   * The wire→consensus boundary conversion {@code LeiosProducerService.RbContext.castOf} performs
   * in production: the demo-wire vote as the {@link CastVote} the tally consumes. Tests that drive
   * a {@link LeiosVoteTally} directly go through it, so they exercise the same copy the live path
   * does.
   */
  private static CastVote castOf(DemoLeiosNotify.Vote vote) {
    return new CastVote(vote.rbHash(), vote.voterId(), vote.signature());
  }

  // ---------------------------------------------------------------------------------------------
  // Defect 1 + 3 + 5 — a certificate must not outlive the committee it was aggregated under.
  // ---------------------------------------------------------------------------------------------

  /**
   * (-) A refresh with NO subsequent vote must invalidate the cached certificate.
   *
   * <p>This is the whole cost of lazy rebinding. Nothing re-binds a context except {@code offer},
   * so an epoch boundary that lands in a quiet moment — the common case, since a context's votes
   * arrive in a 5-slot burst and the boundary does not wait for one — leaves the old certificate in
   * place. The forge then embeds a certificate whose bitfield names seats of a committee that no
   * longer exists, and every peer rejects the block that carries it.
   */
  @Test
  @DisplayName("(-) a refresh with no subsequent vote must invalidate the cached certificate")
  void aRefreshWithoutAVoteMustInvalidateTheCachedCertificate() {
    LeiosProducerService svc = serviceOnA();
    svc.enableDemoWire();
    byte[] rbX = rb(1);
    announceWithClosure(svc, rbX, 1000);

    // P1 alone is 300/400 = τ ⇒ the certificate assembles under committee A.
    svc.onDemoVotes(List.of(voteOf(P1, rbX, committeeOf(distA()))));
    assertTrue(
        svc.certifyFor(1015, rbX, 1000).isPresent(),
        "precondition: the cert assembled under committee A and certifyFor would embed it");

    // The epoch boundary. NOTHING votes afterwards — the whole point.
    assertTrue(
        svc.refreshCommittee(0, distB()), "the changed distribution must swap the committee");
    assertEquals(1L, svc.currentCommitteeState().generation(), "an effective swap advances by one");
    assertEquals(
        1L,
        svc.contextFor(rbX).generation(),
        "and the live context was advanced EAGERLY — not left waiting for a vote that never comes");

    assertFalse(
        svc.certifyFor(1016, rbX, 1000).isPresent(),
        "the cached cert was aggregated over committee A's seat table, keys and τ denominator;"
            + " embedding it now hands peers a certificate they validate against B and reject");
  }

  // ---------------------------------------------------------------------------------------------
  // Defect 2 — rebinding must be monotonic in the committee generation.
  // ---------------------------------------------------------------------------------------------

  /**
   * (-) A delayed thread carrying an older {@code CommitteeState} must not move a context
   * backwards.
   *
   * <p>Object identity detects that two snapshots DIFFER but cannot say which is newer, so the old
   * rebind happily re-bound a context to whatever it was handed. A thread that snapshotted the
   * committee before a refresh and reached {@code offer} after one therefore discarded the tally
   * built under the current committee and started admitting votes against superseded seats.
   *
   * <p><b>Not practically reachable through the public surface once the lifecycle lock exists</b> —
   * that is the point of the lock. The monotonic guard is asserted through the package-private
   * context seam, where the stale snapshot can be handed over deterministically instead of raced.
   */
  @Test
  @DisplayName("(-) a stale committee snapshot must not drag a context back to an older generation")
  void aStaleCommitteeSnapshotMustNotDragAContextBackwards() {
    LeiosProducerService svc = serviceOnA();
    svc.enableDemoWire();
    LeiosProducerService.CommitteeState stale = svc.currentCommitteeState(); // committee A
    byte[] rbX = rb(2);
    announceWithClosure(svc, rbX, 2000);

    assertTrue(svc.refreshCommittee(0, distB()), "the boundary swaps A → B");

    // A peer vote under the CURRENT committee: P1 is 300 of B's 800 total.
    svc.onDemoVotes(List.of(voteOf(P1, rbX, committeeOf(distB()))));
    LeiosProducerService.RbContext ctx = svc.contextFor(rbX);
    assertEquals(300.0 / 800.0, ctx.tallyFraction(), 1e-12, "precondition: tallied under B");

    // THE DELAYED THREAD. Its vote is bean's own P0 stamped with P0's seat under the OLD
    // committee, and it carries the old snapshot — exactly what a pre-refresh capture looks like.
    DemoLeiosNotify.Vote stalePoolVote = voteOf(P0, rbX, committeeOf(distA()));
    ctx.offer(stalePoolVote, stale);

    assertEquals(1L, ctx.generation(), "the context stays on the generation in force");
    assertEquals(
        300.0 / 800.0,
        ctx.tallyFraction(),
        1e-12,
        "a superseded generation must neither replace the current tally nor be counted into it —"
            + " the stale offer re-bound the context to committee A and threw away the vote that"
            + " the committee in force had already accepted");
  }

  // ---------------------------------------------------------------------------------------------
  // Defect 4 — the local-vote guard is scoped to one generation.
  // ---------------------------------------------------------------------------------------------

  /**
   * (-) A local pool that voted, then was reseated, must vote again under the new generation.
   *
   * <p>The guard lived outside the rebind and was consulted first, so the repair inside the rebind
   * was dead code. After a boundary bean's earlier vote is not a vote in the new tally at all (it
   * names a seat that now belongs to someone else), yet the guard still said "already voted" — bean
   * withheld the one signature that could complete its own quorum.
   *
   * <p>A second cast is NOT equivocation: the BLS preimage is {@code 0x5820‖rbHash} alone, so both
   * votes carry the SAME signature and differ only in the unsigned {@code voter_id}. A peer dedups
   * by recovered signer identity ({@code LeiosVoteTally.countedSigners}), so it can count the pool
   * once at most, and the respin path has no misbehaviour treatment for a dropped vote.
   */
  @Test
  @DisplayName("(-) a reseated local pool must be able to vote again under the new generation")
  void aReseatedLocalPoolMustVoteAgainUnderTheNewGeneration() {
    LeiosProducerService svc = serviceOnA();
    List<DemoLeiosNotify.Vote> diffused = new CopyOnWriteArrayList<>();
    svc.enableDemoWire().setVoteObserver(diffused::addAll);

    byte[] rbX = rb(3);
    announceWithClosure(svc, rbX, 3000);
    svc.setSelectedTipSupplier(() -> Optional.of(rbX));

    svc.onVoteTick(3003); // inside [3003, 3007]
    assertEquals(1, diffused.size(), "precondition: bean casts once under committee A");
    assertEquals(
        committeeOf(distA()).voterId(P0).orElseThrow(),
        diffused.get(0).voterId(),
        "precondition: stamped with P0's seat on A");

    assertTrue(svc.refreshCommittee(0, distB()), "the boundary reseats P0");

    svc.onVoteTick(3004); // still inside the window, now under committee B

    assertEquals(
        2, diffused.size(), "bean must cast again — its earlier vote named a foreign seat");
    assertEquals(
        committeeOf(distB()).voterId(P0).orElseThrow(),
        diffused.get(1).voterId(),
        "and the new vote must carry P0's seat on the CURRENT committee");
    assertEquals(1L, svc.contextFor(rbX).generation(), "the context is on the new generation");
    assertEquals(
        100.0 / 800.0,
        svc.contextFor(rbX).tallyFraction(),
        1e-12,
        "and it must land in the tally the new generation owns");
  }

  // ---------------------------------------------------------------------------------------------
  // The regression guard — a genuine no-op must still be a no-op.
  // ---------------------------------------------------------------------------------------------

  /**
   * (+) Re-observing the same distribution must not churn.
   *
   * <p>The dangerous over-correction: a comparison strict enough to swap on every poll would reset
   * an in-flight tally every few hundred milliseconds and no window would ever reach quorum. The
   * no-op path must keep the committee object, its generation, the tally and the certificate.
   */
  @Test
  @DisplayName("(+) an unchanged committee must not churn an in-flight tally or its certificate")
  void anUnchangedCommitteeMustNotChurnTheInFlightState() {
    LeiosProducerService svc = serviceOnA();
    svc.enableDemoWire();
    byte[] rbX = rb(4);
    announceWithClosure(svc, rbX, 4000);
    svc.onDemoVotes(List.of(voteOf(P1, rbX, committeeOf(distA()))));
    assertTrue(svc.certifyFor(4015, rbX, 4000).isPresent(), "precondition: certified under A");

    assertFalse(svc.refreshCommittee(0, distA()), "an equal distribution must not swap");
    assertEquals(
        0L,
        svc.currentCommitteeState().generation(),
        "a no-op KEEPS the committee object and its generation — a generation bump would advance"
            + " every context and discard exactly the state this test protects");
    assertEquals(0L, svc.contextFor(rbX).generation(), "so no context moved");

    assertEquals(
        300.0 / 400.0,
        svc.contextFor(rbX).tallyFraction(),
        1e-12,
        "the in-flight tally survives a no-op refresh");
    assertTrue(
        svc.certifyFor(4016, rbX, 4000).isPresent(),
        "and so does the certificate — nothing a vote depends on changed");
  }

  // ---------------------------------------------------------------------------------------------
  // Defect 5 — the certify decision point.
  // ---------------------------------------------------------------------------------------------

  /**
   * {@code certifyFor} must never throw, and never hand out a certificate that does not verify,
   * while committee refreshes race it.
   *
   * <p>The previous attempt at this area cleared {@code certificate} on rebind while {@code
   * certifyFor} still read the field twice — a null-check then a {@code clone()} — and put an NPE
   * on the FORGE path, losing a leader slot. That is the worst failure mode here, so it gets its
   * own guard even though the value it protects is only observable at the decision point.
   *
   * <p><b>The window has to be OPEN for a racer to find it.</b> This test used to refresh A → B,
   * which discards the certificate and — because P1 alone is under τ on B — leaves nothing able to
   * rebuild one. Every subsequent call returned empty, so the conditional assertion never ran and
   * the whole loop tested nothing. Two changes fix that: the racer re-offers P1's vote each round,
   * so a certificate exists under whatever generation is in force, and the refresher alternates A
   * with A′ — a different committee (so every refresh is an effective swap) whose seats, keys and
   * quorum still let P1 alone certify. Both preconditions are now ASSERTED: at least one swap
   * happened, and at least one decision actually embedded.
   *
   * <p><b>Honest about what remains probabilistic.</b> A nanosecond-wide check-then-act window is
   * not reliably reachable from any stress loop; the fix is to make the window not exist (ONE
   * guarded read). What this proves deterministically is that nothing escapes and that everything
   * handed to the forge is a certificate the committee VERIFIES. The eager-rebind case above and
   * the aliasing case below are the deterministic halves.
   */
  @Test
  @DisplayName(
      "certifyFor never throws, and only ever hands out a verifying cert, while refreshes race")
  void certifyForNeverThrowsWhileRefreshesRaceIt() throws InterruptedException {
    LeiosProducerService svc = serviceOnA();
    svc.enableDemoWire();
    byte[] rbX = rb(5);
    announceWithClosure(svc, rbX, 5000);
    // P1's seat and key are identical on A and A′, so this ONE vote is a current-seat vote under
    // whichever of the two is in force when the racer offers it.
    DemoLeiosNotify.Vote p1UnderBoth = voteOf(P1, rbX, committeeOf(distA()));
    LeiosProducerService.CommitteeState a = stateOf(distA());

    AtomicReference<Throwable> failure = new AtomicReference<>();
    CountDownLatch start = new CountDownLatch(1);
    java.util.concurrent.atomic.AtomicInteger embedded =
        new java.util.concurrent.atomic.AtomicInteger();
    java.util.concurrent.atomic.AtomicInteger swaps =
        new java.util.concurrent.atomic.AtomicInteger();
    int rounds = 40;

    Thread certifier =
        new Thread(
            () -> {
              try {
                start.await();
                for (int i = 0; i < rounds * 8; i++) {
                  // Rebuild a certificate under whatever generation is in force RIGHT NOW, so the
                  // window this test is about is open on essentially every iteration.
                  svc.onDemoVotes(List.of(p1UnderBoth));
                  Optional<byte[]> cert = svc.certifyFor(5015 + i, rbX, 5000);
                  if (cert.isPresent()) {
                    embedded.incrementAndGet();
                    LeiosCert decoded = LeiosCert.decode(cert.get());
                    assertEquals(
                        48, decoded.aggregatedSignature().length, "a well-formed aggregate");
                    // A and A′ share seats and keys, so a certificate aggregated under either must
                    // verify against either. Anything the forge is handed has to be embeddable.
                    assertTrue(
                        LeiosVoteTally.verify(a.committee(), a.committeeKeys(), rbX, decoded, 3, 4),
                        "a certificate handed to the forge must VERIFY against the committee");
                  }
                }
              } catch (Throwable t) {
                failure.compareAndSet(null, t);
              }
            },
            "certify-racer");
    Thread refresher =
        new Thread(
            () -> {
              try {
                start.await();
                for (int i = 0; i < rounds; i++) {
                  if (svc.refreshCommittee(0, i % 2 == 0 ? distAprime() : distA())) {
                    swaps.incrementAndGet();
                  }
                }
              } catch (Throwable t) {
                failure.compareAndSet(null, t);
              }
            },
            "committee-refresher");

    certifier.start();
    refresher.start();
    start.countDown();
    certifier.join(60_000);
    refresher.join(60_000);

    assertFalse(certifier.isAlive(), "the certify thread must not be wedged (lock-order deadlock)");
    assertFalse(refresher.isAlive(), "the refresh thread must not be wedged");
    if (failure.get() != null) {
      throw new AssertionError("certifyFor raced a refresh and failed", failure.get());
    }
    assertEquals(rounds, swaps.get(), "precondition: every refresh was an EFFECTIVE swap");
    assertTrue(
        embedded.get() > 0,
        "precondition: the race never entered the window this test is about — with nothing"
            + " rebuilding a certificate after a refresh, every decision returns empty and the"
            + " assertions inside the loop never run");
  }

  // ---------------------------------------------------------------------------------------------
  // The premise clearing `localVoted` rests on — verified, not assumed.
  // ---------------------------------------------------------------------------------------------

  /**
   * A peer counts a reseated pool's vote AT MOST ONCE, so casting again after a reseat is not
   * equivocation.
   *
   * <p>Clearing the local-vote guard on an advance permits one cast per (pool, RB, GENERATION)
   * rather than per (pool, RB). That is only safe if the network cannot count both, so it is
   * checked here against the real wire format and the real verification path rather than argued:
   *
   * <ol>
   *   <li>The BLS preimage is {@code 0x5820‖rbHash} ({@code LeiosVoteTally.preimage}) — the seat
   *       and the committee are NOT signed. Both casts are therefore the same 48 bytes, differing
   *       only in the unsigned {@code voter_id}: the same statement re-addressed, not a second one.
   *   <li>{@code LeiosVoteTally} dedups by RECOVERED SIGNER IDENTITY ({@code countedSigners}), not
   *       by claimed seat, and BLS makes the verifying key unique — so whichever branch the
   *       stale-seat cast takes, its weight is charged once.
   *   <li>A dropped vote carries no misbehaviour treatment anywhere on the respin path: {@code
   *       offer} returns false, the vote is discarded, and there is no scoring, ban or equivocation
   *       proof for demo-wire votes.
   * </ol>
   *
   * <p>Both dedup branches are exercised, because they are reached by different reseats: a
   * weight-DISTANT stale seat is rejected as unrecoverable, a weight-NEAR one is recovered onto the
   * signer's true seat and then deduped there. <b>Both here arrive in the SAFE order</b> — the
   * current-seat vote first. That is the only order this case can speak about; the stale-first
   * order is a different outcome entirely and has its own case below.
   */
  @Test
  @DisplayName(
      "a peer counts a reseated pool's vote at most once — a second cast is not equivocation")
  void aPeerCountsAReseatedPoolsVoteAtMostOnce() {
    byte[] rbX = rb(7);

    // (1) WEIGHT-DISTANT reseat — the fixtures' own A → B move (P0: seat 1 of 400 → seat 2 of 800).
    LeiosProducerService.CommitteeState peer =
        LeiosProducerService.buildCommitteeState(0, distB(), Map.of(), List.of()).orElseThrow();
    LeiosVoteTally distant = new LeiosVoteTally(peer.committee(), peer.committeeKeys(), rbX, 3, 4);
    DemoLeiosNotify.Vote underA = voteOf(P0, rbX, committeeOf(distA()));
    DemoLeiosNotify.Vote underB = voteOf(P0, rbX, committeeOf(distB()));
    assertArrayEquals(
        underA.signature(),
        underB.signature(),
        "the preimage binds the RB hash alone, so a reseat re-addresses the SAME signature");
    assertTrue(distant.offer(castOf(underB)), "the current-seat cast is counted");
    assertFalse(distant.offer(castOf(underA)), "and the stale-seat cast is not");
    assertEquals(
        100.0 / 800.0,
        distant.signedWeightFraction(),
        1e-12,
        "P0's weight is counted exactly once");
    assertEquals(
        1,
        distant.unrecoverableCount(),
        "and a weight-distant stale seat is booked as unrecoverable — what that costs is proved in"
            + " anUnrecoverableStaleSeatMakesThisNodeFailClosed, not asserted here");

    // (2) WEIGHT-NEAR reseat — inside the σ-drift tolerance, so identity recovery fires and the
    // dedup has to happen on the RECOVERED seat instead.
    LeiosProducerService.CommitteeState nearPeer =
        LeiosProducerService.buildCommitteeState(0, nearDist(), Map.of(), List.of()).orElseThrow();
    LeiosCommittee nearCommittee = nearPeer.committee();
    int p0Seat = nearCommittee.voterId(P0).orElseThrow();
    int neighbourSeat = nearCommittee.voterId(NEAR).orElseThrow();
    byte[] sig = BlsVote.signDemoVote(LeiosTestStake.secretFor(P0), LeiosVoteTally.preimage(rbX));
    LeiosVoteTally recovered =
        new LeiosVoteTally(nearCommittee, nearPeer.committeeKeys(), rbX, 3, 4);
    assertTrue(recovered.offer(new CastVote(rbX, p0Seat, sig)), "the true-seat cast counts");
    assertFalse(
        recovered.offer(new CastVote(rbX, neighbourSeat, sig)),
        "the near-seat cast is recovered onto P0's seat and deduped there");
    assertEquals(
        999_000.0 / 11_999_000.0,
        recovered.signedWeightFraction(),
        1e-12,
        "still exactly one charge of P0's weight");
  }

  /**
   * (-) STALE FIRST: the obsolete seat keeps the bit, and the certificate that comes out DOES NOT
   * VERIFY.
   *
   * <p>This is the arrival order the production race can actually deliver, and it is why a vote may
   * never be published naming a superseded seat. Dedup by signer identity protects the WEIGHT, not
   * the BITFIELD: whichever vote arrives first owns the bit. Stale first ⇒
   *
   * <ol>
   *   <li>the stale vote is accepted, recovered onto the signer's true seat (the stakes are inside
   *       the 1% σ-drift tolerance) and its weight credited — but the signature is stored under the
   *       seat the vote CLAIMED, which is the obsolete one;
   *   <li>the later, correct vote is rejected as a duplicate signer, so the bit is never corrected;
   *   <li>once τ is reached the certificate names a seat whose key did not sign, and the aggregate
   *       cannot verify.
   * </ol>
   *
   * <p>Nothing downstream can repair this. Recovery keeps the claimed bit ON PURPOSE — that is what
   * makes a genuine σ-drift permutation (bean's seat order differing from the network's) produce a
   * network-valid certificate. A tally cannot tell that case from a vote out of a superseded
   * generation. The repair therefore has to be at the source, which is what {@code tryVoteRespin}
   * holding one lock from seat selection through publication buys.
   */
  @Test
  @DisplayName("(-) a stale-first arrival keeps the wrong bit, and its certificate does not verify")
  void aStaleFirstArrivalMustNotLeaveTheWrongBitInACertificate() {
    byte[] rbX = rb(8);
    LeiosProducerService.CommitteeState peer =
        LeiosProducerService.buildCommitteeState(0, nearDist(), Map.of(), List.of()).orElseThrow();
    LeiosCommittee committee = peer.committee();
    int p0Seat = committee.voterId(P0).orElseThrow();
    int obsoleteSeat = committee.voterId(NEAR).orElseThrow();
    byte[] sigP0 = BlsVote.signDemoVote(LeiosTestStake.secretFor(P0), LeiosVoteTally.preimage(rbX));

    LeiosVoteTally tally = new LeiosVoteTally(committee, peer.committeeKeys(), rbX, 3, 4);
    assertTrue(
        tally.offer(new CastVote(rbX, obsoleteSeat, sigP0)),
        "the STALE vote arrives first and is accepted — recovered onto P0's true seat");
    assertEquals(1, tally.recoveredCount(), "precondition: identity recovery is what accepted it");
    assertFalse(
        tally.offer(new CastVote(rbX, p0Seat, sigP0)),
        "and the later CORRECT vote is now rejected as a duplicate signer, so the bit is never"
            + " corrected");

    // A whale carries the tally past τ on its own, so a certificate is actually assembled.
    assertTrue(
        tally.offer(castOf(voteOf(WHALE, rbX, committee))), "the whale's vote reaches quorum");
    assertTrue(tally.hasQuorum());
    LeiosCert cert =
        tally
            .certificate()
            .orElseThrow(() -> new AssertionError("precondition: a certificate is assembled"));
    assertTrue(
        cert.voterIds(committee.size()).contains(obsoleteSeat),
        "the obsolete seat owns the bit — the whole cost of the stale-first order");
    assertFalse(
        LeiosVoteTally.verify(committee, peer.committeeKeys(), rbX, cert, 3, 4),
        "and the certificate does NOT verify: bit "
            + obsoleteSeat
            + " names a key that did not sign, so the aggregate cannot check out. This is what a"
            + " vote published under a superseded seat costs, and no tally can repair it —"
            + " recovery keeps the claimed bit deliberately, because for a genuine σ-drift"
            + " permutation that is exactly what makes the certificate network-valid");
  }

  /**
   * (+) The fail-closed caveat, PROVEN rather than asserted in a comment.
   *
   * <p>{@code aPeerCountsAReseatedPoolsVoteAtMostOnce} books a weight-distant stale seat as
   * unrecoverable and used to claim, in an assertion message, that this "makes that peer fail
   * closed on its own certificate — a liveness cost, never a safety one". Nothing in that case
   * called {@code offerOwn}, reached quorum, or called {@code certificate()}, so the claim was
   * unproven. Both halves are proved here, because the caveat has two:
   *
   * <ul>
   *   <li><b>Safety.</b> An unrecoverable vote is evidence that this node's seat ordering and the
   *       network's disagree, so this node's OWN bit — the one bit not in network space — is
   *       dropped from the certificate. What remains verifies.
   *   <li><b>Liveness.</b> When the own bit was load-bearing, dropping it loses quorum and the node
   *       declines to certify at all. That is the cost, and it is only ever a lost opportunity.
   * </ul>
   */
  @Test
  @DisplayName(
      "(+) an unrecoverable stale seat drops this node's own bit — a liveness cost, never a safety"
          + " one")
  void anUnrecoverableStaleSeatMakesThisNodeFailClosed() {
    byte[] rbX = rb(9);

    // SAFETY. Committee B, bean's own P0 votes at its true seat, then its own superseded A-seat
    // cast arrives (weight-distant ⇒ unrecoverable), then P1 and P2 vote correctly.
    LeiosProducerService.CommitteeState peer =
        LeiosProducerService.buildCommitteeState(0, distB(), Map.of(), List.of()).orElseThrow();
    LeiosVoteTally tally = new LeiosVoteTally(peer.committee(), peer.committeeKeys(), rbX, 3, 4);
    int ownSeat = committeeOf(distB()).voterId(P0).orElseThrow();
    assertTrue(
        tally.offerOwn(castOf(voteOf(P0, rbX, committeeOf(distB())))),
        "our own vote, current seat");
    assertFalse(
        tally.offer(castOf(voteOf(P0, rbX, committeeOf(distA())))),
        "our superseded A-seat cast arrives");
    assertEquals(1, tally.unrecoverableCount(), "precondition: booked unrecoverable");
    assertTrue(tally.offer(castOf(voteOf(P2, rbX, committeeOf(distB())))));
    assertTrue(tally.offer(castOf(voteOf(P1, rbX, committeeOf(distB())))));
    assertTrue(tally.hasQuorum(), "precondition: τ is reached WITH our own bit");

    LeiosCert cert =
        tally
            .certificate()
            .orElseThrow(() -> new AssertionError("precondition: the peers alone still reach τ"));
    assertFalse(
        cert.voterIds(peer.committee().size()).contains(ownSeat),
        "our own bit is dropped — an unrecoverable vote proves the orderings differ, so that bit"
            + " may not be trusted to be in network space");
    assertTrue(
        LeiosVoteTally.verify(peer.committee(), peer.committeeKeys(), rbX, cert, 3, 4),
        "and what remains VERIFIES: the residual really is a liveness cost, not a safety one");

    // LIVENESS. Same shape, but our own weight was load-bearing: dropping it loses τ, so nothing is
    // certified at all. {Q0:500, Q1:300, Q2:200} of 1000, τ=3/4 ⇒ 750; Q0+Q1 = 800 clears it, Q0
    // alone does not.
    LeiosBlsStakeDistribution loadBearing =
        LeiosTestStake.keyed(
            List.of(new PoolStake(Q0, 500), new PoolStake(Q1, 300), new PoolStake(Q2, 200)));
    LeiosProducerService.CommitteeState q =
        LeiosProducerService.buildCommitteeState(0, loadBearing, Map.of(), List.of()).orElseThrow();
    LeiosVoteTally scarce = new LeiosVoteTally(q.committee(), q.committeeKeys(), rbX, 3, 4);
    assertTrue(scarce.offerOwn(castOf(voteOf(Q1, rbX, q.committee()))), "our own vote (300)");
    byte[] sigQ2 = BlsVote.signDemoVote(LeiosTestStake.secretFor(Q2), LeiosVoteTally.preimage(rbX));
    assertFalse(
        scarce.offer(new CastVote(rbX, q.committee().voterId(Q0).orElseThrow(), sigQ2)),
        "a weight-distant stale seat: Q2 signed but claims Q0's seat");
    assertEquals(1, scarce.unrecoverableCount(), "precondition: booked unrecoverable");
    assertTrue(
        scarce.offer(castOf(voteOf(Q0, rbX, q.committee()))), "and Q0 votes correctly (500)");
    assertTrue(scarce.hasQuorum(), "precondition: 800 of 1000 clears τ WITH our own bit");
    assertTrue(
        scarce.certificate().isEmpty(),
        "but dropping our own bit leaves 500 of 1000, under τ — so this node certifies NOTHING."
            + " One lost certification opportunity, recoverable at the next window; never an"
            + " invalid certificate on the wire");
  }

  // ---------------------------------------------------------------------------------------------
  // The publication rule — a vote's seat and its publication belong to one committee generation.
  // ---------------------------------------------------------------------------------------------

  /**
   * (-) A vote must NEVER be published naming a seat from a superseded committee generation.
   *
   * <p>This is the half of the lifecycle the "diffuse after releasing the lock" workaround gave
   * away. Selecting the seat under the read lock and then publishing outside it lets a refresh land
   * in between, so {@code [X, seat_under_g, sig_P]} goes out while generation g+1 is in force. A
   * peer on g+1 fails verification at that seat, RECOVERS the signer at its true seat when the two
   * seats' stakes are within the 1% σ-drift tolerance, credits the recovered signer but stores the
   * signature under the OBSOLETE bit — and a later correct {@code [X, seat_under_g+1, sig_P]} is
   * deduplicated by signer identity, so the wrong bit stays. Past τ that is a certificate on the
   * wire whose bitfield names a key that did not sign. (The arrival-order half of that argument is
   * proved directly in {@code aStaleFirstArrivalMustNotLeaveTheWrongBitInACertificate}.)
   *
   * <p><b>Deterministic, not raced.</b> The vote-accounting seam fires between the cast and the
   * publication, which is exactly the interval the workaround left unlocked. A refresh is started
   * there and given every chance to land: the probe waits until it has either COMPLETED or been
   * QUEUED on the lifecycle lock, both of which are exact states, so no sleep and no timing window
   * decides the outcome. Publication then records the seat it actually carried alongside the seat
   * the committee IN FORCE at that instant assigns to the same pool; the two must agree.
   */
  @Test
  @DisplayName("(-) a vote must never be published naming a seat from a superseded generation")
  void aVoteMustNeverBePublishedNamingASupersededSeat() throws InterruptedException {
    LeiosProducerService svc = serviceOnA();
    LeiosRelayStore store = svc.enableDemoWire();
    byte[] rbX = rb(12);
    announceWithClosure(svc, rbX, 12_000);
    svc.setSelectedTipSupplier(() -> Optional.of(rbX));

    // {seat the published vote NAMES, seat the committee in force assigns P0, that generation,
    //  this thread's read holds on the lifecycle lock}. The observer runs ON the publishing thread.
    List<int[]> published = new CopyOnWriteArrayList<>();
    store.setVoteObserver(
        votes -> {
          LeiosProducerService.CommitteeState inForce = svc.currentCommitteeState();
          int holds = svc.lifecycleReadHoldCount();
          for (DemoLeiosNotify.Vote v : votes) {
            published.add(
                new int[] {
                  v.voterId(),
                  inForce.committee().voterId(P0).orElse(-1),
                  (int) inForce.generation(),
                  holds
                });
          }
        });

    AtomicReference<Thread> refresher = new AtomicReference<>();
    svc.setVoteAccounting(
        new LeiosVoteAccounting() {
          @Override
          public void onVoteCast(byte[] rbHash, int seat) {
            if (refresher.get() != null) {
              return; // one probe is enough; a re-entrant cast must not spawn another
            }
            Thread boundary =
                new Thread(
                    () -> svc.refreshCommittee(0, distB()), "refresh-between-cast-and-publish");
            refresher.set(boundary);
            boundary.start();
            // Exact, not timed: a refresh that CAN proceed acquires the write lock without ever
            // enqueueing and finishes; one shut out by a held read lock is enqueued at once.
            long deadline =
                System.nanoTime() + 30_000_000_000L; // a hang guard, never a timing gate
            while (boundary.isAlive()
                && svc.lifecycleQueueLength() == 0
                && System.nanoTime() < deadline) {
              Thread.onSpinWait();
            }
          }
        });

    svc.onVoteTick(12_003); // inside [12003, 12007] ⇒ cast, then publish

    Thread boundary = refresher.get();
    assertTrue(boundary != null, "precondition: bean actually cast a vote");
    boundary.join(30_000);
    assertFalse(boundary.isAlive(), "the refresh must complete once the publication is done");
    assertEquals(1, published.size(), "precondition: exactly one vote was published");

    int[] row = published.get(0);
    // The DIRECT statement of the rule, and the one a narrowed lock scope cannot pass: the seat and
    // the publication are inside one hold, so no refresh can have landed between them. The seat
    // comparison below says why that matters; on its own it only proves the refresh lost the race.
    assertTrue(
        row[3] > 0,
        "the publishing thread must still hold the lifecycle read lock that chose the seat —"
            + " releasing it first leaves a window in which a refresh installs a new seat table and"
            + " the vote goes out naming the old one");
    assertEquals(
        row[1],
        row[0],
        "the published vote names seat "
            + row[0]
            + " but the committee in force at publication (generation "
            + row[2]
            + ") seats that pool at "
            + row[1]
            + " — a vote naming a superseded seat reached the wire, which a peer can recover onto"
            + " the true signer while keeping the obsolete bit, and that bit survives into the"
            + " certificate");
  }

  /**
   * (-) This bean's OWN vote must not enter the local tally before it is published.
   *
   * <p>The tally is ORDER-DEPENDENT — the first accepted claimed seat owns the certificate bit
   * ({@code LeiosVoteTally.offer} → {@code countedSigners}), and a later vote from the same signer
   * under another claimed seat is deduplicated away. So the local tally must consume vote batches
   * in the ONE sequence the batches were published in; a batch tallied at cast time takes a
   * position in the local tally that it does not have in that sequence, and a peer batch appended
   * in between is then tallied here in the opposite order from everywhere else. Past τ that is a
   * certificate assembled from a bit its peers dropped.
   *
   * <p>The fix splits own voting into two context operations: a RESERVATION under the lifecycle
   * read lock (advance, at-most-once guard, sign — no tally mutation), and an APPLICATION that runs
   * as the published batch's ordered delivery. This test states the half that is local and exact:
   * at the cast, which happens before publication, the tally must still be empty. The other half —
   * that deliveries then run in publication order — is {@code
   * Regression_leios_vote_delivery_order_matches_broadcast} in {@code network-protocols}.
   *
   * <p><b>Deterministic, not raced.</b> Single-threaded: the vote-accounting seam fires between the
   * cast and the publication, and the tally is read there directly.
   */
  @Test
  @DisplayName("(-) our own vote must not be tallied before the batch carrying it is published")
  void ourOwnVoteMustNotBeTalliedBeforeItIsPublished() {
    LeiosProducerService svc = serviceOnA();
    LeiosRelayStore store = svc.enableDemoWire();
    store.setVoteObserver(svc::onDemoVotes); // THE production wiring (FullNodeMain)
    byte[] rbX = rb(21);
    announceWithClosure(svc, rbX, 21_000);
    svc.setSelectedTipSupplier(() -> Optional.of(rbX));

    java.util.concurrent.atomic.AtomicInteger talliedAtCast =
        new java.util.concurrent.atomic.AtomicInteger(-1);
    svc.setVoteAccounting(
        new LeiosVoteAccounting() {
          @Override
          public void onVoteCast(byte[] rbHash, int seat) {
            talliedAtCast.compareAndSet(-1, svc.contextFor(rbX).tallySigners());
          }
        });

    svc.onVoteTick(21_003); // inside [21003, 21007] ⇒ cast, then publish

    assertEquals(
        0,
        talliedAtCast.get(),
        "the own vote was already in the tally at cast time, before the batch carrying it was"
            + " published — so its position in the local tally is not its position in the"
            + " publication sequence, and a peer batch published in between is tallied here in the"
            + " opposite order from every node that received both");
    assertEquals(
        1,
        svc.contextFor(rbX).tallySigners(),
        "(+) and it IS tallied — at its published position, by the batch's ordered delivery");
  }

  // ---------------------------------------------------------------------------------------------
  // A refresh must not install a candidate that a later-started refresh has already superseded.
  // ---------------------------------------------------------------------------------------------

  /**
   * (-) A slow earlier refresh must not install its stale candidate as the NEWEST generation.
   *
   * <p>{@code refreshCommittee} builds its candidate outside the write lock, so two refreshes
   * overlap: epoch E starts building A, epoch E+1 builds B faster and installs it as generation
   * g+1, and then the E call wakes up. Comparing A against B says only that they DIFFER — never
   * which input is fresher — so A goes in as generation g+2 and every live context is EAGERLY
   * rebound onto seats the network abandoned an epoch ago. Detecting difference is not detecting
   * freshness, and the method's own doc promised the latter.
   *
   * <p>Not reachable from today's single-threaded {@code LeiosCommitteeRefresher}, but {@code
   * refreshCommittee} is public and documents a concurrent-refresh guarantee it did not provide.
   *
   * <p><b>Deterministic by construction.</b> The entry ticket — the freshness ordering, normally
   * taken at call entry — is handed over through the package-private seam, so the "slow" refresh is
   * expressed exactly rather than produced by racing two threads and hoping.
   */
  @Test
  @DisplayName("(-) a slow earlier refresh must not install its candidate over a newer one")
  void aStaleCandidateMustNotBeInstalledAsTheNewestGeneration() {
    LeiosProducerService svc = serviceOnA();
    byte[] rbX = rb(14);
    announceWithClosure(svc, rbX, 14_000);
    svc.onDemoVotes(List.of(voteOf(P1, rbX, committeeOf(distA()))));
    assertTrue(svc.certifyFor(14_015, rbX, 14_000).isPresent(), "precondition: certified under A");

    // Epoch E+1 (ticket 2) builds fast and installs committee B.
    assertTrue(
        svc.refreshCommittee(0, distB(), 2), "the later-started refresh installs its committee");
    assertEquals(1L, svc.currentCommitteeState().generation());
    assertEquals(3, svc.currentCommitteeState().committee().size(), "precondition: B is in force");

    // Epoch E (ticket 1) finally finishes building A, an epoch too late.
    assertFalse(
        svc.refreshCommittee(0, distA(), 1),
        "a candidate from an EARLIER refresh must be dropped, not installed as the newest");
    assertEquals(
        1L,
        svc.currentCommitteeState().generation(),
        "no generation may be burned on a superseded candidate — a bump alone rebinds every"
            + " context");
    assertEquals(
        3,
        svc.currentCommitteeState().committee().size(),
        "committee B must still be in force; installing A would seat every pool by an epoch-old"
            + " stake table and make every vote resolve to the wrong key");
    assertEquals(
        committeeOf(distB()).voterId(P0).orElseThrow(),
        svc.currentCommitteeState().committee().voterId(P0).orElseThrow(),
        "and bean's own seat is still B's");
    assertEquals(1L, svc.contextFor(rbX).generation(), "no live context was dragged onto it");
  }

  /**
   * (+) The guard must not reject the ordinary sequence: tickets arriving in order still install. A
   * freshness check strict enough to drop a legitimate later refresh would freeze the committee at
   * the first epoch and is far worse than the defect it prevents.
   */
  @Test
  @DisplayName("(+) refreshes that arrive in entry order still install, one generation each")
  void refreshesInEntryOrderStillInstall() {
    LeiosProducerService svc = serviceOnA();
    assertTrue(svc.refreshCommittee(0, distB(), 1), "the first effective swap installs");
    assertEquals(1L, svc.currentCommitteeState().generation());
    assertFalse(svc.refreshCommittee(0, distB(), 2), "an unchanged committee is still a no-op");
    assertEquals(1L, svc.currentCommitteeState().generation());
    assertTrue(svc.refreshCommittee(0, distA(), 3), "and a later change still installs");
    assertEquals(2L, svc.currentCommitteeState().generation());
    // A no-op does not merely pass through: it moves the freshness watermark too, so an older
    // candidate cannot slip in behind a refresh that confirmed the committee in force.
    assertFalse(svc.refreshCommittee(0, distB(), 2), "ticket 2 is behind the no-op at ticket 3");
    assertEquals(2L, svc.currentCommitteeState().generation());
  }

  /**
   * (+) The generation is monotone: it advances by exactly one per EFFECTIVE swap and never on a
   * no-op, so "older" is a decidable question at every consumer. Object identity — what the
   * previous rebind compared — can only say "different", which is why a stale snapshot could win.
   */
  @Test
  @DisplayName("(+) the committee generation advances by one per effective swap, never on a no-op")
  void theGenerationIsMonotoneAcrossEffectiveSwapsOnly() {
    LeiosProducerService svc = serviceOnA();
    assertEquals(
        0L, svc.currentCommitteeState().generation(), "a booted committee is generation 0");
    assertFalse(svc.refreshCommittee(0, distA()));
    assertEquals(0L, svc.currentCommitteeState().generation(), "no-op ⇒ no bump");
    assertTrue(svc.refreshCommittee(0, distB()));
    assertEquals(1L, svc.currentCommitteeState().generation());
    assertFalse(svc.refreshCommittee(0, distB()), "re-observing B is a no-op");
    assertEquals(1L, svc.currentCommitteeState().generation());
    assertTrue(svc.refreshCommittee(0, distA()), "back to A is still an EFFECTIVE change");
    assertEquals(
        2L,
        svc.currentCommitteeState().generation(),
        "returning to an earlier committee is a NEW generation — the ordering is over swaps, not"
            + " over committee contents, so a flap can never make a context go backwards");
  }

  /**
   * (-) The whole vote path must survive a follow thread that is inside {@code putVotes} while this
   * bean is publishing and a committee refresh is queued. That is the exact three-way cycle the
   * lifecycle lock can close, and it used to be closed:
   *
   * <pre>
   *   caster   holds {lifecycle read}   wants  store monitor   (publishing its own votes)
   *   follower holds {store monitor}    wants  lifecycle read  (queued behind the refresh)
   *   refresh                           wants  lifecycle write (queued behind the caster)
   * </pre>
   *
   * <p>The previous version of this test asserted the opposite property — that a refresh COMPLETES
   * during a publication — because the implementation had deviated and published outside the lock.
   * That deviation let a vote naming a superseded seat reach the wire, so the property is now false
   * BY DESIGN and could not simply be repaired. It is replaced by the property the fixed design
   * actually has: nobody wedges, and the refresh completes as soon as the publication is done.
   *
   * <p>It also fixes what made the old probe unfalsifiable: it asserted only {@code isAlive()}, so
   * a refresher that threw, or that returned before ever reaching the write lock, passed. Here the
   * refresher's exception is captured and rethrown, its RESULT is asserted, and it is required to
   * have been genuinely QUEUED on the lifecycle lock before the publication proceeds.
   *
   * <p><b>Deterministic, not raced.</b> Every step waits for an exact state — a thread queued on
   * the lifecycle lock, a thread parked — never for a duration. Every worker is a daemon, so a
   * regression fails this test on a join timeout instead of hanging the suite.
   */
  @Test
  @DisplayName(
      "(-) a follow thread inside putVotes must not wedge the caster, the refresh or itself")
  void theVotePathMustNotWedgeWhileAFollowThreadIsInsidePutVotes() throws InterruptedException {
    LeiosProducerService svc = serviceOnA();
    LeiosRelayStore store = svc.enableDemoWire();
    // THE production wiring (FullNodeMain): every deposited batch re-enters the producer's tally.
    store.setVoteObserver(svc::onDemoVotes);

    byte[] rbX = rb(13);
    announceWithClosure(svc, rbX, 13_000);
    svc.setSelectedTipSupplier(() -> Optional.of(rbX));

    AtomicReference<Throwable> failure = new AtomicReference<>();
    AtomicReference<Boolean> refreshResult = new AtomicReference<>();
    AtomicReference<Thread> refresherRef = new AtomicReference<>();
    AtomicReference<Thread> followerRef = new AtomicReference<>();
    java.util.concurrent.atomic.AtomicBoolean refreshWasQueued =
        new java.util.concurrent.atomic.AtomicBoolean();

    svc.setVoteAccounting(
        new LeiosVoteAccounting() {
          @Override
          public void onVoteCast(byte[] rbHash, int seat) {
            if (refresherRef.get() != null) {
              return; // the re-entrant offer from our own publication must not re-arm the probe
            }
            // 1. An epoch boundary lands mid-cast and queues for the write lock.
            Thread refresher =
                daemon(
                    "committee-refresh",
                    () -> refreshResult.set(svc.refreshCommittee(0, distB())),
                    failure);
            refresherRef.set(refresher);
            refresher.start();
            // Exact, not timed: a writer shut out by a held read lock is enqueued at once, and one
            // that is not shut out never enqueues at all.
            spinUntil(() -> svc.lifecycleQueueLength() > 0 || !refresher.isAlive());
            refreshWasQueued.set(svc.lifecycleQueueLength() > 0);

            // 2. A follow thread deposits a peer vote — the production path into putVotes.
            Thread follower =
                daemon(
                    "follow-putVotes",
                    () -> store.putVotes(List.of(voteOf(P1, rbX, committeeOf(distA())))),
                    failure);
            followerRef.set(follower);
            follower.start();
            // It must reach the lifecycle read lock (queued behind the refresher) and park there.
            spinUntil(() -> parked(follower));
          }
        });

    Thread caster = daemon("vote-caster", () -> svc.onVoteTick(13_003), failure);
    caster.start();
    caster.join(JOIN_BUDGET_MILLIS);

    assertFalse(
        caster.isAlive(),
        "the caster is wedged: it holds the lifecycle read lock and is waiting for the relay-store"
            + " monitor, which a follow thread holds while waiting for that same read lock behind a"
            + " queued refresh — the three-way deadlock");
    assertTrue(
        refreshWasQueued.get(), "precondition: the refresh really was shut out, not a no-op");
    Thread refresher = refresherRef.get();
    Thread follower = followerRef.get();
    assertTrue(refresher != null && follower != null, "precondition: both probes were started");
    refresher.join(JOIN_BUDGET_MILLIS);
    follower.join(JOIN_BUDGET_MILLIS);
    assertFalse(refresher.isAlive(), "the refresh must complete once the publication releases");
    assertFalse(follower.isAlive(), "and so must the follow thread");
    if (failure.get() != null) {
      throw new AssertionError("a thread on the vote path failed", failure.get());
    }
    assertEquals(
        Boolean.TRUE,
        refreshResult.get(),
        "the refresh must REPORT its swap — asserting only that the thread finished passes for a"
            + " refresher that threw or returned without ever taking the write lock");
    assertEquals(1L, svc.contextFor(rbX).generation(), "and the context is on the new generation");
  }

  /** A join budget that is a hang guard, never a timing gate: every wait below is state-driven. */
  private static final long JOIN_BUDGET_MILLIS = 30_000;

  /** A named daemon worker that records the first throwable it sees into {@code failure}. */
  private static Thread daemon(String name, Runnable body, AtomicReference<Throwable> failure) {
    Thread t =
        new Thread(
            () -> {
              try {
                body.run();
              } catch (Throwable caught) {
                failure.compareAndSet(null, caught);
              }
            },
            name);
    t.setDaemon(true); // a wedge must fail a join, never hold the test JVM open
    return t;
  }

  /**
   * Spin until {@code condition} holds, with a hang guard so a regression fails rather than hangs.
   */
  private static void spinUntil(java.util.function.BooleanSupplier condition) {
    long deadline = System.nanoTime() + JOIN_BUDGET_MILLIS * 1_000_000L;
    while (!condition.getAsBoolean() && System.nanoTime() < deadline) {
      Thread.onSpinWait();
    }
  }

  /** Whether {@code t} has stopped making progress — parked on a lock/monitor, or finished. */
  private static boolean parked(Thread t) {
    Thread.State state = t.getState();
    return state == Thread.State.WAITING
        || state == Thread.State.TIMED_WAITING
        || state == Thread.State.BLOCKED
        || state == Thread.State.TERMINATED;
  }

  /**
   * The deterministic half of defect 5: the certify decision hands out a CLONE taken from ONE
   * reference, so a caller cannot reach back into the context's state.
   *
   * <p>{@code ForgeLoop} stores these bytes and assembles the body later, so the array outlives the
   * decision by a long way. Handing out the live array would let a later mutation — or a later
   * generation's rebuild — reach a block already being built.
   */
  @Test
  @DisplayName("the embedded certificate is a clone, never an alias of the context's own bytes")
  void theEmbeddedCertificateIsACloneNotAnAlias() {
    LeiosProducerService svc = serviceOnA();
    svc.enableDemoWire();
    byte[] rbX = rb(6);
    announceWithClosure(svc, rbX, 6000);
    svc.onDemoVotes(List.of(voteOf(P1, rbX, committeeOf(distA()))));

    byte[] first = svc.certifyFor(6015, rbX, 6000).orElseThrow();
    byte[] second = svc.certifyFor(6016, rbX, 6000).orElseThrow();
    assertNotSame(first, second, "each decision returns its own array");
    java.util.Arrays.fill(first, (byte) 0);
    byte[] third = svc.certifyFor(6017, rbX, 6000).orElseThrow();
    org.junit.jupiter.api.Assertions.assertArrayEquals(
        second, third, "mutating a handed-out cert must not corrupt the context's own bytes");
  }
}
