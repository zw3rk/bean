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
package com.zw3rk.bean.consensus.leios;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.crypto.BlsVote;
import com.zw3rk.bean.network.protocols.leios.LeiosCert;
import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.TreeMap;
import org.junit.jupiter.api.Test;

/**
 * {@link LeiosVoteTally} — the respin per-announcing-RB vote tally that assembles the real {@code
 * [signers_bitfield, 48B aggregate]} certificate at τ=3/4 of committee weight, and verifies one:
 * aggregate the set-bit voters' G2 keys, one pairing over the 34-byte {@code 0x58 0x20 ‖ rbHash}
 * preimage, plus the weight check ({@code Cardano.Crypto.Leios verifyLeiosCert} / {@code
 * LeiosVoteState.hs}). Keys are the pool-id-derived demo scheme (the prototype's committee), so the
 * whole round-trip needs no key exchange.
 */
final class LeiosVoteTallyTest {

  private static byte[] pid(int n) {
    byte[] b = new byte[28];
    for (int i = 0; i < 28; i++) {
      b[i] = (byte) (n * 17 + i);
    }
    return b;
  }

  private static byte[] rbHash(int seed) {
    byte[] b = new byte[32];
    for (int i = 0; i < 32; i++) {
      b[i] = (byte) (seed * 29 + i);
    }
    return b;
  }

  /** stakes 100/200/300 (total 600) at σ_c=1/1 — seats ascending: 0→100, 1→200, 2→300. */
  private static LeiosCommittee committee() {
    return LeiosCommittee.select(
        List.of(new PoolStake(pid(1), 100), new PoolStake(pid(2), 200), new PoolStake(pid(3), 300)),
        1,
        1);
  }

  /** The demo-scheme (pool-id-derived) public keys, indexed by voter_id. */
  private static List<byte[]> keys(LeiosCommittee c) {
    List<byte[]> keys = new ArrayList<>();
    for (LeiosCommittee.Member m : c.members()) {
      keys.add(BlsVote.publicKey(BlsVote.demoVoteSecretKeyFromPoolId(m.poolId())));
    }
    return keys;
  }

  private static CastVote vote(LeiosCommittee c, int voterId, byte[] rb) {
    BigInteger sk = BlsVote.demoVoteSecretKeyFromPoolId(c.member(voterId).orElseThrow().poolId());
    return new CastVote(rb, voterId, BlsVote.signDemoVote(sk, LeiosVoteTally.preimage(rb)));
  }

  @Test
  void preimageIsTheCbor34ByteRbHashEncoding() {
    byte[] rb = rbHash(1);
    byte[] p = LeiosVoteTally.preimage(rb);
    assertEquals(34, p.length);
    assertEquals((byte) 0x58, p[0]);
    assertEquals((byte) 0x20, p[1]);
  }

  @Test
  void exactlyThreeQuartersPassesJustUnderFails() {
    byte[] rb = rbHash(2);
    LeiosCommittee c = committee();
    // Total 600, τ=3/4 ⇒ threshold 450. Voters {1,2} = 200+300 = 500 ≥ 450; {0,2} = 400 < 450;
    // and the EXACT boundary: use stakes where Σ == 3/4 exactly.
    LeiosVoteTally tally = new LeiosVoteTally(c, keys(c), rb, 3, 4);
    assertTrue(tally.offer(vote(c, 2, rb)), "valid vote accepted");
    assertFalse(tally.hasQuorum(), "300/600 < 3/4");
    assertTrue(tally.offer(vote(c, 0, rb)));
    assertFalse(tally.hasQuorum(), "400/600 < 3/4 — just under fails");
    assertTrue(tally.certificate().isEmpty());
    assertTrue(tally.offer(vote(c, 1, rb)));
    assertTrue(tally.hasQuorum(), "600/600 ≥ 3/4");

    // Exact boundary: stakes 300 + 150 of a 600 total = 450 = exactly 3/4 — passes.
    LeiosCommittee cx =
        LeiosCommittee.select(
            List.of(
                new PoolStake(pid(1), 150), new PoolStake(pid(2), 150), new PoolStake(pid(3), 300)),
            1,
            1);
    LeiosVoteTally tx = new LeiosVoteTally(cx, keys(cx), rb, 3, 4);
    assertTrue(tx.offer(vote(cx, 2, rb))); // 300
    assertTrue(tx.offer(vote(cx, 0, rb))); // +150 = 450 = exactly 3/4
    assertTrue(tx.hasQuorum(), "exactly 3/4 passes (≥, not >)");
    // And one seat less (150+150=300... use {0,1}: 300 < 450) fails.
    LeiosVoteTally tu = new LeiosVoteTally(cx, keys(cx), rb, 3, 4);
    assertTrue(tu.offer(vote(cx, 0, rb)));
    assertTrue(tu.offer(vote(cx, 1, rb)));
    assertFalse(tu.hasQuorum(), "300/600 fails");
  }

