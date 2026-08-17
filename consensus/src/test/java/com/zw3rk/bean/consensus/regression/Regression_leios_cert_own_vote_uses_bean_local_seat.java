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

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.consensus.leios.LeiosCommittee;
import com.zw3rk.bean.consensus.leios.LeiosVoteTally;
import com.zw3rk.bean.consensus.leios.PoolStake;
import com.zw3rk.bean.crypto.BlsVote;
import com.zw3rk.bean.network.protocols.leios.LeiosCert;
import com.zw3rk.bean.network.protocols.leios.demo.DemoLeiosNotify;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Optional;
import java.util.function.ToLongFunction;
import org.junit.jupiter.api.Test;

/**
 * Regression (Leios-testnet-wide crash, 2026-08-02T10:23:05Z) — <b>bean embedded a Leios
 * certificate whose signers bitfield mixes TWO committee index spaces, so the aggregate verifies
 * under NO committee. Upstream {@code LedgerDB.Forker.applyBlock} hit a hard {@code error} on the
 * resulting {@code InvalidSignature} and every Leios-testnet node crashed on chain selection.</b>
 *
 * <p>Offending block: {@code 98458}, slot {@code 2802185}, hash {@code 0e564d4ef4f7ee10…},
 * certifying announcing RB {@code 5a0e1dfeaff0…} (slot 2802151) from a tally of 22 signers, 6 of
 * them WP16-identity-recovered. Upstream fix: ouroboros-consensus {@code 80c800fa1d3b} (reject as
 * InvalidBlock instead of crashing).
 *
 * <h2>The defect</h2>
 *
 * A certificate's bitfield bit {@code i} is resolved by the verifier against <em>its own</em>
 * committee: {@code key = committee[i]}. bean writes bits from two different index spaces into the
 * same bitfield:
 *
 * <ul>
 *   <li><b>received votes</b> — {@code LeiosVoteTally.offer} keys the accepted signature by the
 *       vote's wire {@code voter_id}, i.e. the <b>network's</b> seat, deliberately (WP16) so a
 *       σ-drift permutation stays network-valid;
 *   <li><b>bean's own votes</b> — {@code LeiosProducerService.tryVoteRespin} stamps {@code
 *       committee.voterId(poolId)}, i.e. <b>bean's local</b> seat, because bean has no way to learn
 *       its own network seat.
 * </ul>
 *
 * When bean's committee ordering differs from the network's — which the 6 {@code vote recovered}
 * events on RB {@code 5a0e1dfeaff0} prove it did — the two spaces disagree and the cert is a
 * chimera. It fails the single pairing under the network's committee (the crash) <em>and</em> under
 * bean's own (proving bean could have caught it: nothing in {@code src/main} ever calls {@link
 * LeiosVoteTally#verify} on a self-assembled cert before {@code certifyFor} hands it to the forge).
 *
 * <h2>Why aggregation hides most permutations</h2>
 *
 * The aggregate is an order-independent point sum, so a permutation whose transposed pools
 * <em>both</em> signed is invisible (the key sum is unchanged) — which is why bean shipped 191
 * earlier certs that the network adopted. The cert only breaks when a named seat resolves to a pool
 * that did <b>not</b> sign. bean's own vote is exactly that case: it names bean's local seat, whose
 * network occupant is a different, non-signing pool.
 *
 * <p>Synthetic ground truth — no external oracle: the two committees are constructed here, so the
 * correct seat of every pool is known by construction.
 */
final class Regression_leios_cert_own_vote_uses_bean_local_seat {

  /** One pool: id, the network's frozen σ-stake, and bean's drifted stake for the same pool. */
  private record Row(String name, byte[] poolId, long networkStake, long beanStake) {}

  private static Row p(String name, int idByte, long networkStake, long beanStake) {
    byte[] id = new byte[28];
    java.util.Arrays.fill(id, (byte) idByte);
    return new Row(name, id, networkStake, beanStake);
  }

  private static final long T = 1_000_000_000L; // 1e9 lovelace, the unit below

