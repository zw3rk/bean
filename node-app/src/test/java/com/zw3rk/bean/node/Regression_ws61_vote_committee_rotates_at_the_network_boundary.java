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
package com.zw3rk.bean.node;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.consensus.leios.CastVote;
import com.zw3rk.bean.consensus.leios.LeiosBlsStake;
import com.zw3rk.bean.consensus.leios.LeiosBlsStakeDistribution;
import com.zw3rk.bean.consensus.leios.LeiosParams;
import com.zw3rk.bean.consensus.leios.LeiosVoteTally;
import com.zw3rk.bean.consensus.runtime.LedgerStateTracker;
import com.zw3rk.bean.crypto.BlsVote;
import com.zw3rk.bean.ledger.conway.Credential;
import com.zw3rk.bean.ledger.conway.LedgerState;
import com.zw3rk.bean.ledger.conway.LeiosPrototype;
import com.zw3rk.bean.ledger.conway.Mempool;
import com.zw3rk.bean.ledger.conway.PoolDistribution;
import com.zw3rk.bean.ledger.conway.PoolParameters;
import com.zw3rk.bean.ledger.conway.Ratio;
import com.zw3rk.bean.ledger.conway.StakeDelegationCerts.PoolDelegation;
import com.zw3rk.bean.ledger.conway.StakeDelegationCerts.PoolRegistration;
import com.zw3rk.bean.ledger.conway.StakeDelegationCerts.TxStakeCerts;
import com.zw3rk.bean.ledger.conway.StakeSnapshot;
import com.zw3rk.bean.ledger.conway.Transaction;
import com.zw3rk.bean.network.protocols.leios.EndorserBlock;
import com.zw3rk.bean.network.protocols.leios.LeiosAnnounce;
import com.zw3rk.bean.network.protocols.leios.LeiosProducerStore;
import com.zw3rk.bean.network.protocols.leios.demo.DemoLeiosNotify;
import com.zw3rk.bean.node.leios.LeiosCommitteeRefresher;
import com.zw3rk.bean.node.leios.LeiosLedgerCertVerifier;
import com.zw3rk.bean.node.leios.LeiosProducerService;
import java.math.BigInteger;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CopyOnWriteArrayList;
import org.junit.jupiter.api.Test;

/**
 * WS61 (VOTE-COMMITTEE-LIVE-KEYS, end to end): a {@code leios_key} rotated in the middle of epoch
 * {@code N} must not change the key a VOTE seat holds until the network seats it, at {@code N+2} —
 * and then it must change. Driven through real epoch boundaries ({@link LedgerState#tickEpoch}),
 * the production committee join ({@link LeiosBootWiring#leiosW32Distribution}) and the production
 * refresher ({@link LeiosCommitteeRefresher}), with bean's own vote checked against the committee
 * bean verifies certificates against.
 *
 * <p>Upstream (ouroboros-consensus {@code 27fa649f}, cardano-ledger {@code d93c6546}):
 *
 * <ul>
 *   <li>One committee. {@code getLeiosCommittee} reads {@code
 *       esSnapshots.ssStakeSet.ssLeiosCommittee} ({@code Shelley/Ledger/Ledger.hs:1038-1044}) to
 *       find the node's own seats ({@code LeiosVoting.hs:344-353}), to tally incoming votes ({@code
 *       NodeKernel.hs:798-803}) and to check certificates ({@code Forker.hs:630}).
 *   <li>Seat keys are the ones frozen into the mark. {@code mkSetSnapShot} seats the committee from
 *       the mark's {@code spssBlsKey} ({@code SnapShots.hs:506-516}, {@code :600-605}); SNAP copies
 *       {@code spsBlsKey} into it ({@code SnapShots.hs:237}).
 *   <li>A re-registration in {@code N} is staged in {@code psFutureStakePoolParams} ({@code
 *       Dijkstra/Rules/Pool.hs:184-189}), activated by POOLREAP at the boundary into {@code N+1}
 *       ({@code Shelley/Rules/PoolReap.hs:151-166}), which runs before SNAP ({@code
 *       Dijkstra/Rules/Epoch.hs:168-170}, {@code :233-239}); that mark becomes the set at the
 *       boundary into {@code N+2} ({@code Dijkstra/Rules/Snap.hs:120-123}).
 * </ul>
 *
 * <p>The scenario: bean's pool {@code A} registers {@code K1} in 300; the ledger crosses 301 and
 * 302 on its own snapshots; in 302 {@code A} rotates to {@code K2}. The network seats {@code K1}
 * for 302 and 303 and {@code K2} from 304. The operator holds the keys the runbook says to hold.
 *
 * <p>Why 303 matters: since re-registrations are staged until POOLREAP (WS40), the LIVE
 * registration still says {@code K1} in 302, so a live-key join passes every 302 check — including
 * the rotation cases of {@code Regression_vote_committee_frozen_keys}, which seed 302 directly. The
 * live join first differs from the network in 303, after POOLREAP has activated {@code K2} but
 * before that mark is the set. Each test here fails in 303 when {@code leiosW32Distribution} joins
 * {@code currentPoolParametersOf} again.
 */
