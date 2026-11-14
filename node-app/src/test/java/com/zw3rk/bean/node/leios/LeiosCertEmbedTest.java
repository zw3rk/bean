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
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.consensus.leios.LeiosBlsStakeDistribution;
import com.zw3rk.bean.consensus.leios.LeiosParams;
import com.zw3rk.bean.consensus.leios.LeiosSeatEvidence;
import com.zw3rk.bean.consensus.leios.LeiosVoteTally;
import com.zw3rk.bean.consensus.leios.PoolStake;
import com.zw3rk.bean.crypto.BlsVote;
import com.zw3rk.bean.ledger.conway.LeiosPrototype;
import com.zw3rk.bean.ledger.conway.Mempool;
import com.zw3rk.bean.network.protocols.leios.EndorserBlock;
import com.zw3rk.bean.network.protocols.leios.LeiosAnnounce;
import com.zw3rk.bean.network.protocols.leios.LeiosCert;
import com.zw3rk.bean.network.protocols.leios.LeiosProducerStore;
import com.zw3rk.bean.network.protocols.leios.demo.DemoLeiosNotify;
import com.zw3rk.bean.node.EbFoldingBlockSink;
import com.zw3rk.bean.node.EbFoldingBlockSink.CertVerdict;
import com.zw3rk.bean.node.forge.ForgePhaseTimers;
import com.zw3rk.bean.node.leios.LeiosCertEmbed.Fallback;
import com.zw3rk.bean.node.leios.LeiosCertEmbed.Mode;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * The opt-in full-vote certificate embed ({@link LeiosCertEmbed}). The fixture is the live
 * disagreement: the proven (WS93) path has no evidence, so it declines {@code no-cert-ready}, while
 * the tally holds a quorum whose certificate verifies against the ledger committee.
 */
final class LeiosCertEmbedTest {

  private static final LeiosParams PARAMS =
      new LeiosParams(1, 4, 40, 90_000, 65_536, 10_000_000, 1, 1, 3, 4);

  private static final long EPOCH_1 = 86_400L;

  private static byte[] pool(int n) {
    byte[] b = new byte[28];
    for (int i = 0; i < 28; i++) {
      b[i] = (byte) (n * 5 + i + 1);
    }
    return b;
  }

  private static byte[] rb(int seed) {
    byte[] b = new byte[32];
    for (int i = 0; i < 32; i++) {
      b[i] = (byte) (seed * 3 + i);
    }
    return b;
  }

  private static final byte[] P0 = pool(0); // bean's pool (100)
  private static final byte[] P1 = pool(1); // 300: exactly tau = 3/4 on its own
  private static final String P0_HEX = HexFormat.of().formatHex(P0);

  @BeforeEach
  void unarmed() {
    LeiosPrototype.resetForTesting();
  }

  @AfterEach
  void cleanup() {
    LeiosPrototype.resetForTesting();
    ForgePhaseTimers.resetForTest();
  }

  /** One service + the ledger-committee verifier a peer would use. */
  private static final class Rig {
    final LeiosProducerService svc;
    final LeiosProducerService.CommitteeState state;
    final LeiosLedgerCertVerifier ledger;
    final AtomicInteger verifyCalls = new AtomicInteger();
    final byte[] rbHash = rb(6);

    Rig(long committeeEpoch, LeiosCertEmbed embed, boolean provenEvidence) {
      this(committeeEpoch, embed, provenEvidence, null);
    }