  @Test
  void aggregateCertificateRoundTripsThroughVerify() {
    byte[] rb = rbHash(3);
    LeiosCommittee c = committee();
    List<byte[]> keys = keys(c);
    LeiosVoteTally tally = new LeiosVoteTally(c, keys, rb, 3, 4);
    assertTrue(tally.offer(vote(c, 0, rb)));
    assertTrue(tally.offer(vote(c, 1, rb)));
    assertTrue(tally.offer(vote(c, 2, rb)));
    Optional<LeiosCert> cert = tally.certificate();
    assertTrue(cert.isPresent(), "quorum reached ⇒ cert assembled");
    assertArrayEquals(
        LeiosCert.bitfield(3, List.of(0, 1, 2)),
        cert.get().signers(),
        "all three seats set in the bitfield");
    assertTrue(
        LeiosVoteTally.verify(c, keys, rb, cert.get(), 3, 4),
        "the [bitfield, aggregate] cert verifies: aggregate keys + one pairing + weight");
  }

  @Test
  void verifyRejectsWrongBitfieldLengthWeightAndSignature() {
    byte[] rb = rbHash(4);
    LeiosCommittee c = committee();
    List<byte[]> keys = keys(c);
    LeiosVoteTally tally = new LeiosVoteTally(c, keys, rb, 3, 4);
    tally.offer(vote(c, 1, rb));
    tally.offer(vote(c, 2, rb));
    LeiosCert good = tally.certificate().orElseThrow();

    // Wrong bitfield length (2 bytes for a 3-seat committee) ⇒ MalformedSigners reject.
    assertFalse(
        LeiosVoteTally.verify(
            c,
            keys,
            rb,
            new LeiosCert(new byte[] {good.signers()[0], 0}, good.aggregatedSignature()),
            3,
            4));
    // Below-quorum signer set (seat 2 alone = 300/600) ⇒ weight reject even with a valid sig.
    LeiosVoteTally solo = new LeiosVoteTally(c, keys, rb, 1, 2);
    solo.offer(vote(c, 2, rb));
    LeiosCert underCert = solo.certificate().orElseThrow(); // τ=1/2: 300/600 passes there
    assertFalse(LeiosVoteTally.verify(c, keys, rb, underCert, 3, 4), "300/600 < 3/4");
    // A tampered aggregate ⇒ pairing reject.
    byte[] tampered = good.aggregatedSignature().clone();
    LeiosVoteTally other = new LeiosVoteTally(c, keys, rbHash(5), 3, 4);
    other.offer(vote(c, 1, rbHash(5)));
    other.offer(vote(c, 2, rbHash(5)));
    tampered = other.certificate().orElseThrow().aggregatedSignature(); // valid sig, wrong rb
    assertFalse(
        LeiosVoteTally.verify(c, keys, rb, new LeiosCert(good.signers(), tampered), 3, 4),
        "an aggregate over a different rbHash must not verify");
    // The good cert still verifies (control).
    assertTrue(LeiosVoteTally.verify(c, keys, rb, good, 3, 4));
  }