  /**
   * Ten near-equal-weight pools. The network's stake column defines the true seat order
   * (ascending); bean's column drifts by 0.01% on two adjacent pairs — {@code (N3,B)} and {@code
   * (N7,S7)} — which is enough to transpose them. Everything else is identical, so bean's committee
   * MEMBERSHIP is exactly the network's and only seats 0–3 are permuted. This is the live shape:
   * bean's per-pool σ differs from {@code nesPd} by a fraction of a percent (#162/#158).
   *
   * <pre>
   *   network seat: 0=N3 1=B  2=N7 3=S7 4=S1 5=S2 6=S3 7=S4 8=S5 9=S6 10=S8 11=S9
   *   bean    seat: 0=B  1=N3 2=S7 3=N7 4=S1 5=S2 6=S3 7=S4 8=S5 9=S6 10=S8 11=S9
   * </pre>
   */
  private static final List<Row> ROWS =
      List.of(
          // name  id   network stake        bean stake
          p("N3", 0x10, 1000 * T + 0, 1000 * T + 100_000_000L),
          p("B", 0x11, 1000 * T + 100_000_000L, 1000 * T + 0),
          p("N7", 0x12, 1001 * T + 0, 1001 * T + 100_000_000L),
          p("S7", 0x13, 1001 * T + 100_000_000L, 1001 * T + 0),
          p("S1", 0x14, 1002 * T, 1002 * T),
          p("S2", 0x15, 1003 * T, 1003 * T),
          p("S3", 0x16, 1004 * T, 1004 * T),
          p("S4", 0x17, 1005 * T, 1005 * T),
          p("S5", 0x18, 1006 * T, 1006 * T),
          p("S6", 0x19, 1007 * T, 1007 * T),
          p("S8", 0x1a, 1008 * T, 1008 * T),
          p("S9", 0x1b, 1009 * T, 1009 * T));

  /** bean's own pool — it holds a committee seat and casts a vote for every announcing RB. */
  private static final String BEAN_POOL = "B";

  /**
   * The pools that sign: bean's own pool plus every peer except {@code N3} and {@code N7} (the two
   * transposition partners that stay silent). 10 of 12 seats ⇒ 83.4% of stake ≥ τ=3/4.
   */
  private static final List<String> SIGNERS =
      List.of("B", "S7", "S1", "S2", "S3", "S4", "S5", "S6", "S8", "S9");

  private static final byte[] RB_HASH = new byte[32];

  static {
    java.util.Arrays.fill(RB_HASH, (byte) 0xAB);
  }

  private static LeiosCommittee committee(ToLongFunction<Row> stakeOf) {
    List<PoolStake> dist = new ArrayList<>(ROWS.size());
    for (Row r : ROWS) {
      dist.add(new PoolStake(r.poolId(), stakeOf.applyAsLong(r)));
    }
    return LeiosCommittee.select(dist, 1, 1);
  }

  private static List<byte[]> keys(LeiosCommittee c) {
    List<byte[]> keys = new ArrayList<>(c.size());
    for (LeiosCommittee.Member m : c.members()) {
      keys.add(BlsVote.publicKey(BlsVote.demoVoteSecretKeyFromPoolId(m.poolId())));
    }
    return keys;
  }

  private static Row row(String name) {
    return ROWS.stream().filter(r -> r.name().equals(name)).findFirst().orElseThrow();
  }

  /** The wire vote a peer emits: its signature under the seat the NETWORK gives it. */
  private static DemoLeiosNotify.Vote peerVote(LeiosCommittee network, String name) {
    Row r = row(name);
    int networkSeat = network.voterId(r.poolId()).orElseThrow();
    return vote(r, networkSeat);
  }

  /**
   * The vote bean casts for its own pool — {@code LeiosProducerService.tryVoteRespin} stamps {@code
   * committee.voterId(pool.poolId())}, i.e. BEAN's local seat, which is the whole defect.
   */
  private static DemoLeiosNotify.Vote beanOwnVote(LeiosCommittee bean, String name) {
    Row r = row(name);
    int beanSeat = bean.voterId(r.poolId()).orElseThrow();
    return vote(r, beanSeat);
  }