    Rig(
        long committeeEpoch,
        LeiosCertEmbed embed,
        boolean provenEvidence,
        LeiosBlsStakeDistribution ledgerDist) {
      LeiosBlsStakeDistribution dist =
          LeiosTestStake.keyed(List.of(new PoolStake(P0, 100), new PoolStake(P1, 300)));
      svc =
          LeiosProducerService.build(
                  committeeEpoch,
                  LeiosTestStake.DEVNET_EPOCHS,
                  dist,
                  LeiosTestStake.operators(List.of(P0)),
                  List.of(P0),
                  PARAMS,
                  new Mempool(new HashMap<>(), null, -1, 1 << 20),
                  new LeiosProducerStore())
              .orElseThrow();
      svc.enableDemoWire();
      state =
          LeiosProducerService.buildCommitteeState(
                  0, ledgerDist == null ? dist : ledgerDist, LeiosTestStake.operators(List.of(P0)), List.of(P0))
              .orElseThrow();
      ledger =
          new LeiosLedgerCertVerifier(
              LeiosTestStake.DEVNET_EPOCHS,
              e ->
                  Optional.of(
                      new LeiosLedgerCertVerifier.EpochCommittee(
                          state.committee(), state.committeeKeys(), 3, 4)));
      svc.setCertEmbed(embed);
      int p1Seat = ownSeatOfP1();
      svc.setSeatEvidenceSource(
          (epoch, keys) -> {
            LeiosSeatEvidence none = LeiosSeatEvidence.none(keys);
            return Optional.of(provenEvidence ? none.with(List.of(p1Seat)) : none);
          });
    }

    /** P1's seat in the SERVICE's committee (the ledger's may differ in the invalid test). */
    int ownSeatOfP1() {
      return svc.currentCommitteeState().committee().voterId(P1).orElseThrow();
    }

    void wireRealVerifier() {
      svc.setFullCertVerifier(counting(ledger));
    }

    EbFoldingBlockSink.CertVerifier counting(LeiosLedgerCertVerifier l) {
      return new EbFoldingBlockSink.CertVerifier() {
        @Override
        public CertVerdict verify(byte[] cert, byte[] parent) {
          return CertVerdict.UNVERIFIABLE;
        }

        @Override
        public CertVerdict verify(byte[] cert, byte[] parent, long parentSlot) {
          verifyCalls.incrementAndGet();
          return l.verifyShadow(cert, parent, parentSlot);
        }
      };
    }

    void announce(long slot, boolean closure) {
      EndorserBlock eb = new EndorserBlock(List.of(new EndorserBlock.TxRef(rb(90), 48)));
      svc.onRbAnnouncement(rbHash, slot, eb.id());
      if (closure) {
        svc.sink().announced(new LeiosAnnounce.BlockAnnouncement(slot, eb.id(), 0));
        svc.sink().ebFetched(eb, List.of(new byte[48]));
      }
    }

    void voteP1() {
      byte[] sig =
          BlsVote.signDemoVote(LeiosTestStake.secretFor(P1), LeiosVoteTally.preimage(rbHash));
      svc.onDemoVotes(
          List.of(
              new DemoLeiosNotify.Vote(
                  rbHash, ownSeatOfP1(), sig)));
    }

    /** Announce at 1000 with closure, one quorum vote: the live shape. */
    Rig ready() {
      announce(1000, true);
      voteP1();
      return this;
    }
  }

  private static LeiosCertEmbed full(String pools) {
    return new LeiosCertEmbed(Mode.FULL, pools, 2_000);
  }

  // ---- default / policy ----

  @Test
  void defaultIsProvenAndByteIdenticalToToday() {
    // Same fixture, proven evidence present: default vs explicit proven mode with a listed pool.
    Rig a = new Rig(0, LeiosCertEmbed.proven(), true).ready();
    Rig b = new Rig(0, new LeiosCertEmbed(Mode.PROVEN, P0_HEX, 50), true).ready();
    Optional<byte[]> ca = a.svc.certifyFor(1011, a.rbHash, 1000, P0_HEX);
    Optional<byte[]> cb = b.svc.certifyFor(1011, b.rbHash, 1000, P0_HEX);
    assertTrue(ca.isPresent());
    assertArrayEquals(ca.get(), cb.get());
    assertEquals(1, a.svc.certEmbed().provenEmbeddedCount());
    assertEquals(0, a.svc.certEmbed().fullEmbeddedCount());
    // Without proven evidence the default stays a plain RB, even with a verifier wired.
    Rig c = new Rig(0, LeiosCertEmbed.proven(), false).ready();
    c.wireRealVerifier();
    assertTrue(c.svc.certifyFor(1011, c.rbHash, 1000, P0_HEX).isEmpty());
    assertEquals(0, c.verifyCalls.get(), "proven mode never reaches the verifier");
    assertEquals(1, c.svc.certEmbed().plainCount());
    assertTrue(c.svc.status().contains("last-skip=no-cert-ready"), c.svc.status());
  }

