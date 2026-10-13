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
package com.zw3rk.bean.consensus.regression;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.consensus.runtime.LedgerStateTracker;
import com.zw3rk.bean.ledger.conway.Credential;
import com.zw3rk.bean.ledger.conway.LedgerPoint;
import com.zw3rk.bean.ledger.conway.LedgerState;
import com.zw3rk.bean.ledger.conway.SigmaFoldCensus;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.Test;

/**
 * Regression: a transaction body the σ fold cannot apply must be <b>counted</b>, not silently
 * swallowed — {@code LedgerStateTracker.applyTxBody}.
 *
 * <p><b>The defect.</b> The fold's failure path was:
 *
 * <pre>{@code
 * } catch (RuntimeException e) {
 *   System.err.println("ledger-state: skipping tx whose body failed to decode: " + e);
 * }
 * }</pre>
 *
 * <p>One stderr line, no counter, and then {@code commitBlock()} — so the block committed as if
 * complete and {@code currentPoint} advanced past the dropped body, which is never revisited. What
 * that body carried is therefore missing from σ <em>permanently</em>: a {@code stake_delegation}
 * never counts toward its pool; a {@code pool_registration} leaves the pool with no VRF key, so
 * {@code distributionOf} drops it and the node can never be VRF-elected for it; a {@code
 * pool_retirement} is never scheduled, so POOLREAP never clears its delegations; a de-registration
 * leaves a departed delegator counted forever; a withdrawal leaves the reward half of σ stale and
 * over-counted (#160); the inputs/outputs never move in the incremental stake, so σ's UTxO half
 * desynchronises from the UTxO sink (#159); and the fee never reaches the pot, under-paying every
 * pool at the next boundary.
 *
 * <p><b>Evidence this is not hypothetical.</b> {@code applyTxBody}'s own #173 javadoc records that
 * this exact catch <em>already</em> swallowed a real defect: the Leios EB layer diffuses standalone
 * transactions (a CBOR array), the fold assumed the bare-body map form, {@code decodeBody} threw
 * {@code "expected major type 5 but found major type 4"}, and the catch dropped <b>every</b>
 * EB-carried delegation and pool registration from σ. Nothing alarmed. The σ-6 POOLREAP defect
 * (fixed on master 872fb72fe) is the same failure class and was likewise found by reading upstream
 * Haskell rather than by any signal from the node — on mainnet the divergence took 9.5 days to
 * become visible, on preprod 8.9.
 *
 * <p><b>The fix under test.</b> The drop is still a drop — fail-closed would let one undecodable
 * payload wedge the follow, which is the outcome the WP9 closure-fetch fallback exists to avoid —
 * but it is now (a) unwound to a savepoint in the block's undo journal so it is genuinely
 * all-or-nothing rather than a committed half-application, and (b) counted into the {@link
 * SigmaFoldCensus} that the node's periodic status lines re-report for as long as it runs.
 *
 * <p><b>Reachability, established rather than assumed.</b> {@code ConwayBlockBody.decode} calls
 * {@code ConwayTx.decodeBody} on every ranking-block transaction. This file used to pin that path
 * as <em>fail-closed</em> — an RB body bean could not decode failed the whole block decode, {@code
 * applyDecodedBlock} rolled its frame back and rethrew, and the block was refused outright — on the
 * reasoning that fail-closed is correct for a ranking block. <b>That reasoning was wrong, and it
 * cost a live network.</b> On 2026-09-16 at 21:06:45Z the magic-164 producer met a ranking block at
 * slot 853600 carrying a Dijkstra {@code sub_transactions} body (key 23); the refusal escaped to
 * the reorg coordinator, which rolled the chain and every sink back to the parent and refetched the
 * same block — 490+ times, with the tip frozen at 853590 and the node out of consensus. The
 * identical payload had arrived two hours earlier inside an Endorser Block and cost nothing,
 * because that path had this catch. A bean-side decoder gap does not stop being a bean-side decoder
 * gap because the transaction arrived in a ranking block: refusing the block refuses a chain the
 * whole network accepted, and no amount of retrying changes bean's decoder. So {@code
 * ConwayBlockBody} CONTAINED a refused transaction to that one transaction and the fold counted it
 * here, until the owner ruled on 2026-10-13 that a transaction no era decoder reads refuses the
 * whole block ({@link #aRankingBlockThatCarriesAnUndecodableBodyIsRefused} pins that). The swallow
 * is additionally reached by every <b>Endorser-Block</b> body, whose raw bytes are not pre-decoded
 * (the #173 defect above, live on magic-164), and on the RB path by a failure in {@code
 * StakeDelegationCerts.fromTxBody} (a σ-only certificate decoder, independent of the transaction
 * decoder) or in the mutation itself — the σ-6 class: a divergence only the stake pipeline can
 * produce, and previously the only one nothing could see.
 *
 * <p>Everything below drives the <b>production path</b> ({@code applyBlock}), because the defect is
 * precisely that a block commits with a hole in it.
 */
