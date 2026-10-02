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
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.consensus.leios.CastVote;
import com.zw3rk.bean.consensus.leios.LeiosCommittee;
import com.zw3rk.bean.consensus.leios.LeiosSeatEvidence;
import com.zw3rk.bean.consensus.leios.LeiosVoteTally;
import com.zw3rk.bean.consensus.leios.PoolStake;
import com.zw3rk.bean.crypto.BlsVote;
import com.zw3rk.bean.network.protocols.leios.LeiosCert;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.TreeSet;
import java.util.function.ToLongFunction;
import org.junit.jupiter.api.Test;

/**
 * WS93 — the own-bit hazard of the fail-closed vote rule (L-VOTEID), and its fix.
 *
 * <p>Under fail-closed every PEER bit of bean's certificate holds a signature that verified under
 * bean's key at that seat, and bean's OWN bit holds bean's signature at bean's LOCAL seat. When
 * bean's per-pool stake drifts so that its seat order differs from the network's at its own seat,
 * the own bit names a pool the network seats elsewhere: the certificate verifies under no committee
 * (block 98458; measured in WS72, {@code logs/ws72-ownvote-probe-failclosed.txt}).
 *
 * <p>The fix: the producer embeds {@link LeiosVoteTally#certificate(LeiosSeatEvidence)}, which
 * keeps only bits that network-adopted certificates PROVE: a bit whose evidence atom (seats with
 * the same signing pattern over every adopted certificate that verified under bean's committee) is
 * wholly in the bitfield. On those bits both committees hold the same keys, so the aggregate
 * verifies under the network's committee.
 *
 * <p>Synthetic ground truth: the two committees are built here, so the network's seat of every pool
 * is known by construction. Drift: bean's stake transposes the pairs (N3,B) and (N7,S7).
 *
 * <pre>
 *   network seat: 0=N3 1=B  2=N7 3=S7 4=S1 ... 11=S9
 *   bean    seat: 0=B  1=N3 2=S7 3=N7 4=S1 ... 11=S9
 * </pre>
 */
final class Regression_ws93_own_bit_needs_network_evidence {

  private record Row(String name, byte[] poolId, long networkStake, long beanStake) {}

  private static Row p(String name, int idByte, long networkStake, long beanStake) {
    byte[] id = new byte[28];
    java.util.Arrays.fill(id, (byte) idByte);
    return new Row(name, id, networkStake, beanStake);
  }

  private static final long T = 1_000_000_000L;