  private static DemoLeiosNotify.Vote vote(Row r, int claimedSeat) {
    byte[] sig =
        BlsVote.signDemoVote(
            BlsVote.demoVoteSecretKeyFromPoolId(r.poolId()), LeiosVoteTally.preimage(RB_HASH));
    return new DemoLeiosNotify.Vote(RB_HASH, claimedSeat, sig);
  }

  /** Pins the fixture: bean's drift transposes exactly seats 0–3 and nothing else. */
  @Test
  void driftTransposesExactlyTheFirstTwoAdjacentPairs() {
    LeiosCommittee network = committee(Row::networkStake);
    LeiosCommittee bean = committee(Row::beanStake);
    assertEquals(ROWS.size(), network.size());
    assertEquals(network.size(), bean.size(), "membership is identical — only the ORDER differs");

    assertArrayEquals(row("N3").poolId(), network.member(0).orElseThrow().poolId());
    assertArrayEquals(row("B").poolId(), network.member(1).orElseThrow().poolId());
    assertArrayEquals(row("N7").poolId(), network.member(2).orElseThrow().poolId());
    assertArrayEquals(row("S7").poolId(), network.member(3).orElseThrow().poolId());

    assertArrayEquals(row("B").poolId(), bean.member(0).orElseThrow().poolId());
    assertArrayEquals(row("N3").poolId(), bean.member(1).orElseThrow().poolId());
    assertArrayEquals(row("S7").poolId(), bean.member(2).orElseThrow().poolId());
    assertArrayEquals(row("N7").poolId(), bean.member(3).orElseThrow().poolId());

    for (int seat = 4; seat < ROWS.size(); seat++) {
      assertArrayEquals(
          network.member(seat).orElseThrow().poolId(),
          bean.member(seat).orElseThrow().poolId(),
          "seat " + seat + " is unaffected by the drift");
    }
  }