final class Regression_sigma_fold_swallowed_tx_body_is_counted {

  private static byte[] filled(int n, int b) {
    byte[] a = new byte[n];
    Arrays.fill(a, (byte) b);
    return a;
  }

  /** transaction_body { 0: inputs, 1: [], 2: 0, 4: certificates [ (2, [0, staker], poolId) ] }. */
  private static byte[] delegationBody(byte[] staker, byte[] poolId) {
    return new CborWriter()
        .writeMapHeader(4)
        .writeUInt(0)
        .writeArrayHeader(0)
        .writeUInt(1) // outputs
        .writeArrayHeader(0)
        .writeUInt(2) // fee
        .writeUInt(0)
        .writeUInt(4)
        .writeArrayHeader(1)
        .writeArrayHeader(3)
        .writeUInt(2) // stake_delegation
        .writeArrayHeader(2)
        .writeUInt(0)
        .writeBytes(staker)
        .writeBytes(poolId)
        .toByteArray();
  }

  /**
   * A body the fold cannot decode: a bare CBOR uint. Not an array (so it is not taken for the
   * standalone-transaction wire form) and not a map, so {@code ConwayTx.decodeBody} throws — the
   * decode-phase failure the production catch used to swallow.
   */
  private static byte[] undecodableBody() {
    return new CborWriter().writeUInt(7).toByteArray();
  }

  private static LedgerPoint point(long slot) {
    return new LedgerPoint(slot, filled(32, (int) (slot & 0xFF)));
  }

  /**
   * (−) The defect: an Endorser-Block body the fold cannot apply must not leave σ short without
   * trace. The block still commits (liveness — see below), so the count is the ONLY thing that
   * distinguishes this node from one whose σ is the ledger's. This is the exact shape of the #173
   * defect: EB bodies reach the fold undecoded, so the catch fired for every one of them and every
   * EB-carried delegation and pool registration vanished from σ.
   */
  @Test
  void aDroppedTxBodyIsCountedIntoTheSigmaFoldCensus() {
    LedgerStateTracker t = new LedgerStateTracker();
    assertTrue(t.sigmaFoldCensus().clean(), "a fresh tracker has folded everything it was handed");

    t.applyBlock(point(100L), dijkstraBlock(100L, filled(32, 0xC0)), List.of(undecodableBody()));

    SigmaFoldCensus census = t.sigmaFoldCensus();
    assertEquals(1, census.total(), "the dropped transaction must be counted");
    assertEquals(1, census.dropped(), "a decode-phase failure mutated nothing — a clean drop");
    assertEquals(0, census.partial(), "nothing was half-applied");
    assertFalse(census.clean(), "the census must report this node's σ as diverged");
    assertFalse(
        t.sigmaDependentStateReady(), "leadership/admission must quarantine the divergent state");
  }

  /**
   * (−) The counter must render an alarm a periodic status loop can print. A stderr line at the
   * failure site scrolls away; the whole point of the census is that it does not.
   */
  @Test
  void aDroppedBodyProducesAnAlarmLineForThePeriodicStatusLoop() {
    LedgerStateTracker t = new LedgerStateTracker();
    assertNull(
        t.sigmaFoldCensus().alarmLine(), "a healthy node must add no noise to the status loop");

    t.applyBlock(point(100L), dijkstraBlock(100L, filled(32, 0xC0)), List.of(undecodableBody()));

    String alarm = t.sigmaFoldCensus().alarmLine();
    assertNotNull(alarm, "once σ has a hole the status loop must say so on every tick");
    assertTrue(alarm.contains("σ DIVERGENCE"), alarm);
    assertTrue(t.sigmaFoldCensus().statusLine().contains("1"), t.sigmaFoldCensus().statusLine());
  }