  @Test
  void propertiesParseModePoolsAndWildcard() {
    LeiosCertEmbed d = LeiosCertEmbed.fromProperties(k -> null);
    assertEquals(Mode.PROVEN, d.mode());
    assertFalse(d.fullFor(P0_HEX));
    LeiosCertEmbed f =
        LeiosCertEmbed.fromProperties(
            k ->
                switch (k) {
                  case "cardano.bean.leios.certEmbed" -> "full";
                  case "cardano.bean.leios.certEmbedPools" -> " " + P0_HEX.substring(0, 8) + " ,ab";
                  default -> null;
                });
    assertEquals(Mode.FULL, f.mode());
    assertTrue(f.fullFor(P0_HEX));
    assertFalse(f.fullFor(HexFormat.of().formatHex(P1)));
    assertFalse(f.fullFor(null));
    assertTrue(LeiosCertEmbed.fromProperties(k -> k.endsWith("certEmbed") ? "full" : null).mode() == Mode.FULL);
    assertFalse(
        LeiosCertEmbed.fromProperties(k -> k.endsWith("certEmbed") ? "full" : null).fullFor(P0_HEX),
        "empty allowlist = none");
    assertTrue(new LeiosCertEmbed(Mode.FULL, "*", 50).fullFor(null));
    assertTrue(f.bootLine().contains("certEmbed=full"), f.bootLine());
    assertTrue(f.bootLine().contains(P0_HEX.substring(0, 8)), f.bootLine());
  }

  @Test
  void shortAndNonHexAllowlistEntriesAreDropped() {
    LeiosCertEmbed e =
        new LeiosCertEmbed(
            Mode.FULL, "ab,pool1qqqqqqqqqqqqqqqqqqq," + P0_HEX.substring(0, 8) + ",zzzzzzzz", 50);
    assertTrue(e.fullFor(P0_HEX));
    assertEquals(P0_HEX.substring(0, 8), e.poolsLabel(), "only the valid entry survives");
    assertFalse(new LeiosCertEmbed(Mode.FULL, "ab", 50).fullFor("ab" + P0_HEX.substring(2)));
    assertEquals("(none)", new LeiosCertEmbed(Mode.FULL, "pool1abc", 50).poolsLabel());
  }

  // ---- full mode ----

  @Test
  void fullEmbedsTheVerifiedFullVoteCertificateExactlyAsTheProvenPathWould() {
    Rig full = new Rig(0, full(P0_HEX), false).ready();
    full.wireRealVerifier();
    Optional<byte[]> got = full.svc.certifyFor(1011, full.rbHash, 1000, P0_HEX);
    assertTrue(got.isPresent(), full.svc.status());
    assertEquals(1, full.verifyCalls.get());
    assertEquals(1, full.svc.certEmbed().fullEmbeddedCount());
    assertEquals(0, full.svc.certEmbed().plainCount());

    // The bits and the structure: the arity-2 LeiosCert the ForgeLoop wraps unchanged.
    LeiosCert decoded = LeiosCert.decode(got.get());
    int p1Seat = full.ownSeatOfP1();
    assertEquals(List.of(p1Seat), decoded.voterIds(full.state.committee().size()));

    // The proven path over the SAME bits produces the SAME bytes.
    Rig proven = new Rig(0, LeiosCertEmbed.proven(), true).ready();
    Optional<byte[]> expected = proven.svc.certifyFor(1011, proven.rbHash, 1000, P0_HEX);
    assertTrue(expected.isPresent());
    assertArrayEquals(expected.get(), got.get());

    // And it passes the NETWORK check (verify, not verifyShadow).
    assertEquals(
        CertVerdict.VALID, full.ledger.verify(got.get(), full.rbHash, 1000, 1011), "network verify");
    assertTrue(full.svc.status().contains("embeds=1"), full.svc.status());
  }