  /**
   * THE BUG. bean casts its own vote under its LOCAL seat, tallies peers' votes under their NETWORK
   * seats (recovering the permuted one), reaches quorum and assembles a certificate — which
   * verifies under NEITHER committee.
   *
   * <ul>
   *   <li>under the <b>network's</b> committee the bit bean set for its own pool (local seat 0)
   *       resolves to {@code N3}, which never signed ⇒ the pairing fails ⇒ upstream {@code
   *       InvalidSignature} ⇒ (pre-{@code 80c800fa}) every node crashes in {@code applyBlock};
   *   <li>under <b>bean's own</b> committee the WP16 network-seat bit 3 resolves to {@code N7},
   *       which never signed ⇒ the pairing fails too. bean could have rejected its own certificate
   *       before embedding it — no production code path ever asks.
   * </ul>
   */
  @Test
  void beanEmbedsACertificateThatVerifiesUnderNoCommittee() {
    LeiosCommittee network = committee(Row::networkStake);
    List<byte[]> networkKeys = keys(network);
    LeiosCommittee bean = committee(Row::beanStake);
    List<byte[]> beanKeys = keys(bean);

    LeiosVoteTally tally = new LeiosVoteTally(bean, beanKeys, RB_HASH, 3, 4);

    // bean casts first (the live order: the vote pulse fires at announce+3). offerOwn is what the
    // producer now calls for its OWN vote — the tally must know which bit came from bean's local
    // ordering rather than off the wire.
    assertTrue(tally.offerOwn(beanOwnVote(bean, BEAN_POOL)), "bean's own vote is accepted");
    for (String name : SIGNERS) {
      if (!name.equals(BEAN_POOL)) {
        assertTrue(tally.offer(peerVote(network, name)), name + "'s vote is accepted");
      }
    }

    // S7 signed at network seat 3, where bean seats N7 — WP16 identity-recovers it and keeps the
    // NETWORK seat as the bitfield bit. bean's own vote took the fast path (no recovery), silently.
    assertEquals(1, tally.recoveredCount(), "exactly S7 needed identity recovery");
    assertEquals(0, tally.unrecoverableCount());
    assertEquals(0, tally.invalidCount());
    assertTrue(tally.hasQuorum(), "10 of 12 near-equal seats ⇒ 83.4% ≥ τ=3/4");

    // FIXED. Quorum is reached and a certificate IS still assembled — but without bean's own bit.
    //
    // Before the fix the bitfield was a chimera of bean's LOCAL seat 0 (naming N3 on the network, a
    // pool that never signed) and NETWORK seats, giving [0,3,4,5,6,7,8,9,10,11]. The network's
    // verifier aggregated N3's key against a sum lacking N3's signature — InvalidSignature, the
    // hard error that crashed every Leios-testnet node. That is block 98458 exactly.
    //
    // Recovery firing proves the two orderings differ here, so bean's own seat is not a network
    // seat and that one bit is dropped. Every remaining bit came off the wire in network space, so
    // what ships is network-valid — asserted below against the NETWORK committee, which is the only
    // verifier that matters.
    Optional<LeiosCert> cert = tally.certificate();
    assertTrue(cert.isPresent(), "the peer votes still reach τ without bean's own");
    List<Integer> bits = cert.get().voterIds(bean.size());
    assertFalse(bits.contains(0), "bean's own LOCAL seat 0 must NOT be named");
    assertEquals(List.of(3, 4, 5, 6, 7, 8, 9, 10, 11), bits, "only network-space seats remain");
    assertTrue(
        LeiosVoteTally.verify(network, networkKeys, RB_HASH, cert.get(), 3, 4),
        "and the certificate bean ships now VERIFIES against the network committee");

    // The seat confusion that made the original cert invalid is still asserted, so this stays a
    // test of the real defect and not merely of the guard.
    assertArrayEquals(
        row("N3").poolId(),
        network.member(0).orElseThrow().poolId(),
        "bit 0 would have named N3 on the network — a pool that never signed");
  }

  /**
   * The residual the self-verify gate does NOT catch: strip the WP16-recovered vote and bean's cert
   * verifies cleanly under bean's own committee while still failing on the network. Self-verifying
   * is necessary but not sufficient — bean must not certify at all while its seat order is
   * unconfirmed (or must learn its own network seat).
   */
  @Test
  void selfVerifyAloneIsNotSufficient() {
    LeiosCommittee network = committee(Row::networkStake);
    List<byte[]> networkKeys = keys(network);
    LeiosCommittee bean = committee(Row::beanStake);
    List<byte[]> beanKeys = keys(bean);

    LeiosVoteTally tally = new LeiosVoteTally(bean, beanKeys, RB_HASH, 3, 4);
    assertTrue(tally.offer(beanOwnVote(bean, BEAN_POOL)));
    for (String name : List.of("S1", "S2", "S3", "S4", "S5", "S6", "S8", "S9")) {
      assertTrue(tally.offer(peerVote(network, name)));
    }
    assertEquals(0, tally.recoveredCount(), "no vote crosses a permuted seat this time");
    assertTrue(tally.hasQuorum());

    Optional<LeiosCert> cert = tally.certificate();
    assertTrue(cert.isPresent());
    assertTrue(
        LeiosVoteTally.verify(bean, beanKeys, RB_HASH, cert.get(), 3, 4),
        "bean's self-check PASSES — the mis-seated own vote is invisible in bean's index space");
    assertFalse(
        LeiosVoteTally.verify(network, networkKeys, RB_HASH, cert.get(), 3, 4),
        "and the network still rejects it: bit 0 is N3, which never signed");
  }