final class Regression_ws61_vote_committee_rotates_at_the_network_boundary {

  private static final HexFormat HEX = HexFormat.of();
  private static final byte[] A = filled(28, 0xA1); // bean's pool
  private static final byte[] B = filled(28, 0xB2); // a remote pool
  private static final BigInteger K1 = sk(1);
  private static final BigInteger K2 = sk(2);
  private static final BigInteger KB = sk(3);

  /** magic-164's maxKeyAge: nothing expires here. */
  private static final long MAX_KEY_AGE = 374;

  /** Every pool seated under either generation: σ_c = 1, committee size 10. */
  private static final LeiosParams PARAMS =
      new LeiosParams(
          1, 4, 40, 90_000, 65_536, 10_000_000, 1, 1, 3, 4, 10, LeiosParams.MIN_CERTIFICATION_GAP);

  private static final long SLOTS_PER_EPOCH = 1_000;

  private static byte[] filled(int n, int b) {
    byte[] a = new byte[n];
    Arrays.fill(a, (byte) b);
    return a;
  }

  private static BigInteger sk(int seed) {
    byte[] ikm = new byte[32];
    ikm[31] = (byte) seed;
    ikm[0] = (byte) (seed * 13 + 7);
    return BlsVote.secretKeyFromIetfKeygen(ikm);
  }

  private static Credential key(int b) {
    return Credential.keyHash(filled(28, b));
  }

  private static PoolParameters params(BigInteger leiosKey, int rewardByte) {
    return new PoolParameters(1_000L, 340L, Ratio.of(1, 50), key(rewardByte), List.of())
        .withLeiosKey(
            Optional.of(
                PoolParameters.encodeLeiosKey(
                    BlsVote.publicKey(leiosKey), BlsVote.possessionProof(leiosKey, BlsVote.PopDst.SIGNING_SUITE))));
  }

  private static TxStakeCerts registerPool(byte[] pool, int vrfByte, PoolParameters p) {
    return new TxStakeCerts(
        List.of(),
        List.of(),
        List.of(),
        List.of(new PoolRegistration(pool, filled(32, vrfByte), p)),
        List.of());
  }

  private static byte[] baseAddress(int stakeByte) {
    byte[] a = new byte[57];
    a[0] = 0x00;
    Arrays.fill(a, 1, 29, (byte) 0x11);
    Arrays.fill(a, 29, 57, (byte) stakeByte);
    return a;
  }

  private static Transaction produce(int txByte, int stakeByte, long coin) {
    return new Transaction(
        filled(32, txByte),
        List.of(),
        List.of(new Transaction.Output(baseAddress(stakeByte), Transaction.Value.ada(coin))),
        0L);
  }

  /** The ledger in 302 on its own snapshots, then {@code A}'s rotation to {@code K2} in 302. */
  private static LedgerState rotatedIn302() {
    LedgerState s = new LedgerState();
    // W42: tickEpoch runs Dijkstra's EPOCH order (POOLREAP -> SNAP) and applyStakeCerts stamps
    // w42BlsStamps consistently with the frozen key lookup.
    s.setLeiosPrototype(LeiosPrototype.W42);
    StakeSnapshot empty = new StakeSnapshot(Map.of(), Map.of(), Map.of(), Map.of());
    s.seedSnapshots(empty, empty, empty, 300);
    s.applyStakeCerts(registerPool(A, 0xEA, params(K1, 0x91)));
    s.applyStakeCerts(registerPool(B, 0xEB, params(KB, 0x92)));
    s.applyStakeCerts(
        new TxStakeCerts(
            List.of(), List.of(key(0xD1), key(0xD2)), List.of(), List.of(), List.of()));
    s.applyStakeCerts(
        new TxStakeCerts(
            List.of(new PoolDelegation(key(0xD1), A), new PoolDelegation(key(0xD2), B)),
            List.of(),
            List.of(),
            List.of(),
            List.of()));
    s.applyTransaction(produce(0x31, 0xD1, 1_000L));
    s.applyTransaction(produce(0x32, 0xD2, 3_000L));
    s.tickEpoch(); // → 301: the mark carries K1
    s.tickEpoch(); // → 302: set = that mark
    s.applyStakeCerts(registerPool(A, 0xEA, params(K2, 0x91))); // the rotation, mid-302
    return s;
  }

