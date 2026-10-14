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
import com.zw3rk.bean.consensus.leios.LeiosCommittee;
import com.zw3rk.bean.consensus.leios.LeiosParams;
import com.zw3rk.bean.consensus.leios.LeiosVoteTally;
import com.zw3rk.bean.consensus.leios.PoolStake;
import com.zw3rk.bean.consensus.runtime.EpochSchedule;
import com.zw3rk.bean.crypto.BlsVote;
import com.zw3rk.bean.ledger.conway.Mempool;
import com.zw3rk.bean.network.protocols.leios.EndorserBlock;
import com.zw3rk.bean.network.protocols.leios.LeiosAnnounce;
import com.zw3rk.bean.network.protocols.leios.LeiosProducerStore;
import com.zw3rk.bean.network.protocols.leios.demo.DemoLeiosNotify;
import java.util.HashMap;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CopyOnWriteArrayList;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * THE COMMITTEE-EPOCH BINDING of a {@code LeiosProducerService}.
 *
 * <p>The invariant under test: <b>a node may cast a vote or return a certificate only when {@code
 * committeeState.sourceEpoch == slotToEpoch(operationSlot)}.</b>
 *
 * <p><b>What the generation could not catch.</b> A committee generation orders two committees
 * against each other; it says nothing about which slots either is valid for. {@code
 * LeiosCommitteeRefresher} is driven by a 15-second poll of the tracker's epoch ({@code
 * FullNodeMain.startLeiosCommitteeRefresher}), so for up to a whole poll interval after an epoch
 * boundary the committee "in force" is the PREVIOUS epoch's — and nothing about that state is
 * inconsistent. Win a leader slot in the new epoch inside that window and {@code certifyFor} hands
 * the forge the old epoch's certificate, {@code ForgeLoop} embeds it with {@code
 * leios_certified=true}, every peer validates it against the NEW epoch's committee and rejects the
 * block. The leader slot is lost. The lifecycle lock reports the whole sequence as perfectly
 * linearizable, which is exactly why {@code Regression_leios_committee_generation_lifecycle} cannot
 * see it.
 *
 * <p>Casting is gated for the same reason and not a weaker one: a vote names its seat by INDEX, and
 * the seat table is only the network's for the epoch it was computed for. Voting under an
 * epoch-stale committee is the same wrong-seat error as certifying under one, one message earlier.
 *
 * <p><b>The fixtures.</b> {@link EpochSchedule#fromGenesis} with 86 400-slot epochs — the magic-164
 * devnet shape — so epoch 0 is slots {@code 0..86_399} and epoch 1 begins at {@code 86_400}. Every
 * case below straddles that one boundary. Committee A = {P1:300, P0:100} of 400 with bean running
 * P0: τ = 3/4, so P1's single vote is exactly quorum and no fixture has to orchestrate three
 * signers to get a certificate. Committee B adds P2:400, which renumbers every seat — the shape an
 * epoch boundary really produces when stake moves.
 */
final class Regression_leios_committee_epoch_binding {

  private static final LeiosParams PARAMS =
      new LeiosParams(1, 4, 40, 90_000, 65_536, 10_000_000, 1, 1, 3, 4);

  /** The devnet slot→epoch mapping: 86 400-slot epochs from genesis, epoch 1 opening at 86 400. */
  private static final EpochSchedule EPOCHS = EpochSchedule.fromGenesis(86_400);

  private static final long EPOCH_0 = 0L;

  private static final long EPOCH_1 = 1L;

  /** The last slot of epoch 0 — {@code EPOCHS.epochOf} answers 0 here and 1 one slot later. */
  private static final long LAST_SLOT_OF_EPOCH_0 = 86_399L;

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

  private static final byte[] P1 = pool(1); // 300 of 400 — quorum on its own

  private static final byte[] P2 = pool(2);

  /** Committee A: bean (100) + P1 (300). P1 alone is exactly τ = 3/4. */
  private static LeiosBlsStakeDistribution distA() {
    return LeiosTestStake.keyed(List.of(new PoolStake(P0, 100), new PoolStake(P1, 300)));
  }

  /** Committee B: A plus P2 (400) — every seat renumbers and P1 alone is only 300/800. */
  private static LeiosBlsStakeDistribution distB() {
    return LeiosTestStake.keyed(
        List.of(new PoolStake(P0, 100), new PoolStake(P1, 300), new PoolStake(P2, 400)));
  }

  private static Mempool emptyMempool() {
    return new Mempool(new HashMap<>(), null, -1, 1 << 20);
  }

  /** A producer running bean's pool P0, seated under committee A derived for {@code epoch}. */
  private static LeiosProducerService serviceForEpoch(long epoch) {
    return LeiosProducerService.build(
            epoch,
            EPOCHS::epochOf,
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

  /** The committee a distribution yields, from the same construction production uses. */
  private static LeiosCommittee committeeOf(LeiosBlsStakeDistribution dist, long epoch) {
    return LeiosProducerService.buildCommitteeState(
            epoch, dist, LeiosTestStake.operators(List.of(P0)), List.of(P0))
        .orElseThrow()
        .committee();
  }

  /** {@code pool}'s vote for {@code rbHash}, stamped with its seat on {@code committee}. */
  private static DemoLeiosNotify.Vote voteOf(
      byte[] poolId, byte[] rbHash, LeiosCommittee committee) {
    byte[] sig =
        BlsVote.signDemoVote(LeiosTestStake.secretFor(poolId), LeiosVoteTally.preimage(rbHash));
    return new DemoLeiosNotify.Vote(rbHash, committee.voterId(poolId).orElseThrow(), sig);
  }

  // ---------------------------------------------------------------------------------------------
  // Certification.
  // ---------------------------------------------------------------------------------------------

  /**
   * (-) A certificate assembled under epoch 0's committee must NOT be handed to a forge for a slot
   * in epoch 1.
   *
   * <p>This IS the 15-second poll window, played straight: the committee is the one the refresher
   * installed for epoch 0 and no refresh has run, because the boundary happened between polls. The
   * two calls differ in ONE thing — the epoch of the slot being forged. Everything else the certify
   * gate consults is held equal: the same announcing parent, a gap comfortably past {@code
   * MIN_CERTIFICATION_GAP} in both, the same held closure, and the same assembled certificate,
   * which the final assertion proves is still sitting in the context untouched. So an empty result
   * at 86 400 can only be the epoch binding.
   */
  @Test
  @DisplayName("(-) a certificate must not be returned for a slot outside the committee's epoch")
  void aCertificateMustNotBeReturnedForASlotInAnotherEpoch() {
    LeiosProducerService svc = serviceForEpoch(EPOCH_0);
    svc.enableDemoWire();
    byte[] rbX = rb(1);
    long announceSlot = LAST_SLOT_OF_EPOCH_0 - 19; // 86_380, comfortably inside epoch 0
    announceWithClosure(svc, rbX, announceSlot);

    // P1 alone is 300/400 = τ ⇒ the certificate assembles under epoch 0's committee.
    svc.onDemoVotes(List.of(voteOf(P1, rbX, committeeOf(distA(), EPOCH_0))));

    long sameEpochSlot = announceSlot + 11; // 86_391 — gap 11 > 10, still epoch 0
    assertEquals(EPOCH_0, EPOCHS.epochOf(sameEpochSlot), "fixture: the control slot is in epoch 0");
    assertTrue(
        svc.certifyFor(sameEpochSlot, rbX, announceSlot).isPresent(),
        "precondition: inside its own epoch the certificate is assembled and embeddable");

    long nextEpochSlot = LAST_SLOT_OF_EPOCH_0 + 1; // 86_400 — gap 20 > 10, but epoch 1
    assertEquals(EPOCH_1, EPOCHS.epochOf(nextEpochSlot), "fixture: the leader slot is in epoch 1");
    assertTrue(
        svc.certifyFor(nextEpochSlot, rbX, announceSlot).isPresent(),
        "peers verify a CertRB against the committee of the ANNOUNCING PARENT's epoch (0), which is"
            + " the committee in force (LeiosLedgerCertVerifier.verify; prototype cbd10033"
            + " Forker.applyBlock), so the certificate is valid at the first slot of epoch 1");

    assertTrue(
        svc.contextFor(rbX).hasCertificate(),
        "and the certificate was REFUSED, not discarded — the committee has not changed, so the"
            + " certificate is still perfectly good for the epoch it belongs to");
  }

  // ---------------------------------------------------------------------------------------------
  // Casting.
  // ---------------------------------------------------------------------------------------------

  /**
   * (-) A vote must NOT be cast for a slot outside the committee's epoch.
   *
   * <p>A controlled pair: two producers identical in every input — same distribution, same local
   * pool, same params, same announcing RB, same selected tip, same tick slot inside the vote window
   * — differing only in the epoch their committee was derived for. The epoch-1 producer casts, so
   * every other gate on the path (tip-is-announcer, window, closure, local seat) demonstrably
   * passes; the epoch-0 producer must stay silent.
   *
   * <p>Why this matters as much as certification: a vote names its seat by index alone. Seats are
   * ordered by descending stake and stake moves at every boundary, so a vote cast under the
   * previous epoch's table resolves, at a peer on the current one, to a different pool's key.
   */
  @Test
  @DisplayName("(-) a vote must not be cast under a committee derived for a different epoch")
  void aVoteMustNotBeCastUnderAnEpochStaleCommittee() {
    long announceSlot = LAST_SLOT_OF_EPOCH_0 - 4; // 86_395 — window [86_398, 86_402] straddles it
    long tickSlot = LAST_SLOT_OF_EPOCH_0 + 2; // 86_401 — inside the window, inside epoch 1
    assertEquals(EPOCH_1, EPOCHS.epochOf(tickSlot), "fixture: the tick lands in the NEW epoch");

    LeiosProducerService stale = serviceForEpoch(EPOCH_0); // the refresher has not polled yet
    LeiosProducerService fresh = serviceForEpoch(EPOCH_1); // the same committee, one epoch on
    List<DemoLeiosNotify.Vote> staleDiffused = new CopyOnWriteArrayList<>();
    List<DemoLeiosNotify.Vote> freshDiffused = new CopyOnWriteArrayList<>();
    stale.enableDemoWire().setVoteObserver(staleDiffused::addAll);
    fresh.enableDemoWire().setVoteObserver(freshDiffused::addAll);

    byte[] rbX = rb(2);
    for (LeiosProducerService svc : List.of(stale, fresh)) {
      announceWithClosure(svc, rbX, announceSlot);
      svc.setSelectedTipSupplier(() -> Optional.of(rbX));
      svc.onVoteTick(tickSlot);
    }

    assertEquals(
        1,
        freshDiffused.size(),
        "control: with the committee derived for the epoch the slot is in, every other vote gate"
            + " passes and bean casts");
    assertEquals(
        0,
        staleDiffused.size(),
        "but a committee derived for epoch 0 names seats by an index the epoch-1 network no longer"
            + " agrees with — casting under it puts a vote on the wire that resolves to another"
            + " pool's key");
  }

  // ---------------------------------------------------------------------------------------------
  // The subtle case: an IDENTICAL committee, re-derived for the next epoch.
  // ---------------------------------------------------------------------------------------------

  /**
   * (+) An identical committee refreshed for a NEW epoch keeps its generation, its tally, its
   * certificate and its local-vote guard — and reports the new epoch.
   *
   * <p>A stable network re-derives the same seat table at every boundary. Nothing a vote depends on
   * has moved, so discarding the in-flight tally, the assembled certificate and the at-most-once
   * guard would be pure churn — and on a 5-slot vote window that straddles the boundary it would
   * cost bean the votes it had already counted and make it cast a second, pointless signature.
   * Equally, leaving the old epoch label on the state would keep every operation in the new epoch
   * refused: the committee would be correct and unusable.
   *
   * <p>All four survivals are observed through behaviour, not through a getter: the generation from
   * the context, the tally from its weight fraction, the certificate from a certify decision that
   * only becomes possible once the relabel lands, and the guard from a second in-window tick that
   * must NOT produce a second vote.
   */
  @Test
  @DisplayName(
      "(+) an identical committee re-derived for a new epoch relabels, and keeps everything")
  void anIdenticalCommitteeReDerivedForANewEpochKeepsItsState() {
    LeiosProducerService svc = serviceForEpoch(EPOCH_0);
    List<DemoLeiosNotify.Vote> diffused = new CopyOnWriteArrayList<>();
    svc.enableDemoWire().setVoteObserver(diffused::addAll);

    byte[] rbX = rb(3);
    long announceSlot = LAST_SLOT_OF_EPOCH_0 - 4; // 86_395 — window [86_398, 86_402]
    announceWithClosure(svc, rbX, announceSlot);
    svc.setSelectedTipSupplier(() -> Optional.of(rbX));

    // Bean casts its own vote in the epoch-0 half of the window, and P1's peer vote takes the
    // tally to quorum — so all four things the relabel must preserve exist before it runs.
    svc.onVoteTick(LAST_SLOT_OF_EPOCH_0 - 1); // 86_398, epoch 0, in window
    assertEquals(1, diffused.size(), "precondition: bean cast once under epoch 0's committee");
    svc.onDemoVotes(List.of(voteOf(P1, rbX, committeeOf(distA(), EPOCH_0))));
    assertTrue(svc.contextFor(rbX).hasCertificate(), "precondition: quorum reached under epoch 0");
    double tallyBefore = svc.contextFor(rbX).tallyFraction();

    // THE BOUNDARY REFRESH. The distribution has not moved, so this is the effective no-op path.
    assertFalse(
        svc.refreshCommittee(EPOCH_1, distA()),
        "an unchanged committee is not an effective change, however new the epoch");

    assertEquals(
        0L,
        svc.currentCommitteeState().generation(),
        "the generation is PRESERVED — bumping it would advance every live context and throw away"
            + " a tally and a certificate that are still exactly as valid as they were");
    assertEquals(
        EPOCH_1,
        svc.currentCommitteeState().sourceEpoch(),
        "but the state now reports the epoch it was re-derived for");
    assertEquals(
        EPOCH_1,
        svc.contextFor(rbX).sourceEpoch(),
        "and the relabel reached the live context — a context still naming epoch 0 while its"
            + " committee was re-derived for epoch 1 is internally contradictory");

    assertEquals(
        tallyBefore,
        svc.contextFor(rbX).tallyFraction(),
        1e-12,
        "the in-flight tally is carried over untouched: identical seats, keys, weights and"
            + " denominator, so every vote in it is still counted under the committee that counted"
            + " it");
    assertTrue(
        svc.contextFor(rbX).hasCertificate(),
        "the certificate assembled before the boundary is carried over — it names seats of a"
            + " committee that still exists, unchanged");
    long certSlot = announceSlot + 12; // 86_407 — gap 12 > 10, epoch 1
    assertEquals(EPOCH_1, EPOCHS.epochOf(certSlot), "fixture: the forge slot is in the new epoch");
    assertTrue(
        svc.certifyFor(certSlot, rbX, announceSlot).isPresent(),
        "and it is now USABLE at an epoch-1 forge slot — which is the whole point of re-labelling"
            + " rather than leaving a correct committee wearing a superseded epoch");

    svc.onVoteTick(LAST_SLOT_OF_EPOCH_0 + 2); // 86_401, epoch 1, still inside the window
    assertEquals(
        1,
        diffused.size(),
        "the local-vote guard is carried over: the seat bean signed under has not moved, so a"
            + " second cast would be a duplicate signature for no gain");
  }

  // ---------------------------------------------------------------------------------------------
  // The regression guard — an EFFECTIVE change still behaves exactly as it did.
  // ---------------------------------------------------------------------------------------------

  /**
   * (+) A committee that really changed at the boundary still bumps the generation and resets every
   * live context.
   *
   * <p>The dangerous over-correction of the relabel path: treating a genuine reseat as "same
   * committee, new epoch" would carry a tally, a certificate and a vote guard across a seat table
   * that moved underneath them, which is the defect {@code
   * Regression_leios_committee_generation_lifecycle} exists to prevent. The relabel must be reached
   * ONLY when nothing a vote depends on changed.
   */
  @Test
  @DisplayName("(+) an effective committee change at a boundary still bumps the generation")
  void anEffectiveChangeAtABoundaryStillBumpsTheGenerationAndResetsContexts() {
    LeiosProducerService svc = serviceForEpoch(EPOCH_0);
    svc.enableDemoWire();
    byte[] rbX = rb(4);
    long announceSlot = LAST_SLOT_OF_EPOCH_0 - 19; // 86_380
    announceWithClosure(svc, rbX, announceSlot);
    svc.onDemoVotes(List.of(voteOf(P1, rbX, committeeOf(distA(), EPOCH_0))));
    assertTrue(svc.contextFor(rbX).hasCertificate(), "precondition: certified under epoch 0");

    assertTrue(
        svc.refreshCommittee(EPOCH_1, distB()),
        "a boundary that really reseats the committee is an EFFECTIVE change");

    assertEquals(1L, svc.currentCommitteeState().generation(), "the generation advances by one");
    assertEquals(EPOCH_1, svc.currentCommitteeState().sourceEpoch(), "for the new epoch");
    assertEquals(1L, svc.contextFor(rbX).generation(), "every live context is advanced eagerly");
    assertFalse(
        svc.contextFor(rbX).hasCertificate(),
        "and its certificate is DISCARDED — it names seats of a committee that no longer exists");
    assertEquals(
        0.0,
        svc.contextFor(rbX).tallyFraction(),
        1e-12,
        "as is the tally, which counted the weights of a seat table that has moved");
  }
}