  @Test
  void hc65AKeylessBitIsRefusedBeforeWeightAndKeyedSeatsStillCertify() {
    // HC65: committee 100/200/300 (τ 3/4 = 450). Seat 1 (200) keyless: {1,2} = 500 would pass the
    // weight predicate on keyless stake. Upstream refuses the keyless bit before any weight.
    byte[] rb = rbHash(6);
    LeiosCommittee c = committee();
    List<byte[]> keys = keys(c);
    LeiosVoteTally full = new LeiosVoteTally(c, keys, rb, 3, 4);
    full.offer(vote(c, 1, rb));
    full.offer(vote(c, 2, rb));
    LeiosCert cert = full.certificate().orElseThrow();
    assertTrue(LeiosVoteTally.verify(c, keys, rb, cert, 3, 4), "control: all seats keyed");
    List<byte[]> keyless = new ArrayList<>(keys);
    keyless.set(1, LeiosVoteTally.keylessSeatKey());
    long refusedBefore = LeiosVoteTally.keylessSignerRefusals();
    assertFalse(LeiosVoteTally.verify(c, keyless, rb, cert, 3, 4), "keyless bit 1: refused");
    assertTrue(
        LeiosVoteTally.keylessSignerRefusals() > refusedBefore,
        "a keyless-signer refusal is counted, so a key bean failed to learn is visible");
    assertFalse(
        LeiosVoteTally.verify(c, keyless, rb, cert, List.of(1, 2), 3, 4),
        "and over a pre-expanded signer list");
    // A keyless seat with no bit set does not taint a certificate the keyed seats carry.
    List<byte[]> keyless0 = new ArrayList<>(keys);
    keyless0.set(0, LeiosVoteTally.keylessSeatKey());
    assertTrue(LeiosVoteTally.verify(c, keyless0, rb, cert, 3, 4));
  }

  @Test
  void hc65KeylessSeatKeyIsTheAllZeroPlaceholderOnly() {
    assertTrue(LeiosVoteTally.isKeylessSeatKey(LeiosVoteTally.keylessSeatKey()));
    assertFalse(LeiosVoteTally.isKeylessSeatKey(new byte[95]), "wrong length");
    assertFalse(LeiosVoteTally.isKeylessSeatKey(null));
    byte[] real = keys(committee()).get(0);
    assertFalse(LeiosVoteTally.isKeylessSeatKey(real), "a real G2 key");
  }

  @Test
  void rejectsBadVotes() {
    byte[] rb = rbHash(6);
    LeiosCommittee c = committee();
    List<byte[]> keys = keys(c);
    LeiosVoteTally tally = new LeiosVoteTally(c, keys, rb, 3, 4);

    // Wrong target rbHash.
    assertFalse(tally.offer(vote(c, 0, rbHash(7))), "a vote for another RB is rejected");
    // Out-of-committee voter id.
    CastVote member = vote(c, 0, rb);
    assertFalse(tally.offer(new CastVote(rb, 9, member.signature())), "seat 9 of 3 rejected");
    // Wrong signature (signed by another seat's key).
    assertFalse(
        tally.offer(new CastVote(rb, 1, member.signature())),
        "seat 0's signature under seat 1's key rejected");
    // Valid then duplicate.
    assertTrue(tally.offer(member));
    assertFalse(tally.offer(member), "duplicate vote from the same seat rejected");
    assertEquals(1, tally.collectedCount());
  }