  /**
   * The other half of the boundary, <b>inverted by the magic-164 wedge of 2026-09-16</b>. This test
   * used to assert that an undecodable RANKING-block body failed closed: the block decode threw,
   * {@code applyDecodedBlock} rolled back and rethrew, and the block was refused. That is precisely
   * what took the producer out of consensus — the refusal escaped to {@code ReorgCoordinator},
   * which rolled the chain and every sink back and refetched the same block 490+ times while the
   * tip stayed frozen at slot 853590. Retrying cannot fix a bean-side decoder gap, and the network
   * had already accepted the block.
   *
   * <p>So the posture is now the EB path's: {@code ConwayBlockBody} contains the refusal to the one
   * transaction, the block <b>commits</b>, and the fold <b>counts</b> the transaction — which is
   * the honest report, because σ really is missing that transaction's effects. The count is what
   * keeps this from being a silent acceptance: it is monotone, so {@code
   * sigmaDependentStateReady()} stays false and every σ-dependent decision — leadership above all —
   * stays quarantined until a clean refold.
   */
  @Test
  void aRankingBlockThatCarriesAnUndecodableBodyIsRefused() {
    LedgerStateTracker t = new LedgerStateTracker();

    // Owner's ruling, 2026-10-13: a transaction no era decoder reads refuses the whole block, as
    // the Haskell node refuses it (a block body is decoded whole). Until then the block was
    // adopted, the transaction counted and forging vetoed.
    assertThrows(
        RuntimeException.class,
        () -> t.applyBlock(point(100L), dijkstraBlock(100L, filled(32, 0xC0), undecodableBody())));

    assertTrue(t.trackerPoint().isEmpty(), "a refused block is not adopted");
    SigmaFoldCensus census = t.sigmaFoldCensus();
    assertEquals(0, census.total(), "nothing was folded, so there is no σ hole to count");
    assertTrue(t.sigmaDependentStateReady(), "σ is exact at the parent");
  }

  /**
   * The ENFORCE posture still applies to a contained ranking-block transaction: a soak that would
   * rather stop at the first divergence than measure it gets the rollback-and-rethrow it asked for.
   * Default-off, so the live producer keeps the monitor behaviour pinned above.
   */
  @Test
  void enforcePostureStillRefusesAContainedRankingBlockTransaction() {
    LedgerStateTracker t = new LedgerStateTracker();
    t.setFoldFailureEnforce(true);

    assertThrows(
        RuntimeException.class,
        () -> t.applyBlock(point(100L), dijkstraBlock(100L, filled(32, 0xC0), undecodableBody())));

    assertEquals(
        0,
        t.sigmaFoldCensus().total(),
        "the block is refused at its decode, before the fold: there is nothing to count");
    assertTrue(t.trackerPoint().isEmpty(), "an enforced block must not commit");
  }

  /**
   * (+) A block that folds cleanly must leave the census clean — the counter is not a false alarm.
   */
  @Test
  void aFoldableBlockLeavesTheCensusClean() {
    LedgerStateTracker t = new LedgerStateTracker();
    byte[] staker = filled(28, 0xB1);
    byte[] poolId = filled(28, 0xAA);

    t.applyBlock(
        point(100L), dijkstraBlock(100L, filled(32, 0xC0), delegationBody(staker, poolId)));

    assertEquals(
        Optional.of(HexFormat.of().formatHex(poolId)),
        t.ledgerState().delegatedPool(Credential.keyHash(staker)),
        "the delegation must still fold exactly as before");
    assertTrue(t.sigmaFoldCensus().clean(), "a successful fold must not register a drop");
    assertTrue(t.sigmaDependentStateReady(), "a clean deterministic fold remains live");
    assertNull(t.sigmaFoldCensus().alarmLine());
  }