  @Test
  void aWildcardAllowlistEmbedsAndAPrefixMatches() {
    for (String pools : new String[] {"*", P0_HEX.substring(0, 8)}) {
      Rig r = new Rig(0, full(pools), false).ready();
      r.wireRealVerifier();
      assertTrue(r.svc.certifyFor(1011, r.rbHash, 1000, P0_HEX).isPresent(), pools);
    }
  }

  @Test
  void aPoolOutsideTheAllowlistGetsAPlainRb() {
    Rig r = new Rig(0, full(HexFormat.of().formatHex(P1)), false).ready();
    r.wireRealVerifier();
    assertTrue(r.svc.certifyFor(1011, r.rbHash, 1000, P0_HEX).isEmpty());
    assertTrue(r.svc.certifyFor(1012, r.rbHash, 1000).isEmpty(), "unbound pool is not allowlisted");
    assertEquals(0, r.verifyCalls.get());
    assertEquals(0, r.svc.certEmbed().fullEmbeddedCount());
    assertEquals(2, r.svc.certEmbed().plainCount());
  }

  @Test
  void anInvalidFullCertificateIsNeverEmbedded() {
    // The ledger committee holds a third pool: bean's seat table differs, tau is missed there.
    LeiosBlsStakeDistribution other =
        LeiosTestStake.keyed(
            List.of(new PoolStake(P0, 100), new PoolStake(P1, 300), new PoolStake(pool(2), 900)));
    Rig r = new Rig(0, full(P0_HEX), false, other).ready();
    r.wireRealVerifier();
    assertTrue(r.svc.certifyFor(1011, r.rbHash, 1000, P0_HEX).isEmpty());
    assertEquals(1, r.verifyCalls.get());
    assertEquals(1, r.svc.certEmbed().fallbackCount(Fallback.INVALID));
    assertEquals(1, r.svc.certEmbed().plainCount());
    assertEquals(0, r.svc.certEmbed().fullEmbeddedCount());
  }

  @Test
  void aStubInvalidVerdictAlsoFallsBack() {
    Rig r = new Rig(0, full(P0_HEX), false).ready();
    r.svc.setFullCertVerifier(verdict(CertVerdict.INVALID, 0));
    assertTrue(r.svc.certifyFor(1011, r.rbHash, 1000, P0_HEX).isEmpty());
    assertEquals(1, r.svc.certEmbed().fallbackCount(Fallback.INVALID));
  }

  @Test
  void aVerifyOverBudgetFallsBackToAPlainRb() {
    Rig r = new Rig(0, new LeiosCertEmbed(Mode.FULL, P0_HEX, 20), false).ready();
    r.svc.setFullCertVerifier(verdict(CertVerdict.VALID, 600));
    long t0 = System.nanoTime();
    assertTrue(r.svc.certifyFor(1011, r.rbHash, 1000, P0_HEX).isEmpty());
    long ms = (System.nanoTime() - t0) / 1_000_000;
    assertTrue(ms < 400, "the forge thread waited " + ms + " ms, not the 600 ms verify");
    assertEquals(1, r.svc.certEmbed().fallbackCount(Fallback.BUDGET));
    assertEquals(0, r.svc.certEmbed().fullEmbeddedCount());
  }

  @Test
  void noVerifierOrNoCommitteeFallsBack() {
    Rig r = new Rig(0, full(P0_HEX), false).ready();
    assertTrue(r.svc.certifyFor(1011, r.rbHash, 1000, P0_HEX).isEmpty(), "no verifier wired");
    assertEquals(1, r.svc.certEmbed().fallbackCount(Fallback.NO_VERIFIER));
    r.svc.setFullCertVerifier(verdict(CertVerdict.UNVERIFIABLE, 0));
    assertTrue(r.svc.certifyFor(1012, r.rbHash, 1000, P0_HEX).isEmpty());
    assertEquals(2, r.svc.certEmbed().fallbackCount(Fallback.NO_VERIFIER));
  }