  private static LeiosBlsStakeDistribution voteCommittee(LedgerStateTracker t) {
    long epoch = t.currentEpoch();
    PoolDistribution pd = t.poolDistributionForEpoch(epoch).orElseThrow();
    return LeiosBootWiring.leiosW32Distribution(t, pd, epoch, MAX_KEY_AGE, null).orElseThrow();
  }

  private static LeiosBlsStakeDistribution certCommittee(LedgerStateTracker t) {
    long epoch = t.currentEpoch();
    PoolDistribution pd = t.poolDistributionForEpoch(epoch).orElseThrow();
    return LeiosBootWiring.leiosCertCommitteeDistribution(t, pd, epoch, MAX_KEY_AGE, null)
        .orElseThrow();
  }

  private static byte[] seatKeyOf(LeiosBlsStakeDistribution d, byte[] pool) {
    LeiosBlsStake e =
        d.entries().stream().filter(x -> Arrays.equals(x.poolId(), pool)).findFirst().orElseThrow();
    assertTrue(e.hasRegisteredKey(), "the seat is keyed");
    return e.blsPublicKey();
  }

  /** The certificate committee of the ledger's epoch, wired as {@code ledgerCertVerifier} does. */
  private static LeiosLedgerCertVerifier.EpochCommittee certificateCommittee(LedgerStateTracker t) {
    return LeiosLedgerCertVerifier.fromLedger(
            t::currentEpoch,
            epoch ->
                t.poolDistributionForEpoch(epoch)
                    .flatMap(
                        pd ->
                            LeiosBootWiring.leiosCertCommitteeDistribution(
                                t, pd, epoch, MAX_KEY_AGE, null)),
            epoch -> PARAMS,
            LeiosPrototype.active())
        .apply(t.currentEpoch())
        .orElseThrow();
  }

  /** bean's producer, booted in 302 and refreshed each epoch by the production refresher. */
  private static final class Producer {
    final LedgerStateTracker tracker;
    final LeiosProducerService svc;
    final LeiosCommitteeRefresher refresher;
    final List<DemoLeiosNotify.Vote> diffused = new CopyOnWriteArrayList<>();
    Optional<byte[]> tip = Optional.empty();

    Producer(LedgerStateTracker tracker, List<BigInteger> operatorKeysForA) {
      this.tracker = tracker;
      long epoch = tracker.currentEpoch();
      svc =
          LeiosProducerService.build(
                  epoch,
                  slot -> slot / SLOTS_PER_EPOCH,
                  voteCommittee(tracker),
                  Map.of(HEX.formatHex(A), operatorKeysForA),
                  List.of(A),
                  LeiosProducerService.seatingParamsFor(e -> PARAMS, epoch),
                  new Mempool(new HashMap<>(), null, -1, 1 << 20),
                  new LeiosProducerStore())
              .orElseThrow();
      svc.setSelectedTipSupplier(() -> tip);
      svc.enableDemoWire().setVoteObserver(diffused::addAll);
      refresher = new LeiosCommitteeRefresher(svc);
      refresh();
    }

    /** One poll of {@code LeiosBootWiring.startLeiosCommitteeRefresher}. */
    void refresh() {
      long epoch = tracker.currentEpoch();
      refresher.onEpoch(
          epoch,
          () ->
              LeiosBootWiring.leiosW32Distribution(
                  tracker,
                  tracker.poolDistributionForEpoch(epoch).orElseThrow(),
                  epoch,
                  MAX_KEY_AGE,
                  null));
    }