  /**
   * Positive control: with bean's σ exact (no drift) the identical flow yields a certificate that
   * verifies under both committees — the ordering, not the aggregation, is what is broken.
   */
  @Test
  void withExactSigmaTheSameFlowProducesAValidCertificate() {
    LeiosCommittee network = committee(Row::networkStake);
    List<byte[]> networkKeys = keys(network);
    LeiosCommittee bean = committee(Row::networkStake); // bean's σ is exact
    List<byte[]> beanKeys = keys(bean);

    LeiosVoteTally tally = new LeiosVoteTally(bean, beanKeys, RB_HASH, 3, 4);
    assertTrue(tally.offer(beanOwnVote(bean, BEAN_POOL)));
    for (String name : SIGNERS) {
      if (!name.equals(BEAN_POOL)) {
        assertTrue(tally.offer(peerVote(network, name)));
      }
    }
    assertEquals(0, tally.recoveredCount(), "no recovery is needed when the orders agree");
    Optional<LeiosCert> cert = tally.certificate();
    assertTrue(cert.isPresent());
    assertTrue(LeiosVoteTally.verify(network, networkKeys, RB_HASH, cert.get(), 3, 4));
    assertTrue(LeiosVoteTally.verify(bean, beanKeys, RB_HASH, cert.get(), 3, 4));
  }

  /**
   * Adversarial variant — <b>any peer can weaponise this</b>. A single peer sends one genuinely
   * valid signature under a {@code voter_id} that is NOT its own network seat (here {@code S1}'s
   * signature claiming seat 2, {@code N7}'s). WP16 recovery accepts it (a committee key verifies,
   * within the 1% stake tolerance), charges the weight to the true signer and writes the CLAIMED
   * seat into the bitfield — so bean assembles, and would embed, a certificate that upstream
   * rejects. Before {@code 80c800fa} that is a remote whole-network kill switch routed through
   * bean.
   */
  @Test
  void oneMislabelledPeerVotePoisonsTheCertificate() {
    LeiosCommittee network = committee(Row::networkStake);
    List<byte[]> networkKeys = keys(network);
    LeiosCommittee bean = committee(Row::networkStake); // bean's σ is EXACT — no drift at all
    List<byte[]> beanKeys = keys(bean);

    LeiosVoteTally tally = new LeiosVoteTally(bean, beanKeys, RB_HASH, 3, 4);
    // S1 signs honestly but claims seat 2 (N7's seat) — one byte on the wire.
    assertTrue(tally.offer(vote(row("S1"), 2)));
    for (String name : List.of("B", "S7", "S2", "S3", "S4", "S5", "S6", "S8", "S9")) {
      assertTrue(tally.offer(peerVote(network, name)));
    }
    assertEquals(1, tally.recoveredCount(), "the mislabelled vote is 'recovered', not rejected");
    assertTrue(tally.hasQuorum());

    // STILL OPEN — deliberately not fixed here. bean's σ is EXACT, so its committee matches the
    // network's and the own-vote guard does not fire: the only abnormality is one peer lying about
    // its voter_id, and bean cannot tell that apart from its own ordering having drifted. The two
    // are byte-identical locally (a signature that verifies under a different seat's key), so the
    // only local defence is to reject every recovered vote — which is exactly the liveness WP16
    // exists to recover (Regression_wp16_… : 63.95% → ≥ τ). That is a safety/liveness tradeoff of
    // the same shape as the Gate B decision, and it is the owner's to make, so this test pins the
    // exposure rather than silently choosing a side.
    Optional<LeiosCert> cert = tally.certificate();
    assertTrue(cert.isPresent(), "bean still assembles a certificate from a poisoned tally");
    assertFalse(
        LeiosVoteTally.verify(network, networkKeys, RB_HASH, cert.get(), 3, 4),
        "the certificate names N7 (seat 2), which never signed — InvalidSignature");
  }

  /** Human-readable seat dump, useful when this fixture is re-derived from a live committee. */
  @SuppressWarnings("unused")
  private static String dump(LeiosCommittee c) {
    StringBuilder sb = new StringBuilder();
    for (LeiosCommittee.Member m : c.members()) {
      sb.append(m.voterId())
          .append(':')
          .append(HexFormat.of().formatHex(m.poolId()).substring(0, 4))
          .append('/')
          .append(m.stake())
          .append(' ');
    }
    return sb.toString();
  }
}