  /**
   * (+) Liveness is preserved, and the hole is attributed. The block must still <b>commit</b> and
   * its foldable transaction must fold. This is why the default posture is monitor rather than
   * fail-closed: a bean-side decoder gap at a hard fork would otherwise throw on a block the whole
   * network accepted, and the follower's rewind → refetch → rethrow loop would wedge every bean
   * node at once — the failure two days were spent undoing.
   */
  @Test
  void aBlockCommitsWithAHoleAndKeepsFoldingTheRest() {
    LedgerStateTracker t = new LedgerStateTracker();
    byte[] staker = filled(28, 0xB3);
    byte[] poolId = filled(28, 0xAC);

    t.applyBlock(
        point(100L),
        dijkstraBlock(100L, filled(32, 0xC0), delegationBody(staker, poolId)),
        List.of(undecodableBody()));

    assertEquals(
        Optional.of(HexFormat.of().formatHex(poolId)),
        t.ledgerState().delegatedPool(Credential.keyHash(staker)),
        "the fold must continue past a body it could not apply");
    assertEquals(
        Optional.of(100L),
        t.trackerPoint().map(LedgerPoint::slot),
        "the block must still commit — wedging the follow is the outcome we refuse");
    assertEquals(1, t.sigmaFoldCensus().total(), "exactly the one bad body is counted");
  }

  /**
   * An Endorser-Block-carried body is labelled separately (#167). A real EB tx is as load-bearing
   * for σ as an RB one, but the {@code --leios-wire demo} wire also diffuses synthetic payloads
   * that were never Conway transactions — so the label is what lets an operator tell "the demo wire
   * is noisy" from "we are dropping chain transactions".
   */
  @Test
  void anUndecodableEndorserBlockBodyIsCountedAndLabelledSeparately() {
    LedgerStateTracker t = new LedgerStateTracker();

    t.applyBlock(point(100L), dijkstraBlock(100L, filled(32, 0xC0)), List.of(undecodableBody()));

    assertEquals(1, t.sigmaFoldCensus().total());
    assertTrue(
        t.sigmaFoldCensus().lastReason().startsWith("EB tx"), t.sigmaFoldCensus().lastReason());
  }

  /**
   * The ENFORCE half of the monitor/enforce split (Gate B's house pattern), off by default: a soak
   * that would rather stop at the first divergence than measure it flips the posture and the fold
   * rethrows, so {@code applyDecodedBlock} rolls the block's frame back and the follow rewinds
   * instead of carrying a known-divergent σ. The drop is counted in both postures, so the census is
   * never incomplete.
   */
  @Test
  void enforcePostureRefusesTheBlockAndStillCounts() {
    LedgerStateTracker t = new LedgerStateTracker();
    t.setFoldFailureEnforce(true);

    assertThrows(
        RuntimeException.class,
        () ->
            t.applyBlock(
                point(100L), dijkstraBlock(100L, filled(32, 0xC0)), List.of(undecodableBody())));

    assertEquals(1, t.sigmaFoldCensus().total(), "enforce must count before it throws");
    assertTrue(
        t.trackerPoint().isEmpty(), "an enforced block must not commit — the follow rewinds to it");
  }

  /**
   * …but ENFORCE is a <b>local verdict</b>, and a local verdict must not refuse a closure a network
   * quorum has certified. {@code applyCertifiedBlock} is the "the certificate wins" entry point
   * ({@code EbFoldingBlockSink#foldOnCertificate}): the same fold, minus the rethrow.
   *
   * <p>Left in force here, ENFORCE did worse than the silent divergence that fix removed. The UTxO
   * sink skips an entry it cannot decode while this sink refuses the whole block; the composite
   * rolls back, the follower is re-presented the same CertRB, and it crash/reconnect loops for
   * ever — a wedged producer instead of a drifting one. So the census counts the σ hole and the
   * block STAYS applied.
   */
  @Test
  void enforceMustNotRefuseAQuorumCertifiedClosure() {
    LedgerStateTracker t = new LedgerStateTracker();
    t.setFoldFailureEnforce(true);

    t.applyCertifiedBlock(
        point(100L), dijkstraBlock(100L, filled(32, 0xC0)), List.of(undecodableBody()));

    assertEquals(1, t.sigmaFoldCensus().total(), "the σ hole is counted, exactly as in monitor");
    assertEquals(
        100L,
        t.trackerPoint().orElseThrow().slot(),
        "the certified block must COMMIT — a rollback here is the crash/reconnect loop");
  }