  @Test
  void belowTauFallsBack() {
    Rig r = new Rig(0, full(P0_HEX), false);
    r.wireRealVerifier();
    r.announce(1000, true); // no votes at all
    assertTrue(r.svc.certifyFor(1011, r.rbHash, 1000, P0_HEX).isEmpty());
    assertEquals(1, r.svc.certEmbed().fallbackCount(Fallback.BELOW_TAU));
    assertEquals(0, r.verifyCalls.get());
  }

  // ---- every other gate still wins in full mode ----

  @Test
  void everyExistingGateStillYieldsAPlainRbInFullMode() {
    // gap < min
    Rig gap = new Rig(0, full("*"), false).ready();
    gap.wireRealVerifier();
    assertTrue(gap.svc.certifyFor(1005, gap.rbHash, 1000, P0_HEX).isEmpty());
    assertTrue(gap.svc.status().contains("last-skip=gap"), gap.svc.status());

    // closure missing
    Rig noClosure = new Rig(0, full("*"), false);
    noClosure.wireRealVerifier();
    noClosure.announce(1000, false);
    noClosure.voteP1();
    assertTrue(noClosure.svc.certifyFor(1011, noClosure.rbHash, 1000, P0_HEX).isEmpty());
    assertTrue(noClosure.svc.status().contains("last-skip=no-closure"), noClosure.svc.status());

    // parent did not announce
    Rig bare = new Rig(0, full("*"), false);
    bare.wireRealVerifier();
    assertTrue(bare.svc.certifyFor(1011, rb(77), 1000, P0_HEX).isEmpty());
    assertTrue(bare.svc.status().contains("last-skip=parent-not-announcer"), bare.svc.status());

    // committee epoch != parent epoch (committee labelled epoch 1, parent in epoch 0)
    Rig mismatch = new Rig(1, full("*"), false);
    mismatch.wireRealVerifier();
    mismatch.announce(EPOCH_1 - 20, true);
    mismatch.voteP1();
    assertTrue(mismatch.svc.certifyFor(EPOCH_1, mismatch.rbHash, EPOCH_1 - 20, P0_HEX).isEmpty());
    // (The proven path reports no-cert-ready first when it has no certificate; the full path must
    // still not run: the committee is not the parent epoch's.)

    for (Rig r : List.of(gap, noClosure, bare, mismatch)) {
      assertEquals(0, r.verifyCalls.get(), "a closed gate never reaches the verifier");
      assertEquals(0, r.svc.certEmbed().fullEmbeddedCount());
    }
  }

  @Test
  void crossEpochStaysPlainUnderW42() {
    Rig r = new Rig(0, full("*"), false);
    LeiosPrototype.arm(LeiosPrototype.W42);
    r.wireRealVerifier();
    long announceSlot = EPOCH_1 - 11;
    r.announce(announceSlot, true);
    r.voteP1();
    assertTrue(r.svc.certifyFor(EPOCH_1, r.rbHash, announceSlot, P0_HEX).isEmpty());
    assertTrue(r.svc.status().contains("last-skip=cross-epoch"), r.svc.status());
    assertEquals(0, r.verifyCalls.get());
  }

  // ---- instrumentation ----

  @Test
  void theCertFullPhaseIsTimed() throws Exception {
    List<String> lines = new CopyOnWriteArrayList<>();
    ForgePhaseTimers.configureForTest(true, System::nanoTime, () -> 0L);
    ForgePhaseTimers.tapLinesForTest(lines::add);
    Rig r = new Rig(0, full(P0_HEX), false).ready();
    r.wireRealVerifier();
    assertTrue(r.svc.certifyFor(1011, r.rbHash, 1000, P0_HEX).isPresent());
    long deadline = System.currentTimeMillis() + 5_000;
    while (System.currentTimeMillis() < deadline
        && lines.stream().noneMatch(l -> l.contains("forge-cert-embed"))) {
      Thread.sleep(20);
    }
    String line =
        lines.stream().filter(l -> l.contains("forge-cert-embed")).findFirst().orElse("");
    assertTrue(line.contains("certFull="), line);
  }