  private static final List<Row> ROWS =
      List.of(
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

  private static final byte[] RB_HASH = rb(0xAB);

  private static byte[] rb(int fill) {
    byte[] h = new byte[32];
    java.util.Arrays.fill(h, (byte) fill);
    return h;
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

  private static byte[] sig(Row r, byte[] rbHash) {
    return BlsVote.signDemoVote(
        BlsVote.demoVoteSecretKeyFromPoolId(r.poolId()), LeiosVoteTally.preimage(rbHash));
  }

  private static CastVote vote(Row r, int claimedSeat) {
    return new CastVote(RB_HASH, claimedSeat, sig(r, RB_HASH));
  }

  /**
   * A certificate the NETWORK assembles over {@code rbHash}: every pool but {@code silent} signs.
   */
  private static LeiosCert networkCert(LeiosCommittee network, byte[] rbHash, Set<String> silent) {
    TreeSet<Integer> seats = new TreeSet<>();
    List<byte[]> sigs = new ArrayList<>();
    for (Row r : ROWS) {
      if (!silent.contains(r.name())) {
        seats.add(network.voterId(r.poolId()).orElseThrow());
      }
    }
    for (int s : seats) {
      byte[] pool = network.member(s).orElseThrow().poolId();
      sigs.add(
          sig(
              ROWS.stream()
                  .filter(r -> java.util.Arrays.equals(r.poolId(), pool))
                  .findFirst()
                  .orElseThrow(),
              rbHash));
    }
    return new LeiosCert(
        LeiosCert.bitfield(network.size(), seats), BlsVote.aggregateSignatures(sigs));
  }

  /**
   * Evidence as the follow path gathers it: each network certificate that verifies under bean's
   * committee contributes its signer seats. (The ones that do not verify contribute nothing.)
   */
  private static LeiosSeatEvidence evidence(
      LeiosCommittee network, LeiosCommittee bean, List<Set<String>> silentPerCert) {
    List<byte[]> beanKeys = keys(bean);
    LeiosSeatEvidence e = LeiosSeatEvidence.none(beanKeys);
    int i = 0;
    for (Set<String> silent : silentPerCert) {
      byte[] h = rb(0x30 + i++);
      LeiosCert c = networkCert(network, h, silent);
      assertTrue(
          LeiosVoteTally.verify(network, keys(network), h, c, 3, 4),
          "precondition: the network's own certificate is network-valid");
      if (LeiosVoteTally.verify(bean, beanKeys, h, c, 3, 4)) {
        e = e.with(c.voterIds(bean.size()));
      }
    }
    return e;
  }

  /**
   * The network certificates of the epoch so far: one pool silent in each, in turn, and each
   * transposed pair silent together once.
   */
  private static final List<Set<String>> EPOCH =
      List.of(
          Set.of(),
          Set.of("N3"),
          Set.of("B"),
          Set.of("N3", "B"),
          Set.of("N7"),
          Set.of("N7", "S7"),
          Set.of("S7"),
          Set.of("S1"),
          Set.of("S2"),
          Set.of("S3"),
          Set.of("S4"),
          Set.of("S5"),
          Set.of("S6"),
          Set.of("S8"),
          Set.of("S9"));

  /** bean (pool B) votes at its LOCAL seat; every peer but N3 and N7 votes at its NETWORK seat. */
  private static LeiosVoteTally driftedTally(LeiosCommittee network, LeiosCommittee bean) {
    LeiosVoteTally tally = new LeiosVoteTally(bean, keys(bean), RB_HASH, 3, 4);
    assertTrue(tally.offerOwn(vote(row("B"), bean.voterId(row("B").poolId()).orElseThrow())));
    for (String name : List.of("S7", "S1", "S2", "S3", "S4", "S5", "S6", "S8", "S9")) {
      tally.offer(vote(row(name), network.voterId(row(name).poolId()).orElseThrow()));
    }
    return tally;
  }

  @Test
  void theHazardWithoutEvidence_failClosedEmbedsTheOwnLocalBit() {
    LeiosCommittee network = committee(Row::networkStake);
    LeiosCommittee bean = committee(Row::beanStake);
    LeiosVoteTally tally = driftedTally(network, bean);
    assertEquals(0, tally.recoveredCount(), "fail-closed: nothing is recovered");
    Optional<LeiosCert> legacy = tally.certificate();
    assertTrue(legacy.isPresent(), "the bean-local certificate() still assembles");
    assertTrue(legacy.get().voterIds(bean.size()).contains(0), "with bean's local seat 0");
    assertFalse(
        LeiosVoteTally.verify(network, keys(network), RB_HASH, legacy.get(), 3, 4),
        "and the network rejects it: its seat 0 is N3, which never signed");
  }

  @Test
  void withEvidenceTheOwnBitIsDroppedAndNothingNetworkInvalidIsEmbedded() {
    LeiosCommittee network = committee(Row::networkStake);
    LeiosCommittee bean = committee(Row::beanStake);
    LeiosSeatEvidence e = evidence(network, bean, EPOCH);
    // The certificates in which exactly one of a transposed pair was silent do not verify under
    // bean's committee, so the pairs {0,1} and {2,3} stay atoms: bean cannot place B alone.
    assertEquals(Set.of(), e.provable(Set.of(0)), "B's local seat alone is not provable");
    assertEquals(Set.of(0, 1), e.provable(Set.of(0, 1)), "the whole atom is");
    LeiosVoteTally tally = driftedTally(network, bean);
    Optional<LeiosCert> cert = tally.certificate(e);
    cert.ifPresent(
        c ->
            assertTrue(
                LeiosVoteTally.verify(network, keys(network), RB_HASH, c, 3, 4),
                "whatever bean embeds must verify under the network's committee"));
    assertTrue(cert.isEmpty(), "without B's bit the 8 provable peers (66.7%) miss τ: no cert");
  }

  @Test
  void aWholeAtomIsProvableEvenWhenItsBitsAreTransposed() {
    // An attacker re-stamps N3's vote (network seat 0) onto seat 1, where bean seats N3.
    // Fail-closed
    // accepts it (it verifies under bean's key at 1). Now bean's bits cover the whole atom {0,1}:
    // bit 0 holds B's signature and bit 1 N3's, while the network seats N3 at 0 and B at 1 — the
    // same two keys, so the aggregate still verifies under the network's committee.
    LeiosCommittee network = committee(Row::networkStake);
    LeiosCommittee bean = committee(Row::beanStake);
    LeiosSeatEvidence e = evidence(network, bean, EPOCH);
    LeiosVoteTally tally = driftedTally(network, bean);
    assertTrue(tally.offer(vote(row("N3"), 1)), "the re-stamped vote verifies at bean's seat 1");
    LeiosCert cert = tally.certificate(e).orElseThrow(() -> new AssertionError("a cert"));
    assertTrue(cert.voterIds(bean.size()).containsAll(List.of(0, 1)));
    assertTrue(LeiosVoteTally.verify(network, keys(network), RB_HASH, cert, 3, 4));
  }

  @Test
  void withExactStakeTheOwnBitIsProvenAndKept() {
    LeiosCommittee network = committee(Row::networkStake);
    LeiosSeatEvidence e = evidence(network, network, EPOCH);
    LeiosVoteTally tally = new LeiosVoteTally(network, keys(network), RB_HASH, 3, 4);
    assertTrue(tally.offerOwn(vote(row("B"), network.voterId(row("B").poolId()).orElseThrow())));
    for (Row r : ROWS) {
      if (!r.name().equals("B") && !r.name().equals("N7")) {
        assertTrue(tally.offer(vote(r, network.voterId(r.poolId()).orElseThrow())));
      }
    }
    LeiosCert cert = tally.certificate(e).orElseThrow(() -> new AssertionError("a cert"));
    assertTrue(cert.voterIds(network.size()).contains(1), "B's own bit (seat 1) is kept");
    assertEquals(11, cert.voterIds(network.size()).size(), "every signer is kept");
    assertTrue(LeiosVoteTally.verify(network, keys(network), RB_HASH, cert, 3, 4));
  }

  @Test
  void noEvidenceOrEvidenceForAnotherCommitteeCertifiesNothing() {
    LeiosCommittee network = committee(Row::networkStake);
    LeiosCommittee bean = committee(Row::beanStake);
    LeiosVoteTally tally = new LeiosVoteTally(network, keys(network), RB_HASH, 3, 4);
    for (Row r : ROWS) {
      tally.offer(vote(r, network.voterId(r.poolId()).orElseThrow()));
    }
    assertTrue(tally.hasQuorum());
    assertTrue(tally.certificate(LeiosSeatEvidence.none(keys(network))).isEmpty(), "no evidence");
    assertTrue(
        tally.certificate(evidence(network, bean, EPOCH)).isEmpty(),
        "evidence about bean's drifted committee says nothing about this one");
  }
}