  /**
   * CRY33-1 (−): accepted votes that cancel to the identity yield no certificate from either
   * overload. White-box by necessity: {@link LeiosVoteTally#offer} verifies every vote under its
   * seat's key and distinct verifying keys cannot sum to zero, so a canceling pair is unreachable
   * through the public API — the guard is defence in depth for key material the demo scheme cannot
   * express.
   */
  @Test
  void cancelingVotesYieldNoCertificate() throws Exception {
    byte[] rb = rbHash(8);
    LeiosCommittee c = committee();
    List<byte[]> keys = keys(c);
    LeiosVoteTally tally = new LeiosVoteTally(c, keys, rb, 3, 4);
    byte[] pre = LeiosVoteTally.preimage(rb);
    BigInteger sk = BlsVote.secretKeyFromSeed("cry33-1-tally".getBytes(StandardCharsets.UTF_8));
    byte[] sig = BlsVote.signLeios(sk, pre, pre);
    byte[] neg = BlsVote.signLeios(BlsVote.GROUP_ORDER.subtract(sk), pre, pre);
    assertNull(
        BlsVote.aggregateSignatures(List.of(sig, neg)), "the pair really cancels to the identity");
    seatVotes(tally, 1, sig, 2, neg);
    assertTrue(tally.hasQuorum(), "seats {1,2} = 500/600 reach τ=3/4");
    assertTrue(tally.certificate().isEmpty(), "canceling votes ⇒ no certificate");
    assertTrue(
        tally.certificate(LeiosSeatEvidence.none(keys).with(List.of(1, 2))).isEmpty(),
        "canceling votes ⇒ no certificate from the evidence overload either");
  }

  /**
   * CRY33-1 (+): the same white-box harness with non-canceling votes still certifies (guards the
   * harness itself, and guards against an overcorrection that refuses every aggregate).
   */
  @Test
  void nonCancelingVotesStillCertify() throws Exception {
    byte[] rb = rbHash(9);
    LeiosCommittee c = committee();
    List<byte[]> keys = keys(c);
    LeiosVoteTally tally = new LeiosVoteTally(c, keys, rb, 3, 4);
    byte[] pre = LeiosVoteTally.preimage(rb);
    // Genuine seat-key demo votes (as offer() would accept): non-canceling by construction.
    byte[] sig1 =
        BlsVote.signDemoVote(
            BlsVote.demoVoteSecretKeyFromPoolId(c.member(1).orElseThrow().poolId()), pre);
    byte[] sig2 =
        BlsVote.signDemoVote(
            BlsVote.demoVoteSecretKeyFromPoolId(c.member(2).orElseThrow().poolId()), pre);
    seatVotes(tally, 1, sig1, 2, sig2);
    Optional<LeiosCert> cert = tally.certificate();
    assertTrue(cert.isPresent(), "non-canceling votes ⇒ a certificate");
    assertTrue(LeiosVoteTally.verify(c, keys, rb, cert.get(), 3, 4));
  }

  /** Directly seat two accepted votes, bypassing {@link LeiosVoteTally#offer} (see above). */
  private static void seatVotes(
      LeiosVoteTally tally, int seat1, byte[] sig1, int seat2, byte[] sig2) throws Exception {
    Constructor<?> accepted =
        Class.forName("com.zw3rk.bean.consensus.leios.LeiosVoteTally$Accepted")
            .getDeclaredConstructor(int.class, byte[].class);
    accepted.setAccessible(true);
    Field signatures = LeiosVoteTally.class.getDeclaredField("signatures");
    signatures.setAccessible(true);
    @SuppressWarnings("unchecked")
    TreeMap<Integer, Object> votes = (TreeMap<Integer, Object>) signatures.get(tally);
    votes.put(seat1, accepted.newInstance(seat1, sig1));
    votes.put(seat2, accepted.newInstance(seat2, sig2));
  }

  /** certificate() and assemble(fullSnapshot()) must be byte-identical (one source of the logic). */
  private static Optional<byte[]> viaSnapshot(LeiosVoteTally t) {
    return LeiosVoteTally.assemble(t.fullSnapshot()).map(LeiosCert::encode);
  }