  @Test
  void metricsAndSummaryCarryEveryCounter() {
    Rig r = new Rig(0, full(P0_HEX), false).ready();
    r.wireRealVerifier();
    r.svc.certifyFor(1011, r.rbHash, 1000, P0_HEX);
    String prom = r.svc.certEmbed().prometheus();
    for (String m :
        new String[] {
          "bean_leios_cert_embed_proven_embedded_total",
          "bean_leios_cert_embed_full_embedded_total 1",
          "bean_leios_cert_embed_plain_total",
          "bean_leios_cert_embed_full_fallback_total{reason=\"budget\"}",
          "bean_leios_cert_embed_full_fallback_total{reason=\"invalid\"}",
          "bean_leios_cert_embed_full_fallback_total{reason=\"below-tau\"}",
          "bean_leios_cert_embed_full_fallback_total{reason=\"no-verifier\"}"
        }) {
      assertTrue(prom.contains(m), m + "\n" + prom);
    }
    assertTrue(r.svc.certEmbed().summaryLine().contains("full-embedded=1"));
  }

  /** Measure the synchronous assemble+verify on a mainnet-sized (151 seat) committee. */
  @Test
  void measureVerifyOnA151SeatCommittee() {
    int n = 151;
    List<PoolStake> pools = new ArrayList<>();
    for (int i = 0; i < n; i++) {
      pools.add(new PoolStake(pool(i + 10), i == 0 ? 1_000 : 100));
    }
    byte[] local = pools.get(0).poolId();
    LeiosBlsStakeDistribution dist = LeiosTestStake.keyed(pools);
    LeiosProducerService svc =
        LeiosProducerService.build(
                0,
                LeiosTestStake.DEVNET_EPOCHS,
                dist,
                LeiosTestStake.operators(List.of(local)),
                List.of(local),
                PARAMS,
                new Mempool(new HashMap<>(), null, -1, 1 << 20),
                new LeiosProducerStore())
            .orElseThrow();
    svc.enableDemoWire();
    LeiosProducerService.CommitteeState st =
        LeiosProducerService.buildCommitteeState(
                0, dist, LeiosTestStake.operators(List.of(local)), List.of(local))
            .orElseThrow();
    LeiosLedgerCertVerifier ledger =
        new LeiosLedgerCertVerifier(
            LeiosTestStake.DEVNET_EPOCHS,
            e ->
                Optional.of(
                    new LeiosLedgerCertVerifier.EpochCommittee(
                        st.committee(), st.committeeKeys(), 3, 4)));
    LeiosCertEmbed embed = new LeiosCertEmbed(Mode.FULL, "*", 1_000);
    svc.setCertEmbed(embed);
    svc.setSeatEvidenceSource((e, k) -> Optional.of(LeiosSeatEvidence.none(k)));
    svc.setFullCertVerifier(
        new EbFoldingBlockSink.CertVerifier() {
          @Override
          public CertVerdict verify(byte[] c, byte[] p) {
            return CertVerdict.UNVERIFIABLE;
          }

          @Override
          public CertVerdict verify(byte[] c, byte[] p, long s) {
            return ledger.verifyShadow(c, p, s);
          }
        });
    byte[] rbHash = rb(8);
    EndorserBlock eb = new EndorserBlock(List.of(new EndorserBlock.TxRef(rb(90), 48)));
    svc.onRbAnnouncement(rbHash, 1000, eb.id());
    svc.sink().announced(new LeiosAnnounce.BlockAnnouncement(1000, eb.id(), 0));
    svc.sink().ebFetched(eb, List.of(new byte[48]));
    List<DemoLeiosNotify.Vote> votes = new ArrayList<>();
    for (int i = 1; i < n; i++) { // everyone seated but bean's own seat
      byte[] id = pools.get(i).poolId();
      if (st.committee().voterId(id).isEmpty()) {
        continue;
      }
      votes.add(
          new DemoLeiosNotify.Vote(
              rbHash,
              st.committee().voterId(id).orElseThrow(),
              BlsVote.signDemoVote(LeiosTestStake.secretFor(id), LeiosVoteTally.preimage(rbHash))));
    }
    svc.onDemoVotes(votes);
    System.out.println("MEASURED committee seats=" + st.committee().size() + " votes=" + votes.size());
    String poolHex = HexFormat.of().formatHex(local);
    assertTrue(svc.certifyFor(1011, rbHash, 1000, poolHex).isPresent(), svc.status());
    double firstMs = embed.verifyMaxMillis();
    // Second timing on a warm JIT with a fresh slot.
    long t0 = System.nanoTime();
    svc.certifyFor(1012, rbHash, 1000, poolHex);
    double warmMs = (System.nanoTime() - t0) / 1e6;
    System.out.printf(
        "MEASURED cert-embed %d seats: cold assemble+verify %.2f ms, warm %.2f ms%n",
        n, firstMs, warmMs);
    assertEquals(2, embed.fullEmbeddedCount());
  }