    /** Announce an RB with its EB closure held, select it, and tick inside the vote window. */
    Optional<DemoLeiosNotify.Vote> voteOnce(int seed) {
      byte[] rbHash = filled(32, seed);
      long rbSlot = tracker.currentEpoch() * SLOTS_PER_EPOCH + 100;
      EndorserBlock eb = new EndorserBlock(List.of(new EndorserBlock.TxRef(filled(32, 0x90), 48)));
      svc.onRbAnnouncement(rbHash, rbSlot, eb.id());
      svc.sink().announced(new LeiosAnnounce.BlockAnnouncement(rbSlot, eb.id(), 0));
      svc.sink().ebFetched(eb, List.of(new byte[48]));
      tip = Optional.of(rbHash);
      int before = diffused.size();
      svc.onForgeTick(rbSlot + 3);
      return diffused.size() == before ? Optional.empty() : Optional.of(diffused.get(before));
    }
  }

  /** Whether the certificate committee accepts {@code vote} at the seat it claims. */
  private static boolean acceptedAtItsSeat(LedgerStateTracker t, DemoLeiosNotify.Vote vote) {
    LeiosLedgerCertVerifier.EpochCommittee c = certificateCommittee(t);
    LeiosVoteTally tally =
        new LeiosVoteTally(c.committee(), c.keys(), vote.rbHash(), c.tauNum(), c.tauDen());
    // L-VOTEID: offer accepts a vote only under its claimed seat's key (HC64 deleted the
    // recovered counter that used to be checked here; it could not become non-zero).
    return tally.offer(new CastVote(vote.rbHash(), vote.voterId(), vote.signature()));
  }

  /**
   * (−/+) The VOTE seat holds {@code K1} in 302 (the rotation's epoch) and 303, and {@code K2} from
   * 304; at every epoch the vote committee is the certificate committee, entry for entry.
   */
  @Test
  void theVoteSeatKeyChangesAtTheSecondBoundaryAfterTheRotation() {
    LedgerState s = rotatedIn302();
    LedgerStateTracker t = new LedgerStateTracker(s);
    byte[][] expected = {BlsVote.publicKey(K1), BlsVote.publicKey(K1), BlsVote.publicKey(K2)};
    for (int i = 0; i < expected.length; i++) {
      long epoch = 302 + i;
      assertEquals(epoch, t.currentEpoch());
      assertArrayEquals(
          expected[i],
          seatKeyOf(voteCommittee(t), A),
          "A's vote seat key in " + epoch + " (rotation registered in 302, seated from 304)");
      assertArrayEquals(
          BlsVote.publicKey(KB), seatKeyOf(voteCommittee(t), B), "B never rotated: " + epoch);
      assertEquals(certCommittee(t), voteCommittee(t), "one committee in " + epoch);
      s.tickEpoch();
    }
  }

  /**
   * (+) An operator holding the rotation pair (the runbook procedure) votes in every epoch, and the
   * committee bean checks certificates against accepts each vote at the seat it names: {@code K1}
   * in 302 and 303, {@code K2} from 304.
   */
  @Test
  void beanVotesWithTheKeyTheNetworkSeatsInEveryEpochOfTheRotation() {
    LedgerState s = rotatedIn302();
    LedgerStateTracker t = new LedgerStateTracker(s);
    Producer p = new Producer(t, List.of(K1, K2));
    for (long epoch = 302; epoch <= 304; epoch++) {
      assertEquals(1, p.svc.localCommitteeCount(), "A holds its seat in " + epoch);
      DemoLeiosNotify.Vote vote = p.voteOnce((int) epoch).orElseThrow();
      assertTrue(
          acceptedAtItsSeat(t, vote),
          "bean's own vote in " + epoch + " verifies at its seat under the network's key");
      s.tickEpoch();
      p.refresh();
    }
  }

  /**
   * (−/+) An operator holding ONLY the new key {@code K2} has no seat the network keys with it in
   * 302 or 303, so it stays mute; from 304 it votes, and the vote is accepted.
   */
  @Test
  void anOperatorHoldingOnlyTheNewKeyIsMuteUntilTheNetworkSeatsIt() {
    LedgerState s = rotatedIn302();
    LedgerStateTracker t = new LedgerStateTracker(s);
    Producer p = new Producer(t, List.of(K2));
    for (long epoch = 302; epoch <= 303; epoch++) {
      assertEquals(0, p.svc.localCommitteeCount(), "K2 is not seated in " + epoch);
      assertTrue(p.voteOnce((int) epoch).isEmpty(), "no vote in " + epoch);
      s.tickEpoch();
      p.refresh();
    }
    assertEquals(304, t.currentEpoch());
    assertEquals(1, p.svc.localCommitteeCount(), "K2 is seated in 304");
    assertTrue(acceptedAtItsSeat(t, p.voteOnce(304).orElseThrow()), "and its vote is accepted");
  }
}