  /**
   * The census lives on the {@link LedgerState}, not the tracker, so the boot replay ({@code
   * MultiEraStakingReplay}, which folds into the very same state) and the live follow fold
   * contribute to <b>one</b> running total: a σ hole punched during boot is still on the node's
   * status lines hours later.
   */
  @Test
  void theCensusIsSharedWithTheStateSoBootReplayDropsStayVisible() {
    LedgerState shared = new LedgerState();
    LedgerStateTracker t = new LedgerStateTracker(shared);

    shared.sigmaFoldCensus().recordDropped("staking-replay tx: boot-time drop");
    t.applyBlock(point(100L), dijkstraBlock(100L, filled(32, 0xC0)), List.of(undecodableBody()));

    assertEquals(
        2,
        t.sigmaFoldCensus().total(),
        "the live tracker must report the boot replay's drops as well as its own");
  }

  /**
   * Build a Dijkstra (Leios) ranking block — HFC block arm 8 — wrapping the given raw tx bodies: a
   * 10-field Praos {@code header_body} plus the four Conway body segments and two Leios {@code
   * StrictMaybe} (null) cert segments. Mirrors {@code LedgerStateTrackerTest.dijkstraBlock}.
   */
  private static byte[] dijkstraBlock(long slot, byte[] issuerVkey, byte[]... txBodies) {
    byte[] header =
        new CborWriter()
            .writeArrayHeader(2) // header = [header_body, body_signature]
            .writeArrayHeader(10) // header_body (10-field Praos layout, shared with Conway)
            .writeUInt(1) // 0 block_number
            .writeUInt(slot) // 1 slot
            .writeNull() // 2 prev_hash
            .writeBytes(issuerVkey) // 3 issuer_vkey
            .writeBytes(filled(32, 0x22)) // 4 vrf_vkey
            .writeArrayHeader(2)
            .writeBytes(filled(64, 0x33)) // 5 vrf_cert = [output, proof]
            .writeBytes(filled(80, 0x44))
            .writeUInt(0) // 6 block_body_size
            .writeBytes(filled(32, 0x00)) // 7 block_body_hash
            .writeArrayHeader(4)
            .writeBytes(filled(32, 0x55))
            .writeUInt(0) // 8 operational_cert = [hot_vkey, counter, kes_period, sigma]
            .writeUInt(0)
            .writeBytes(filled(64, 0x66))
            .writeArrayHeader(2)
            .writeUInt(9)
            .writeUInt(0) // 9 protocol_version = [major, minor]
            .writeBytes(filled(448, 0x77)) // body_signature (kes_signature)
            .toByteArray();
    CborWriter txSeg = new CborWriter().writeArrayHeader(txBodies.length);
    for (byte[] b : txBodies) {
      txSeg.writeEncoded(b);
    }
    // transaction_witness_sets: one empty witness set per body (b == w, D-BVEC).
    CborWriter witSeg = new CborWriter().writeArrayHeader(txBodies.length);
    for (int i = 0; i < txBodies.length; i++) {
      witSeg.writeMapHeader(0);
    }
    byte[] emptyArray = new CborWriter().writeArrayHeader(0).toByteArray();
    byte[] emptyMap = new CborWriter().writeMapHeader(0).toByteArray();
    return new CborWriter()
        .writeArrayHeader(2)
        .writeUInt(8) // Dijkstra cardanoBlock union arm
        .writeArrayHeader(7) // header + six segregated-witness body segments
        .writeEncoded(header)
        .writeEncoded(txSeg.toByteArray()) // 0 transaction_bodies
        .writeEncoded(witSeg.toByteArray()) // 1 transaction_witness_sets
        .writeEncoded(emptyMap) // 2 auxiliary_data_set
        .writeEncoded(emptyArray) // 3 invalid_transactions
        .writeNull() // 4 leios_cert (StrictMaybe = null)
        .writeNull() // 5 peras_cert (StrictMaybe = null)
        .toByteArray();
  }
}