  // ---- F5: the forge never embeds a proven certificate its own fold sinks would refuse ----

  /** (+) Under the self-check, a proven certificate that verifies against the ledger embeds. */
  @Test
  void f5AProvenCertificateThatPassesTheSelfCheckIsEmbedded() {
    Rig r = new Rig(0, LeiosCertEmbed.proven(), true).ready();
    r.svc.setEmbedSelfCheck(r.counting(r.ledger));
    Optional<byte[]> cert = r.svc.certifyFor(1011, r.rbHash, 1000, P0_HEX);
    assertTrue(cert.isPresent(), r.svc.status());
    assertEquals(1, r.verifyCalls.get(), "the proven certificate was checked once");
    assertEquals(CertVerdict.VALID, r.ledger.verifyShadow(cert.get(), r.rbHash, 1000));
    assertEquals(0, r.svc.embedSelfRefusedCount());
    assertEquals(1, r.svc.certEmbed().provenEmbeddedCount());
  }

  /**
   * (−) A proven certificate the self-check does not call VALID (INVALID, UNVERIFIABLE, or over the
   * embed budget) is not embedded: the forge falls back to a plain RB instead of forging a CertRB
   * that its own adoption would refuse, which would leave the chain store ahead of the ledger.
   */
  @Test
  void f5AProvenCertificateThatFailsTheSelfCheckIsNotEmbedded() {
    // Without the check (observe-only posture, or no wiring) the same rig embeds: the control.
    Rig control = new Rig(0, LeiosCertEmbed.proven(), true).ready();
    assertTrue(control.svc.certifyFor(1011, control.rbHash, 1000, P0_HEX).isPresent());

    long slot = 1011;
    for (EbFoldingBlockSink.CertVerifier check :
        List.of(
            verdict(CertVerdict.INVALID, 0),
            verdict(CertVerdict.UNVERIFIABLE, 0),
            EbFoldingBlockSink.CertVerifier.NOT_WIRED,
            verdict(CertVerdict.VALID, 600))) {
      Rig r = new Rig(0, LeiosCertEmbed.proven(), true).ready();
      r.svc.setEmbedSelfCheck(check);
      assertTrue(r.svc.certifyFor(slot, r.rbHash, 1000, P0_HEX).isEmpty(), r.svc.status());
      assertEquals(1, r.svc.embedSelfRefusedCount());
      assertEquals(0, r.svc.certEmbed().provenEmbeddedCount());
      assertEquals(1, r.svc.certEmbed().plainCount());
      assertTrue(r.svc.status().contains("last-skip=self-check-"), r.svc.status());
    }
  }