  private static void assertSnapshotMatchesCertificate(LeiosVoteTally t) {
    Optional<byte[]> expected = t.certificate().map(LeiosCert::encode);
    Optional<byte[]> actual = viaSnapshot(t);
    assertEquals(expected.isPresent(), actual.isPresent());
    if (expected.isPresent()) {
      assertArrayEquals(expected.get(), actual.get());
    }
  }

  /** Pretend recovery fired: the only way to reach the own-seat drop in a unit test. */
  private static void markRecovered(LeiosVoteTally t) throws Exception {
    Field f = LeiosVoteTally.class.getDeclaredField("recoveredVotes");
    f.setAccessible(true);
    f.setInt(t, 1);
  }

  @Test
  void snapshotAssemblyEqualsCertificateBelowTau() {
    byte[] rb = rbHash(40);
    LeiosCommittee c = committee();
    LeiosVoteTally t = new LeiosVoteTally(c, keys(c), rb, 3, 4);
    assertTrue(t.offer(vote(c, 0, rb))); // 100 of 600
    LeiosVoteTally.FullSnapshot snap = t.fullSnapshot();
    assertFalse(snap.quorum());
    assertTrue(snap.bits().isEmpty());
    assertSnapshotMatchesCertificate(t);
    assertTrue(viaSnapshot(t).isEmpty());
  }

  @Test
  void snapshotAssemblyEqualsCertificateAtQuorum() {
    byte[] rb = rbHash(41);
    LeiosCommittee c = committee();
    LeiosVoteTally t = new LeiosVoteTally(c, keys(c), rb, 3, 4);
    assertTrue(t.offer(vote(c, 1, rb)));
    assertTrue(t.offer(vote(c, 2, rb))); // 500 of 600
    LeiosVoteTally.FullSnapshot snap = t.fullSnapshot();
    assertTrue(snap.quorum());
    assertFalse(snap.declined() || snap.ownDropped());
    assertSnapshotMatchesCertificate(t);
    assertTrue(viaSnapshot(t).isPresent());
  }

  @Test
  void snapshotAssemblyEqualsCertificateWhenTheOwnSeatIsDroppedAndPeersReachTau()
      throws Exception {
    byte[] rb = rbHash(42);
    LeiosCommittee c = committee();
    LeiosVoteTally t = new LeiosVoteTally(c, keys(c), rb, 3, 4);
    assertTrue(t.offerOwn(vote(c, 0, rb))); // own seat 0 (100)
    assertTrue(t.offer(vote(c, 1, rb)));
    assertTrue(t.offer(vote(c, 2, rb))); // peers 500 >= 450
    markRecovered(t);
    LeiosVoteTally.FullSnapshot snap = t.fullSnapshot();
    assertTrue(snap.ownDropped());
    assertFalse(snap.declined());
    assertEquals(2, snap.peerVotes());
    assertFalse(snap.bits().containsKey(0));
    assertSnapshotMatchesCertificate(t);
    assertTrue(viaSnapshot(t).isPresent());
  }

  @Test
  void snapshotAssemblyEqualsCertificateWhenTheOwnSeatIsDroppedAndPeersMissTau()
      throws Exception {
    byte[] rb = rbHash(43);
    LeiosCommittee c = committee();
    LeiosVoteTally t = new LeiosVoteTally(c, keys(c), rb, 3, 4);
    assertTrue(t.offerOwn(vote(c, 2, rb))); // own seat 2 (300)
    assertTrue(t.offer(vote(c, 0, rb)));
    assertTrue(t.offer(vote(c, 1, rb))); // total 600 quorum, peers 300 < 450
    markRecovered(t);
    LeiosVoteTally.FullSnapshot snap = t.fullSnapshot();
    assertTrue(snap.quorum());
    assertTrue(snap.declined());
    assertTrue(snap.bits().isEmpty());
    assertSnapshotMatchesCertificate(t);
    assertTrue(viaSnapshot(t).isEmpty());
  }
}