  /**
   * R2-1 (−): the production judge ({@link LeiosProducerService#ledgerSelfCheck}) never waits for a
   * committee to be built inside the embed budget. Here building it blocks (as on the tracker
   * monitor): the forge returns a plain RB well within the budget, counted as cold-committee on the
   * shared observation, and the committee is built off the forge thread. (+) Once built, the next
   * slot embeds.
   */
  @Test
  void f5AColdCommitteeIsNotWaitedForAndIsBuiltForTheNextSlot() throws Exception {
    Rig r = new Rig(0, LeiosCertEmbed.proven(), true).ready();
    java.util.concurrent.CountDownLatch trackerFree = new java.util.concurrent.CountDownLatch(1);
    java.util.concurrent.atomic.AtomicInteger builds = new java.util.concurrent.atomic.AtomicInteger();
    LeiosLedgerCertVerifier blocking =
        new LeiosLedgerCertVerifier(
            LeiosTestStake.DEVNET_EPOCHS,
            e -> {
              builds.incrementAndGet();
              try {
                trackerFree.await();
              } catch (InterruptedException ie) {
                Thread.currentThread().interrupt();
              }
              return Optional.of(
                  new LeiosLedgerCertVerifier.EpochCommittee(
                      r.state.committee(), r.state.committeeKeys(), 3, 4));
            });
    LeiosCertObservation shared = new LeiosCertObservation();
    r.svc.setCertObservation(shared);
    r.svc.setEmbedSelfCheckIfWarm(LeiosProducerService.ledgerSelfCheck(blocking));

    long t0 = System.nanoTime();
    assertTrue(r.svc.certifyFor(1011, r.rbHash, 1000, P0_HEX).isEmpty(), r.svc.status());
    long ms = (System.nanoTime() - t0) / 1_000_000;
    assertTrue(ms < 1_000, "the forge did not wait for the committee: " + ms + " ms");
    assertEquals(
        1, r.svc.embedSelfRefusedCount(LeiosCertObservation.SelfCheckRefusal.COLD_COMMITTEE));
    assertTrue(shared.statusLine().contains("self-check-refused=1[cold-committee=1]"),
        shared.statusLine());
    assertTrue(
        shared.prometheus().contains(
            "bean_leios_cert_self_check_refused_total{reason=\"cold-committee\"} 1\n"),
        shared.prometheus());

    // A second cold slot while the build is still blocked: refused again, no second build queued.
    assertTrue(r.svc.certifyFor(1012, r.rbHash, 1000, P0_HEX).isEmpty());
    trackerFree.countDown();
    long deadline = System.nanoTime() + 5_000_000_000L;
    while (blocking.verifyShadowIfWarm(new byte[0], r.rbHash, 1000).isEmpty()
        && System.nanoTime() < deadline) {
      Thread.sleep(10);
    }
    assertEquals(1, builds.get(), "one off-thread build");

    Optional<byte[]> cert = r.svc.certifyFor(1013, r.rbHash, 1000, P0_HEX);
    assertTrue(cert.isPresent(), r.svc.status());
    assertEquals(2, r.svc.embedSelfRefusedCount());
  }

  /** R2-1: without a ledger verifier the production judge refuses every proven certificate. */
  @Test
  void f5TheProductionJudgeWithoutALedgerVerifierRefuses() {
    Rig r = new Rig(0, LeiosCertEmbed.proven(), true).ready();
    r.svc.setEmbedSelfCheckIfWarm(LeiosProducerService.ledgerSelfCheck(null));
    assertTrue(r.svc.certifyFor(1011, r.rbHash, 1000, P0_HEX).isEmpty());
    assertEquals(
        1, r.svc.embedSelfRefusedCount(LeiosCertObservation.SelfCheckRefusal.UNVERIFIABLE));
  }

  private static EbFoldingBlockSink.CertVerifier verdict(CertVerdict v, long sleepMs) {
    return new EbFoldingBlockSink.CertVerifier() {
      @Override
      public CertVerdict verify(byte[] cert, byte[] parent) {
        return CertVerdict.UNVERIFIABLE;
      }

      @Override
      public CertVerdict verify(byte[] cert, byte[] parent, long parentSlot) {
        try {
          Thread.sleep(sleepMs);
        } catch (InterruptedException e) {
          Thread.currentThread().interrupt();
        }
        return v;
      }
    };
  }
}
